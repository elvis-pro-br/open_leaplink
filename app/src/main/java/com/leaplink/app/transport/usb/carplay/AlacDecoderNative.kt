package com.leaplink.app.transport.usb.carplay

import android.util.Log
import java.io.Closeable

/**
 * Pacote ALAC (Apple Lossless) do CarPlay → PCM 16 bits little-endian, para o mesmo
 * reprodutor do LPCM. O C10 não tem `audio/alac` no MediaCodec (nem por hardware
 * nem por software), então o decoder de referência da Apple vai embutido
 * (`libleaplink_alac`, `cpp/alac/`, Apache-2.0).
 */
class AlacDecoderNative private constructor(private var handle: Long) : Closeable {
    /** PCM do pacote; vazio se o pacote não decodifica. */
    @Synchronized
    fun decode(packet: ByteArray): ByteArray {
        if (handle == 0L || packet.isEmpty()) return EMPTY
        return nativeDecode(handle, packet) ?: EMPTY
    }

    @Synchronized
    override fun close() {
        val current = handle
        handle = 0L
        if (current != 0L) nativeDestroy(current)
    }

    companion object {
        private const val TAG = "leaplink-carplay-alac"
        private val EMPTY = ByteArray(0)

        /** Amostras por pacote quando o SETUP não diz (`spf`): o padrão do AirPlay. */
        const val DEFAULT_FRAME_LENGTH = 352

        val available: Boolean by lazy {
            runCatching { System.loadLibrary("leaplink_alac"); true }
                .onFailure { Log.w(TAG, "ALAC decoder library unavailable", it) }
                .getOrDefault(false)
        }

        /** Null sem a biblioteca nativa ou com parâmetros que o decoder recusa. */
        fun create(frameLength: Int, sampleRate: Int, channels: Int): AlacDecoderNative? {
            if (!available) return null
            val length = if (frameLength > 0) frameLength else DEFAULT_FRAME_LENGTH
            val handle = runCatching { nativeCreate(length, sampleRate, channels, 16) }.getOrDefault(0L)
            return if (handle == 0L) null else AlacDecoderNative(handle)
        }

        @JvmStatic private external fun nativeCreate(frameLength: Int, sampleRate: Int, channels: Int, bitDepth: Int): Long
        @JvmStatic private external fun nativeDecode(handle: Long, packet: ByteArray): ByteArray?
        @JvmStatic private external fun nativeDestroy(handle: Long)
    }
}
