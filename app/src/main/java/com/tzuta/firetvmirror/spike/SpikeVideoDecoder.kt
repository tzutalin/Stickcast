package com.tzuta.firetvmirror.spike

import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface

/** Throwaway Phase-0 H.264 decoder: raw MediaCodec rendering straight to a Surface. */
class SpikeVideoDecoder(private val surface: Surface) {
    private val thread = HandlerThread("spike-video").apply { start() }
    private val handler = Handler(thread.looper)

    // Touched only on [handler]'s thread.
    private var codec: MediaCodec? = null
    private var width = 1920
    private var height = 1080
    private var loggedSps = false
    private var frames = 0
    private var lastFpsLogMs = 0L

    fun onFormat(w: Int, h: Int) = handler.post {
        Log.i(TAG, "video format ${w}x$h (was ${width}x$height)")
        if (w != width || h != height) {
            width = w
            height = h
            releaseCodec() // reconfigure on next SPS
        }
    }

    fun onData(data: ByteArray, ptsUs: Long) = handler.post { decode(data, ptsUs) }

    fun reset() = handler.post { releaseCodec() }

    fun release() {
        handler.post {
            releaseCodec()
            thread.quitSafely()
        }
    }

    private fun decode(data: ByteArray, ptsUs: Long) {
        if (codec == null) {
            if (!hasSpsAndPps(data)) return
            if (!loggedSps) {
                loggedSps = true
                Log.i(TAG, "first SPS buffer (${data.size} B) head64: " +
                    data.take(64).joinToString("") { "%02x".format(it) })
            }
            try {
                codec = MediaCodec.createDecoderByType(MIME).apply {
                    configure(MediaFormat.createVideoFormat(MIME, width, height), surface, null, 0)
                    start()
                }
                Log.i(TAG, "codec started ${width}x$height")
            } catch (e: Exception) {
                Log.e(TAG, "codec start failed", e)
                releaseCodec()
                return
            }
        }
        val c = codec ?: return
        try {
            val inIdx = c.dequeueInputBuffer(10_000)
            if (inIdx >= 0) {
                val buf = c.getInputBuffer(inIdx)!!
                buf.clear()
                buf.put(data)
                c.queueInputBuffer(inIdx, 0, data.size, ptsUs, 0)
            }
            drainOutput(c)
        } catch (e: Exception) {
            Log.e(TAG, "decode error", e)
            releaseCodec()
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
                idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                    Log.i(TAG, "output format ${c.outputFormat}")
                else -> return
            }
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
