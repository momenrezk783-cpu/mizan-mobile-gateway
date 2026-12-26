package io.github.sparkcyf.voicesipagent.mizan

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PcmResamplerTest {

    @Test
    fun `same rate returns a copy untouched`() {
        val input = shortArrayOf(1, -2, 3, -4)
        val output = PcmResampler(16_000, 16_000).process(input)
        assertArrayEquals(input, output)
        assertTrue(input !== output)
    }

    @Test
    fun `empty input returns empty output`() {
        assertEquals(0, PcmResampler(24_000, 16_000).process(ShortArray(0)).size)
    }

    @Test
    fun `downsampling 24k to 16k keeps about two of every three samples`() {
        val input = ShortArray(240) { it.toShort() }
        val output = PcmResampler(24_000, 16_000).process(input)
        // Streaming keeps the filter-width tail pending, so one chunk can be a
        // sample or two short of the exact ratio.
        assertTrue("got ${output.size}", output.size in 158..160)
    }

    @Test
    fun `upsampling 8k to 16k roughly doubles the length`() {
        val resampler = PcmResampler(8_000, 16_000)
        val first = resampler.process(ShortArray(100) { it.toShort() })
        val second = resampler.process(ShortArray(100) { (it + 100).toShort() })
        assertTrue("two chunks yield about 400 samples, got ${first.size + second.size}",
            first.size + second.size in 396..400)
    }

    @Test
    fun `chunked processing matches one continuous stream`() {
        val signal = ShortArray(480) { ((it * 37) % 2000 - 1000).toShort() }

        val oneShot = PcmResampler(24_000, 16_000).process(signal)

        val chunked = PcmResampler(24_000, 16_000)
        val joined = chunked.process(signal.copyOfRange(0, 97)) +
            chunked.process(signal.copyOfRange(97, 201)) +
            chunked.process(signal.copyOfRange(201, signal.size))

        assertArrayEquals(oneShot, joined)
    }

    @Test
    fun `full-scale input is handled without throwing`() {
        val input = ShortArray(400) { if (it % 2 == 0) Short.MAX_VALUE else Short.MIN_VALUE }
        val output = PcmResampler(48_000, 16_000).process(input)
        assertTrue(output.isNotEmpty())
    }

    @Test
    fun `unsupported rates are refused`() {
        try {
            PcmResampler(4_000, 16_000)
            throw AssertionError("expected an exception")
        } catch (expected: IllegalArgumentException) {
            // ok
        }
    }
}
