package com.example

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaRecorder
import android.os.Build
import android.util.Log
import android.view.Surface
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SurfaceVideoEncoder
 *
 * Yol A — Sıfır Kopya Donanım Surface Video Hattı:
 * VirtualDisplay -> MediaCodec.createInputSurface() [video/avc, COLOR_FormatSurface] -> MediaMuxer (MP4)
 *
 * Özellikler:
 * - CPU kopyası yok, Bitmap/ByteArray tahsisi yok, GC baskısı yok.
 * - MediaCodecList(REGULAR_CODECS) üzerinden donanımsal H.264 kodlayıcı seçimi ve
 *   VideoCapabilities.areSizeAndRateSupported() doğrulaması + güvenli fallback.
 * - Opsiyonel mikrofon sesi (audio/mp4a-latm) ayrı thread üzerinde izole çalışır ve
 *   aynı monotonik System.nanoTime() / 1000L saatiyle senkronize edilir.
 * - MediaMuxer.start() yalnızca aktif tüm track'ler INFO_OUTPUT_FORMAT_CHANGED verdikten
 *   sonra çağrılır; 0 karelik durdurmalarda IllegalStateException korumalıdır.
 */
class SurfaceVideoEncoder(
    val outputFile: File,
    requestedWidth: Int,
    requestedHeight: Int,
    requestedFps: Int,
    private val includeAudio: Boolean = false
) {
    data class ResolvedProfile(
        val width: Int,
        val height: Int,
        val fps: Int,
        val bitrateBps: Int,
        val codecName: String?,
        val bitrateMode: Int
    )

    companion object {
        private const val TAG = "SurfaceVideoEncoder"
        private const val AUDIO_SAMPLE_RATE = 44_100
        private const val AUDIO_BIT_RATE = 128_000
        private const val REPEAT_FRAME_US_30 = 100_000L
        private const val REPEAT_FRAME_US_60 = 50_000L

        /**
         * H.264 makroblok hizalaması: boyutları mümkünse 16'nın, her koşulda 2'nin katına yuvarlar.
         */
        fun alignDimension16(value: Int): Int {
            val safe = value.coerceAtLeast(16)
            val rounded = (safe / 16) * 16
            return if (rounded >= 16) rounded else (safe and 1.inv()).coerceAtLeast(2)
        }

        /**
         * Hedef bitrate preset tablosu (Yol A / Redmi Note 12):
         * - 720×1600 @ 30 FPS → 5 Mbps
         * - 1080×2400 @ 30 FPS → 8 Mbps
         * - 720×1600 @ 60 FPS → 9 Mbps
         * - 1080×2400 @ 60 FPS → 12 Mbps
         */
        fun recommendedBitrate(width: Int, height: Int, fps: Int): Int {
            val shortEdge = minOf(width, height)
            val is60 = fps >= 50
            return when {
                shortEdge >= 1000 && is60 -> 12_000_000
                shortEdge >= 1000 -> 8_000_000
                shortEdge >= 700 && is60 -> 9_000_000
                shortEdge >= 700 -> 5_000_000
                is60 -> 6_000_000
                else -> 4_000_000
            }
        }

        /**
         * Verilen ekran oranı ve preset için donanım kodlayıcının destekleyeceği
         * en yakın güvenli profili (çökme olmadan) döndürür.
         */
        fun resolveBestProfile(
            reqWidth: Int,
            reqHeight: Int,
            reqFps: Int
        ): ResolvedProfile {
            val isPortrait = reqHeight >= reqWidth
            val aspect = reqHeight.toFloat() / reqWidth.coerceAtLeast(1).toFloat()

            val alignedReqW = alignDimension16(reqWidth)
            val alignedReqH = alignDimension16(reqHeight)

            // Güvenli düşüş adayları (en yüksek istenenden başlayarak)
            val candidates = linkedSetOf(
                Triple(alignedReqW, alignedReqH, reqFps.coerceIn(24, 60)),
                Triple(alignedReqW, alignedReqH, 30),
                buildCandidateForShortEdge(720, isPortrait, aspect, 30),
                buildCandidateForShortEdge(720, isPortrait, aspect, if (reqFps >= 50) 60 else 30),
                buildCandidateForShortEdge(540, isPortrait, aspect, 30),
                buildCandidateForShortEdge(480, isPortrait, aspect, 30)
            )

            val hwInfos = listHardwareAvcEncoders()
            val allInfos = hwInfos.ifEmpty { listAllAvcEncoders() }

            for ((w, h, fps) in candidates) {
                for (info in allInfos) {
                    val caps = try {
                        info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                    } catch (_: Exception) {
                        null
                    } ?: continue

                    val videoCaps = caps.videoCapabilities ?: continue
                    val supported = try {
                        videoCaps.areSizeAndRateSupported(w, h, fps.toDouble())
                    } catch (_: Exception) {
                        false
                    }
                    if (supported) {
                        val bitrate = recommendedBitrate(w, h, fps)
                        val mode = selectBitrateMode(caps)
                        return ResolvedProfile(
                            width = w,
                            height = h,
                            fps = fps,
                            bitrateBps = bitrate,
                            codecName = info.name,
                            bitrateMode = mode
                        )
                    }
                }
            }

            // Son emniyet fallback'i
            val fallbackW = alignDimension16(minOf(720, reqWidth))
            val fallbackH = alignDimension16((fallbackW * aspect).toInt())
            val finalW = if (isPortrait) minOf(fallbackW, fallbackH) else maxOf(fallbackW, fallbackH)
            val finalH = if (isPortrait) maxOf(fallbackW, fallbackH) else minOf(fallbackW, fallbackH)
            return ResolvedProfile(
                width = finalW,
                height = finalH,
                fps = 30,
                bitrateBps = recommendedBitrate(finalW, finalH, 30),
                codecName = null,
                bitrateMode = MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            )
        }

        /**
         * Cihaz donanım H.264 kodlayıcısı verilen boyut ve 60 FPS hızını destekliyor mu?
         */
        fun isRateSupported(width: Int, height: Int, fps: Int): Boolean {
            val w = alignDimension16(width)
            val h = alignDimension16(height)
            val encoders = listHardwareAvcEncoders().ifEmpty { listAllAvcEncoders() }
            return encoders.any { info ->
                try {
                    val vCaps = info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC).videoCapabilities
                    vCaps?.areSizeAndRateSupported(w, h, fps.toDouble()) == true
                } catch (_: Exception) {
                    false
                }
            }
        }

        private fun buildCandidateForShortEdge(
            shortEdge: Int,
            isPortrait: Boolean,
            aspect: Float,
            fps: Int
        ): Triple<Int, Int, Int> {
            val s = alignDimension16(shortEdge)
            val l = if (isPortrait) {
                alignDimension16((s * aspect).toInt())
            } else {
                alignDimension16((s / aspect.coerceAtLeast(0.1f)).toInt())
            }
            return if (isPortrait) Triple(s, l, fps) else Triple(l, s, fps)
        }

        private fun listHardwareAvcEncoders(): List<MediaCodecInfo> {
            return listAllAvcEncoders().filter { info ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    info.isHardwareAccelerated
                } else {
                    val lower = info.name.lowercase()
                    !lower.startsWith("omx.google.") && !lower.startsWith("c2.android.")
                }
            }
        }

        private fun listAllAvcEncoders(): List<MediaCodecInfo> {
            return try {
                MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { info ->
                    info.isEncoder && info.supportedTypes.any {
                        it.equals(MediaFormat.MIMETYPE_VIDEO_AVC, ignoreCase = true)
                    }
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        private fun selectBitrateMode(caps: MediaCodecInfo.CodecCapabilities): Int {
            val encCaps = caps.encoderCapabilities
            return if (encCaps != null &&
                encCaps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            ) {
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
            } else {
                MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
            }
        }
    }

    val profile: ResolvedProfile = resolveBestProfile(requestedWidth, requestedHeight, requestedFps)

    private var videoCodec: MediaCodec? = null
    private var audioCodec: MediaCodec? = null
    private var audioRecord: AudioRecord? = null
    private var muxer: MediaMuxer? = null

    @Volatile
    var inputSurface: Surface? = null
        private set

    private val muxerLock = Object()
    private var videoTrackIndex = -1
    private var audioTrackIndex = -1
    private var muxerStarted = false
    private var audioActive = false
    private var audioFormatReady = false

    private var startTimeNs = 0L
    private var lastVideoPtsUs = -1L
    private var lastAudioPtsUs = -1L

    @Volatile
    private var writtenVideoFrames = 0

    @Volatile
    private var audioFramesWritten = 0

    private val isRunning = AtomicBoolean(false)
    private val stopRequested = AtomicBoolean(false)
    private var videoDrainThread: Thread? = null
    private var audioThread: Thread? = null

    /**
     * Donanımsal H.264 kodlayıcıyı ve (istenirse) izole AAC ses hattını hazırlar.
     * VirtualDisplay'e bağlanacak giriş Surface'ını döndürür.
     */
    @SuppressLint("MissingPermission")
    fun prepare(): Surface {
        val videoFormat = MediaFormat.createVideoFormat(
            MediaFormat.MIMETYPE_VIDEO_AVC,
            profile.width,
            profile.height
        ).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, profile.bitrateBps)
            setInteger(MediaFormat.KEY_BITRATE_MODE, profile.bitrateMode)
            setInteger(MediaFormat.KEY_FRAME_RATE, profile.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setLong(
                MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER,
                if (profile.fps >= 50) REPEAT_FRAME_US_60 else REPEAT_FRAME_US_30
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                setInteger(MediaFormat.KEY_PRIORITY, 0) // Gerçek zamanlı öncelik
                setInteger(MediaFormat.KEY_OPERATING_RATE, profile.fps)
            }
        }

        val vCodec = if (profile.codecName != null) {
            try {
                MediaCodec.createByCodecName(profile.codecName)
            } catch (_: Exception) {
                MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            }
        } else {
            MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
        }

        vCodec.configure(videoFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        val surface = vCodec.createInputSurface()
        videoCodec = vCodec
        inputSurface = surface

        muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        if (includeAudio) {
            prepareAudioLocked()
        }

        Log.d(
            TAG,
            "Hazırlandı: codec=${profile.codecName ?: "default"} ${profile.width}x${profile.height}@${profile.fps} " +
                "bitrate=${profile.bitrateBps / 1000}kbps mode=${profile.bitrateMode} audio=$audioActive"
        )
        return surface
    }

    @SuppressLint("MissingPermission")
    private fun prepareAudioLocked() {
        try {
            val minBufSize = AudioRecord.getMinBufferSize(
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBufSize <= 0) {
                Log.w(TAG, "AudioRecord tampon boyutu alınamadı, ses devre dışı.")
                return
            }
            val bufferSize = maxOf(minBufSize * 2, 4096)
            val record = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                AUDIO_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                Log.w(TAG, "AudioRecord başlatılamadı, ses devre dışı.")
                return
            }

            val aFormat = MediaFormat.createAudioFormat(
                MediaFormat.MIMETYPE_AUDIO_AAC,
                AUDIO_SAMPLE_RATE,
                1
            ).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BIT_RATE)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, bufferSize)
            }
            val aCodec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            aCodec.configure(aFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)

            audioRecord = record
            audioCodec = aCodec
            audioActive = true
        } catch (e: Exception) {
            Log.w(TAG, "Ses hattı hazırlanamadı, sessiz devam ediliyor: ${e.message}")
            try { audioRecord?.release() } catch (_: Exception) {}
            try { audioCodec?.release() } catch (_: Exception) {}
            audioRecord = null
            audioCodec = null
            audioActive = false
        }
    }

    fun start() {
        if (isRunning.getAndSet(true)) return
        stopRequested.set(false)
        startTimeNs = System.nanoTime()

        PerfTelemetry.beginSession(
            resolution = "${profile.width}x${profile.height}",
            bitrateBps = profile.bitrateBps,
            backend = PerfTelemetry.BACKEND_SURFACE_MEDIACODEC
        )

        videoCodec?.start()
        videoDrainThread = Thread(::drainVideoLoop, "SurfaceVideoDrainThread").apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }

        if (audioActive) {
            try {
                audioCodec?.start()
                audioRecord?.startRecording()
                audioThread = Thread(::recordAndEncodeAudioLoop, "AudioAacEncoderThread").apply {
                    priority = Thread.NORM_PRIORITY + 1
                    start()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Ses kaydı başlatılamadı, sessiz devam ediliyor: ${e.message}")
                synchronized(muxerLock) {
                    audioActive = false
                    maybeStartMuxerLocked()
                }
            }
        }
    }

    private fun monotonicPtsUs(nowNs: Long = System.nanoTime()): Long {
        return ((nowNs - startTimeNs).coerceAtLeast(0L)) / 1000L
    }

    private fun maybeStartMuxerLocked() {
        if (muxerStarted) return
        val videoReady = videoTrackIndex >= 0
        val audioReadyOrDisabled = !audioActive || audioTrackIndex >= 0
        if (videoReady && audioReadyOrDisabled) {
            muxer?.start()
            muxerStarted = true
            muxerLock.notifyAll()
            Log.d(TAG, "MediaMuxer başlatıldı (videoTrack=$videoTrackIndex audioTrack=$audioTrackIndex)")
        }
    }

    private fun waitForMuxerStart(timeoutMs: Long = 1500L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        synchronized(muxerLock) {
            while (!muxerStarted && !stopRequested.get()) {
                val remain = deadline - System.currentTimeMillis()
                if (remain <= 0L) {
                    // Ses formatı gecikirse video kaydını kilitlememek için sesi devre dışı bırak
                    if (videoTrackIndex >= 0 && audioActive && audioTrackIndex < 0) {
                        audioActive = false
                        maybeStartMuxerLocked()
                    }
                    break
                }
                try {
                    muxerLock.wait(minOf(remain, 50L))
                } catch (_: InterruptedException) {
                    break
                }
            }
            return muxerStarted
        }
    }

    private fun drainVideoLoop() {
        val codec = videoCodec ?: return
        val bufferInfo = MediaCodec.BufferInfo()
        var eosSent = false
        var emptyTries = 0

        while (true) {
            if (stopRequested.get() && !eosSent) {
                try {
                    codec.signalEndOfInputStream()
                } catch (e: Exception) {
                    Log.w(TAG, "signalEndOfInputStream hatası: ${e.message}")
                    break
                }
                eosSent = true
            }

            val outputIndex = try {
                codec.dequeueOutputBuffer(bufferInfo, 10_000L)
            } catch (e: Exception) {
                if (!stopRequested.get()) {
                    Log.e(TAG, "Video dequeueOutputBuffer hatası: ${e.message}")
                }
                break
            }

            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (eosSent) {
                        emptyTries++
                        if (emptyTries > 80) break
                    }
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    synchronized(muxerLock) {
                        if (videoTrackIndex < 0) {
                            videoTrackIndex = muxer?.addTrack(codec.outputFormat) ?: -1
                            maybeStartMuxerLocked()
                        }
                    }
                }
                outputIndex >= 0 -> {
                    emptyTries = 0
                    val encodedData = codec.getOutputBuffer(outputIndex)
                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (encodedData != null && !isConfig && bufferInfo.size > 0) {
                        val ready = synchronized(muxerLock) { muxerStarted } || waitForMuxerStart(800L)
                        if (ready) {
                            val nowNs = System.nanoTime()
                            val rawPts = if (bufferInfo.presentationTimeUs > 0L && lastVideoPtsUs < 0L) {
                                // Kodlayıcı zaman damgası epoch tabanlıysa kendi monotonik saatimizi kullan
                                monotonicPtsUs(nowNs)
                            } else {
                                monotonicPtsUs(nowNs)
                            }
                            val safePts = if (lastVideoPtsUs < 0L) rawPts else maxOf(rawPts, lastVideoPtsUs + 1_000L)
                            lastVideoPtsUs = safePts

                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            bufferInfo.presentationTimeUs = safePts

                            try {
                                synchronized(muxerLock) {
                                    if (muxerStarted && videoTrackIndex >= 0) {
                                        muxer?.writeSampleData(videoTrackIndex, encodedData, bufferInfo)
                                        writtenVideoFrames++
                                    }
                                }
                                PerfTelemetry.recordCaptureFrame(nowNs)
                                PerfTelemetry.recordEncodedFrame(0f, nowNs)
                            } catch (e: Exception) {
                                PerfTelemetry.recordDroppedFrame(nowNs)
                                Log.w(TAG, "Video writeSampleData hatası: ${e.message}")
                            }
                        } else {
                            PerfTelemetry.recordDroppedFrame()
                        }
                    }
                    try {
                        codec.releaseOutputBuffer(outputIndex, false)
                    } catch (_: Exception) {
                        break
                    }
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }

    private fun recordAndEncodeAudioLoop() {
        val record = audioRecord ?: return
        val codec = audioCodec ?: return
        val pcmBuffer = ByteArray(2048)
        val bufferInfo = MediaCodec.BufferInfo()
        var eosSent = false

        while (true) {
            if (!stopRequested.get()) {
                val read = try {
                    record.read(pcmBuffer, 0, pcmBuffer.size)
                } catch (_: Exception) {
                    -1
                }
                if (read > 0) {
                    val inputIndex = try {
                        codec.dequeueInputBuffer(10_000L)
                    } catch (_: Exception) {
                        -1
                    }
                    if (inputIndex >= 0) {
                        val inBuf = codec.getInputBuffer(inputIndex)
                        if (inBuf != null) {
                            inBuf.clear()
                            val toCopy = minOf(read, inBuf.remaining())
                            inBuf.put(pcmBuffer, 0, toCopy)
                            val ptsUs = monotonicPtsUs()
                            try {
                                codec.queueInputBuffer(inputIndex, 0, toCopy, ptsUs, 0)
                            } catch (_: Exception) {}
                        }
                    }
                }
            } else if (!eosSent) {
                val inputIndex = try {
                    codec.dequeueInputBuffer(10_000L)
                } catch (_: Exception) {
                    -1
                }
                if (inputIndex >= 0) {
                    try {
                        codec.queueInputBuffer(
                            inputIndex,
                            0,
                            0,
                            monotonicPtsUs(),
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM
                        )
                    } catch (_: Exception) {}
                    eosSent = true
                } else {
                    eosSent = true
                }
            }

            // Çıkış AAC paketlerini boşalt
            while (true) {
                val outIndex = try {
                    codec.dequeueOutputBuffer(bufferInfo, if (eosSent) 5_000L else 0L)
                } catch (_: Exception) {
                    MediaCodec.INFO_TRY_AGAIN_LATER
                }
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> break
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        synchronized(muxerLock) {
                            if (audioTrackIndex < 0) {
                                audioTrackIndex = muxer?.addTrack(codec.outputFormat) ?: -1
                                audioFormatReady = true
                                maybeStartMuxerLocked()
                            }
                        }
                    }
                    outIndex >= 0 -> {
                        val outBuf = codec.getOutputBuffer(outIndex)
                        val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                        if (outBuf != null && !isConfig && bufferInfo.size > 0) {
                            synchronized(muxerLock) {
                                if (muxerStarted && audioTrackIndex >= 0) {
                                    val rawPts = bufferInfo.presentationTimeUs
                                    val safePts = if (lastAudioPtsUs < 0L) rawPts else maxOf(rawPts, lastAudioPtsUs + 1_000L)
                                    lastAudioPtsUs = safePts
                                    outBuf.position(bufferInfo.offset)
                                    outBuf.limit(bufferInfo.offset + bufferInfo.size)
                                    bufferInfo.presentationTimeUs = safePts
                                    try {
                                        muxer?.writeSampleData(audioTrackIndex, outBuf, bufferInfo)
                                        audioFramesWritten++
                                    } catch (e: Exception) {
                                        Log.w(TAG, "Audio writeSampleData hatası: ${e.message}")
                                    }
                                }
                            }
                        }
                        try {
                            codec.releaseOutputBuffer(outIndex, false)
                        } catch (_: Exception) {
                            break
                        }
                        if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                            return
                        }
                    }
                }
            }

            if (eosSent && !audioFormatReady) break
        }
    }

    /**
     * Kaydı güvenli şekilde durdurur ve dosyayı kapatır.
     * Ana thread'den çağrılmamalıdır (Dispatchers.IO üzerinden çağırın).
     * 0 kare yazıldıysa IllegalStateException oluşturmadan boş dosyayı siler ve false döner.
     */
    fun stopAndFinish(): Boolean {
        if (!stopRequested.compareAndSet(false, true)) {
            return outputFile.exists() && outputFile.length() > 0L
        }
        isRunning.set(false)

        synchronized(muxerLock) {
            muxerLock.notifyAll()
        }

        try {
            audioRecord?.stop()
        } catch (_: Exception) {}

        try {
            videoDrainThread?.join(2_500L)
        } catch (_: InterruptedException) {}
        try {
            audioThread?.join(1_500L)
        } catch (_: InterruptedException) {}

        val success: Boolean
        synchronized(muxerLock) {
            val wroteFrames = muxerStarted && writtenVideoFrames > 0
            if (wroteFrames) {
                success = try {
                    muxer?.stop()
                    true
                } catch (e: IllegalStateException) {
                    Log.w(TAG, "MediaMuxer.stop() 0-kare/durum koruması: ${e.message}")
                    false
                } catch (e: Exception) {
                    Log.e(TAG, "MediaMuxer.stop() hatası: ${e.message}")
                    false
                }
            } else {
                Log.w(TAG, "Hiç video karesi yazılmadı; boş MP4 temizleniyor.")
                success = false
            }
        }

        releaseAll()
        PerfTelemetry.endSession()

        return if (success && outputFile.exists() && outputFile.length() > 0L) {
            Log.d(
                TAG,
                "Kayıt tamamlandı: ${outputFile.name} (${writtenVideoFrames} video karesi, ${audioFramesWritten} ses paketi, ${outputFile.length() / 1024} KB)"
            )
            true
        } else {
            try {
                if (outputFile.exists()) outputFile.delete()
            } catch (_: Exception) {}
            false
        }
    }

    fun getWrittenFrameCount(): Int = writtenVideoFrames

    fun releaseAll() {
        stopRequested.set(true)
        isRunning.set(false)
        try { videoCodec?.stop() } catch (_: Exception) {}
        try { videoCodec?.release() } catch (_: Exception) {}
        videoCodec = null

        try { inputSurface?.release() } catch (_: Exception) {}
        inputSurface = null

        try { audioRecord?.stop() } catch (_: Exception) {}
        try { audioRecord?.release() } catch (_: Exception) {}
        audioRecord = null

        try { audioCodec?.stop() } catch (_: Exception) {}
        try { audioCodec?.release() } catch (_: Exception) {}
        audioCodec = null

        synchronized(muxerLock) {
            try { muxer?.release() } catch (_: Exception) {}
            muxer = null
            muxerStarted = false
        }
    }
}
