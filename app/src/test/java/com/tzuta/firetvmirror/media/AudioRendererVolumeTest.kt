package com.tzuta.firetvmirror.media

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
        val frames = CopyOnWriteArrayList<Long>() // pts of decoded frames
        val flushes = AtomicInteger()
        @Volatile var gate: CountDownLatch? = null // when set, decode() blocks until opened
        @Volatile private var entered = CountDownLatch(1) // armed together with the gate
        /** Gates the next decode and returns once armed; use [awaitGatedDecode] to wait for it. */
        fun armGate() { entered = CountDownLatch(1); gate = CountDownLatch(1) }
        /** Waits until the renderer thread is blocked inside the gated decode. */
        fun awaitGatedDecode() = assertTrue("decode never reached the gate", entered.await(2, TimeUnit.SECONDS))
        @Volatile var failNext = false
        @Volatile var released = false
        override fun decode(data: ByteArray, ptsUs: Long) {
            gate?.let { g -> entered.countDown(); g.await(5, TimeUnit.SECONDS) }
            if (failNext) { failNext = false; throw IllegalStateException("boom") }
            frames.add(ptsUs)
        }
        override fun flush() { flushes.incrementAndGet() }
        override fun setGain(gain: Float) { gains.add(gain) }
        override fun release() { released = true }
    }

    private val created = CopyOnWriteArrayList<FakeBackend>()
    private val renderer = AudioRenderer(backendFactory = { gain -> FakeBackend(gain).also { created.add(it) } })

    @After
    fun tearDown() = renderer.releaseAndWait()

    private fun idle(r: AudioRenderer = renderer) = assertTrue("renderer did not go idle", r.awaitIdle())

    @Test
    fun volumeSetBeforeConfigureIsAppliedAfter() {
        renderer.setVolumeDb(-30f)
        renderer.configure(ct = 8, spf = 480)
        renderer.queue(ByteArray(10), 0)
        idle()
        assertEquals(AacEld.gainFromDb(-30f), created.single().initialGain, 1e-6f)
    }

    @Test
    fun volumeAfterStartReachesBackend() {
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 0)
        idle()
        renderer.setVolumeDb(-144f)
        idle()
        assertEquals(0f, created.single().gains.last(), 0f)
    }

    @Test
    fun volumeSurvivesReconfigure() {
        renderer.setVolumeDb(-20f)
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 0)
        idle()
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 1)
        idle()
        assertEquals(2, created.size)
        assertEquals(AacEld.gainFromDb(-20f), created[1].initialGain, 1e-6f)
        assertTrue(created[0].released)
    }

    @Test
    fun nonEldIsIgnored() {
        renderer.configure(ct = 2, spf = 352) // ALAC
        renderer.queue(ByteArray(10), 0)
        idle()
        assertTrue(created.isEmpty())
    }

    @Test
    fun unsupportedDecoderIsIgnored() {
        val calls = AtomicInteger()
        val r = AudioRenderer(backendFactory = { calls.incrementAndGet(); null })
        r.configure(8, 480)
        repeat(5) { r.queue(ByteArray(10), it.toLong()) }
        idle(r)
        assertEquals("factory asked once, no retry on later frames", 1, calls.get())
        r.releaseAndWait()
    }

    @Test
    fun queueIsBoundedAndDropsOldest() {
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 0)
        idle()
        val b = created.single()
        b.armGate()
        renderer.queue(ByteArray(10), 1) // blocks inside decode
        b.awaitGatedDecode()
        for (i in 2L..60L) renderer.queue(ByteArray(10), i)
        b.gate!!.countDown()
        idle()
        // 0 and 1 decoded, then only the newest bounded batch survives (12), ending at 60.
        assertEquals(60L, b.frames.last())
        assertTrue("decoded ${b.frames.size}", b.frames.size <= 2 + 12)
        assertEquals(49L, b.frames[2])
    }

    @Test
    fun flushReachesBackendAndDropsEarlierData() {
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 0)
        idle()
        val b = created.single()
        b.armGate()
        renderer.queue(ByteArray(10), 1) // in flight
        b.awaitGatedDecode()
        for (i in 2L..6L) renderer.queue(ByteArray(10), i) // stale
        renderer.flush()
        renderer.queue(ByteArray(10), 100)
        b.gate!!.countDown()
        idle()
        assertEquals(1, b.flushes.get())
        assertEquals(listOf(0L, 1L, 100L), b.frames.toList())
    }

    @Test
    fun errorRestartsBackendAfterBackoff() {
        val now = AtomicLong(10_000)
        val clockCalls = AtomicInteger()
        val r = AudioRenderer(
            backendFactory = { g -> FakeBackend(g).also { created.add(it) } },
            clock = { clockCalls.incrementAndGet(); now.get() },
        )
        r.configure(8, 480)
        r.queue(ByteArray(10), 0)
        idle(r)
        created[0].failNext = true
        r.queue(ByteArray(10), 1) // throws -> backend released
        idle(r)
        assertTrue(created[0].released)
        r.queue(ByteArray(10), 2) // inside backoff window: no new backend
        idle(r)
        assertEquals(1, created.size)
        now.addAndGet(1_000)
        r.queue(ByteArray(10), 3)
        idle(r)
        assertEquals(2, created.size)
        assertEquals(listOf(3L), created[1].frames.toList())
        r.releaseAndWait()
    }

    @Test
    fun releaseIsIdempotentAndRendererIsReusable() {
        renderer.release() // before configure: no-op
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 0)
        idle()
        renderer.release()
        renderer.release()
        renderer.queue(ByteArray(10), 1) // not configured: ignored
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 2)
        idle()
        assertEquals(2, created.size)
        assertEquals(listOf(2L), created[1].frames.toList())
        renderer.releaseAndWait()
        assertTrue(created[1].released)
        renderer.releaseAndWait()
    }

    @Test
    fun staleThreadDoesNotConsumeNewSessionCommands() {
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 0)
        idle()
        val old = created.single()
        old.armGate()
        renderer.queue(ByteArray(10), 1) // old thread stuck in decode
        old.awaitGatedDecode()
        renderer.release() // non-blocking even though the old thread is stuck
        renderer.configure(8, 480)
        renderer.queue(ByteArray(10), 2)
        idle()
        assertEquals(2, created.size)
        assertEquals(listOf(2L), created[1].frames.toList())
        old.gate!!.countDown()
    }
}
