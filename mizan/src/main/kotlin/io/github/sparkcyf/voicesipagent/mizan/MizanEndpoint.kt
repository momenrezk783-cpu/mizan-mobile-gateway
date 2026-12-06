package io.github.sparkcyf.voicesipagent.mizan

import io.github.sparkcyf.voicesipagent.voice.CallEndpoint
import io.github.sparkcyf.voicesipagent.voice.CallLeg
import io.github.sparkcyf.voicesipagent.voice.EndpointStatus
import io.github.sparkcyf.voicesipagent.voice.EndpointStatusListener
import io.github.sparkcyf.voicesipagent.voice.HangupCause
import io.github.sparkcyf.voicesipagent.voice.IncomingCallHandler
import io.github.sparkcyf.voicesipagent.voice.PcmFormat
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.ThreadLocalRandom
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.atomic.AtomicInteger

data class MizanDeviceInfo(
    val appVersion: String,
    val androidSdk: Int,
    val shizuku: String,
    val audioReady: Boolean,
    val networkQuality: String,
    val batteryOptimized: Boolean,
)

/**
 * Mizan cloud agent as an outbound-only [CallEndpoint].
 *
 * Readiness is driven by the signed heartbeat, never by credentials alone: a
 * revoked device or an unreachable server reports not-ready so the gateway keeps
 * incoming calls on the phone instead of answering into silence.
 */
class MizanEndpoint(
    private val credentialsProvider: () -> MizanCredentials?,
    private val deviceInfo: () -> MizanDeviceInfo,
    private val logger: (String) -> Unit,
    private val format: PcmFormat = PcmFormat.NARROWBAND,
    private val onHumanHandoff: () -> Unit = {},
    private val apiClient: okhttp3.OkHttpClient = MizanApi.defaultApiClient(),
    private val wsClient: okhttp3.OkHttpClient = MizanApi.defaultWebSocketClient(),
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "mizan-control").apply { isDaemon = true }
    },
    private val worker: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "mizan-leg").apply { isDaemon = true }
    },
) : CallEndpoint {
    override val name = "mizan"

    @Volatile override var status = EndpointStatus(false, "Mizan disabled")
        private set

    @Volatile private var activeLeg: MizanLeg? = null
    @Volatile private var tenantSlug: String? = null
    @Volatile private var running = false
    @Volatile private var consecutiveFailures = 0

    private val statusListeners = CopyOnWriteArrayList<EndpointStatusListener>()
    private val ids = AtomicInteger(1)
    private var nextBeat: ScheduledFuture<*>? = null
    private var generation = 0L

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
    fun start() {
        if (!running) {
            running = true
            generation++
            tenantSlug = null
            consecutiveFailures = 0
            setStatus(false, "Connecting to Mizan")
            scheduleBeat(0)
        }
    }

    @Synchronized
    fun stop() {
        running = false
        generation++
        nextBeat?.cancel(false)
        nextBeat = null
        activeLeg?.onEndpointClosed()
        activeLeg = null
        setStatus(false, "Mizan disabled")
    }

    @Synchronized
    fun refresh() {
        if (!running) return
        generation++
        nextBeat?.cancel(false)
        scheduleBeat(0)
    }

    @Synchronized
    fun networkLost() {
        if (!running) return
        setStatus(false, "Network unavailable")
        refresh()
    }

    override fun dial(target: String, caller: io.github.sparkcyf.voicesipagent.voice.Party, line: Int?): CallLeg {
        val previous = activeLeg
        val leg = MizanLeg("m${ids.getAndIncrement()}", target, this, format, worker, scheduler)
        activeLeg = leg
        leg.addListener(object : CallLeg.Listener {
            override fun onStateChanged(leg: CallLeg, state: io.github.sparkcyf.voicesipagent.voice.LegState) {
                logger("mizan leg ${leg.id} -> $state")
            }
        })
        when {
            !status.ready -> leg.failNow(HangupCause.UNAVAILABLE)
            previous != null && previous !== leg -> leg.failNow(HangupCause.BUSY)
            else -> leg.start()
        }
        if (activeLeg === leg && leg.state == io.github.sparkcyf.voicesipagent.voice.LegState.ENDED) activeLeg = null
        return leg
    }

    internal fun apiOrNull(): MizanApi? {
        val credentials = credentialsProvider() ?: return null
        if (!credentials.valid || MizanServer.normalize(credentials.serverUrl) == null) return null
        return MizanApi(credentials, apiClient, wsClient)
    }

    internal fun log(message: String) = logger(message)

    internal fun setTenant(slug: String) {
        if (slug.isBlank()) return
        tenantSlug = slug
        if (status.ready) setStatus(true, "Mizan ready ($slug)")
    }

    internal fun onLegEnded(leg: MizanLeg) {
        if (activeLeg === leg) activeLeg = null
    }

    internal fun onHumanHandoff() = onHumanHandoff.invoke()

    fun reportMissedCall() {
        event("missed-${java.util.UUID.randomUUID()}", "call_missed", null, null, null)
    }

    internal fun event(eventId: String, type: String, sessionId: String?, outcome: String?, detail: String?) {
        val api = apiOrNull() ?: return
        worker.execute { api.event(eventId, type, sessionId, outcome, detail) }
    }

    private fun scheduleBeat(delayMillis: Long) {
        val expectedGeneration = generation
        nextBeat = scheduler.schedule({ beat(expectedGeneration) }, delayMillis, TimeUnit.MILLISECONDS)
    }

    private fun beat(expectedGeneration: Long) {
        val api = apiOrNull()
        if (api == null) {
            synchronized(this) {
                if (expectedGeneration != generation) return
                setStatus(false, "Mizan enrollment required")
                scheduleBeat(30_000)
            }
            return
        }
        val result = readHeartbeat(api)
        synchronized(this) {
            if (expectedGeneration != generation) return
            applyHeartbeat(result)
        }
    }

    private fun readHeartbeat(api: MizanApi): MizanApi.HeartbeatResult? {
        val info = runCatching { deviceInfo() }.getOrNull()
        val active = activeLeg?.isActive() == true
        return api.heartbeat(
            activeCall = active,
            appVersion = info?.appVersion ?: "unknown",
            androidSdk = info?.androidSdk ?: 0,
            shizuku = info?.shizuku ?: "unknown",
            audioReady = info?.audioReady ?: false,
            networkQuality = info?.networkQuality ?: "unknown",
            batteryOptimized = info?.batteryOptimized ?: false,
        )
    }

    private fun applyHeartbeat(result: MizanApi.HeartbeatResult?) {
        if (result != null) {
            consecutiveFailures = 0
            tenantSlug = result.tenantSlug.ifBlank { tenantSlug }
            if (result.activeSessionId != null && activeLeg == null) {
                setStatus(false, "Mizan session already active")
            } else {
                setStatus(true, "Mizan ready${tenantSlug?.let { " ($it)" } ?: ""}")
            }
            val delay = result.heartbeatIntervalSeconds.coerceIn(15, 300) * 1000L
            scheduleBeat(delay)
        } else {
            consecutiveFailures++
            setStatus(false, "Mizan heartbeat failed")
            val delay = (5_000L shl (consecutiveFailures - 1).coerceIn(0, 4)).coerceAtMost(60_000L)
                + ThreadLocalRandom.current().nextLong(0, 2_500)
            scheduleBeat(delay)
        }
    }

    private fun setStatus(ready: Boolean, detail: String) {
        val next = EndpointStatus(ready, detail)
        if (next == status) return
        status = next
        statusListeners.forEach { it.onStatusChanged(this, next) }
    }
}
