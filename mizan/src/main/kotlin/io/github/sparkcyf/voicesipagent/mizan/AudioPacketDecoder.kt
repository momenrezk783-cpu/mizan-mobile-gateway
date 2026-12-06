package io.github.sparkcyf.voicesipagent.mizan

import android.media.MediaCodec
import android.media.MediaFormat
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class DecodedAudio(val samples: ShortArray, val sampleRate: Int, val channels: Int = 1)

/**
 * The browser pipeline is documented as "mp3" but streaming providers actually
 * send independent RIFF/WAV packets (Google and ElevenLabs PCM streams) while
 * the buffered ElevenLabs fallback sends MP3. Detect the real container instead
 * of trusting the status label.
 */
object AudioPacketDecoder {
    private const val MAX_BYTES = 8 * 1024 * 1024

    fun decode(bytes: ByteArray): DecodedAudio? {
        if (bytes.size < 2 || bytes.size > MAX_BYTES) return null
        return when {
            WavDecoder.looksLikeWav(bytes) -> WavDecoder.decode(bytes)
            looksLikeMp3(bytes) -> Mp3Decoder.decode(bytes)
            (bytes.size and 1) == 0 -> DecodedAudio(rawPcm16(bytes), 24_000, 1)
            else -> null
        }
    }

    private fun looksLikeMp3(bytes: ByteArray): Boolean {
        if (bytes.size >= 3 && bytes[0] == 'I'.code.toByte() && bytes[1] == 'D'.code.toByte() && bytes[2] == '3'.code.toByte()) return true
        return bytes.size >= 2 && (bytes[0].toInt() and 0xff) == 0xff && (bytes[1].toInt() and 0xe0) == 0xe0
    }

    private fun rawPcm16(bytes: ByteArray): ShortArray {
        val out = ShortArray(bytes.size / 2)
        for (i in out.indices) {
            val lo = bytes[2 * i].toInt() and 0xff
            val hi = bytes[2 * i + 1].toInt()
            out[i] = ((hi shl 8) or lo).toShort()
        }
        return out
    }
}

object WavDecoder {
    fun looksLikeWav(bytes: ByteArray): Boolean =
        bytes.size >= 12 && ascii(bytes, 0, 4) == "RIFF" && ascii(bytes, 8, 4) == "WAVE"

    fun decode(bytes: ByteArray): DecodedAudio? {
        if (!looksLikeWav(bytes) || bytes.size > 8 * 1024 * 1024) return null
        var position = 12
        var channels = 1
        var sampleRate = 24_000
        var bits = 16
        var dataStart = -1
        var dataLength = 0
        while (position + 8 <= bytes.size) {
            val id = ascii(bytes, position, 4)
            val length = leInt(bytes, position + 4)
            if (length < 0) return null
            val body = position + 8
            if (id == "fmt " && length >= 16 && body + 16 <= bytes.size) {
                channels = leShort(bytes, body + 2)
                sampleRate = leInt(bytes, body + 4)
                bits = leShort(bytes, body + 14)
            } else if (id == "data") {
                dataStart = body
                dataLength = minOf(length, bytes.size - body)
                if (dataLength <= 0) return null
                break
            }
            position = body + length + (length and 1)
        }
        if (dataStart < 0 || channels !in 1..2 || sampleRate !in 8_000..48_000) return null
        val bytesPerSample = bits / 8
        if (bytesPerSample !in 1..4) return null
        val frames = dataLength / (bytesPerSample * channels)
        if (frames <= 0) return null
        val mono = ShortArray(frames)
        for (frame in 0 until frames) {
            var sum = 0
            for (channel in 0 until channels) {
                sum += readSample(bytes, dataStart + (frame * channels + channel) * bytesPerSample, bytesPerSample)
            }
            mono[frame] = (sum / channels).toShort()
        }
        return DecodedAudio(mono, sampleRate, 1)
    }

    private fun readSample(bytes: ByteArray, offset: Int, size: Int): Int = when (size) {
        1 -> ((bytes[offset].toInt() and 0xff) - 128) shl 8
        2 -> {
            val lo = bytes[offset].toInt() and 0xff
            val hi = bytes[offset + 1].toInt()
            ((hi shl 8) or lo).toShort().toInt()
        }
        3 -> {
            val b0 = bytes[offset].toInt() and 0xff
            val b1 = bytes[offset + 1].toInt() and 0xff
            val b2 = bytes[offset + 2].toInt()
            ((b2 shl 16) or (b1 shl 8) or b0) shr 8
        }
        else -> {
            val b0 = bytes[offset].toInt() and 0xff
            val b1 = bytes[offset + 1].toInt() and 0xff
            val b2 = bytes[offset + 2].toInt() and 0xff
            val b3 = bytes[offset + 3].toInt()
            ((b3 shl 24) or (b2 shl 16) or (b1 shl 8) or b0) shr 16
        }
    }

    private fun ascii(bytes: ByteArray, offset: Int, length: Int): String =
        String(bytes, offset, length, Charsets.US_ASCII)

    private fun leShort(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)

    private fun leInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8) or
            ((bytes[offset + 2].toInt() and 0xff) shl 16) or ((bytes[offset + 3].toInt() and 0xff) shl 24)
}

/** Best-effort MP3 decode for the buffered TTS fallback. Streaming packets are WAV. */
object Mp3Decoder {
    private const val MAX_BYTES = 8 * 1024 * 1024

    fun decode(input: ByteArray): DecodedAudio? {
        if (input.size > MAX_BYTES) return null
        var codec: MediaCodec? = null
        return try {
            codec = MediaCodec.createDecoderByType("audio/mpeg")
            codec.configure(MediaFormat.createAudioFormat("audio/mpeg", 24_000, 1), null, null, 0)
            codec.start()
            val out = ShortBuffer(MAX_BYTES / 2)
            var sampleRate = 24_000
            var channels = 1
            var offset = 0
            var inputDone = false
            val info = MediaCodec.BufferInfo()
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                if (!inputDone) {
                    val index = codec.dequeueInputBuffer(10_000)
                    if (index >= 0) {
                        val buffer = codec.getInputBuffer(index) ?: continue
                        buffer.clear()
                        val count = minOf(buffer.remaining(), input.size - offset)
                        if (count > 0) buffer.put(input, offset, count)
                        offset += count
                        inputDone = offset >= input.size
                        codec.queueInputBuffer(index, 0, count, 0,
                            if (inputDone) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0)
                    }
                }
                when (val index = codec.dequeueOutputBuffer(info, 10_000)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val format = codec.outputFormat
                        sampleRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE, sampleRate)
                        channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT, channels).coerceIn(1, 2)
                    }
                    MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    else -> if (index >= 0) {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0) {
                            buffer.position(info.offset)
                            buffer.limit(info.offset + info.size)
                            val shorts = buffer.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                            out.append(shorts)
                        }
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                }
            }
            val samples = out.toArray()
            if (samples.isEmpty()) return null
            DecodedAudio(downmix(samples, channels), sampleRate, 1)
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
        }
    }

    private fun downmix(samples: ShortArray, channels: Int): ShortArray {
        if (channels <= 1) return samples
        val frames = samples.size / channels
        return ShortArray(frames) { frame ->
            var sum = 0
            for (c in 0 until channels) sum += samples[frame * channels + c]
            (sum / channels).toShort()
        }
    }

    private class ShortBuffer(capacity: Int) {
        private var data = ShortArray(capacity.coerceAtLeast(1024))
        var size = 0
            private set

        fun append(source: java.nio.ShortBuffer) {
            val count = source.remaining()
            if (size + count > data.size) data = data.copyOf((size + count).coerceAtMost(MAX_BYTES / 2))
            if (size + count > data.size) return // hard cap
            source.get(data, size, count)
            size += count
        }

        fun toArray(): ShortArray = data.copyOf(size)
    }
}
