package com.tzuta.firetvmirror.nativebridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ResetTypeTest {
    @Test
    fun valuesMatchRaopH() {
        assertEquals(listOf(0, 1, 2, 3, 4, 5), listOf(
            ResetType.NOHOLD, ResetType.RTP_SHUTDOWN, ResetType.HLS_SHUTDOWN,
            ResetType.HLS_EOS, ResetType.ON_VIDEO_PLAY, ResetType.RTP_TO_HLS_TEARDOWN,
        ))
    }

    @Test
    fun onlyHlsEndTypesEndTheCast() {
        assertTrue(ResetType.endsCast(2))
        assertTrue(ResetType.endsCast(3))
        for (t in listOf(0, 1, 4, 5)) assertFalse(ResetType.endsCast(t))
        assertTrue(ResetType.handsOverToCast(5))
        assertFalse(ResetType.handsOverToCast(2))
    }

    @Test
    fun onlyRtpShutdownEndsMirror() {
        assertTrue(ResetType.endsMirror(1))
        for (t in listOf(0, 2, 3, 4, 5)) assertFalse(ResetType.endsMirror(t))
    }
}
