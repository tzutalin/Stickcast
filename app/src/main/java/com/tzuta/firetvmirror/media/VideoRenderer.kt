package com.tzuta.firetvmirror.media

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import androidx.annotation.VisibleForTesting
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Future
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * AirPlay mirror video: Annex-B H.264 access units -> hardware MediaCodec -> Surface.
 *
 * Deviation from the plan's `VideoRenderer(surface)`: the surface is supplied via [setSurface] because it
 * can be created/destroyed independently of the stream (proven in the Phase-0 spike); SPS/PPS are cached so
 * the codec restarts whenever both a surface and parameters are available.
 *
 * All public methods are cheap and thread-safe (callers are native threads and the main thread); every
 * piece of codec state lives on one private thread. A new SPS (different bytes) reconfigures the codec
 * (rotation / resolution change); until the first IDR after that, non-IDR slices are dropped so the user
 * never sees reference-less green garbage. Reusable until [release].
 *
 * @param waitForIdrAfterConfigure drop slices until an IDR follows an SPS-triggered reconfigure.
 * @param waitForIdrOnRestart same, after a codec error / surface-recreation restart from cached SPS/PPS.
 *   Off by default: nothing in the native API can request a keyframe. A restart replays the last cached
 *   IDR access unit first (as the proven spike did), so it recovers without waiting.
 * Any IDR wait gives up after [IDR_WAIT_CEILING_MS] and decodes anyway, so a sender that never sends
 * another IDR cannot freeze the picture.
 *
 * UxPlay prepends the stored SPS+PPS to the next packet, so the first buffer (and the first after a
 * rotation) is one SPS+PPS(+SEI)+IDR access unit; it is fed to the codec as-is.
 *
 * Backpressure: at most [maxPendingBuffers] buffers wait for the renderer thread; beyond that non-IDR,
 * non-parameter buffers are dropped (IDR / SPS / PPS buffers never are).
 */
class VideoRenderer(
    private val codecFactory: (MediaFormat, Surface) -> CodecHandle = { f, s -> AndroidCodecHandle.create(f, s) },
    /** Called on the renderer thread, on change only, with the displayed (cropped) picture size. */
    private val onPictureSize: (width: Int, height: Int) -> Unit = { _, _ -> },
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val restartIntervalMs: Long = MIN_RESTART_INTERVAL_MS,
    private val waitForIdrAfterConfigure: Boolean = true,
    private val waitForIdrOnRestart: Boolean = false,
    private val maxPendingBuffers: Int = MAX_PENDING_BUFFERS,
) {
    /** One started decoder. Only ever touched from the renderer thread; may throw on failure. */
    interface CodecHandle {
        /** Queues one input buffer; false if dropped (no free input buffer). */
        fun queueInput(data: ByteArray, ptsUs: Long): Boolean

        /** Renders all ready output immediately; reports the displayed size on output-format changes. */
        fun drainOutput(onPictureSize: (width: Int, height: Int) -> Unit)

        fun release()
    }

    private val executor = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "video-renderer").apply { isDaemon = true } }.apply {
        setRemoveOnCancelPolicy(true)
        executeExistingDelayedTasksAfterShutdownPolicy = false
        continueExistingPeriodicTasksAfterShutdownPolicy = false
    }
    private val released = AtomicBoolean(false)

    @Volatile private var surface: Surface? = null
    @Volatile private var fallbackWidth = 1920
    @Volatile private var fallbackHeight = 1080

    // Renderer-thread state.
    private var codec: CodecHandle? = null
    private var sps: ByteArray? = null
    private var pps: ByteArray? = null
    private var configuredWidth = 0
    private var configuredHeight = 0
    private var needsIdr = false
    private var lastFailureMs = -restartIntervalMs
    private var needsIdrSinceMs = 0L
    private var consecutiveFailures = 0
    private var backoffMs = restartIntervalMs
    private var codecStartMs = 0L
    // Last IDR access unit (reference to the sender's buffer, not a copy) replayed first on any restart.
    private var lastIdr: ByteArray? = null
    private var lastIdrHasParams = false
    private var lastReported: Pair<Int, Int>? = null
    private var structureLogsLeft = 0
    private var drainFuture: Future<*>? = null
    private var retryFuture: Future<*>? = null
    private val pending = AtomicInteger()
    // Set by queue() callers when a buffer was dropped for backpressure; consumed on the renderer thread.
    private val droppedSinceDecode = AtomicBoolean(false)
    private var droppedForBackpressure = 0

    /** Sets the render surface; null releases the codec and blocks (up to 1 s) until done. */
    fun setSurface(s: Surface?) {
        surface = s
        if (s == null) {
            val latch = CountDownLatch(1)
            if (post { cancelRetry(); releaseCodec(); latch.countDown() } && !latch.await(1, TimeUnit.SECONDS)) {
                Log.w(TAG, "codec release timed out")
            }
        } else {
            post { tryStart() }
        }
    }

    /** Sender-announced size; only a fallback for SPS parsing (the SPS drives reconfiguration). */
    fun onFormat(w: Int, h: Int) {
        Log.i(TAG, "video format ${w}x$h")
        if (w > 0 && h > 0) {
            fallbackWidth = w
            fallbackHeight = h
        }
    }

    /** One Annex-B access unit (or parameter-set buffer) from the sender. */
    fun queue(data: ByteArray, ptsUs: Long) {
        val nals = H264.scan(data) // offsets only, no copy
        if (nals.isEmpty()) return
        val critical = nals.any { it.type == H264.NAL_IDR || it.type == H264.NAL_SPS || it.type == H264.NAL_PPS }
        if (!critical && pending.get() > maxPendingBuffers) {
            // Racy counter by design: an approximate bound is all that is needed.
            if (++droppedForBackpressure % 30 == 1) Log.w(TAG, "backpressure: dropped $droppedForBackpressure non-IDR buffers so far")
            droppedSinceDecode.set(true) // a P-frame is missing from the GOP: later ones would smear
            return
        }
        pending.incrementAndGet()
        val posted = post {
            try {
                decode(data, ptsUs, nals)
            } finally {
                pending.decrementAndGet()
            }
        }
        if (!posted) pending.decrementAndGet()
    }

    /** Connection closed / video reset: drop codec and cached parameters. */
    fun reset() {
        post {
            cancelRetry()
            sps = null
            pps = null
            lastIdr = null
            needsIdr = false
            droppedSinceDecode.set(false)
            lastReported = null
            consecutiveFailures = 0
            releaseCodec()
        }
    }

    /**
     * Idempotent and non-blocking: the renderer thread releases the codec and exits. The release is
     * therefore asynchronous: the Stick HD has a single hardware decoder, so a replacement renderer's
     * codec creation can race this release and fail; the capped-backoff retry absorbs that.
     */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        surface = null
        try {
            executor.execute {
                cancelRetry()
                sps = null
                pps = null
                lastIdr = null
                releaseCodec()
            }
        } catch (_: RejectedExecutionException) {
        }
        executor.shutdown()
    }

    /** Test hook: waits until every command queued so far has been handled. */
    @VisibleForTesting
    internal fun awaitIdle(timeoutMs: Long = 2000): Boolean = try {
        executor.submit {}.get(timeoutMs, TimeUnit.MILLISECONDS)
        true
    } catch (_: Exception) {
        false
    }

    /** Test hook: waits for the renderer thread to exit after [release]. */
    @VisibleForTesting
    internal fun awaitTerminated(timeoutMs: Long = 2000): Boolean = executor.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)

    /** Returns false (and does nothing) after [release]. */
    private fun post(task: () -> Unit): Boolean {
        if (released.get()) return false
        return try {
            executor.execute {
                try {
                    task()
                } catch (e: Throwable) {
                    Log.e(TAG, "video renderer error", e)
                    fail()
                }
            }
            true
        } catch (_: RejectedExecutionException) {
            false
        }
    }

    // ---- renderer thread below ----

    private fun decode(data: ByteArray, ptsUs: Long, nals: List<H264.NalRef>) {
        if (structureLogsLeft > 0) {
            structureLogsLeft--
            Log.i(TAG, "buffer after configure: ${data.size} B NAL types=${nals.map { it.type }}")
        }
        val spsRef = nals.firstOrNull { it.type == H264.NAL_SPS }
        val ppsRef = nals.firstOrNull { it.type == H264.NAL_PPS }
        val hasSlice = nals.any { it.type == H264.NAL_SLICE || it.type == H264.NAL_IDR }
        val hasIdr = nals.any { it.type == H264.NAL_IDR }
        // Only the small parameter sets are copied; the frame itself goes to the codec untouched.
        val newSps = spsRef?.let { data.copyOfRange(it.start, it.end) }
        val newPps = ppsRef?.let { data.copyOfRange(it.start, it.end) }
        val selfContainedIdr = hasIdr && newSps != null && newPps != null

        var started = false
        // Any SPS byte difference tears the codec down, even with unchanged dimensions; accepted because
        // UxPlay resends byte-identical SPS between real changes.
        if (newSps != null && !newSps.contentEquals(sps)) {
            sps = newSps
            pps = newPps ?: pps
            lastIdr = null // belongs to the old parameter sets
            reconfigure(feedParams = !selfContainedIdr)
            started = codec != null
        } else if (newPps != null) {
            pps = newPps
        }
        if (hasIdr && sps != null) {
            // Cache even while no codec runs (backoff / no surface) so the eventual start can replay it.
            lastIdr = data
            lastIdrHasParams = newSps != null && newPps != null
        }
        if (droppedSinceDecode.getAndSet(false) && !needsIdr) setNeedsIdr(true)
        if (codec == null) {
            // An IDR in hand makes the cached one redundant; one carrying its own SPS+PPS needs no extra feed.
            tryStart(feedParams = !selfContainedIdr, replayIdr = !hasIdr)
            started = codec != null
        }
        val c = codec ?: return
        if (!hasSlice && started) return // parameter sets only: tryStart already fed the cached copy
        if (hasSlice && needsIdr) {
            if (hasIdr) {
                needsIdr = false
                Log.i(TAG, "first IDR after configure; decoding")
            } else if (clock() - needsIdrSinceMs > IDR_WAIT_CEILING_MS) {
                needsIdr = false
                Log.w(TAG, "no IDR for ${IDR_WAIT_CEILING_MS}ms; decoding without one")
            } else {
                return // wait for a keyframe after (re)configure
            }
        }
        try {
            if (!c.queueInput(data, ptsUs)) {
                logDrop()
            } else if (hasIdr) {
                lastIdr = data
                lastIdrHasParams = newSps != null && newPps != null
            }
        } catch (e: Exception) {
            Log.e(TAG, "decode error; restarting from cached SPS", e)
            fail()
        }
    }

    /** New SPS: tear down the old codec and start one sized for it. */
    private fun reconfigure(feedParams: Boolean) {
        val dims = try {
            H264.spsDimensions(sps!!)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "SPS parse failed (${e.message}); using announced size ${fallbackWidth}x$fallbackHeight")
            fallbackWidth to fallbackHeight
        }
        Log.i(TAG, "SPS ${sps!!.size} B -> ${dims.first}x${dims.second}; reconfiguring")
        releaseCodec()
        configuredWidth = dims.first
        configuredHeight = dims.second
        setNeedsIdr(waitForIdrAfterConfigure)
        structureLogsLeft = STRUCTURE_LOG_BUFFERS
        reportSize(dims.first, dims.second)
        tryStart(feedParams = feedParams, replayIdr = false)
    }

    private fun setNeedsIdr(value: Boolean) {
        needsIdr = value
        if (value) needsIdrSinceMs = clock()
    }

    /**
     * Starts the codec if a surface and cached SPS+PPS exist. Feeds the cached parameters (unless
     * [feedParams] is false because the caller's buffer carries them) and then replays the last IDR
     * access unit (unless [replayIdr] is false because the caller has a newer IDR), so a restart shows a
     * picture immediately. [ignoreBackoff] is for the scheduled retry that is itself the backoff.
     */
    private fun tryStart(feedParams: Boolean = true, replayIdr: Boolean = true, ignoreBackoff: Boolean = false) {
        val s = surface
        val spsBytes = sps
        val ppsBytes = pps
        if (codec != null || s == null || !s.isValid || spsBytes == null || ppsBytes == null) return
        if (!ignoreBackoff && clock() - lastFailureMs < backoffMs) return
        if (configuredWidth == 0) {
            val d = try { H264.spsDimensions(spsBytes) } catch (_: IllegalArgumentException) { fallbackWidth to fallbackHeight }
            configuredWidth = d.first
            configuredHeight = d.second
        }
        try {
            val format = MediaFormat.createVideoFormat(MIME, configuredWidth, configuredHeight).apply {
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE)
                setInteger(MediaFormat.KEY_PRIORITY, 0) // real-time
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
            }
            val handle = codecFactory(format, s)
            codec = handle
            codecStartMs = clock()
            if (needsIdr) needsIdrSinceMs = codecStartMs // the IDR wait only starts counting once a codec can decode
            drainFuture = executor.scheduleWithFixedDelay(::drain, DRAIN_INTERVAL_MS, DRAIN_INTERVAL_MS, TimeUnit.MILLISECONDS)
            Log.i(TAG, "codec started ${configuredWidth}x$configuredHeight")
            val replay = if (replayIdr) lastIdr else null
            if (feedParams && !(replay != null && lastIdrHasParams)) {
                handle.queueInput(START_CODE + spsBytes + START_CODE + ppsBytes, 0)
            }
            if (replay != null) {
                Log.i(TAG, "replaying cached IDR (${replay.size} B)")
                if (handle.queueInput(replay, 0)) needsIdr = false
            }
        } catch (e: Exception) {
            Log.e(TAG, "codec start failed", e)
            fail()
        }
    }

    private fun drain() {
        val c = codec ?: return
        try {
            c.drainOutput(::reportSize)
        } catch (e: Throwable) { // must not escape: an uncaught throw silently cancels the periodic drain
            Log.e(TAG, "drain error", e)
            fail()
        }
    }

    private fun reportSize(w: Int, h: Int) {
        if (w <= 0 || h <= 0 || lastReported == (w to h)) return
        lastReported = w to h
        Log.i(TAG, "picture size ${w}x$h")
        try {
            onPictureSize(w, h)
        } catch (e: Exception) {
            Log.w(TAG, "onPictureSize failed", e)
        }
    }

    /**
     * Releases the codec and schedules one retry after the backoff; never retries inline. Retries are
     * unlimited (the stream is useless without a decoder) but back off 500 ms, 1 s, 2 s ... capped at 5 s;
     * a codec that ran for [STABLE_CODEC_MS] resets the backoff.
     */
    private fun fail() {
        val now = clock()
        if (codec != null && now - codecStartMs > STABLE_CODEC_MS) consecutiveFailures = 0
        releaseCodec()
        consecutiveFailures++
        val cap = maxOf(restartIntervalMs, MAX_BACKOFF_MS)
        backoffMs = (restartIntervalMs shl (consecutiveFailures - 1).coerceIn(0, 10)).coerceAtMost(cap)
        lastFailureMs = now
        if (waitForIdrOnRestart) setNeedsIdr(true)
        cancelRetry()
        if (released.get()) return
        try {
            retryFuture = executor.schedule({
                try { tryStart(ignoreBackoff = true) } catch (e: Throwable) { Log.e(TAG, "restart failed", e) }
            }, backoffMs, TimeUnit.MILLISECONDS)
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun cancelRetry() {
        retryFuture?.cancel(false)
        retryFuture = null
    }

    private fun releaseCodec() {
        drainFuture?.cancel(false)
        drainFuture = null
        val c = codec ?: return
        codec = null
        try { c.release() } catch (e: Throwable) { Log.w(TAG, "codec release failed", e) }
    }

    private fun logDrop() {
        Log.w(TAG, "no free codec input buffer; dropped one access unit")
    }

    /** Real MediaCodec-backed decoder. */
    class AndroidCodecHandle private constructor(private val codec: MediaCodec) : CodecHandle {
        private val info = MediaCodec.BufferInfo()
        private var frames = 0
        private var lastFpsLogMs = 0L

        override fun queueInput(data: ByteArray, ptsUs: Long): Boolean {
            // Known limitation: blocks the renderer thread up to 10 ms when the decoder is saturated; the
            // caller then drops the access unit (real-time mirroring prefers dropping to latency).
            val idx = codec.dequeueInputBuffer(10_000)
            if (idx < 0) return false
            val buf = codec.getInputBuffer(idx)!!
            buf.clear()
            if (data.size > buf.capacity()) {
                Log.e(TAG, "input overflow: ${data.size} B > capacity ${buf.capacity()}; dropping")
                codec.queueInputBuffer(idx, 0, 0, ptsUs, 0)
                return false
            }
            buf.put(data)
            codec.queueInputBuffer(idx, 0, data.size, ptsUs, 0)
            return true
        }

        override fun drainOutput(onPictureSize: (Int, Int) -> Unit) {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, 0)
                when {
                    idx >= 0 -> {
                        codec.releaseOutputBuffer(idx, true) // render immediately: no A/V sync in v1
                        countFrame()
                    }
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val f = codec.outputFormat
                        Log.i(TAG, "output format $f")
                        pictureSize(f)?.let { onPictureSize(it.first, it.second) }
                    }
                    else -> return
                }
            }
        }

        override fun release() {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
        }

        private fun countFrame() {
            val now = System.currentTimeMillis()
            if (lastFpsLogMs == 0L) lastFpsLogMs = now
            frames++
            if (now - lastFpsLogMs >= 5_000) {
                Log.i(TAG, "fps=%.1f".format(frames * 1000.0 / (now - lastFpsLogMs)))
                frames = 0
                lastFpsLogMs = now
            }
        }

        companion object {
            fun create(format: MediaFormat, surface: Surface): AndroidCodecHandle {
                val c = MediaCodec.createDecoderByType(MIME)
                try {
                    c.configure(format, surface, null, 0)
                    c.start()
                } catch (e: Exception) {
                    c.release()
                    throw e
                }
                return AndroidCodecHandle(c)
            }

            /** Displayed size: decoder output crop rect, else the output buffer size. */
            internal fun pictureSize(f: MediaFormat): Pair<Int, Int>? {
                fun int(k: String) = if (f.containsKey(k)) f.getInteger(k) else null
                return H264.pictureSize(
                    int(KEY_CROP_LEFT), int(KEY_CROP_RIGHT), int(KEY_CROP_TOP), int(KEY_CROP_BOTTOM),
                    int(MediaFormat.KEY_WIDTH), int(MediaFormat.KEY_HEIGHT),
                )
            }
        }
    }

    private companion object {
        const val TAG = "VideoRenderer"
        const val MIME = "video/avc"
        // MediaFormat crop keys are public only from API 33; the strings are stable.
        const val KEY_CROP_LEFT = "crop-left"
        const val KEY_CROP_RIGHT = "crop-right"
        const val KEY_CROP_TOP = "crop-top"
        const val KEY_CROP_BOTTOM = "crop-bottom"
        const val MAX_INPUT_SIZE = 1_048_576
        const val DRAIN_INTERVAL_MS = 5L
        const val MIN_RESTART_INTERVAL_MS = 500L
        const val STRUCTURE_LOG_BUFFERS = 6
        // Known limitation: no KEY_OPERATING_RATE (vendor quirks) and no hardware-vs-software decoder choice.
        const val IDR_WAIT_CEILING_MS = 2_000L
        const val MAX_PENDING_BUFFERS = 30
        const val MAX_BACKOFF_MS = 5_000L
        const val STABLE_CODEC_MS = 5_000L
        val START_CODE = byteArrayOf(0, 0, 0, 1)
    }
}
