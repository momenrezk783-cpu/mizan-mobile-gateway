package io.github.sparkcyf.voicesipagent.mizan

import kotlin.math.ceil
import kotlin.math.floor

/**
 * Streaming mono PCM16 resampler. Keeps a fractional phase and a short input
 * tail between calls so 20 ms cellular frames and 200 ms TTS packets share one
 * continuous timeline. Downsampling uses a box low-pass over the source width
 * before interpolation to avoid obvious aliasing in 24 kHz speech.
 */
class PcmResampler(private val inputRate: Int, private val outputRate: Int) {
    init {
        require(inputRate in 8_000..48_000 && outputRate in 8_000..48_000) { "Unsupported PCM rate" }
    }

    private val step = inputRate.toDouble() / outputRate
    private var pending = ShortArray(0)
    private var phase = 0.0
    private val width = if (step > 1.0) ceil(step).toInt().coerceAtLeast(1) else 1

    @Synchronized
    fun process(input: ShortArray): ShortArray {
        if (input.isEmpty()) return ShortArray(0)
        if (inputRate == outputRate) return input.copyOf()
        val merged = ShortArray(pending.size + input.size)
        pending.copyInto(merged, 0)
        input.copyInto(merged, pending.size)

        val estimate = (merged.size / step).toInt() + 2
        val out = ShortArray(estimate)
        var count = 0
        while (phase < merged.size - width) {
            val index = floor(phase).toInt().coerceAtLeast(0)
            val next = (index + 1).coerceAtMost(merged.size - 1)
            val frac = phase - index
            val interpolated: Double
            if (width == 1) {
                interpolated = merged[index] * (1.0 - frac) + merged[next] * frac
            } else {
                var sum = 0
                var used = 0
                for (k in 0 until width) {
                    val at = index + k
                    if (at < merged.size) { sum += merged[at].toInt(); used++ }
                }
                val average = if (used == 0) 0.0 else sum.toDouble() / used
                interpolated = average * (1.0 - frac) + average * frac
            }
            out[count++] = interpolated.toInt().coerceIn(-32768, 32767).toShort()
            phase += step
        }
        val consumed = floor(phase).toInt().coerceAtMost(merged.size)
        pending = if (consumed < merged.size) merged.copyOfRange(consumed, merged.size) else ShortArray(0)
        phase -= consumed
        return out.copyOf(count)
    }

    @Synchronized
    fun reset() {
        pending = ShortArray(0)
        phase = 0.0
    }
}
