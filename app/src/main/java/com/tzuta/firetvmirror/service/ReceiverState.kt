package com.tzuta.firetvmirror.service

sealed interface ReceiverState {
    /** Native server not running (starting up, failed, or no network). */
    object Stopped : ReceiverState

    /** Advertised and waiting for a sender. */
    object Ready : ReceiverState

    data class Mirroring(val w: Int, val h: Int) : ReceiverState

    data class Casting(val url: String) : ReceiverState
}

sealed interface ReceiverEvent {
    object Started : ReceiverEvent
    object Stopped : ReceiverEvent
    object Connected : ReceiverEvent
    data class VideoFormat(val w: Int, val h: Int) : ReceiverEvent
    data class HlsPlay(val url: String) : ReceiverEvent
    object HlsStop : ReceiverEvent
    data class Closed(val reason: Int) : ReceiverEvent
    object NetworkLost : ReceiverEvent
    object NetworkAvailable : ReceiverEvent
}

/** Pure state machine. While [ReceiverState.Stopped], only [ReceiverEvent.Started] leaves the state. */
fun reduce(state: ReceiverState, event: ReceiverEvent): ReceiverState = when (event) {
    ReceiverEvent.Started -> if (state == ReceiverState.Stopped) ReceiverState.Ready else state
    ReceiverEvent.Stopped, ReceiverEvent.NetworkLost -> ReceiverState.Stopped
    // The restart (and the Started event) is driven by the service; availability alone changes nothing.
    ReceiverEvent.NetworkAvailable -> state
    ReceiverEvent.Connected -> state
    // A (new) mirroring stream always takes over, including from a cast or an older mirror session.
    is ReceiverEvent.VideoFormat -> if (state == ReceiverState.Stopped) state else ReceiverState.Mirroring(event.w, event.h)
    is ReceiverEvent.HlsPlay -> if (state == ReceiverState.Stopped) state else ReceiverState.Casting(event.url)
    ReceiverEvent.HlsStop -> if (state is ReceiverState.Casting) ReceiverState.Ready else state
    is ReceiverEvent.Closed -> if (state == ReceiverState.Stopped) state else ReceiverState.Ready
}
