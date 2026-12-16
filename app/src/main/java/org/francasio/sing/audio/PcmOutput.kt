package org.francasio.sing.audio

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** ExoPlayer PCM encoding constants and format helpers shared across audio paths. */
internal object PcmEncoding {
    const val ENCODING_PCM_16BIT = 2
    const val ENCODING_PCM_FLOAT = 4
    const val ENCODING_PCM_24BIT = 0x20000000 // 536,870,912
    const val ENCODING_PCM_32BIT = 0x30000000 // 805,306,368

    fun isSupported(encoding: Int): Boolean = when (encoding) {
        ENCODING_PCM_16BIT, ENCODING_PCM_FLOAT, ENCODING_PCM_24BIT, ENCODING_PCM_32BIT -> true
        else -> false
    }

    fun bytesPerSample(encoding: Int): Int = when (encoding) {
        ENCODING_PCM_16BIT -> 2
        ENCODING_PCM_FLOAT -> 4
        ENCODING_PCM_24BIT -> 3
        ENCODING_PCM_32BIT -> 4
        else -> 2
    }
}

/** Encodes processed samples in the format negotiated with the audio sink. */
internal object PcmOutput {
    fun copy(input: ByteBuffer, output: ByteBuffer) {
        output.put(input)
    }

    fun write(buffer: ByteBuffer, samples: FloatArray, count: Int, encoding: Int) {
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until count) {
            val value = samples[i].let { if (it.isFinite()) it.coerceIn(-1f, 1f) else 0f }
            when (encoding) {
                PcmEncoding.ENCODING_PCM_FLOAT -> buffer.putFloat(value)
                PcmEncoding.ENCODING_PCM_16BIT -> buffer.putShort((value.toDouble() * 32768.0).toLong().coerceIn(-32768L, 32767L).toShort())
                PcmEncoding.ENCODING_PCM_24BIT -> {
                    val pcm = (value.toDouble() * 8388608.0).toLong().coerceIn(-8388608L, 8388607L).toInt()
                    buffer.put(pcm.toByte())
                    buffer.put((pcm shr 8).toByte())
                    buffer.put((pcm shr 16).toByte())
                }
                PcmEncoding.ENCODING_PCM_32BIT -> buffer.putInt((value.toDouble() * 2147483648.0).toLong().coerceIn(-2147483648L, 2147483647L).toInt())
                else -> error("Unsupported PCM encoding: $encoding")
            }
        }
    }
}
