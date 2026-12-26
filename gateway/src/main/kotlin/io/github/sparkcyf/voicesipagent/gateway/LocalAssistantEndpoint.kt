package io.github.sparkcyf.voicesipagent.gateway

import io.github.sparkcyf.voicesipagent.voice.AbstractCallLeg
import io.github.sparkcyf.voicesipagent.voice.CallEndpoint
import io.github.sparkcyf.voicesipagent.voice.CallLeg
import io.github.sparkcyf.voicesipagent.voice.EndpointStatus
import io.github.sparkcyf.voicesipagent.voice.EndpointStatusListener
import io.github.sparkcyf.voicesipagent.voice.FrameClockListener
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.IncomingCallHandler
import io.github.sparkcyf.voicesipagent.voice.LegDirection
import io.github.sparkcyf.voicesipagent.voice.LegState
import io.github.sparkcyf.voicesipagent.voice.MediaPort
import io.github.sparkcyf.voicesipagent.voice.Party
import io.github.sparkcyf.voicesipagent.voice.PcmFormat
import java.util.ArrayDeque
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.sin

/**
 * One on-device assistant conversation. Implementations are fed caller PCM in the endpoint's fixed
 * [PcmFormat] and return assistant PCM frames when they are ready. [pollFrame] must never block.
 */
interface LocalAudioPipeline {
    fun createSession(remote: Party, line: Int?): Session

    interface Session {
        fun onFrame(frame: ShortArray)
        fun pollFrame(): ShortArray?
        fun close()
    }
}

/**
 * Outbound-only endpoint used as the B side of a call bridge for an on-device assistant.
 *
 * The bridge sees it exactly like a SIP or cloud-agent leg: once this leg connects, the bridge
 * answers the inbound cellular leg and cross-connects media. Caller audio arrives through
 * [MediaPort.writeFrame]; assistant audio is pulled from [MediaPort.readFrame] by the bridge's
 * clock (normally the cellular tap), so a slow pipeline can never stall the call clock.
 */
class LocalAssistantEndpoint(
    private val pipeline: LocalAudioPipeline,
    private val format: PcmFormat = PcmFormat.WIDEBAND,
    private val answerDelayMs: Long = 250,
    private val log: (String) -> Unit = {},
) : CallEndpoint, AutoCloseable {
    override val name = "local-assistant"

    @Volatile private var closed = false
    @Volatile private var activeLeg: LocalAssistantLeg? = null
    private val ids = AtomicInteger(1)
    private val statusListeners = CopyOnWriteArrayList<EndpointStatusListener>()
    private val scheduler: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "local-assistant").apply { isDaemon = true } }

    override val status: EndpointStatus
        get() = if (closed) EndpointStatus(false, "local assistant stopped")
        else EndpointStatus(true, "local assistant ready")

    override fun setIncomingCallHandler(handler: IncomingCallHandler?) {
        // Outbound-only endpoint: the cellular leg owns the caller side.
    }

    override fun addStatusListener(listener: EndpointStatusListener) {
        statusListeners.addIfAbsent(listener)
    }

    override fun removeStatusListener(listener: EndpointStatusListener) {
        statusListeners.remove(listener)
    }

    @Synchronized
    override fun dial(target: String, caller: Party, line: Int?): CallLeg {
        val previous = activeLeg
        val session = if (!closed && (previous == null || previous.state == LegState.ENDED)) {
            runCatching { pipeline.createSession(caller, line) }
                .onFailure { log("local assistant session failed: ${it.message}") }
                .getOrNull()
        } else null
        val leg = LocalAssistantLeg(
            id = "a${ids.getAndIncrement()}",
            target = target,
            caller = caller,
            line = line,
            session = session,
            format = format,
            onEnded = { ended ->
                synchronized(this@LocalAssistantEndpoint) {
                    if (activeLeg === ended) activeLeg = null
                }
            },
        )
        when {
            closed -> leg.fail(HangupCause.UNAVAILABLE)
            previous != null && previous.state != LegState.ENDED -> {
                session?.close()
                leg.fail(HangupCause.BUSY)
            }
            session == null -> leg.fail(HangupCause.UNAVAILABLE)
            else -> {
                activeLeg = leg
                leg.proceed()
                if (answerDelayMs <= 0) {
                    leg.connect()
                } else {
                    scheduler.schedule({
                        synchronized(this@LocalAssistantEndpoint) {
                            if (!closed && activeLeg === leg) leg.connect()
                        }
                    }, answerDelayMs, TimeUnit.MILLISECONDS)
                }
            }
        }
        if (activeLeg === leg && leg.state == LegState.ENDED) activeLeg = null
        return leg
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        val leg = activeLeg
        activeLeg = null
        scheduler.shutdownNow()
        leg?.hangup(HangupCause.UNAVAILABLE)
        statusListeners.forEach { it.onStatusChanged(this, status) }
    }

    private class LocalAssistantLeg(
        id: String,
        target: String,
        caller: Party,
        line: Int?,
        private val session: LocalAudioPipeline.Session?,
        format: PcmFormat,
        private val onEnded: (LocalAssistantLeg) -> Unit,
    ) : AbstractCallLeg(id, "local-assistant", LegDirection.OUTBOUND, caller, target, line) {
        private val sessionClosed = AtomicBoolean(false)
        private val port = session?.let { LocalAssistantPort(it, format) }

        fun proceed() {
            transition(LegState.PROCEEDING)
        }

        fun connect() {
            val p = port ?: return
            if (state == LegState.ENDED) return
            if (transition(LegState.CONNECTED)) publishMedia(p)
        }

        fun fail(cause: HangupCause) {
            closeSession()
            transition(LegState.ENDED, cause)
            onEnded(this)
        }

        override fun ring() = Unit

        override fun answer() = Unit

        override fun hangup(cause: HangupCause) {
            closeSession()
            transition(LegState.ENDED, cause)
            onEnded(this)
        }

        override fun sendDtmf(digit: Char, durationMs: Int) = Unit

        private fun closeSession() {
            if (sessionClosed.compareAndSet(false, true)) {
                runCatching { session?.close() }
            }
        }
    }

    private class LocalAssistantPort(
        private val session: LocalAudioPipeline.Session,
        override val format: PcmFormat,
    ) : MediaPort {
        override val isClockSource = false

        override fun setClockListener(listener: FrameClockListener?) = Unit

        override fun readFrame(): ShortArray {
            val frame = runCatching { session.pollFrame() }.getOrNull() ?: return format.silence()
            if (frame.size == format.frameSamples) return frame.copyOf()
            val out = format.silence()
            frame.copyInto(out, 0, 0, minOf(frame.size, out.size))
            return out
        }

        override fun writeFrame(frame: ShortArray) {
            // The bridge/clock thread must never block on the pipeline, and the caller may reuse
            // its buffer, so hand the session a copy and swallow pipeline faults here.
            runCatching { session.onFrame(frame.copyOf()) }
        }
    }
}

/**
 * Diagnostic pipeline for proving the on-device call path before ASR/model/TTS are wired in: it
 * plays a short ready tone, then echoes caller audio after a fixed delay. This is a test aid, not
 * an assistant voice; real pipelines implement [LocalAudioPipeline] in the app module.
 */
class DiagnosticLocalAudioPipeline(
    private val format: PcmFormat = PcmFormat.WIDEBAND,
    greetingFrames: Int = 18,
    private val echoDelayFrames: Int = 15,
    private val maxQueuedFrames: Int = 250,
) : LocalAudioPipeline {
    private val greetingFrameCount = greetingFrames.coerceAtLeast(0)

    override fun createSession(remote: Party, line: Int?): LocalAudioPipeline.Session =
        DiagnosticSession(format, greetingFrameCount, echoDelayFrames, maxQueuedFrames)

    private class DiagnosticSession(
        private val format: PcmFormat,
        private var greetingRemaining: Int,
        private val echoDelayFrames: Int,
        private val maxQueuedFrames: Int,
    ) : LocalAudioPipeline.Session {
        private val pending = ArrayDeque<ShortArray>()
        private var greetingIndex = 0
        private var echoDelayRemaining = echoDelayFrames

        @Volatile private var closed = false

        @Synchronized
        override fun onFrame(frame: ShortArray) {
            if (closed) return
            pending.add(frame.copyOf())
            while (pending.size > maxQueuedFrames) pending.pollFirst()
        }

        @Synchronized
        override fun pollFrame(): ShortArray? {
            if (closed) return null
            if (greetingRemaining > 0) {
                greetingRemaining--
                return toneFrame(greetingIndex++)
            }
            if (echoDelayRemaining > 0) {
                echoDelayRemaining--
                return null
            }
            if (pending.isEmpty()) return null
            return pending.pollFirst()
        }

        @Synchronized
        override fun close() {
            closed = true
            greetingRemaining = 0
            pending.clear()
        }

        private fun toneFrame(frameIndex: Int): ShortArray {
            val out = ShortArray(format.frameSamples)
            val base = frameIndex.toLong() * format.frameSamples
            for (i in out.indices) {
                val phase = 2.0 * PI * TONE_HZ * (base + i) / format.sampleRate
                out[i] = (sin(phase) * TONE_AMPLITUDE).toInt().toShort()
            }
            return out
        }
    }

    private companion object {
        const val TONE_HZ = 880.0
        const val TONE_AMPLITUDE = 6000.0
    }
}
