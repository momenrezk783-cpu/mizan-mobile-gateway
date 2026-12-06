package io.github.sparkcyf.voicesipagent.mizan

import io.github.sparkcyf.voicesipagent.voice.FrameClockListener
import io.github.sparkcyf.voicesipagent.voice.MediaPort
import io.github.sparkcyf.voicesipagent.voice.PcmFormat
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

/**
 * Bridge between the cellular 20 ms clock (8 kHz or 16 kHz PCM16) and the Mizan
 * WebSocket (16 kHz linear16 uplink, WAV/MP3 24 kHz downlink).
 *
 * Both directions are bounded: TTS packets that arrive faster than the call can
 * play are capped at 30 seconds, preserving the beginning of a buffered reply, and the uplink queue has a hard 500 ms cap so a
 * stalled socket cannot grow memory without limit.
 */
class MizanMediaPort(
    override val format: PcmFormat,
    private val targetUplinkRate: Int = 16_000,
    private val sendUplink: (ByteArray) -> Unit,
    private val onBargeIn: () -> Unit,
    private val log: (String) -> Unit = {},
) : MediaPort {
    override val isClockSource = false

    private val outbound = ArrayBlockingQueue<ShortArray>(1_500)
    private val uplink = PcmResampler(format.sampleRate, targetUplinkRate)
    private var downlink = PcmResampler(24_000, format.sampleRate)
    private var downlinkRate = 24_000
    private var chunk = ShortArray(0)

    private var voicedRun = 0
    private var lastBargeIn = 0L
    private var lastOutboundAt = 0L
    private var interrupted = false
    private var droppedOutbound = 0L

    val framesSent = AtomicLong()
    val framesReceived = AtomicLong()
    val dropped = AtomicLong()

    override fun setClockListener(listener: FrameClockListener?) {
        // The cellular tap drives the bridge clock; this side is clockless.
    }

    override fun readFrame(): ShortArray {
        val frame = outbound.poll() ?: return format.silence()
        lastOutboundAt = android.os.SystemClock.elapsedRealtime()
        return frame
    }

    override fun writeFrame(frame: ShortArray) {
        val resampled = uplink.process(frame)
        if (resampled.isNotEmpty()) {
            sendUplink(encodePcm16Le(resampled))
            framesSent.incrementAndGet()
        }
        maybeBargeIn(frame)
    }

    @Synchronized
    fun onDecoded(audio: DecodedAudio) {
        if (interrupted || audio.samples.isEmpty()) return
        if (audio.sampleRate != downlinkRate) {
            downlink = PcmResampler(audio.sampleRate, format.sampleRate)
            downlinkRate = audio.sampleRate
        }
        val resampled = downlink.process(audio.samples)
        if (resampled.isEmpty()) return
        val merged = ShortArray(chunk.size + resampled.size)
        chunk.copyInto(merged, 0)
        resampled.copyInto(merged, chunk.size)
        var offset = 0
        while (offset + format.frameSamples <= merged.size) {
            val frame = merged.copyOfRange(offset, offset + format.frameSamples)
            if (!outbound.offer(frame)) {
                dropped.incrementAndGet()
                droppedOutbound++
            }
            framesReceived.incrementAndGet()
            offset += format.frameSamples
        }
        chunk = if (offset < merged.size) merged.copyOfRange(offset, merged.size) else ShortArray(0)
    }

    @Synchronized
    fun beginReply() { interrupted = false }

    @Synchronized
    fun finishReply() {
        if (!interrupted && chunk.isNotEmpty()) outbound.offer(chunk.copyOf(format.frameSamples))
        chunk = ShortArray(0)
        downlink.reset()
    }

    @Synchronized
    fun clearDownlink() {
        outbound.clear()
        chunk = ShortArray(0)
        downlink.reset()
    }

    private fun encodePcm16Le(samples: ShortArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val value = samples[i].toInt()
            out[2 * i] = value.toByte()
            out[2 * i + 1] = (value shr 8).toByte()
        }
        return out
    }

    private fun maybeBargeIn(frame: ShortArray) {
        var peak = 0
        for (sample in frame) {
            val value = abs(sample.toInt())
            if (value > peak) peak = value
        }
        if (peak > BARGE_IN_PEAK) voicedRun++ else voicedRun = 0
        val now = android.os.SystemClock.elapsedRealtime()
        val speakingRecently = outbound.isNotEmpty() || (lastOutboundAt > 0 && now - lastOutboundAt < 200)
        if (voicedRun >= 4 && speakingRecently && now - lastBargeIn > 900) {
            lastBargeIn = now
            voicedRun = 0
            synchronized(this) {
                interrupted = true
                clearDownlink()
            }
            onBargeIn()
            log("barge-in detected; interrupted agent audio")
        }
    }

    fun hasQueuedAudio(): Boolean = outbound.isNotEmpty()

    fun stats(): String =
        "sent=${framesSent.get()} received=${framesReceived.get()} dropped=${dropped.get()} downlinkQueue=${outbound.size}"

    private companion object {
        const val BARGE_IN_PEAK = 900
    }
}
