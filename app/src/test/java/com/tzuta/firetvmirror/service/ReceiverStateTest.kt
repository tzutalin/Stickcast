package com.tzuta.firetvmirror.service

import com.tzuta.firetvmirror.service.ReceiverEvent as E
import com.tzuta.firetvmirror.service.ReceiverState as S
import org.junit.Assert.assertEquals
import org.junit.Test

class ReceiverStateTest {
    @Test fun readyToMirroringOnVideoFormat() = assertEquals(S.Mirroring(1920, 1080), reduce(S.Ready, E.VideoFormat(1920, 1080)))

    @Test fun mirroringToReadyOnClosed() = assertEquals(S.Ready, reduce(S.Mirroring(1920, 1080), E.Closed(0)))

    @Test fun secondConnectionReplacesFirst() {
        var s: S = S.Mirroring(1920, 1080)
        s = reduce(s, E.Connected)
        s = reduce(s, E.VideoFormat(1280, 720))
        assertEquals(S.Mirroring(1280, 720), s)
    }

    @Test fun mirrorToHlsSwitch() = assertEquals(S.Casting("http://localhost/a.m3u8"), reduce(S.Mirroring(1920, 1080), E.HlsPlay("http://localhost/a.m3u8")))

    @Test fun castingToReadyOnHlsStop() = assertEquals(S.Ready, reduce(S.Casting("u"), E.HlsStop))

    @Test fun castingToMirroringOnVideoFormat() = assertEquals(S.Mirroring(1280, 720), reduce(S.Casting("u"), E.VideoFormat(1280, 720)))

    @Test fun networkLostStopsThenRestarts() {
        assertEquals(S.Stopped, reduce(S.Ready, E.NetworkLost))
        assertEquals(S.Stopped, reduce(S.Mirroring(1, 1), E.NetworkLost))
        assertEquals(S.Stopped, reduce(S.Stopped, E.NetworkAvailable))
        assertEquals(S.Ready, reduce(S.Stopped, E.Started))
    }

    @Test fun stoppedIgnoresSessionEvents() {
        assertEquals(S.Stopped, reduce(S.Stopped, E.VideoFormat(1, 1)))
        assertEquals(S.Stopped, reduce(S.Stopped, E.HlsPlay("u")))
        assertEquals(S.Stopped, reduce(S.Stopped, E.Closed(0)))
    }
}
