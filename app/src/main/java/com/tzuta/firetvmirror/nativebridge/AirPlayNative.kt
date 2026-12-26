package com.tzuta.firetvmirror.nativebridge

/**
 * Kotlin face of libairplay.so (UxPlay's AirPlay protocol core).
 *
 * The native library is loaded the first time this object is touched, so code (and
 * JVM unit tests) that only use [Listener] never load it.
 *
 * All [Listener] methods are called on UxPlay's native threads. Implementations must
 * return quickly, hand work to their own threads, and must not call [stop] from inside
 * a callback (stop joins the threads that deliver callbacks).
 */
object AirPlayNative {
    init {
        System.loadLibrary("airplay")
    }

    interface Listener {
        fun onConnectionOpened()
        fun onConnectionClosed(reason: Int)
        fun onVideoFormat(width: Int, height: Int)               // from video_set_codec_and_size, H.264 only
        fun onVideoData(data: ByteArray, ptsUs: Long)             // Annex-B, ntp_time_local → µs
        fun onVideoReset(type: Int)                               // reset_type_t value
        fun onAudioFormat(ct: Int, samplesPerFrame: Int)          // ct 8 = AAC-ELD
        fun onAudioData(data: ByteArray, ptsUs: Long)
        fun onAudioFlush()
        fun onVolume(db: Float)                                   // -144..0, -144 = mute
        fun onHlsPlay(url: String, startPositionSec: Float)
        fun onHlsScrub(positionSec: Float)
        fun onHlsRate(rate: Float)
        fun onHlsStop()
        fun hlsPlaybackInfo(): FloatArray                         // [durationSec, positionSec, rate]
    }

    /** Starts the receiver and advertises it over mDNS. Returns false if already running or on failure. */
    external fun start(
        name: String,
        macAddress: String,
        keyFilePath: String,
        hlsEnabled: Boolean,
        listener: Listener,
    ): Boolean

    /** Stops the receiver; safe to call when not running. */
    external fun stop()

    /** Drops the connected sender(s) while the server and mDNS keep running; onConnectionClosed follows. */
    external fun disconnectClients()

    external fun isRunning(): Boolean
}
