package com.tzuta.firetvmirror.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.annotation.VisibleForTesting
import java.util.ArrayDeque

/**
 * Output is assumed to be 44.1 kHz stereo 16-bit PCM (AAC-ELD ct=8 as negotiated for AirPlay mirroring);
 * a differing decoder output format is only logged, not resampled.
 *
 * AirPlay mirror audio: raw AAC-ELD access units -> MediaCodec -> AudioTrack.
 *
 * All public methods are cheap and thread-safe; decoding runs on a private thread fed by a bounded
 * queue (oldest audio dropped when full). Reusable: [release] stops the thread and codec (non-blocking), and the
 * next [configure] starts a fresh thread. Volume is remembered across reconfigure/release.
 */
class AudioRenderer(
    private val backendFactory: (initialGain: Float) -> Backend? = { AndroidBackend.create(it) },
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) {
    /** Decode+playback pipeline; only ever touched from the renderer thread. May throw on failure. */
    interface Backend {
        fun decode(data: ByteArray, ptsUs: Long)
        fun flush()
        fun setGain(gain: Float)
        fun release()
    }

    private sealed interface Cmd {
        data class Configure(val ct: Int) : Cmd
        class Data(val bytes: ByteArray, val ptsUs: Long) : Cmd
        object Flush : Cmd
        data class Volume(val gain: Float) : Cmd
        object Stop : Cmd
    }

    /**
     * One renderer thread plus its private queue and state. A stale session (after [release]) only
     * ever sees its own Stop, so it cannot interfere with the session started by a later configure().
     */
    private inner class Session {
        val pending = ArrayDeque<Cmd>() // guarded by lock
        var dataCount = 0 // guarded by lock
        var dropped = 0L // guarded by lock
        var busy = false // guarded by lock; true while a command is being handled
        val thread = Thread(::run, "audio-renderer")

        // Renderer-thread state.
        private var backend: Backend? = null
        private var enabled = false
        private var unsupported = false
        private var lastFailureMs = -MIN_RESTART_INTERVAL_MS
        private var frames = 0L

        private fun run() {
            try {
                while (true) {
                    val cmd = try {
                        synchronized(lock) {
                            while (pending.isEmpty()) lock.wait()
                            pending.poll().also { if (it is Cmd.Data) dataCount--; busy = true }
                        }
                    } catch (_: InterruptedException) {
                        break
                    }
                    try {
                        if (!handle(cmd)) break
                    } catch (e: Throwable) {
                        Log.e(TAG, "audio error; will restart", e)
                        failBackend()
                    } finally {
                        synchronized(lock) { busy = false; lock.notifyAll() }
                    }
                }
            } finally {
                releaseBackend()
            }
        }

        /** Returns false to stop the thread. */
        private fun handle(cmd: Cmd): Boolean {
            when (cmd) {
                is Cmd.Stop -> return false
                is Cmd.Configure -> {
                    releaseBackend()
                    unsupported = false
                    enabled = cmd.ct == CT_AAC_ELD
                    if (!enabled && !loggedIgnoredCt) {
                        loggedIgnoredCt = true
                        Log.w(TAG, "audio ct=${cmd.ct} not supported in v1 (only AAC-ELD, ct=8); ignoring audio")
                    }
                }
                is Cmd.Volume -> backend?.setGain(cmd.gain)
                is Cmd.Flush -> backend?.flush()
                is Cmd.Data -> {
                    if (!enabled || unsupported) return true
                    val b = backend ?: startBackend() ?: return true
                    b.decode(cmd.bytes, cmd.ptsUs)
                    if (++frames == 1L) Log.i(TAG, "first audio frame decoded (${cmd.bytes.size} B)")
                }
            }
            return true
        }

        private fun startBackend(): Backend? {
            if (clock() - lastFailureMs < MIN_RESTART_INTERVAL_MS) return null
            val b = try {
                backendFactory(gain)
            } catch (e: Throwable) {
                Log.e(TAG, "audio backend start failed", e)
                failBackend()
                return null
            }
            if (b == null) {
                Log.e(TAG, "AAC-ELD unsupported")
                unsupported = true
                return null
            }
            backend = b
            return b
        }

        private fun failBackend() {
            releaseBackend()
            lastFailureMs = clock()
        }

        private fun releaseBackend() {
            val b = backend ?: return
            backend = null
            try { b.release() } catch (e: Throwable) { Log.w(TAG, "audio release failed", e) }
        }
    }

    private val lock = Object()
    private var session: Session? = null // guarded by lock

    @Volatile private var gain = 1f
    @Volatile private var loggedIgnoredCt = false

    fun configure(ct: Int, spf: Int) {
        Log.i(TAG, "audio configure ct=$ct spf=$spf")
        enqueue(Cmd.Configure(ct), startThread = true)
    }

    fun queue(data: ByteArray, ptsUs: Long) = enqueue(Cmd.Data(data, ptsUs))

    fun flush() = enqueue(Cmd.Flush)

    fun setVolumeDb(db: Float) {
        val g = AacEld.gainFromDb(db)
        gain = g
        enqueue(Cmd.Volume(g))
    }

    /**
     * Idempotent and non-blocking: signals the current renderer thread to stop (it releases codec and
     * track itself); a following configure() starts a fresh thread with its own queue.
     */
    fun release() {
        stopSession()
    }

    /** Like [release] but waits (max 1 s) for the thread to finish. For onDestroy only. */
    fun releaseAndWait() {
        val t = stopSession() ?: return
        if (t !== Thread.currentThread()) {
            t.join(1000)
            if (t.isAlive) Log.w(TAG, "audio thread did not stop in time")
        }
    }

    /** Test hook: waits until the current session has handled every queued command. */
    @VisibleForTesting
    internal fun awaitIdle(timeoutMs: Long = 2000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(lock) {
            val s = session ?: return true
            while (s.pending.isNotEmpty() || s.busy) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) return false
                lock.wait(left)
            }
            return true
        }
    }

    private fun stopSession(): Thread? {
        synchronized(lock) {
            val s = session ?: return null
            session = null
            s.pending.clear()
            s.dataCount = 0
            s.pending.add(Cmd.Stop)
            lock.notifyAll()
            return s.thread
        }
    }

    private fun enqueue(cmd: Cmd, startThread: Boolean = false) {
        synchronized(lock) {
            val s = session ?: if (startThread) Session().also { session = it; it.thread.start() } else return
            when (cmd) {
                is Cmd.Data -> {
                    if (s.dataCount >= MAX_PENDING_FRAMES) dropOldestData(s)
                    s.dataCount++
                }
                is Cmd.Flush -> { // audio queued before a flush is stale
                    val it = s.pending.iterator()
                    while (it.hasNext()) if (it.next() is Cmd.Data) it.remove()
                    s.dataCount = 0
                }
                else -> Unit
            }
            s.pending.add(cmd)
            lock.notifyAll()
        }
    }

    private fun dropOldestData(s: Session) {
        val it = s.pending.iterator()
        while (it.hasNext()) {
            if (it.next() is Cmd.Data) {
                it.remove()
                s.dataCount--
                s.dropped++
                if (s.dropped == 1L || s.dropped % 100 == 0L) Log.w(TAG, "audio queue full; dropped=${s.dropped}")
                return
            }
        }
    }

    /** MediaCodec (AAC-ELD) feeding a low-latency AudioTrack. */
    private class AndroidBackend(
        private val codec: MediaCodec,
        private val track: AudioTrack,
    ) : Backend {
        private val info = MediaCodec.BufferInfo()
        private var scratch = ByteArray(0)

        override fun decode(data: ByteArray, ptsUs: Long) {
            if (data.size > MAX_INPUT_BYTES) { // checked before dequeue: no buffer to hand back
                Log.w(TAG, "audio frame ${data.size} B exceeds max input $MAX_INPUT_BYTES B; skipped")
                return
            }
            drain()
            var idx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (idx < 0) { // codec backed up: make room once, else drop this frame
                drain()
                idx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (idx < 0) return
            }
            val buf = codec.getInputBuffer(idx)!!
            buf.clear()
            buf.put(data)
            codec.queueInputBuffer(idx, 0, data.size, ptsUs, 0)
            drain()
        }

        private fun drain() {
            while (true) {
                val idx = codec.dequeueOutputBuffer(info, 0)
                when {
                    idx >= 0 -> {
                        if (info.size > 0) {
                            val out = codec.getOutputBuffer(idx)!!
                            out.position(info.offset)
                            out.limit(info.offset + info.size)
                            if (scratch.size < info.size) scratch = ByteArray(info.size)
                            out.get(scratch, 0, info.size)
                            val n = track.write(scratch, 0, info.size)
                            if (n < 0) throw IllegalStateException("AudioTrack.write failed: $n")
                        }
                        codec.releaseOutputBuffer(idx, false)
                    }
                    idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED ->
                        Log.i(TAG, "audio output format ${codec.outputFormat}")
                    else -> return
                }
            }
        }

        override fun flush() {
            codec.flush()
            track.pause()
            track.flush()
            track.play()
        }

        override fun setGain(gain: Float) {
            track.setVolume(gain)
        }

        override fun release() {
            try { codec.stop() } catch (_: Exception) {}
            codec.release()
            try { track.pause(); track.flush() } catch (_: Exception) {}
            track.release()
        }

        companion object {
            fun create(initialGain: Float): Backend? {
                val name = findEldDecoder() ?: return null
                val format = MediaFormat.createAudioFormat(MIME, AacEld.SAMPLE_RATE, AacEld.CHANNELS).apply {
                    setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectELD)
                    setInteger(MediaFormat.KEY_IS_ADTS, 0)
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, MAX_INPUT_BYTES)
                    setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(AacEld.CSD_44100_STEREO))
                }
                val codec = MediaCodec.createByCodecName(name)
                var track: AudioTrack? = null
                try {
                    codec.configure(format, null, null, 0)
                    codec.start()
                    track = createTrack() // assigned first so a throwing play() still releases it
                    track.setVolume(initialGain)
                    track.play()
                } catch (e: Throwable) {
                    track?.release()
                    codec.release()
                    throw e
                }
                Log.i(TAG, "audio started: decoder=$name, track buffer=${track.bufferSizeInFrames} frames " +
                    "(~${track.bufferSizeInFrames * 1000L / AacEld.SAMPLE_RATE} ms)")
                return AndroidBackend(codec, track)
            }

            private fun trackBufferBytes(): Int {
                val min = AudioTrack.getMinBufferSize(
                    AacEld.SAMPLE_RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT,
                )
                return min.coerceAtLeast(1) * BUFFER_MULTIPLIER
            }

            private fun createTrack(): AudioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setSampleRate(AacEld.SAMPLE_RATE)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(trackBufferBytes())
                .apply {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                    }
                }
                .build()

            private fun findEldDecoder(): String? {
                val aac = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { ci ->
                    !ci.isEncoder && ci.supportedTypes.any { it.equals(MIME, ignoreCase = true) }
                }
                val eld = aac.firstOrNull { ci ->
                    ci.getCapabilitiesForType(MIME).profileLevels.any {
                        it.profile == MediaCodecInfo.CodecProfileLevel.AACObjectELD
                    }
                }
                if (eld != null) return eld.name
                // Some devices decode ELD without advertising it.
                val fallback = aac.firstOrNull()?.name
                Log.w(TAG, "no decoder advertises AAC-ELD; falling back to ${fallback ?: "none"}")
                return fallback
            }
        }
    }

    private companion object {
        const val TAG = "AudioRenderer"
        const val MIME = "audio/mp4a-latm"
        const val CT_AAC_ELD = 8
        const val MAX_PENDING_FRAMES = 12 // 12 * 480 samples @44.1k ~ 130 ms
        const val MAX_INPUT_BYTES = 8192
        const val MIN_RESTART_INTERVAL_MS = 500L
        const val INPUT_TIMEOUT_US = 5_000L
        const val BUFFER_MULTIPLIER = 2
    }
}
