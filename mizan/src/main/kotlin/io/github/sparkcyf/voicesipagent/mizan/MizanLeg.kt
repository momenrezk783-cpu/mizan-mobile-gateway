package io.github.sparkcyf.voicesipagent.mizan

import io.github.sparkcyf.voicesipagent.voice.AbstractCallLeg
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.LegDirection
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.Party
import io.github.sparkcyf.voicesipagent.voice.PcmFormat
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * One Mizan voice session as an outbound [io.github.sparkcyf.voicesipagent.voice.CallLeg].
 * Reservations and sockets are retried before the call is answered; after answer a
 * socket loss ends the call rather than leaving the caller in dead air.
 */
class MizanLeg internal constructor(
    id: String,
    target: String,
    private val endpoint: MizanEndpoint,
    private val format: PcmFormat,
    private val worker: ExecutorService,
    private val scheduler: ScheduledExecutorService,
) : AbstractCallLeg(id, "mizan", LegDirection.OUTBOUND, Party(target), target) {

    @Volatile private var socket: WebSocket? = null
    @Volatile private var port: MizanMediaPort? = null
    @Volatile private var ticket: MizanApi.Ticket? = null
    @Volatile private var apiUsed: MizanApi? = null
    private val settled = AtomicBoolean(false)
    private val answered = AtomicBoolean(false)
    private val attempts = AtomicInteger(0)
    private val writerQueue = ArrayBlockingQueue<ByteArray>(25)
    private val writerRunning = AtomicBoolean(false)
    @Volatile private var writer: Thread? = null
    @Volatile private var readyTimeout: java.util.concurrent.ScheduledFuture<*>? = null
    @Volatile private var stopping = false
    private val uplinkDrops = AtomicInteger()

    internal fun start() {
        if (endpoint.apiOrNull() == null) {
            failNow(HangupCause.UNAVAILABLE)
            return
        }
        worker.execute { attempt() }
    }

    /** Returns a leg that never reserved anything as already ended. */
    internal fun failNow(cause: HangupCause) {
        if (!settled.compareAndSet(false, true)) return
        stopping = true
        transition(LegState.ENDED, cause)
        endpoint.onLegEnded(this)
    }

    private fun attempt() {
        if (stopping) return
        val api = endpoint.apiOrNull() ?: run { failNow(HangupCause.UNAVAILABLE); return }
        apiUsed = api
        when (val reserved = api.reserveCall()) {
            is MizanApi.ReserveResult.Failed -> {
                endpoint.log("mizan reservation failed: ${reserved.reason}")
                retryOrFail(reserved.reason, reserved.retryable)
            }
            is MizanApi.ReserveResult.Ok -> open(reserved.ticket)
        }
    }

    private fun open(ticket: MizanApi.Ticket) {
        if (stopping) { apiUsed?.endCall(ticket.sessionId); return }
        this.ticket = ticket
        endpoint.setTenant(ticket.tenantSlug)
        transition(LegState.RINGING)
        val ws = apiUsed?.openSocket(ticket, Listener())
        if (ws == null) {
            apiUsed?.endCall(ticket.sessionId)
            failSession("invalid WebSocket URL")
            return
        }
        socket = ws
        readyTimeout = scheduler.schedule({
            if (!answered.get() && !settled.get()) {
                endpoint.log("mizan agent did not become ready")
                failSession("agent readiness timeout")
            }
        }, READY_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }

    private fun becomeReady() {
        if (settled.get() || answered.getAndSet(true)) return
        readyTimeout?.cancel(false)
        val current = ticket ?: return
        val media = MizanMediaPort(
            format = format,
            sendUplink = { bytes ->
                if (!writerQueue.offer(bytes)) {
                    writerQueue.poll()
                    writerQueue.offer(bytes)
                    uplinkDrops.incrementAndGet()
                }
            },
            onBargeIn = { sendControl(JSONObject().put("type", "interrupt_audio")) },
            log = endpoint::log,
        )
        port = media
        startWriter()
        if (transition(LegState.CONNECTED)) {
            publishMedia(media)
            endpoint.log("mizan session ready (${current.tenantSlug})")
            endpoint.event("answered-${current.sessionId}", "call_answered", current.sessionId, "connected", null)
        }
    }

    private fun startWriter() {
        if (!writerRunning.compareAndSet(false, true)) return
        writer = Thread({
            try {
                while (writerRunning.get()) {
                    val bytes = writerQueue.poll(200, TimeUnit.MILLISECONDS) ?: continue
                    val ws = socket ?: break
                    if (!ws.send(ByteString.of(*bytes))) {
                        uplinkDrops.incrementAndGet()
                        Thread.sleep(20)
                    }
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                writerRunning.set(false)
            }
        }, "mizan-uplink").apply { isDaemon = true; start() }
    }

    private fun sendControl(json: JSONObject) {
        socket?.send(json.toString())
    }

    private fun retryOrFail(reason: String, retryable: Boolean) {
        val attempt = attempts.incrementAndGet()
        if (retryable && attempt <= MAX_PRE_ANSWER_RETRIES && !settling()) {
            val delay = 700L * attempt
            endpoint.log("mizan connect retry $attempt in ${delay}ms")
            scheduler.schedule({ attempt() }, delay, TimeUnit.MILLISECONDS)
            return
        }
        endpoint.event("missed-${id}-$attempt", "call_missed", null, "gateway_unavailable", reason)
        finish(HangupCause.UNAVAILABLE, "reservation_failed")
    }

    private fun failSession(reason: String) {
        if (settled.get()) return
        val current = ticket
        val attempt = attempts.incrementAndGet()
        if (current != null) endpoint.event("provider-${current.sessionId}-$attempt", "provider_error",
            current.sessionId, "socket", reason)
        if (attempt <= MAX_PRE_ANSWER_RETRIES && !answered.get()) {
            closeSocket()
            port?.clearDownlink()
            current?.let { apiUsed?.endCall(it.sessionId) }
            scheduler.schedule({ attempt() }, 800L * attempt, TimeUnit.MILLISECONDS)
            return
        }
        finish(HangupCause.NETWORK_ERROR, "socket_failure")
    }

    private fun settling(): Boolean = stopping || settled.get() || state == LegState.ENDED

    private fun closeSocket() {
        readyTimeout?.cancel(false)
        writerRunning.set(false)
        writer?.interrupt()
        writer = null
        val ws = socket
        socket = null
        runCatching { ws?.close(1000, "session ended") }
    }

    private fun finish(cause: HangupCause, outcome: String) {
        if (!settled.compareAndSet(false, true)) return
        stopping = true
        readyTimeout?.cancel(false)
        closeSocket()
        port?.clearDownlink()
        port = null
        publishMedia(null)
        val current = ticket
        transition(LegState.ENDED, cause)
        endpoint.onLegEnded(this)
        if (current != null) {
            endpoint.event("ended-${current.sessionId}", "call_ended", current.sessionId, outcome, cause.name)
            worker.execute { apiUsed?.endCall(current.sessionId) }
        }
    }

    internal fun onEndpointClosed() {
        finish(HangupCause.NORMAL, "gateway_stopped")
    }

    internal fun isActive(): Boolean = state == LegState.CONNECTED && !settled.get()

    override fun ring() = Unit

    override fun answer() = Unit

    override fun hangup(cause: HangupCause) {
        stopping = true
        closeSocket()
        finish(cause, "local_hangup")
    }

    override fun sendDtmf(digit: Char, durationMs: Int) = Unit

    private inner class Listener : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) {
            endpoint.log("mizan socket open")
            webSocket.send(JSONObject().put("type", "audio_format").put("encoding", "linear16").toString())
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            if (settled.get()) return
            try {
                val json = JSONObject(text)
                when (json.optString("type")) {
                    "status" -> {
                        when (json.optString("status")) {
                            "ready" -> becomeReady()
                            "error" -> endpoint.log("mizan status error")
                        }
                    }
                    "error" -> {
                        endpoint.log("mizan agent error")
                        if (!answered.get()) failSession("agent_error")
                    }
                    "handoff" -> {
                        val current = ticket
                        endpoint.log("mizan requested human intervention")
                        current?.let {
                            endpoint.event("handoff-${it.sessionId}", "handoff_requested", it.sessionId,
                                json.optString("status").ifBlank { "human_required" }, "callback_only_no_live_transfer")
                        }
                        endpoint.onHumanHandoff()
                    }
                }
            } catch (_: Exception) {
                // Unknown control frames are ignored; audio uses binary frames.
            }
        }

        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            if (settled.get()) return
            val decoded = AudioPacketDecoder.decode(bytes.toByteArray())
            if (decoded == null) {
                endpoint.log("mizan audio packet could not be decoded")
                return
            }
            port?.onDecoded(decoded)
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            endpoint.log("mizan socket failure: ${t.javaClass.simpleName}")
            if (!settled.get()) failSession("socket_failure")
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (!settled.get()) finish(HangupCause.NORMAL, "socket_closed_$code")
        }
    }

    private companion object {
        const val READY_TIMEOUT_SECONDS = 12L
        const val MAX_PRE_ANSWER_RETRIES = 2
    }
}
