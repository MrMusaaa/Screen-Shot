package com.example

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.util.Log
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream

data class CapturedMediaItem(
    val id: Long,
    val uri: Uri,
    val name: String,
    val isVideo: Boolean,
    val dateAdded: Long,
    val sizeBytes: Long,
    val durationMs: Long = 0L,
    val thumbnailUri: Uri? = null,
    val file: File? = null
)

object CapturedMediaRepository {
    private const val TAG = "CapturedMediaRepo"

    suspend fun loadRecentCaptures(context: Context): List<CapturedMediaItem> = withContext(Dispatchers.IO) {
        val items = mutableListOf<CapturedMediaItem>()

        try {
            val capturesDir = File(context.filesDir, "captures")
            val thumbsDir = File(context.cacheDir, "thumbs").apply {
                if (!exists()) mkdirs()
            }

            if (capturesDir.exists()) {
                val files = capturesDir.listFiles() ?: emptyArray()
                val authority = "${context.packageName}.fileprovider"

                for (file in files) {
                    if (file.isFile && file.length() > 0L && (file.name.endsWith(".jpg") || file.name.endsWith(".mp4"))) {
                        val isVideo = file.name.endsWith(".mp4")
                        val uri = try {
                            FileProvider.getUriForFile(context, authority, file)
                        } catch (e: Exception) {
                            Uri.fromFile(file)
                        }

                        var durationMs = 0L
                        var thumbUri: Uri? = null

                        if (isVideo) {
                            val meta = extractOrLoadVideoMeta(file, thumbsDir)
                            durationMs = meta.first
                            thumbUri = meta.second
                        }

                        items.add(
                            CapturedMediaItem(
                                id = file.lastModified() xor file.name.hashCode().toLong(),
                                uri = uri,
                                name = file.name,
                                isVideo = isVideo,
                                dateAdded = file.lastModified() / 1000,
                                sizeBytes = file.length(),
                                durationMs = durationMs,
                                thumbnailUri = thumbUri,
                                file = file
                            )
                        )
                    }
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Medyalar yüklenirken hata: ${e.message}", e)
        }

        return@withContext items.sortedByDescending { it.dateAdded }
    }

    private fun extractOrLoadVideoMeta(videoFile: File, thumbsDir: File): Pair<Long, Uri?> {
        val thumbFile = File(thumbsDir, "${videoFile.name}.jpg")
        val durFile = File(thumbsDir, "${videoFile.name}.dur")

        val cachedDur = if (durFile.exists()) durFile.readText().trim().toLongOrNull() else null
        if (thumbFile.exists() && thumbFile.length() > 0L && cachedDur != null) {
            return cachedDur to Uri.fromFile(thumbFile)
        }

        var durationMs = cachedDur ?: 0L
        var resultThumbUri: Uri? = if (thumbFile.exists() && thumbFile.length() > 0L) Uri.fromFile(thumbFile) else null

        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(videoFile.absolutePath)

            if (cachedDur == null) {
                durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()
                    ?.coerceAtLeast(0L)
                    ?: 0L
                try {
                    durFile.writeText(durationMs.toString())
                } catch (ignored: Exception) {}
            }

            if (resultThumbUri == null) {
                val rawFrame = retriever.getFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: retriever.getFrameAtTime(-1)
                if (rawFrame != null) {
                    val maxWidth = 480
                    val scaled = if (rawFrame.width > maxWidth) {
                        val h = (maxWidth.toFloat() * rawFrame.height / rawFrame.width).toInt().coerceAtLeast(1)
                        Bitmap.createScaledBitmap(rawFrame, maxWidth, h, true)
                    } else {
                        rawFrame
                    }
                    FileOutputStream(thumbFile).use { out ->
                        scaled.compress(Bitmap.CompressFormat.JPEG, 82, out)
                    }
                    if (scaled !== rawFrame) scaled.recycle()
                    rawFrame.recycle()
                    if (thumbFile.exists() && thumbFile.length() > 0L) {
                        resultThumbUri = Uri.fromFile(thumbFile)
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Video küçük resmi/süresi çıkarılamadı (${videoFile.name}): ${e.message}")
        } finally {
            try {
                retriever.release()
            } catch (ignored: Exception) {}
        }

        return durationMs to resultThumbUri
    }

    suspend fun deleteItem(context: Context, item: CapturedMediaItem): Boolean = withContext(Dispatchers.IO) {
        try {
            val thumbsDir = File(context.cacheDir, "thumbs")
            File(thumbsDir, "${item.name}.jpg").delete()
            File(thumbsDir, "${item.name}.dur").delete()

            if (item.file != null && item.file.exists()) {
                item.file.delete()
            } else {
                context.contentResolver.delete(item.uri, null, null) > 0
            }
        } catch (e: Exception) {
            Log.e(TAG, "Medya silinemedi: ${e.message}", e)
            false
        }
    }

    suspend fun exportMultipleToPublicGallery(
        context: Context,
        items: List<CapturedMediaItem>
    ): Int = withContext(Dispatchers.IO) {
        var successCount = 0
        for (item in items) {
            val file = item.file ?: continue
            if (file.exists()) {
                val exported = FrameCaptureHelper.exportToPublicGallery(context, file)
                if (exported != null) {
                    successCount++
                }
            }
        }
        successCount
    }
}

