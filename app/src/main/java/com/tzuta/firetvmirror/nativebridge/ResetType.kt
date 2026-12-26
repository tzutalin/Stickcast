package com.tzuta.firetvmirror.nativebridge

/** reset_type_t values passed to [AirPlayNative.Listener.onVideoReset] (uxplay lib/raop.h order). */
object ResetType {
    const val NOHOLD = 0
    const val RTP_SHUTDOWN = 1
    const val HLS_SHUTDOWN = 2
    const val HLS_EOS = 3
    const val ON_VIDEO_PLAY = 4
    const val RTP_TO_HLS_TEARDOWN = 5

    /** The HLS session is over (sender shut it down or stream ended): the cast should stop. */
    fun endsCast(type: Int): Boolean = type == HLS_SHUTDOWN || type == HLS_EOS

    /** Mirroring is handing over to a cast: mirror audio/decoder must be released. */
    fun handsOverToCast(type: Int): Boolean = type == RTP_TO_HLS_TEARDOWN

    /** The mirror stream was torn down while the connection may stay open: mirroring is over. */
    fun endsMirror(type: Int): Boolean = type == RTP_SHUTDOWN
}
