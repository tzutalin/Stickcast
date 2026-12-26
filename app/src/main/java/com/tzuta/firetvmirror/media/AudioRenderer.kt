package com.tzuta.firetvmirror.media

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.SystemClock
import android.util.Log
import java.util.ArrayDeque

/**
 * AirPlay mirror audio: raw AAC-ELD access units -> MediaCodec -> AudioTrack.
 *
 * All public methods are cheap and thread-safe; decoding runs on a private thread fed by a bounded
 * queue (oldest audio dropped when full). Reusable: [release] stops the thread and codec, and the
 * next [configure] starts afresh. Volume is remembered across reconfigure/release.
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

    private val lock = Object()
    private val pending = ArrayDeque<Cmd>() // guarded by lock
    private var thread: Thread? = null // guarded by lock
    private var dataCount = 0 // guarded by lock
    private var dropped = 0L // guarded by lock

    @Volatile private var gain = 1f

    // Renderer-thread state.
    private var backend: Backend? = null
    private var enabled = false
    private var unsupported = false
    private var loggedIgnoredCt = false
    private var lastFailureMs = -MIN_RESTART_INTERVAL_MS
    private var frames = 0L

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

    /** Idempotent. Stops the thread (joined, max 1 s) and releases codec and track. */
    fun release() {
        val t: Thread
        synchronized(lock) {
            t = thread ?: return
            thread = null
            pending.clear()
            dataCount = 0
            pending.add(Cmd.Stop)
            lock.notifyAll()
        }
        if (t !== Thread.currentThread()) {
            t.join(1000)
            if (t.isAlive) Log.w(TAG, "audio thread did not stop in time")
        }
    }

    private fun enqueue(cmd: Cmd, startThread: Boolean = false) {
        synchronized(lock) {
            if (thread == null) {
                if (!startThread) return // not configured: nothing to do
                thread = Thread(::run, "audio-renderer").also { it.start() }
            }
            if (cmd is Cmd.Data) {
                if (dataCount >= MAX_PENDING_FRAMES) dropOldestData()
                dataCount++
            }
            pending.add(cmd)
            lock.notifyAll()
        }
    }

    private fun dropOldestData() {
        val it = pending.iterator()
        while (it.hasNext()) {
            if (it.next() is Cmd.Data) {
                it.remove()
                dataCount--
                dropped++
                if (dropped == 1L || dropped % 100 == 0L) Log.w(TAG, "audio queue full; dropped=$dropped")
                return
            }
        }
    }

    private fun run() {
        while (true) {
            val cmd = synchronized(lock) {
                while (pending.isEmpty()) lock.wait()
                pending.poll().also { if (it is Cmd.Data) dataCount-- }
            }
            try {
                if (!handle(cmd)) break
            } catch (e: Throwable) {
                Log.e(TAG, "audio error; will restart", e)
                failBackend()
            }
        }
        releaseBackend()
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

    /** MediaCodec (AAC-ELD) feeding a low-latency AudioTrack. */
    private class AndroidBackend(
        private val codec: MediaCodec,
        private val track: AudioTrack,
    ) : Backend {
        private val info = MediaCodec.BufferInfo()
        private var scratch = ByteArray(0)

        override fun decode(data: ByteArray, ptsUs: Long) {
            drain()
            var idx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
            if (idx < 0) { // codec backed up: make room once, else drop this frame
                drain()
                idx = codec.dequeueInputBuffer(INPUT_TIMEOUT_US)
                if (idx < 0) return
            }
            val buf = codec.getInputBuffer(idx)!!
            buf.clear()
            if (data.size > buf.capacity()) {
                codec.queueInputBuffer(idx, 0, 0, ptsUs, 0)
                return
            }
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
                            track.write(scratch, 0, info.size)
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
                    setByteBuffer("csd-0", java.nio.ByteBuffer.wrap(AacEld.CSD_44100_STEREO))
                }
                val codec = MediaCodec.createByCodecName(name)
                var track: AudioTrack? = null
                try {
                    codec.configure(format, null, null, 0)
                    codec.start()
                    track = createTrack().apply { setVolume(initialGain); play() }
                } catch (e: Throwable) {
                    track?.release()
                    codec.release()
                    throw e
                }
                Log.i(TAG, "audio started: decoder=$name, track buffer=${trackBufferBytes()} B " +
                    "(~${trackBufferBytes() * 1000L / BYTES_PER_SEC} ms)")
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
                .build()

            private fun findEldDecoder(): String? =
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.firstOrNull { ci ->
                    !ci.isEncoder && ci.supportedTypes.any { it.equals(MIME, ignoreCase = true) } &&
                        ci.getCapabilitiesForType(MIME).profileLevels.any {
                            it.profile == MediaCodecInfo.CodecProfileLevel.AACObjectELD
                        }
                }?.name
        }
    }

    private companion object {
        const val TAG = "AudioRenderer"
        const val MIME = "audio/mp4a-latm"
        const val CT_AAC_ELD = 8
        const val MAX_PENDING_FRAMES = 64 // 64 * 480 samples ~ 0.7 s
        const val MIN_RESTART_INTERVAL_MS = 500L
        const val INPUT_TIMEOUT_US = 5_000L
        const val BUFFER_MULTIPLIER = 2
        const val BYTES_PER_SEC = AacEld.SAMPLE_RATE * AacEld.CHANNELS * 2
    }
}
