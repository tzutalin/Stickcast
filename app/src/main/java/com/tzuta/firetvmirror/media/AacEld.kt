package com.tzuta.firetvmirror.media

import kotlin.math.pow

/** AAC-ELD constants and AirPlay volume mapping. */
object AacEld {
    /** AudioSpecificConfig for ELD, 44.1 kHz stereo, 480 samples/frame (same as UxPlay audio_renderer.c). */
    val CSD_44100_STEREO: ByteArray = byteArrayOf(0xF8.toByte(), 0xE8.toByte(), 0x50, 0x00)

    const val SAMPLE_RATE = 44_100
    const val CHANNELS = 2
    const val MUTE_DB = -144f

    /** AirPlay volume (-30..0 dB, -144 = mute) to a linear gain in 0..1. */
    fun gainFromDb(db: Float): Float {
        if (db <= MUTE_DB) return 0f
        return 10.0.pow(db.coerceAtMost(0f) / 20.0).toFloat()
    }
}
