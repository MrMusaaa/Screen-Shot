package com.example

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.Build
import android.util.Log
import android.view.Surface
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors

/**
 * LiveVideoEncoder
 *
 * Ekran karelerini diske geçici JPEG olarak yazmadan ve CPU üzerinde yazılımsal
 * sıkıştırma yapmadan doğrudan GPU (lockHardwareCanvas) -> donanımsal H.264 MediaCodec
 * Surface hattına aktarır. Bu sayede arka planda video izlenirken dahi FPS ve akıcılık
 * korunur, durdurulduğunda MP4 dosyası milisaniyeler içinde hazır olur.
 */
class LiveVideoEncoder(
    val outputFile: File,
    rawWidth: Int,
    rawHeight: Int,
    private val targetFps: Int = 15
) {
    companion object {
        private const val TAG = "LiveVideoEncoder"
    }

    val width: Int
    val height: Int

    init {
        val maxShortEdge = 1080
        val shortEdge = minOf(maxShortEdge, minOf(rawWidth.coerceAtLeast(2), rawHeight.coerceAtLeast(2)))
        val (computedW, computedH) = if (rawWidth <= rawHeight) {
            shortEdge to ((shortEdge.toFloat() * rawHeight / rawWidth.coerceAtLeast(1)).toInt())
        } else {
            ((shortEdge.toFloat() * rawWidth / rawHeight.coerceAtLeast(1)).toInt()) to shortEdge
        }
        width = (if (computedW % 2 == 0) computedW else computedW - 1).coerceAtLeast(2)
        height = (if (computedH % 2 == 0) computedH else computedH - 1).coerceAtLeast(2)
    }

    private val encoderExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "LiveH264EncoderThread").apply { priority = Thread.NORM_PRIORITY + 1 }
    }
    private val encoderDispatcher = encoderExecutor.asCoroutineDispatcher()
    private val encoderScope = CoroutineScope(encoderDispatcher + SupervisorJob())

    private val surfaceLock = Any()
    private val ptsLock = Any()
    private val ptsQueue = ArrayDeque<Long>()

    private var codec: MediaCodec? = null
    private var muxer: MediaMuxer? = null
    private var inputSurface: Surface? = null
    private var trackIndex = -1
    private var muxerStarted = false
    private val bufferInfo = MediaCodec.BufferInfo()

    private var baseTimestampNs: Long = -1L
    private var lastQueuedPtsUs: Long = -1L
    private var lastWrittenPtsUs: Long = -1L
    private var submittedFrameCount: Int = 0
    private var lastTimestampNs: Long = 0L

    private var retainedPaddingBitmap: Bitmap? = null
    private val destRect = Rect(0, 0, width, height)
    private val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    @Volatile
    private var isInitialized = false

    @Volatile
    private var isStopped = false

    @Volatile
    private var isFailed = false

    private val readyDeferred = CompletableDeferred<Boolean>()

    fun startAsync(initialSafeBitmap: Bitmap?, initialTimestampMs: Long) {
        encoderScope.launch {
            try {
                val safeFps = targetFps.coerceIn(6, 60)
                val bitrate = if (minOf(width, height) >= 900) 4_500_000 else 3_000_000
                val c = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val supportsVbr = try {
                    c.codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
                        .encoderCapabilities
                        ?.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR) == true
                } catch (_: Exception) {
                    false
                }
                val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                    setInteger(
                        MediaFormat.KEY_BITRATE_MODE,
                        if (supportsVbr) MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR
                        else MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR
                    )
                    setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                    setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000L)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        setInteger(MediaFormat.KEY_PRIORITY, 0) // Gerçek zamanlı öncelik
                        setInteger(MediaFormat.KEY_OPERATING_RATE, safeFps.coerceAtLeast(30))
                    }
                }

                c.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = c.createInputSurface()
                c.start()

                val m = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                PerfTelemetry.beginSession(
                    resolution = "${width}x${height}",
                    bitrateBps = bitrate,
                    backend = PerfTelemetry.BACKEND_TAKESHOT_FALLBACK
                )

                synchronized(surfaceLock) {
                    if (isStopped) {
                        try { surface.release() } catch (_: Exception) {}
                        try { c.stop(); c.release() } catch (_: Exception) {}
                        try { m.release() } catch (_: Exception) {}
                        readyDeferred.complete(false)
                        return@launch
                    }
                    codec = c
                    inputSurface = surface
                    muxer = m
                }

                if (initialSafeBitmap != null) {
                    retainedPaddingBitmap = initialSafeBitmap
                    drawBitmapToSurface(initialSafeBitmap, initialTimestampMs, bypassInitCheck = true)
                    drainEncoder(endOfStream = false)
                }

                isInitialized = true
                readyDeferred.complete(true)
            } catch (e: Exception) {
                Log.e(TAG, "LiveVideoEncoder başlatma hatası: ${e.message}", e)
                isFailed = true
                initialSafeBitmap?.recycle()
                readyDeferred.complete(false)
            }
        }
    }

    /**
     * Gelen kareyi sıfır JPEG sıkıştırma ve minimum CPU yükü ile doğrudan GPU üzerinden
     * donanımsal MediaCodec yüzeyine çizer.
     */
    fun pushFrame(bitmap: Bitmap, timestampMs: Long): Boolean {
        if (isStopped || isFailed) return false

        if (!isInitialized) {
            // Başlangıç penceresindeki nadir ilk kareler için güvenli kopyayı encoder kuyruğuna at
            val copy = try {
                bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                try {
                    bitmap.copy(Bitmap.Config.ARGB_8888, false)
                } catch (_: Throwable) {
                    null
                }
            } ?: return false

            encoderScope.launch {
                val ok = readyDeferred.await()
                if (ok && !isStopped && !isFailed) {
                    drawBitmapToSurface(copy, timestampMs)
                    drainEncoder(endOfStream = false)
                }
                if (retainedPaddingBitmap !== copy) {
                    copy.recycle()
                }
            }
            return true
        }

        if (submittedFrameCount == 0 && retainedPaddingBitmap == null) {
            retainedPaddingBitmap = try {
                bitmap.copy(bitmap.config ?: Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                try {
                    bitmap.copy(Bitmap.Config.ARGB_8888, false)
                } catch (_: Throwable) {
                    null
                }
            }
        }

        val drawn = drawBitmapToSurface(bitmap, timestampMs)
        if (drawn) {
            encoderScope.launch {
                if (!isStopped && !isFailed) {
                    drainEncoder(endOfStream = false)
                }
            }
        }
        return drawn
    }

    private fun drawBitmapToSurface(
        bitmap: Bitmap,
        timestampMs: Long,
        bypassInitCheck: Boolean = false
    ): Boolean {
        synchronized(surfaceLock) {
            if (isStopped || isFailed || (!bypassInitCheck && !isInitialized)) return false
            val surface = inputSurface ?: return false
            if (bitmap.isRecycled) return false

            try {
                val canvas: Canvas = try {
                    surface.lockHardwareCanvas()
                } catch (_: Throwable) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && bitmap.config == Bitmap.Config.HARDWARE) {
                        val swCopy = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: return false
                        val swCanvas = surface.lockCanvas(null)
                        try {
                            swCanvas.drawColor(Color.BLACK)
                            swCanvas.drawBitmap(swCopy, null, destRect, drawPaint)
                        } finally {
                            surface.unlockCanvasAndPost(swCanvas)
                            swCopy.recycle()
                        }
                        recordTimestamp(timestampMs)
                        return true
                    } else {
                        surface.lockCanvas(null)
                    }
                }

                try {
                    canvas.drawColor(Color.BLACK)
                    canvas.drawBitmap(bitmap, null, destRect, drawPaint)
                } finally {
                    surface.unlockCanvasAndPost(canvas)
                }

                recordTimestamp(timestampMs)
                return true
            } catch (e: Exception) {
                Log.e(TAG, "Surface kare çizim hatası: ${e.message}")
                return false
            }
        }
    }

    private fun recordTimestamp(timestampMs: Long) {
        val nowNs = System.nanoTime()
        synchronized(ptsLock) {
            if (baseTimestampNs < 0L) {
                baseTimestampNs = nowNs
            }
            val rawPtsUs = ((nowNs - baseTimestampNs).coerceAtLeast(0L)) / 1000L
            val monotonicPtsUs = if (submittedFrameCount == 0) {
                0L
            } else {
                maxOf(rawPtsUs, lastQueuedPtsUs + 16_666L)
            }
            lastQueuedPtsUs = monotonicPtsUs
            lastTimestampNs = nowNs
            submittedFrameCount++
            ptsQueue.addLast(monotonicPtsUs)
        }
        PerfTelemetry.recordCaptureFrame(nowNs)
    }

    private fun nextOutputPtsUs(): Long {
        synchronized(ptsLock) {
            val polled = if (ptsQueue.isNotEmpty()) {
                ptsQueue.removeFirst()
            } else {
                if (lastWrittenPtsUs < 0L) 0L else lastWrittenPtsUs + (1_000_000L / targetFps.coerceIn(6, 60))
            }
            val safePts = if (lastWrittenPtsUs < 0L) polled else maxOf(polled, lastWrittenPtsUs + 10_000L)
            lastWrittenPtsUs = safePts
            return safePts
        }
    }

    private fun drainEncoder(endOfStream: Boolean) {
        val c = codec ?: return
        val m = muxer ?: return

        if (endOfStream) {
            try {
                c.signalEndOfInputStream()
            } catch (ignored: Exception) {}
        }

        var emptyTries = 0
        val maxEmptyTries = if (endOfStream) 120 else 3
        while (emptyTries < maxEmptyTries) {
            val outputIndex = try {
                c.dequeueOutputBuffer(bufferInfo, if (endOfStream) 15_000 else 0)
            } catch (e: Exception) {
                Log.e(TAG, "dequeueOutputBuffer hatası: ${e.message}")
                break
            }

            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                    emptyTries++
                }
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = m.addTrack(c.outputFormat)
                        m.start()
                        muxerStarted = true
                    }
                }
                outputIndex >= 0 -> {
                    emptyTries = 0
                    val encodedBuffer = c.getOutputBuffer(outputIndex)
                    val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                    if (encodedBuffer != null && muxerStarted && !isConfig && bufferInfo.size > 0) {
                        encodedBuffer.position(bufferInfo.offset)
                        encodedBuffer.limit(bufferInfo.offset + bufferInfo.size)
                        bufferInfo.presentationTimeUs = nextOutputPtsUs()
                        m.writeSampleData(trackIndex, encodedBuffer, bufferInfo)
                        PerfTelemetry.recordEncodedFrame(0f)
                    }
                    c.releaseOutputBuffer(outputIndex, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
    }

    suspend fun stopAndFinish(): Boolean = withContext(encoderDispatcher) {
        val ready = try {
            readyDeferred.await()
        } catch (_: Exception) {
            false
        }

        if (!ready || isFailed) {
            isStopped = true
            releaseResources()
            return@withContext false
        }

        // Kısa (1-3 karelik) kayıtlarda donanımsal kodlayıcının duration=0 üretmemesi için en az 4 kareye tamamla
        val padBmp = retainedPaddingBitmap
        if (padBmp != null && !padBmp.isRecycled) {
            var padTs = System.currentTimeMillis()
            while (submittedFrameCount in 1..3) {
                padTs += 333L
                drawBitmapToSurface(padBmp, padTs)
                try { Thread.sleep(15) } catch (_: InterruptedException) {}
                drainEncoder(endOfStream = false)
            }
        }

        isStopped = true

        return@withContext try {
            drainEncoder(endOfStream = true)
            val ok = muxerStarted && outputFile.exists() && outputFile.length() > 0L
            Log.d(TAG, "Canlı video tamamlandı=$ok: ${outputFile.name} ($submittedFrameCount kare, ${outputFile.length() / 1024} KB)")
            ok
        } catch (e: Exception) {
            Log.e(TAG, "Canlı video bitirme hatası: ${e.message}", e)
            false
        } finally {
            releaseResources()
        }
    }

    fun cancelAndRelease() {
        isStopped = true
        encoderScope.launch {
            releaseResources()
        }
    }

    private fun releaseResources() {
        synchronized(surfaceLock) {
            isInitialized = false
            try { retainedPaddingBitmap?.recycle() } catch (_: Exception) {}
            retainedPaddingBitmap = null

            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            codec = null

            try { inputSurface?.release() } catch (_: Exception) {}
            inputSurface = null

            if (muxer != null) {
                if (muxerStarted) {
                    try { muxer?.stop() } catch (_: Exception) {}
                }
                try { muxer?.release() } catch (_: Exception) {}
                muxer = null
            }
            muxerStarted = false
        }
        PerfTelemetry.endSession()
        try {
            encoderExecutor.shutdown()
        } catch (_: Exception) {}
    }

    fun getSubmittedFrameCount(): Int = synchronized(ptsLock) { submittedFrameCount }
}
