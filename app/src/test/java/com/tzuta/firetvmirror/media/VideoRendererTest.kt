package com.tzuta.firetvmirror.media

import android.graphics.SurfaceTexture
import android.media.MediaFormat
import android.view.Surface
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class VideoRendererTest {
    private fun hex(s: String): ByteArray = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    private val sc = hex("00000001")

    private val sps1080 = hex("67640028acd940780227e5c044000003000400000300f03c60c658")
    private val sps500 = hex("6764001facd94080089e7970110000030001000003003c0f183196")
    private val pps = hex("68ebe3cb22c0")
    private val idr = hex("6588840000")
    private val pFrame = hex("419a2400")

    private fun annexB(vararg nals: ByteArray) = nals.fold(ByteArray(0)) { acc, n -> acc + sc + n }

    private class FakeHandle(val width: Int, val height: Int) : VideoRenderer.CodecHandle {
        val queuedTypes = CopyOnWriteArrayList<List<Int>>()
        @Volatile var released = false
        @Volatile var failQueue = false
        @Volatile var rejectQueue = false
        val releaseCalls = AtomicInteger()
        @Volatile var gate: java.util.concurrent.CountDownLatch? = null
        override fun queueInput(data: ByteArray, ptsUs: Long): Boolean {
            gate?.await(5, java.util.concurrent.TimeUnit.SECONDS)
            if (failQueue) throw IllegalStateException("boom")
            if (rejectQueue) return false
            queuedTypes.add(H264.splitAnnexB(data).map { H264.nalType(it) })
            return true
        }
        override fun drainOutput(onPictureSize: (Int, Int) -> Unit) = Unit
        override fun release() { released = true; releaseCalls.incrementAndGet() }
    }

    private val handles = CopyOnWriteArrayList<FakeHandle>()
    private var failNextQueue = false
    private var rejectNextQueue = false
    private var factoryGate: java.util.concurrent.CountDownLatch? = null
    private var now = 0L
    private val sizes = CopyOnWriteArrayList<Pair<Int, Int>>()
    private lateinit var surface: Surface
    private lateinit var renderer: VideoRenderer

    private fun newRenderer(
        waitForIdr: Boolean = true,
        waitForIdrOnRestart: Boolean = false,
        interval: Long = 60_000,
        maxPending: Int = 30,
        clk: () -> Long = { now },
    ) = VideoRenderer(
        codecFactory = { f, _ ->
            FakeHandle(f.getInteger(MediaFormat.KEY_WIDTH), f.getInteger(MediaFormat.KEY_HEIGHT))
                .also { it.gate = factoryGate; if (failNextQueue) { it.failQueue = true; failNextQueue = false }; if (rejectNextQueue) { it.rejectQueue = true; rejectNextQueue = false }; handles.add(it) }
        },
        onPictureSize = { w, h -> sizes.add(w to h) },
        clock = clk,
        restartIntervalMs = interval, // default never fires on its own; tests advance [now] and send data
        waitForIdrAfterConfigure = waitForIdr,
        waitForIdrOnRestart = waitForIdrOnRestart,
        maxPendingBuffers = maxPending,
    )

    @Before fun setUp() {
        surface = Surface(SurfaceTexture(0))
        renderer = newRenderer().also { it.setSurface(surface) }
    }

    @After fun tearDown() { renderer.release() }

    private fun swap(r: VideoRenderer) {
        renderer.release()
        handles.clear()
        renderer = r.also { it.setSurface(surface) }
    }

    private val sei = hex("06050401020304")

    private fun settle() = assertTrue(renderer.awaitIdle())

    @Test
    fun reconfiguresOnNewSps() {
        renderer.queue(annexB(sps1080, pps), 0)
        renderer.queue(annexB(idr), 1)
        settle()
        assertEquals(1, handles.size)
        assertEquals(1920 to 1080, handles[0].width to handles[0].height)

        renderer.queue(annexB(sps500, pps), 2)
        settle()
        assertEquals(2, handles.size)
        assertTrue("old codec released", handles[0].released)
        assertFalse(handles[1].released)
        assertEquals(500 to 1080, handles[1].width to handles[1].height)
        assertEquals(listOf(1920 to 1080, 500 to 1080), sizes.toList())
    }

    @Test
    fun sameSpsDoesNotReconfigure() {
        renderer.queue(annexB(sps1080, pps), 0)
        renderer.queue(annexB(idr), 1)
        renderer.queue(annexB(sps1080, pps), 2)
        renderer.queue(annexB(pFrame), 3)
        settle()
        assertEquals(1, handles.size)
        assertFalse(handles[0].released)
        assertEquals(1, sizes.size)
    }

    @Test
    fun dropsUntilIdrAfterReconfigure() {
        renderer.queue(annexB(sps1080, pps), 0)
        renderer.queue(annexB(pFrame), 1) // dropped: no IDR yet
        renderer.queue(annexB(idr), 2)
        renderer.queue(annexB(pFrame), 3)
        settle()
        assertEquals(listOf(listOf(7, 8), listOf(5), listOf(1)), handles[0].queuedTypes.toList())

        renderer.queue(annexB(sps500, pps), 4)
        renderer.queue(annexB(pFrame), 5) // dropped again after reconfigure
        renderer.queue(annexB(idr), 6)
        settle()
        assertEquals(listOf(listOf(7, 8), listOf(5)), handles[1].queuedTypes.toList())
    }

    @Test
    fun idrWaitCanBeDisabled() {
        renderer.release()
        handles.clear()
        renderer = newRenderer(waitForIdr = false).also { it.setSurface(surface) }
        renderer.queue(annexB(sps1080, pps), 0)
        renderer.queue(annexB(pFrame), 1)
        settle()
        assertEquals(listOf(listOf(7, 8), listOf(1)), handles[0].queuedTypes.toList())
    }

    @Test
    fun codecErrorRestartsWithBackoff() {
        failNextQueue = true
        renderer.queue(annexB(sps1080, pps), 0) // codec #1 created, feeding params throws
        settle()
        assertEquals(1, handles.size)
        assertTrue(handles[0].released)

        now += 100 // inside backoff window: no restart
        renderer.queue(annexB(idr), 1)
        settle()
        assertEquals(1, handles.size)

        now += 60_000 // backoff elapsed: restart from the cached SPS/PPS, then the frame is decoded
        renderer.queue(annexB(idr), 2)
        settle()
        assertEquals(2, handles.size)
        assertEquals(listOf(listOf(7, 8), listOf(5)), handles[1].queuedTypes.toList())
    }

    @Test
    fun surfaceLossReleasesCodecAndRecreationRestarts() {
        renderer.queue(annexB(sps1080, pps), 0)
        renderer.queue(annexB(idr), 1)
        settle()
        renderer.setSurface(null)
        assertTrue(handles[0].released)
        renderer.queue(annexB(pFrame), 2) // no surface: ignored
        settle()
        assertEquals(1, handles.size)
        renderer.setSurface(Surface(SurfaceTexture(1)))
        settle()
        assertEquals(2, handles.size)
        assertEquals(listOf(7, 8), handles[1].queuedTypes[0])
    }

    @Test
    fun resetReleasesCodecAndForgetsParameters() {
        renderer.queue(annexB(sps1080, pps), 0)
        settle()
        renderer.reset()
        settle()
        assertTrue(handles[0].released)
        renderer.queue(annexB(pFrame), 1) // no cached SPS -> nothing starts
        settle()
        assertEquals(1, handles.size)
    }

    @Test
    fun releaseIsIdempotent() {
        renderer.queue(annexB(sps1080, pps), 0)
        settle()
        renderer.release()
        renderer.release()
        assertTrue(renderer.awaitTerminated())
        assertEquals(1, handles[0].releaseCalls.get())
        renderer.queue(annexB(idr), 1) // ignored, no crash
        renderer.setSurface(null)
        renderer.reset()
    }

    @Test
    fun iosSingleBufferConfiguresOnceAndIsQueuedWhole() {
        renderer.queue(annexB(sps1080, pps, sei, idr), 0)
        renderer.queue(annexB(pFrame), 1)
        settle()
        assertEquals(1, handles.size)
        assertEquals(listOf(listOf(7, 8, 6, 5), listOf(1)), handles[0].queuedTypes.toList())
    }

    @Test
    fun iosSingleBufferOnRotationReconfiguresOnceWithoutStall() {
        renderer.queue(annexB(sps1080, pps, idr), 0)
        renderer.queue(annexB(sps500, pps, sei, idr), 1)
        renderer.queue(annexB(pFrame), 2)
        settle()
        assertEquals(2, handles.size)
        assertTrue(handles[0].released)
        assertEquals(500 to 1080, handles[1].width to handles[1].height)
        assertEquals(listOf(listOf(7, 8, 6, 5), listOf(1)), handles[1].queuedTypes.toList())
    }

    @Test
    fun restartReplaysCachedIdrAccessUnitFirst() {
        renderer.queue(annexB(sps1080, pps, idr), 0)
        settle()
        handles[0].failQueue = true
        renderer.queue(annexB(pFrame), 1) // codec error
        settle()
        assertTrue(handles[0].released)
        now += 60_000
        renderer.queue(annexB(pFrame), 2) // backoff elapsed: restart
        settle()
        assertEquals(2, handles.size)
        assertEquals(listOf(listOf(7, 8, 5), listOf(1)), handles[1].queuedTypes.toList())
    }

    @Test
    fun surfaceRecreationReplaysCachedIdr() {
        renderer.queue(annexB(sps1080, pps, idr), 0)
        settle()
        renderer.setSurface(null)
        renderer.setSurface(Surface(SurfaceTexture(2)))
        settle()
        assertEquals(listOf(listOf(7, 8, 5)), handles[1].queuedTypes.toList())
    }

    @Test
    fun idrWaitGivesUpAfterCeiling() {
        renderer.queue(annexB(sps1080, pps), 0)
        renderer.queue(annexB(pFrame), 1)
        settle()
        now += 1_000
        renderer.queue(annexB(pFrame), 2) // still waiting
        settle()
        now += 1_500 // 2.5 s since configure
        renderer.queue(annexB(pFrame), 3)
        renderer.queue(annexB(pFrame), 4)
        settle()
        assertEquals(listOf(listOf(7, 8), listOf(1), listOf(1)), handles[0].queuedTypes.toList())
    }

    @Test
    fun backpressureDropsOnlyNonIdrBuffers() {
        factoryGate = java.util.concurrent.CountDownLatch(1)
        swap(newRenderer(waitForIdr = false, maxPending = 5))
        renderer.queue(annexB(sps1080, pps), 0) // renderer thread blocks feeding params
        repeat(10) { renderer.queue(annexB(pFrame), it + 1L) }
        repeat(3) { renderer.queue(annexB(idr), 20L + it) }
        repeat(5) { renderer.queue(annexB(sps1080, pps), 30L + it) }
        factoryGate!!.countDown()
        settle()
        val types = handles[0].queuedTypes.toList()
        assertEquals(3, types.count { it == listOf(5) })
        val ps = types.count { it == listOf(1) }
        assertEquals("P frames after a drop wait for the next IDR", 0, ps)
    }

    @Test
    fun backpressureDropResumesAtNextIdr() {
        factoryGate = java.util.concurrent.CountDownLatch(1)
        swap(newRenderer(waitForIdr = false, maxPending = 5))
        renderer.queue(annexB(sps1080, pps), 0)
        repeat(10) { renderer.queue(annexB(pFrame), it + 1L) }
        factoryGate!!.countDown()
        settle()
        renderer.queue(annexB(pFrame), 20) // mid-GOP after a drop: skipped
        renderer.queue(annexB(idr), 21)
        renderer.queue(annexB(pFrame), 22)
        settle()
        assertEquals(listOf(listOf(7, 8), listOf(5), listOf(1)), handles[0].queuedTypes.toList())
    }

    @Test
    fun idrWaitCeilingStartsWhenCodecStarts() {
        renderer.setSurface(null)
        renderer.queue(annexB(sps1080, pps), 0) // reconfigure stamps the wait, but no codec can start
        settle()
        now += 5_000
        renderer.setSurface(surface)
        renderer.queue(annexB(pFrame), 1) // ceiling counts from codec start, not from the SPS
        settle()
        assertEquals(listOf(listOf(7, 8)), handles[0].queuedTypes.toList())
    }

    @Test
    fun idrArrivingWithoutCodecIsCachedAndReplayedOnStart() {
        renderer.setSurface(null)
        renderer.queue(annexB(sps1080, pps), 0)
        renderer.queue(annexB(idr), 1)
        settle()
        assertEquals(0, handles.size)
        renderer.setSurface(surface)
        renderer.queue(annexB(pFrame), 2)
        settle()
        assertEquals(listOf(listOf(7, 8), listOf(5), listOf(1)), handles[0].queuedTypes.toList())
    }

    @Test
    fun failedIdrReplayKeepsWaitingForIdr() {
        swap(newRenderer(waitForIdrOnRestart = true))
        renderer.queue(annexB(sps1080, pps, idr), 0)
        settle()
        handles[0].failQueue = true
        renderer.queue(annexB(pFrame), 1) // codec error -> restart wait
        settle()
        rejectNextQueue = true
        now += 60_000
        renderer.queue(annexB(pFrame), 2) // restart; replay rejected by the codec
        settle()
        assertEquals(2, handles.size)
        assertTrue(handles[1].queuedTypes.isEmpty())
        handles[1].rejectQueue = false
        renderer.queue(annexB(idr), 3)
        settle()
        assertEquals(listOf(listOf(5)), handles[1].queuedTypes.toList())
    }

    @Test
    fun spsParseFailureFallsBackToAnnouncedSize() {
        renderer.onFormat(1280, 720)
        renderer.queue(annexB(hex("676400"), pps, idr), 0)
        settle()
        assertEquals(1, handles.size)
        assertEquals(1280 to 720, handles[0].width to handles[0].height)
        assertEquals(listOf(1280 to 720), sizes.toList())
    }

    @Test
    fun scheduledRetryActuallyRetries() {
        swap(newRenderer(interval = 50, clk = { System.currentTimeMillis() }))
        failNextQueue = true
        renderer.queue(annexB(sps1080, pps, idr), 0)
        val deadline = System.currentTimeMillis() + 5_000
        while (handles.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        settle()
        assertEquals(2, handles.size)
        assertTrue(handles[0].released)
        assertFalse(handles[1].released)
    }
}
