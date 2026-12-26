package com.tzuta.firetvmirror.media

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AudioRendererVolumeTest {
    private class FakeBackend(val initialGain: Float) : AudioRenderer.Backend {
        val gains = CopyOnWriteArrayList<Float>().apply { add(initialGain) }
        val frames = CopyOnWriteArrayList<Int>()
        val done = CountDownLatch(1)
        @Volatile var released = false
        override fun decode(data: ByteArray, ptsUs: Long) { frames.add(data.size); done.countDown() }
        override fun flush() = Unit
        override fun setGain(gain: Float) { gains.add(gain) }
        override fun release() { released = true }
    }

    private val created = CopyOnWriteArrayList<FakeBackend>()
    private val renderer = AudioRenderer(backendFactory = { gain -> FakeBackend(gain).also { created.add(it) } })

    @After
    fun tearDown() = renderer.release()

    @Test
    fun volumeSetBeforeConfigureIsAppliedAfter() {
        renderer.setVolumeDb(-30f)
        renderer.configure(ct = 8, spf = 480)
        renderer.queue(ByteArray(10), 0)
        val backend = awaitBackend()
        assertEquals(AacEld.gainFromDb(-30f), backend.initialGain, 1e-6f)
    }

    @Test
    fun volumeAfterStartReachesBackend() {
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 0)
        val backend = awaitBackend()
        renderer.setVolumeDb(-144f)
        awaitUntil { backend.gains.last() == 0f }
        assertEquals(0f, backend.gains.last(), 0f)
    }

    @Test
    fun volumeSurvivesReconfigure() {
        renderer.setVolumeDb(-20f)
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 0)
        awaitBackend()
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 1)
        awaitUntil { created.size == 2 }
        assertEquals(2, created.size)
        assertEquals(AacEld.gainFromDb(-20f), created[1].initialGain, 1e-6f)
        assertTrue(created[0].released)
    }

    @Test
    fun nonEldIsIgnored() {
        renderer.configure(ct = 2, spf = 352) // ALAC
        renderer.queue(ByteArray(10), 0)
        Thread.sleep(100) // let the renderer thread process the frame
        renderer.release()
        assertTrue(created.isEmpty())
    }

    @Test
    fun unsupportedDecoderIsIgnored() {
        val r = AudioRenderer(backendFactory = { null })
        r.configure(8, 480)
        r.queue(ByteArray(10), 0)
        r.release()
    }

    private fun awaitUntil(cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 2000
        while (!cond() && System.currentTimeMillis() < deadline) Thread.sleep(5)
    }

    private fun awaitBackend(): FakeBackend {
        val deadline = System.currentTimeMillis() + 2000
        while (created.isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(5)
        val b = created.firstOrNull() ?: error("backend not created")
        assertTrue(b.done.await(2, TimeUnit.SECONDS))
        return b
    }
}
