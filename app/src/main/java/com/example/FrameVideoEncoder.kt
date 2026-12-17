package com.example

import android.graphics.Bitmap
import android.graphics.BitmapFactory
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * FrameVideoEncoder
 *
 * Ardışık yakalanan sessiz ekran görüntüsü karelerini (JPEG dizisi)
 * donanımsal MediaCodec (H.264) ve MediaMuxer kullanarak
 * gerçek zamanlı hızda oynatılabilen standart bir MP4 video dosyasına dönüştürür.
 */
object FrameVideoEncoder {

    private const val TAG = "FrameVideoEncoder"

    suspend fun encodeFramesToMp4(
        frameFiles: List<File>,
        outputFile: File,
        fps: Int = 5,
        targetWidth: Int = 720,
        targetHeight: Int = 1280,
        frameTimestampsMs: List<Long>? = null
    ): Boolean = withContext(Dispatchers.IO) {
        val validPairs = frameFiles.mapIndexedNotNull { index, file ->
            if (file.exists() && file.length() > 0L) {
                val ts = frameTimestampsMs?.getOrNull(index) ?: (index * (1000L / fps.coerceAtLeast(1)))
                file to ts
            } else null
        }.toMutableList()

        if (validPairs.isEmpty()) {
            Log.w(TAG, "Kodlanacak geçerli kare bulunamadı.")
            return@withContext false
        }

        // Donanımsal H.264 kodlayıcıların 1-2 karede kare düşürüp mvhd duration=0 üretmemesi için en az 4 kareye tamamla
        while (validPairs.size in 1..3) {
            val last = validPairs.last()
            validPairs.add(last.first to (last.second + 333L))
        }

        // İlk kareden gerçek en-boy oranını hesapla ki görüntü basık/uzun çıkmasın
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(validPairs.first().first.absolutePath, boundsOpts)

        val rawW = if (boundsOpts.outWidth > 0) boundsOpts.outWidth else targetWidth
        val rawH = if (boundsOpts.outHeight > 0) boundsOpts.outHeight else targetHeight

        val maxShortEdge = 1080
        val scaledShort = minOf(maxShortEdge, minOf(rawW, rawH))
        val (computedW, computedH) = if (rawW <= rawH) {
            scaledShort to ((scaledShort.toFloat() * rawH / rawW).toInt())
        } else {
            ((scaledShort.toFloat() * rawW / rawH).toInt()) to scaledShort
        }

        // H.264 standardı gereği genişlik ve yükseklik çift sayı olmalıdır
        val width = (if (computedW % 2 == 0) computedW else computedW - 1).coerceAtLeast(2)
        val height = (if (computedH % 2 == 0) computedH else computedH - 1).coerceAtLeast(2)

        val safeFps = fps.coerceIn(1, 30)
        val defaultFrameDurationUs = 1_000_000L / safeFps
        val baseTimestampMs = validPairs.first().second

        // Çıkış kareleri için kesinlikle artan (strictly monotonic) mikrosaniye zaman damgası kuyruğu
        val expectedPtsQueue = ArrayDeque<Long>()
        var lastQueuedPtsUs = -1L
        for (i in validPairs.indices) {
            val rawPtsUs = ((validPairs[i].second - baseTimestampMs).coerceAtLeast(0L)) * 1000L
            val monotonicPtsUs = if (i == 0) {
                0L
            } else {
                maxOf(rawPtsUs, lastQueuedPtsUs + 16_666L)
            }
            lastQueuedPtsUs = monotonicPtsUs
            expectedPtsQueue.addLast(monotonicPtsUs)
        }

        var codec: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var inputSurface: Surface? = null
        var muxerStarted = false

        try {
            val bitrate = if (minOf(width, height) >= 900) 8_000_000 else if (safeFps >= 10) 4_500_000 else 3_000_000
            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            inputSurface = codec.createInputSurface()
            codec.start()

            muxer = MediaMuxer(outputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var trackIndex = -1
            val bufferInfo = MediaCodec.BufferInfo()
            var lastWrittenPtsUs = -1L

            fun nextOutputPtsUs(): Long {
                val polled = if (expectedPtsQueue.isNotEmpty()) expectedPtsQueue.removeFirst() else {
                    if (lastWrittenPtsUs < 0L) 0L else lastWrittenPtsUs + defaultFrameDurationUs
                }
                val safePts = if (lastWrittenPtsUs < 0L) polled else maxOf(polled, lastWrittenPtsUs + 10_000L)
                lastWrittenPtsUs = safePts
                return safePts
            }

            fun drainEncoder(endOfStream: Boolean) {
                if (endOfStream) {
                    try {
                        codec?.signalEndOfInputStream()
                    } catch (ignored: Exception) {}
                }

                var emptyTries = 0
                val maxEmptyTries = if (endOfStream) 120 else 3
                while (emptyTries < maxEmptyTries) {
                    val outputIndex = codec!!.dequeueOutputBuffer(bufferInfo, if (endOfStream) 20_000 else 5_000)
                    when {
                        outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                            if (!endOfStream) break
                            emptyTries++
                        }
                        outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                            if (!muxerStarted) {
                                trackIndex = muxer!!.addTrack(codec.outputFormat)
                                muxer.start()
                                muxerStarted = true
                            }
                        }
                        outputIndex >= 0 -> {
                            emptyTries = 0
                            val encodedBuffer = codec.getOutputBuffer(outputIndex)
                            val isConfig = (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (encodedBuffer != null && muxerStarted && !isConfig && bufferInfo.size > 0) {
                                encodedBuffer.position(bufferInfo.offset)
                                encodedBuffer.limit(bufferInfo.offset + bufferInfo.size)
                                bufferInfo.presentationTimeUs = nextOutputPtsUs()
                                muxer!!.writeSampleData(trackIndex, encodedBuffer, bufferInfo)
                            }
                            codec.releaseOutputBuffer(outputIndex, false)
                            if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                                break
                            }
                        }
                    }
                }
            }

            val destRect = Rect(0, 0, width, height)
            val drawPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            for ((file, _) in validPairs) {
                val bitmap = BitmapFactory.decodeFile(file.absolutePath) ?: continue
                try {
                    val canvas: Canvas = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        try {
                            inputSurface.lockHardwareCanvas()
                        } catch (t: Throwable) {
                            inputSurface.lockCanvas(null)
                        }
                    } else {
                        inputSurface.lockCanvas(null)
                    }

                    try {
                        canvas.drawColor(Color.BLACK)
                        canvas.drawBitmap(bitmap, null, destRect, drawPaint)
                    } finally {
                        inputSurface.unlockCanvasAndPost(canvas)
                    }
                } finally {
                    bitmap.recycle()
                }

                // Donanımsal Surface tampon zaman damgalarının çakışmasını önle
                try {
                    Thread.sleep(if (validPairs.size <= 4) 15L else 3L)
                } catch (ignored: InterruptedException) {}

                drainEncoder(endOfStream = false)
            }

            drainEncoder(endOfStream = true)

            val success = muxerStarted && outputFile.exists() && outputFile.length() > 0L
            Log.d(TAG, "Video kodlama sonucu=$success: ${outputFile.name} (${validPairs.size} kare, ${outputFile.length() / 1024} KB)")
            return@withContext success
        } catch (e: Exception) {
            Log.e(TAG, "Kareleri videoya dönüştürme hatası: ${e.message}", e)
            return@withContext false
        } finally {
            try {
                codec?.stop()
            } catch (ignored: Exception) {}
            try {
                codec?.release()
            } catch (ignored: Exception) {}
            try {
                inputSurface?.release()
            } catch (ignored: Exception) {}
            if (muxer != null) {
                if (muxerStarted) {
                    try { muxer.stop() } catch (ignored: Exception) {}
                }
                try { muxer.release() } catch (ignored: Exception) {}
            }
        }
    }
}
