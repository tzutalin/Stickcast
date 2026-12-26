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
        val releaseCalls = AtomicInteger()
        override fun queueInput(data: ByteArray, ptsUs: Long): Boolean {
            if (failQueue) throw IllegalStateException("boom")
            queuedTypes.add(H264.splitAnnexB(data).map { H264.nalType(it) })
            return true
        }
        override fun drainOutput(onPictureSize: (Int, Int) -> Unit) = Unit
        override fun release() { released = true; releaseCalls.incrementAndGet() }
    }

    private val handles = CopyOnWriteArrayList<FakeHandle>()
    private var failNextQueue = false
    private var now = 0L
    private val sizes = CopyOnWriteArrayList<Pair<Int, Int>>()
    private lateinit var surface: Surface
    private lateinit var renderer: VideoRenderer

    private fun newRenderer(waitForIdr: Boolean = true) = VideoRenderer(
        codecFactory = { f, _ ->
            FakeHandle(f.getInteger(MediaFormat.KEY_WIDTH), f.getInteger(MediaFormat.KEY_HEIGHT))
                .also { if (failNextQueue) { it.failQueue = true; failNextQueue = false }; handles.add(it) }
        },
        onPictureSize = { w, h -> sizes.add(w to h) },
        clock = { now },
        restartIntervalMs = 60_000, // never fires on its own; tests advance [now] and send data
        waitForIdrAfterConfigure = waitForIdr,
    )

    @Before fun setUp() {
        surface = Surface(SurfaceTexture(0))
        renderer = newRenderer().also { it.setSurface(surface) }
    }

    @After fun tearDown() { renderer.release() }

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
}
