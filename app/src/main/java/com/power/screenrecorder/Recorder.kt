package com.power.screenrecorder

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioAttributes
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.MediaStore
import android.util.Log
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.min

/**
 * Zero-copy capture pipeline:
 *
 *   MediaProjection ─► VirtualDisplay ─► encoder input Surface ─► HW H.264 ─┐
 *   AudioRecord(s) ─► (mix in place) ─► encoder input buffer ─► AAC ────────┴► MediaMuxer ─► MediaStore fd
 *
 * Frames never touch the CPU or Java heap; the GPU composites straight into the hardware
 * encoder's surface. The video encoder runs on async callbacks (no polling), audio on one
 * blocking-read thread that writes PCM directly into the codec's own buffer.
 */
class Recorder(
    ctx: Context,
    private val projection: MediaProjection,
    audioMode: Int,
    private val onDone: (ok: Boolean) -> Unit,
) {
    companion object {
        const val AUDIO_NONE = 0
        const val AUDIO_MEDIA = 1
        const val AUDIO_MEDIA_MIC = 2

        private const val MIME_VIDEO = MediaFormat.MIMETYPE_VIDEO_AVC
        private const val MIME_AUDIO = MediaFormat.MIMETYPE_AUDIO_AAC
        private const val SAMPLE_RATE = 48_000 // native mixer rate on Samsung: no resampling
        private const val AUDIO_CHUNK = 2048   // samples per read (~43 ms)
        private const val MAX_SHORT_SIDE = 1080
        private const val STOP_TIMEOUT_MS = 3000L
    }

    private val resolver = ctx.contentResolver
    private val display: Display = ctx.getSystemService(DisplayManager::class.java)
        .getDisplay(Display.DEFAULT_DISPLAY)

    private val thread = HandlerThread("rec", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val handler = Handler(thread.looper)

    // Muxer state, guarded by [lock] (written from the video handler thread and the audio thread).
    private val lock = Any()
    private lateinit var uri: Uri
    private lateinit var pfd: ParcelFileDescriptor
    private lateinit var muxer: MediaMuxer
    private var videoTrack = -1
    private var audioTrack = -1
    @Volatile private var muxerStarted = false
    private var wroteVideo = false

    // Video (handler thread only).
    private lateinit var videoCodec: MediaCodec
    private lateinit var inputSurface: Surface
    private var virtualDisplay: VirtualDisplay? = null
    private val pending = ArrayDeque<Int>()             // output buffer indices held until muxer starts
    private val pendingInfo = ArrayDeque<MediaCodec.BufferInfo>()
    private var videoDone = false
    @Volatile private var finished = false

    // Audio.
    @Volatile private var hasAudio = audioMode != AUDIO_NONE
    private val wantMic = audioMode == AUDIO_MEDIA_MIC
    private var mediaRec: AudioRecord? = null
    private var micRec: AudioRecord? = null
    private var audioCodec: MediaCodec? = null
    private var audioThread: Thread? = null
    @Volatile private var audioDone = !hasAudio
    @Volatile private var stopping = false

    private val timeout = Runnable { finish() }

    fun start() {
        try {
            openOutput()
            if (hasAudio && !setupAudio()) { releaseAudio(); hasAudio = false; audioDone = true }
            setupVideo()
            audioThread?.start()
        } catch (e: Exception) {
            Log.e("Recorder", "start failed", e)
            stopping = true
            releaseAudio()
            runCatching { virtualDisplay?.release() }
            runCatching { muxer.release() }
            runCatching { pfd.close() }
            runCatching { resolver.delete(uri, null, null) }
            thread.quitSafely()
            throw e
        }
    }

    /** Async; [onDone] is invoked once the file is finalized (or discarded). Idempotent. */
    fun stop() {
        handler.post {
            if (stopping) return@post
            stopping = true
            virtualDisplay?.release() // stop compositing first: frees GPU work immediately
            virtualDisplay = null
            try { videoCodec.signalEndOfInputStream() } catch (e: Exception) { videoDone = true }
            handler.postDelayed(timeout, STOP_TIMEOUT_MS)
            maybeFinish()
        }
    }

    // ---------------------------------------------------------------- output

    private fun openOutput() {
        val name = "Screen_Recording_" +
            SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date()) + ".mp4"
        val values = ContentValues(4).apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_DCIM + "/Screen recordings")
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        uri = resolver.insert(MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values)
            ?: error("MediaStore insert failed")
        pfd = resolver.openFileDescriptor(uri, "rw") ?: error("open failed") // muxer seeks: needs rw
        muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    }

    private fun addTrack(format: MediaFormat, video: Boolean) {
        synchronized(lock) {
            if (finished) return
            if (video) videoTrack = muxer.addTrack(format) else audioTrack = muxer.addTrack(format)
            if (videoTrack >= 0 && (!hasAudio || audioTrack >= 0)) {
                muxer.start()
                muxerStarted = true
                handler.post { flushPending() }
            }
        }
    }

    // ---------------------------------------------------------------- video

    @Suppress("DEPRECATION")
    private fun setupVideo() {
        val metrics = DisplayMetrics().also { display.getRealMetrics(it) }
        val codecInfo = pickEncoder()
        val caps = codecInfo.getCapabilitiesForType(MIME_VIDEO)
        val vcaps = caps.videoCapabilities

        // Cap at 1080p-class: same perceived sharpness on a phone, ~45% fewer pixels to encode on QHD+.
        var scale = min(1f, MAX_SHORT_SIDE.toFloat() / min(metrics.widthPixels, metrics.heightPixels))
        var w: Int
        var h: Int
        while (true) {
            w = even(metrics.widthPixels * scale)
            h = even(metrics.heightPixels * scale)
            if (vcaps.isSizeSupported(w, h)) break
            val w16 = align16(metrics.widthPixels * scale)
            val h16 = align16(metrics.heightPixels * scale)
            if (vcaps.isSizeSupported(w16, h16)) { w = w16; h = h16; break }
            scale *= 0.9f
            require(scale > 0.2f) { "no supported size" }
        }
        val refresh = display.refreshRate
        val fps = if (refresh >= 59f && vcaps.areSizeAndRateSupported(w, h, 60.0)) 60 else 30
        val bitrate = (w.toLong() * h * fps * 0.07).toInt()
            .coerceIn(vcaps.bitrateRange.lower, min(vcaps.bitrateRange.upper, 20_000_000))

        val format = MediaFormat.createVideoFormat(MIME_VIDEO, w, h).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            if (caps.encoderCapabilities.isBitrateModeSupported(
                    MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            ) setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // 120 Hz panels would otherwise push 2x the frames into the encoder.
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
            // Static screen => no new frames. Repeat at 2 fps so duration/seek stay correct, nearly free.
            setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 500_000L)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // realtime
        }

        videoCodec = MediaCodec.createByCodecName(codecInfo.name)
        videoCodec.setCallback(videoCallback, handler)
        videoCodec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = videoCodec.createInputSurface()
        videoCodec.start()

        Log.i("Recorder", "video ${w}x$h@$fps ${bitrate / 1000}kbps on ${codecInfo.name}")
        virtualDisplay = projection.createVirtualDisplay(
            "ScreenRecorder", w, h, metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, inputSurface, null, null
        )
    }

    /** Prefer a hardware AVC encoder (Exynos/Snapdragon); fall back to whatever exists. */
    private fun pickEncoder(): MediaCodecInfo {
        var fallback: MediaCodecInfo? = null
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder || info.supportedTypes.none { it.equals(MIME_VIDEO, true) }) continue
            if (info.isHardwareAccelerated && !info.isAlias) return info
            if (fallback == null) fallback = info
        }
        return fallback ?: error("no AVC encoder")
    }

    private val videoCallback = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) = Unit // surface input

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) = addTrack(format, true)

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            if (finished) return
            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 || (info.size == 0 && !eos)) {
                codec.releaseOutputBuffer(index, false) // CSD already lives in the output format
            } else if (!muxerStarted || pending.isNotEmpty()) {
                // Hold (don't copy) until the audio track is known: keeps the first keyframe.
                pending.addLast(index)
                pendingInfo.addLast(MediaCodec.BufferInfo().apply {
                    set(info.offset, info.size, info.presentationTimeUs, info.flags)
                })
            } else {
                writeVideo(index, info)
            }
            if (eos) { videoDone = true; maybeFinish() }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            Log.e("Recorder", "video codec error", e)
            videoDone = true
            if (!stopping) stop() else maybeFinish()
        }
    }

    private fun flushPending() {
        while (pending.isNotEmpty() && !finished) writeVideo(pending.removeFirst(), pendingInfo.removeFirst())
    }

    private fun writeVideo(index: Int, info: MediaCodec.BufferInfo) {
        if (info.size > 0) {
            val buf = videoCodec.getOutputBuffer(index)
            if (buf != null) synchronized(lock) {
                if (muxerStarted) { muxer.writeSampleData(videoTrack, buf, info); wroteVideo = true }
            }
        }
        videoCodec.releaseOutputBuffer(index, false)
    }

    // ---------------------------------------------------------------- audio

    @SuppressLint("MissingPermission") // checked by RecorderService before we get here
    private fun setupAudio(): Boolean = try {
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(SAMPLE_RATE)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
            .build()
        val bufBytes = maxOf(
            AudioRecord.getMinBufferSize(SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT),
            AUDIO_CHUNK * 2
        ) * 2

        val capture = AudioPlaybackCaptureConfiguration.Builder(projection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
            .build()
        mediaRec = AudioRecord.Builder()
            .setAudioFormat(fmt)
            .setBufferSizeInBytes(bufBytes)
            .setAudioPlaybackCaptureConfig(capture)
            .build()
        if (wantMic) {
            micRec = AudioRecord.Builder()
                .setAudioSource(MediaRecorder.AudioSource.MIC)
                .setAudioFormat(fmt)
                .setBufferSizeInBytes(bufBytes)
                .build()
        }
        if (mediaRec?.state != AudioRecord.STATE_INITIALIZED ||
            (wantMic && micRec?.state != AudioRecord.STATE_INITIALIZED)
        ) error("AudioRecord init failed")

        val af = MediaFormat.createAudioFormat(MIME_AUDIO, SAMPLE_RATE, 1).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, 128_000)
            setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, AUDIO_CHUNK * 2)
        }
        audioCodec = MediaCodec.createEncoderByType(MIME_AUDIO).apply {
            configure(af, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            start()
        }
        audioThread = Thread(::audioLoop, "rec-audio")
        true
    } catch (e: Exception) {
        Log.w("Recorder", "audio unavailable, recording video only", e)
        false
    }

    private fun audioLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val codec = audioCodec!!
        val media = mediaRec!!
        val mic = micRec
        val a = if (mic != null) ShortArray(AUDIO_CHUNK) else null // allocated once, reused
        val b = if (mic != null) ShortArray(AUDIO_CHUNK) else null
        val info = MediaCodec.BufferInfo()
        var startUs = -1L
        var frames = 0L
        var lastPts = -1L
        var inputDone = false

        try {
            media.startRecording()
            mic?.startRecording()
            outer@ while (true) {
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(20_000)
                    if (idx >= 0) {
                        val buf = codec.getInputBuffer(idx)!!.order(ByteOrder.nativeOrder())
                        buf.clear()
                        val max = min(buf.capacity() / 2, AUDIO_CHUNK)
                        val n: Int = if (stopping) -1 else if (mic == null) {
                            // Zero-copy: AudioRecord writes straight into the codec's direct buffer.
                            media.read(buf, max * 2, AudioRecord.READ_BLOCKING).let { if (it > 0) it / 2 else it }
                        } else {
                            val na = media.read(a!!, 0, max, AudioRecord.READ_BLOCKING)
                            if (na > 0) {
                                val nb = mic.read(b!!, 0, na, AudioRecord.READ_BLOCKING)
                                for (i in 0 until na) {
                                    val s = a[i] + (if (i < nb) b[i].toInt() else 0)
                                    a[i] = (if (s > 32767) 32767 else if (s < -32768) -32768 else s).toShort()
                                }
                                buf.asShortBuffer().put(a, 0, na)
                            }
                            na
                        }
                        if (startUs < 0 && n > 0) startUs = System.nanoTime() / 1000 - n * 1_000_000L / SAMPLE_RATE
                        val pts = if (startUs < 0) System.nanoTime() / 1000
                                  else startUs + frames * 1_000_000L / SAMPLE_RATE
                        if (n > 0) {
                            codec.queueInputBuffer(idx, 0, n * 2, pts, 0)
                            frames += n
                        } else if (stopping || n < 0) {
                            codec.queueInputBuffer(idx, 0, 0, pts, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(idx, 0, 0, pts, 0)
                        }
                    }
                }
                // Drain everything currently available.
                while (true) {
                    val out = codec.dequeueOutputBuffer(info, if (inputDone) 20_000 else 0)
                    when {
                        out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> addTrack(codec.outputFormat, false)
                        out >= 0 -> {
                            val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                            if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
                                info.size > 0 && info.presentationTimeUs > lastPts
                            ) {
                                val ob = codec.getOutputBuffer(out)
                                if (ob != null) synchronized(lock) {
                                    if (muxerStarted) {
                                        muxer.writeSampleData(audioTrack, ob, info)
                                        lastPts = info.presentationTimeUs
                                    }
                                }
                            }
                            codec.releaseOutputBuffer(out, false)
                            if (eos) break@outer
                        }
                        out == MediaCodec.INFO_TRY_AGAIN_LATER -> if (inputDone && finished) break@outer else if (!inputDone) break
                        else -> Unit
                    }
                }
            }
        } catch (e: Exception) {
            Log.w("Recorder", "audio loop ended", e) // video still finalizes; audio just ends early
        } finally {
            releaseAudio()
            audioDone = true
            handler.post { maybeFinish() }
        }
    }

    private fun releaseAudio() {
        runCatching { mediaRec?.stop() }; runCatching { mediaRec?.release() }
        runCatching { micRec?.stop() }; runCatching { micRec?.release() }
        runCatching { audioCodec?.stop() }; runCatching { audioCodec?.release() }
        mediaRec = null; micRec = null; audioCodec = null
    }

    // ---------------------------------------------------------------- finish

    private fun maybeFinish() {
        if (stopping && videoDone && audioDone) finish()
    }

    /** Runs on the handler thread exactly once. */
    private fun finish() {
        if (finished) return
        handler.removeCallbacks(timeout)
        var ok = false
        synchronized(lock) {
            finished = true
            if (muxerStarted && wroteVideo) ok = runCatching { muxer.stop() }.isSuccess
            muxerStarted = false
            runCatching { muxer.release() }
        }
        if (!audioDone) { runCatching { mediaRec?.stop() }; runCatching { micRec?.stop() } } // unblock read()
        runCatching { virtualDisplay?.release() }
        runCatching { videoCodec.stop() }
        runCatching { videoCodec.release() }
        runCatching { inputSurface.release() }
        runCatching { pfd.close() }
        pending.clear(); pendingInfo.clear()

        if (ok) {
            ok = runCatching {
                resolver.update(uri, ContentValues(1).apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            }.isSuccess
        }
        if (!ok) runCatching { resolver.delete(uri, null, null) }

        Log.i("Recorder", "finished ok=$ok video=$wroteVideo audio=$hasAudio")
        thread.quitSafely()
        onDone(ok)
    }

    private fun even(v: Float) = (v.toInt() / 2) * 2
    private fun align16(v: Float) = (v.toInt() / 16) * 16
}
