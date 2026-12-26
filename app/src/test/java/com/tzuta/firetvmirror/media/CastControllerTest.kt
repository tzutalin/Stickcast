package com.tzuta.firetvmirror.media

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CastControllerTest {
    private class FakePlayer : PlayerFacade {
        val calls = mutableListOf<String>()
        override var state = PlayerFacade.State.IDLE
        override var playWhenReady = false
        override var durationMs = 0L
        override var positionMs = 0L
        override var isLive = false

        override fun setMediaItem(url: String) { calls += "setMediaItem($url)" }
        override fun prepare() { calls += "prepare" }
        override fun seekTo(positionMs: Long) { calls += "seekTo($positionMs)"; this.positionMs = positionMs }
        override fun play() { calls += "play"; playWhenReady = true }
        override fun pause() { calls += "pause"; playWhenReady = false }
        override fun stop() { calls += "stop"; state = PlayerFacade.State.IDLE }
    }

    private val player = FakePlayer()
    private val controller = CastController(player)

    @Test
    fun playSeeksToStart() {
        controller.play("http://localhost:7000/a.m3u8", 12.5f)
        assertEquals(
            listOf("setMediaItem(http://localhost:7000/a.m3u8)", "prepare", "seekTo(12500)", "play"),
            player.calls,
        )
    }

    @Test
    fun rateZeroPauses() {
        controller.play("u", 0f)
        controller.rate(0f)
        assertFalse(player.playWhenReady)
        assertEquals("pause", player.calls.last())
    }

    @Test
    fun rateOnePlays() {
        controller.play("u", 0f)
        controller.rate(0f)
        controller.rate(1f)
        assertTrue(player.playWhenReady)
    }

    @Test
    fun scrubSeeks() {
        controller.play("u", 0f)
        controller.scrub(30f)
        assertEquals("seekTo(30000)", player.calls.last())
    }

    @Test
    fun playbackInfoBeforeReadyIsZero() {
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), controller.playbackInfo(), 0f)
        controller.play("u", 0f) // still IDLE/buffering with unknown duration
        controller.refresh()
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), controller.playbackInfo(), 0f)
    }

    @Test
    fun playbackInfoReportsSeconds() {
        controller.play("u", 0f)
        player.state = PlayerFacade.State.READY
        player.durationMs = 60_000
        player.positionMs = 15_000
        controller.refresh()
        assertArrayEquals(floatArrayOf(60f, 15f, 1f), controller.playbackInfo(), 0f)
    }

    @Test
    fun pausedReportsRateZero() {
        controller.play("u", 0f)
        player.state = PlayerFacade.State.READY
        player.durationMs = 60_000
        controller.rate(0f)
        controller.refresh()
        assertEquals(0f, controller.playbackInfo()[2], 0f)
    }

    @Test
    fun endedReportsNegativeDuration() {
        controller.play("u", 0f)
        player.state = PlayerFacade.State.ENDED
        player.durationMs = 60_000
        controller.refresh()
        assertTrue(controller.playbackInfo()[0] < 0f)
    }

    @Test
    fun liveDurationPositive() {
        controller.play("u", 0f)
        player.state = PlayerFacade.State.READY
        player.isLive = true
        player.durationMs = -1
        player.positionMs = 5_000
        controller.refresh()
        val info = controller.playbackInfo()
        assertTrue(info[0] > info[1])
        assertEquals(5f, info[1], 0f)
    }

    @Test
    fun errorReportsEndedAndNotifies() {
        var active = true
        controller.onActiveChanged = { active = it }
        controller.play("u", 0f)
        assertTrue(active)
        controller.onPlayerError(RuntimeException("boom"))
        assertFalse(active)
        assertTrue(controller.playbackInfo()[0] < 0f)
        assertEquals("stop", player.calls.last())
    }

    @Test
    fun stopResetsInfoAndDeactivates() {
        var active = false
        controller.onActiveChanged = { active = it }
        controller.play("u", 0f)
        controller.endLocally()
        assertTrue(controller.playbackInfo()[0] < 0f)
        controller.stop()
        assertFalse(active)
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), controller.playbackInfo(), 0f)
    }

    @Test
    fun togglePauseFlipsRate() {
        controller.play("u", 0f)
        player.state = PlayerFacade.State.READY
        player.durationMs = 60_000
        controller.togglePause()
        assertEquals(0f, controller.playbackInfo()[2], 0f)
        controller.togglePause()
        assertEquals(1f, controller.playbackInfo()[2], 0f)
    }
}
