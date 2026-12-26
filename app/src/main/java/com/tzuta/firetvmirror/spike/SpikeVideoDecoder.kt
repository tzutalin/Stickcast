package com.tzuta.firetvmirror.spike

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Throwaway Phase-0 H.264 decoder: raw MediaCodec rendering straight to a Surface.
 * Independent of the surface lifetime: SPS+PPS is cached so the codec can (re)start
 * whenever a surface and parameters are both available.
 */
class SpikeVideoDecoder(
    /** Called on the decoder thread with the displayed (cropped) picture size. */
    private val onPictureSize: (width: Int, height: Int) -> Unit = { _, _ -> },
) {
    private val thread = HandlerThread("spike-video").apply { start() }
    private val handler = Handler(thread.looper)

    @Volatile private var surface: Surface? = null

    // Touched only on [handler]'s thread.
    private var codec: MediaCodec? = null
    @Volatile private var width = 1920
    @Volatile private var height = 1080
    private var lastParams: ByteArray? = null
    private var loggedSps = false
    private var frames = 0
    private var lastFpsLogMs = 0L

    private var lastFailureMs = -MIN_RESTART_INTERVAL_MS
    private val retryTask = Runnable { tryStart() }

    private val drainTask = object : Runnable {
        override fun run() {
            val c = codec ?: return
            try {
                drainOutput(c)
            } catch (e: Exception) {
                Log.e(TAG, "drain error", e)
                fail()
                return
            }
            handler.postDelayed(this, DRAIN_INTERVAL_MS)
        }
    }

    /** Sets the render surface; null releases the codec and blocks (up to 1 s) until done. */
    fun setSurface(s: Surface?) {
        surface = s
        val latch = CountDownLatch(1)
        val posted = handler.post {
            if (s == null) {
                handler.removeCallbacks(retryTask)
                releaseCodec()
            } else {
                tryStart()
            }
            latch.countDown()
        }
        if (s == null && posted && !latch.await(1, TimeUnit.SECONDS)) Log.w(TAG, "codec release timed out")
    }

    fun onFormat(w: Int, h: Int) {
        handler.post {
            Log.i(TAG, "video format ${w}x$h (was ${width}x$height)")
            if (w != width || h != height) {
                width = w
                height = h
                lastParams = null
                releaseCodec() // reconfigure on next SPS
            }
        }
    }

    fun onData(data: ByteArray, ptsUs: Long) {
        handler.post { decode(data, ptsUs) }
    }

    /** Connection closed / video reset: drop codec and cached parameters. */
    fun reset() {
        handler.post {
            handler.removeCallbacks(retryTask)
            lastParams = null
            releaseCodec()
        }
    }

    fun release() {
        surface = null
        handler.post {
            lastParams = null
            releaseCodec()
            thread.quitSafely()
        }
    }

    private fun decode(data: ByteArray, ptsUs: Long) {
        val isParams = hasSpsAndPps(data)
        if (isParams) {
            lastParams = data.copyOf()
            if (!loggedSps) {
                loggedSps = true
                Log.i(TAG, "first SPS buffer (${data.size} B) head64: " +
                    data.take(64).joinToString("") { "%02x".format(it) })
            }
        }
        if (codec == null) {
            tryStart(ptsUs)
            return // tryStart queued lastParams (this buffer, if it carried them)
        }
        queue(data, ptsUs)
    }

    /** Starts the codec if possible and queues the cached SPS+PPS first. */
    private fun tryStart(ptsUs: Long = 0) {
        val s = surface
        val params = lastParams
        if (codec != null || s == null || !s.isValid || params == null) return
        if (SystemClock.elapsedRealtime() - lastFailureMs < MIN_RESTART_INTERVAL_MS) return
        try {
            val format = MediaFormat.createVideoFormat(MIME, width, height)
                .apply { setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_SIZE) }
            codec = MediaCodec.createDecoderByType(MIME).apply {
                configure(format, s, null, 0)
                start()
            }
            Log.i(TAG, "codec started ${width}x$height")
            handler.postDelayed(drainTask, DRAIN_INTERVAL_MS)
            queue(params, ptsUs)
        } catch (e: Exception) {
            Log.e(TAG, "codec start failed", e)
            fail()
        }
    }

    /** Releases the codec and schedules one retry after the backoff; never retries inline. */
    private fun fail() {
        releaseCodec()
        lastFailureMs = SystemClock.elapsedRealtime()
        handler.removeCallbacks(retryTask)
        handler.postDelayed(retryTask, MIN_RESTART_INTERVAL_MS)
    }

    private fun queue(data: ByteArray, ptsUs: Long) {
        val c = codec ?: return
        try {
            val inIdx = c.dequeueInputBuffer(10_000)
            if (inIdx < 0) return // drop
            val buf = c.getInputBuffer(inIdx)!!
            buf.clear()
            if (data.size > buf.capacity()) {
                Log.e(TAG, "input overflow: ${data.size} B > capacity ${buf.capacity()}; dropping")
                c.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                return
            }
            buf.put(data)
            c.queueInputBuffer(inIdx, 0, data.size, ptsUs, 0)
        } catch (e: Exception) {
            Log.e(TAG, "decode error; restarting from cached SPS", e)
            fail()
        }
    }

    private fun drainOutput(c: MediaCodec) {
        val info = MediaCodec.BufferInfo()
        while (true) {
            val idx = c.dequeueOutputBuffer(info, 0)
            when {
                idx >= 0 -> {
                    c.releaseOutputBuffer(idx, true)
                    countFrame()
                }
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    val f = c.outputFormat
                    Log.i(TAG, "output format $f")
                    reportPictureSize(f)
                }
                else -> return
            }
        }
    }

    private fun reportPictureSize(f: MediaFormat) {
        val hasCrop = f.containsKey(KEY_CROP_LEFT) && f.containsKey(KEY_CROP_RIGHT) &&
            f.containsKey(KEY_CROP_TOP) && f.containsKey(KEY_CROP_BOTTOM)
        val w = if (hasCrop) f.getInteger(KEY_CROP_RIGHT) - f.getInteger(KEY_CROP_LEFT) + 1
        else f.getInteger(MediaFormat.KEY_WIDTH)
        val h = if (hasCrop) f.getInteger(KEY_CROP_BOTTOM) - f.getInteger(KEY_CROP_TOP) + 1
        else f.getInteger(MediaFormat.KEY_HEIGHT)
        if (w > 0 && h > 0) {
            Log.i(TAG, "picture size ${w}x$h")
            onPictureSize(w, h)
        }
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

    private fun releaseCodec() {
        handler.removeCallbacks(drainTask)
        codec?.let {
            try { it.stop() } catch (_: Exception) {}
            it.release()
        }
        codec = null
        frames = 0
        lastFpsLogMs = 0L
    }

    companion object {
        private const val TAG = "Spike"
        private const val MIME = "video/avc"
        // MediaFormat crop keys are public only from API 33; the strings are stable.
        private const val KEY_CROP_LEFT = "crop-left"
        private const val KEY_CROP_RIGHT = "crop-right"
        private const val KEY_CROP_TOP = "crop-top"
        private const val KEY_CROP_BOTTOM = "crop-bottom"
        private const val MAX_INPUT_SIZE = 1_048_576
        private const val DRAIN_INTERVAL_MS = 5L
        private const val MIN_RESTART_INTERVAL_MS = 500L

        /** True if the Annex-B buffer holds both an SPS (type 7) and a PPS (type 8) NAL. */
        fun hasSpsAndPps(d: ByteArray): Boolean {
            var sps = false
            var pps = false
            var i = 0
            while (i + 3 < d.size) {
                if (d[i].toInt() == 0 && d[i + 1].toInt() == 0 &&
                    (d[i + 2].toInt() == 1 || (d[i + 2].toInt() == 0 && d[i + 3].toInt() == 1 && i + 4 < d.size))
                ) {
                    val nalPos = if (d[i + 2].toInt() == 1) i + 3 else i + 4
                    when (d[nalPos].toInt() and 0x1F) {
                        7 -> sps = true
                        8 -> pps = true
                    }
                    i = nalPos
                } else {
                    i++
                }
            }
            return sps && pps
        }
    }
}
