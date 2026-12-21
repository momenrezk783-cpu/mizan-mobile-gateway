package io.github.sparkcyf.voicesipagent.mizan

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WavDecoderTest {

    private fun wav(
        sampleRate: Int = 24_000,
        channels: Int = 1,
        bits: Int = 16,
        data: ByteArray,
    ): ByteArray {
        val blockAlign = channels * bits / 8
        val byteRate = sampleRate * blockAlign
        fun le16(value: Int) = byteArrayOf((value and 0xff).toByte(), ((value shr 8) and 0xff).toByte())
        fun le32(value: Int) = byteArrayOf(
            (value and 0xff).toByte(), ((value shr 8) and 0xff).toByte(),
            ((value shr 16) and 0xff).toByte(), ((value shr 24) and 0xff).toByte(),
        )
        val header = "RIFF".toByteArray() + le32(36 + data.size) + "WAVE".toByteArray() +
            "fmt ".toByteArray() + le32(16) + le16(1) + le16(channels) + le32(sampleRate) +
            le32(byteRate) + le16(blockAlign) + le16(bits) +
            "data".toByteArray() + le32(data.size)
        return header + data
    }

    private fun pcm16(vararg samples: Int): ByteArray =
        samples.flatMap { listOf((it and 0xff).toByte(), ((it shr 8) and 0xff).toByte()) }.toByteArray()

    @Test
    fun `detects a RIFF WAVE header`() {
        assertTrue(WavDecoder.looksLikeWav(wav(data = pcm16(1))))
        assertFalse(WavDecoder.looksLikeWav("not a wav file at all".toByteArray()))
        assertNull(WavDecoder.decode("not a wav file at all".toByteArray()))
    }

    @Test
    fun `decodes mono 16-bit PCM with its rate`() {
        val decoded = WavDecoder.decode(wav(sampleRate = 24_000, data = pcm16(1000, -2000, 3000)))
        assertNotNull(decoded)
        assertEquals(24_000, decoded!!.sampleRate)
        assertEquals(1, decoded.channels)
        assertArrayEquals(shortArrayOf(1000, -2000, 3000), decoded.samples)
    }

    @Test
    fun `downmixes stereo by averaging the channels`() {
        val interleaved = pcm16(100, 300, -200, 200)
        val decoded = WavDecoder.decode(wav(channels = 2, data = interleaved))
        assertNotNull(decoded)
        assertArrayEquals(shortArrayOf(200, 0), decoded!!.samples)
    }

    @Test
    fun `reads 8-bit unsigned samples as signed PCM16`() {
        val data = byteArrayOf(0x80.toByte(), 0xff.toByte(), 0x00.toByte())
        val decoded = WavDecoder.decode(wav(bits = 8, data = data))
        assertNotNull(decoded)
        assertArrayEquals(shortArrayOf(0, 32512, -32768), decoded!!.samples)
    }

    @Test
    fun `an empty data chunk is refused`() {
        assertNull(WavDecoder.decode(wav(data = ByteArray(0))))
    }
}
