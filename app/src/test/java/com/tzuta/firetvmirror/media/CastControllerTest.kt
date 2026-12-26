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
    private val errors = mutableListOf<String>()
    private val controller = CastController(player) { m, _ -> errors += m }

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

    private fun ready(durationMs: Long = 60_000, positionMs: Long = 0) {
        player.state = PlayerFacade.State.READY
        player.durationMs = durationMs
        player.positionMs = positionMs
    }

    @Test
    fun playWhileActiveReplacesMedia() {
        var changes = 0
        controller.onActiveChanged = { changes++ }
        controller.play("a", 0f)
        controller.play("b", 5f)
        assertEquals(1, changes)
        assertEquals(listOf("setMediaItem(a)", "prepare", "play", "setMediaItem(b)", "prepare", "seekTo(5000)", "play"), player.calls)
    }

    @Test
    fun scrubAndRateIgnoredWhenInactive() {
        controller.scrub(10f)
        controller.rate(1f)
        controller.rate(0f)
        controller.togglePause()
        assertTrue(player.calls.isEmpty())
    }

    @Test
    fun bufferingWithKnownDurationAtZeroIsNotReady() {
        controller.play("u", 0f)
        player.state = PlayerFacade.State.BUFFERING
        player.durationMs = 60_000
        player.positionMs = 0
        controller.refresh()
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), controller.playbackInfo(), 0f)
        player.positionMs = 4_000 // rebuffering mid-stream is still reported
        controller.refresh()
        assertEquals(60f, controller.playbackInfo()[0], 0f)
    }

    @Test
    fun endedLatchesUntilPlay() {
        controller.play("a", 0f)
        player.state = PlayerFacade.State.ENDED
        controller.refresh()
        player.state = PlayerFacade.State.READY // e.g. a late scrub: still reported ended
        ready()
        controller.refresh()
        assertTrue(controller.playbackInfo()[0] < 0f)
        controller.play("b", 0f)
        ready(positionMs = 1_000)
        controller.refresh()
        assertArrayEquals(floatArrayOf(60f, 1f, 1f), controller.playbackInfo(), 0f)
    }

    @Test
    fun stopAfterNaturalEndedClearsEverything() {
        var active = false
        controller.onActiveChanged = { active = it }
        controller.play("a", 0f)
        player.state = PlayerFacade.State.ENDED
        controller.refresh()
        assertTrue(controller.playbackInfo()[0] < 0f)
        controller.stop()
        assertFalse(active)
        assertArrayEquals(floatArrayOf(0f, 0f, 0f), controller.playbackInfo(), 0f)
    }

    @Test
    fun startZeroDoesNotSeek() {
        controller.play("a", 0f)
        assertFalse(player.calls.any { it.startsWith("seekTo") })
    }

    @Test
    fun rateOnEndedJustPlays() {
        controller.play("a", 0f)
        player.state = PlayerFacade.State.ENDED
        controller.refresh()
        controller.rate(1f)
        assertEquals("play", player.calls.last())
        assertFalse(player.calls.any { it.startsWith("seekTo") })
    }

    @Test
    fun commandsRefreshSnapshotImmediately() {
        controller.play("a", 0f)
        ready()
        controller.refresh()
        controller.scrub(30f)
        assertEquals(30f, controller.playbackInfo()[1], 0f)
        controller.rate(0f)
        assertEquals(0f, controller.playbackInfo()[2], 0f)
    }

    @Test
    fun playerErrorIsLoggedViaInjectedLogger() {
        controller.play("a", 0f)
        controller.onPlayerError(RuntimeException("x"))
        assertEquals(listOf("player error"), errors)
    }

    @Test
    fun mimeSelection() {
        assertTrue(CastMedia.isHls("http://localhost:7000/master.m3u8"))
        assertTrue(CastMedia.isHls("http://localhost:7000/master.M3U8?token=a.mp4"))
        assertTrue(CastMedia.isHls("https://h/x.m3u8#frag"))
        assertFalse(CastMedia.isHls("https://h/video.mp4"))
        assertFalse(CastMedia.isHls("https://h/video.mp4?playlist=x.m3u8"))
        assertFalse(CastMedia.isHls("https://h/stream"))
    }
}
