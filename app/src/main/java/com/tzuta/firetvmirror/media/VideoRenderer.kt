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
 *   Off by default: nothing in the native API can request a keyframe, so waiting could stall until the
 *   sender's next periodic IDR; the spike restarted straight from cached parameters and recovered.
 */
class VideoRenderer(
    private val codecFactory: (MediaFormat, Surface) -> CodecHandle = { f, s -> AndroidCodecHandle.create(f, s) },
    /** Called on the renderer thread, on change only, with the displayed (cropped) picture size. */
    private val onPictureSize: (width: Int, height: Int) -> Unit = { _, _ -> },
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val restartIntervalMs: Long = MIN_RESTART_INTERVAL_MS,
    private val waitForIdrAfterConfigure: Boolean = true,
    private val waitForIdrOnRestart: Boolean = false,
) {
    /** One started decoder. Only ever touched from the renderer thread; may throw on failure. */
    interface CodecHandle {
        /** Queues one input buffer; false if dropped (no free input buffer). */
        fun queueInput(data: ByteArray, ptsUs: Long): Boolean

        /** Renders all ready output immediately; reports the displayed size on output-format changes. */
        fun drainOutput(onPictureSize: (width: Int, height: Int) -> Unit)

        fun release()
    }

    private val executor = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "video-renderer") }.apply {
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
    private var lastReported: Pair<Int, Int>? = null
    private var structureLogsLeft = 0
    private var drainFuture: Future<*>? = null
    private var retryFuture: Future<*>? = null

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
        post { decode(data, ptsUs) }
    }

    /** Connection closed / video reset: drop codec and cached parameters. */
    fun reset() {
        post {
            cancelRetry()
            sps = null
            pps = null
            needsIdr = false
            lastReported = null
            releaseCodec()
        }
    }

    /** Idempotent and non-blocking: the renderer thread releases the codec and exits. */
    fun release() {
        if (!released.compareAndSet(false, true)) return
        surface = null
        try {
            executor.execute {
                cancelRetry()
                sps = null
                pps = null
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

    private fun decode(data: ByteArray, ptsUs: Long) {
        val nals = H264.splitAnnexB(data)
        if (nals.isEmpty()) return
        val types = nals.map { H264.nalType(it) }
        if (structureLogsLeft > 0) {
            structureLogsLeft--
            Log.i(TAG, "buffer after configure: ${data.size} B NAL types=$types")
        }
        val newSps = nals.firstOrNull { H264.nalType(it) == H264.NAL_SPS }
        val newPps = nals.firstOrNull { H264.nalType(it) == H264.NAL_PPS }
        val hasSlice = types.any { it == H264.NAL_SLICE || it == H264.NAL_IDR }
        val hasIdr = H264.NAL_IDR in types

        var started = false
        if (newSps != null && !newSps.contentEquals(sps)) {
            sps = newSps
            pps = newPps ?: pps
            reconfigure()
            started = codec != null
        } else if (newPps != null) {
            pps = newPps
        }
        if (codec == null) {
            tryStart()
            started = codec != null
        }
        val c = codec ?: return
        if (!hasSlice && started) return // parameter sets only: tryStart already fed the cached copy
        if (hasSlice && needsIdr) {
            if (!hasIdr) return // wait for a keyframe after (re)configure
            needsIdr = false
            Log.i(TAG, "first IDR after configure; decoding")
        }
        try {
            if (!c.queueInput(data, ptsUs)) logDrop()
        } catch (e: Exception) {
            Log.e(TAG, "decode error; restarting from cached SPS", e)
            fail()
        }
    }

    /** New SPS: tear down the old codec and start one sized for it. */
    private fun reconfigure() {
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
        needsIdr = waitForIdrAfterConfigure
        structureLogsLeft = STRUCTURE_LOG_BUFFERS
        reportSize(dims.first, dims.second)
        tryStart()
    }

    /** Starts the codec if a surface and cached SPS+PPS exist, feeding the parameters first. */
    private fun tryStart() {
        val s = surface
        val spsBytes = sps
        val ppsBytes = pps
        if (codec != null || s == null || !s.isValid || spsBytes == null || ppsBytes == null) return
        if (clock() - lastFailureMs < restartIntervalMs) return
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
            drainFuture = executor.scheduleWithFixedDelay(::drain, DRAIN_INTERVAL_MS, DRAIN_INTERVAL_MS, TimeUnit.MILLISECONDS)
            Log.i(TAG, "codec started ${configuredWidth}x$configuredHeight")
            handle.queueInput(START_CODE + spsBytes + START_CODE + ppsBytes, 0)
        } catch (e: Exception) {
            Log.e(TAG, "codec start failed", e)
            fail()
        }
    }

    private fun drain() {
        val c = codec ?: return
        try {
            c.drainOutput(::reportSize)
        } catch (e: Exception) {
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

    /** Releases the codec and schedules one retry after the backoff; never retries inline. */
    private fun fail() {
        releaseCodec()
        lastFailureMs = clock()
        if (waitForIdrOnRestart) needsIdr = true
        cancelRetry()
        if (released.get()) return
        try {
            retryFuture = executor.schedule({
                try { tryStart() } catch (e: Throwable) { Log.e(TAG, "restart failed", e) }
            }, restartIntervalMs, TimeUnit.MILLISECONDS)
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
                val hasCrop = f.containsKey(KEY_CROP_LEFT) && f.containsKey(KEY_CROP_RIGHT) &&
                    f.containsKey(KEY_CROP_TOP) && f.containsKey(KEY_CROP_BOTTOM)
                val w = if (hasCrop) f.getInteger(KEY_CROP_RIGHT) - f.getInteger(KEY_CROP_LEFT) + 1
                else if (f.containsKey(MediaFormat.KEY_WIDTH)) f.getInteger(MediaFormat.KEY_WIDTH) else 0
                val h = if (hasCrop) f.getInteger(KEY_CROP_BOTTOM) - f.getInteger(KEY_CROP_TOP) + 1
                else if (f.containsKey(MediaFormat.KEY_HEIGHT)) f.getInteger(MediaFormat.KEY_HEIGHT) else 0
                return if (w > 0 && h > 0) w to h else null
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
        val START_CODE = byteArrayOf(0, 0, 0, 1)
    }
}
