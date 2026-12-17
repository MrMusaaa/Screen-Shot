package com.example.assistant

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.util.Log
import androidx.core.content.FileProvider
import com.example.CaptureEvent
import com.example.CaptureStateManager
import com.example.FrameVideoEncoder
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

/**
 * GeminiVoiceService
 *
 * Cihazın Varsayılan Dijital Asistanı (Digital Assistant) olarak çalışır.
 *
 * 1. MediaProjection / Ekran Paylaşımı izni gerektirmeden doğrudan Android Asistan
 *    mimarisi üzerinden sessiz tekli ekran görüntüsü ve ardışık kare (burst) video
 *    kaydı yapabilir.
 * 2. Arka planda güç tuşuna hızlıca 2 kez basılmasını (Ekran Kapanıp-Açılma döngüsü)
 *    algılayarak tek hareketle sessiz video kaydını başlatır ve durdurur.
 * 3. Tüm kayıtlar uygulamanın özel kum havuzuna (Sandbox) yazılır; karşı tarafa
 *    (Instagram, Snapchat, WhatsApp vb.) SIFIR bildirim gider.
 */
class GeminiVoiceService : VoiceInteractionService() {

    companion object {
        private const val TAG = "GeminiVoiceService"

        @Volatile
        private var activeInstance: GeminiVoiceService? = null

        @Volatile
        private var burstTempDir: File? = null

        @Volatile
        private var burstFrameIndex: Int = 0

        @Volatile
        private var consecutiveNullFrames: Int = 0

        @Volatile
        private var pendingFrameDeferred: CompletableDeferred<Boolean>? = null

        private val burstFrames = mutableListOf<Pair<File, Long>>()

        fun isAssistantDefault(context: Context): Boolean {
            return try {
                isActiveService(context, ComponentName(context, GeminiVoiceService::class.java))
            } catch (e: Exception) {
                activeInstance != null
            }
        }

        fun onAssistantBurstFrame(context: Context, bitmap: Bitmap) {
            val dir = burstTempDir ?: run {
                pendingFrameDeferred?.complete(false)
                return
            }
            if (!CaptureStateManager.state.value.isRecording) {
                pendingFrameDeferred?.complete(false)
                return
            }

            consecutiveNullFrames = 0
            try {
                // 720p'ye ölçekle (düşük bellek & hızlı JPEG kaydetme)
                val targetW = 720
                val targetH = ((targetW.toFloat() * bitmap.height / bitmap.width).toInt())
                    .let { if (it % 2 == 0) it else it - 1 }
                    .coerceAtLeast(2)

                val scaled = if (bitmap.width != targetW) {
                    Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
                } else {
                    bitmap
                }

                val idx = burstFrameIndex++
                val frameFile = File(dir, String.format(Locale.US, "assist_%05d.jpg", idx))
                FileOutputStream(frameFile).use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 85, out)
                }
                if (scaled !== bitmap) {
                    scaled.recycle()
                }

                val ts = System.currentTimeMillis()
                val totalCount = synchronized(burstFrames) {
                    burstFrames.add(frameFile to ts)
                    burstFrames.size
                }
                val currentSec = CaptureStateManager.state.value.recordingDurationSec
                CaptureStateManager.updateRecording(
                    isRecording = true,
                    durationSec = currentSec,
                    frameCount = totalCount
                )
                pendingFrameDeferred?.complete(true)
            } catch (e: Exception) {
                Log.e(TAG, "Asistan karesi kaydetme hatası: ${e.message}", e)
                pendingFrameDeferred?.complete(false)
            }
        }

        fun onAssistantBurstNullFrame() {
            consecutiveNullFrames++
            pendingFrameDeferred?.complete(false)
            if (consecutiveNullFrames >= 4) {
                activeInstance?.handleConsecutiveNullFrames()
            }
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var eventJob: Job? = null
    private var burstLoopJob: Job? = null
    private var powerButtonReceiver: BroadcastReceiver? = null
    private var lastScreenOffTime: Long = 0L

    @Volatile
    private var isAssistantBurstRunning = false

    override fun onReady() {
        super.onReady()
        activeInstance = this
        CaptureStateManager.updateAssistantActive(true)
        registerPowerButtonReceiver()
        observeCaptureEvents()
        Log.d(TAG, "GeminiVoiceService hazır (Varsayılan Dijital Asistan aktif).")
    }

    private fun observeCaptureEvents() {
        eventJob?.cancel()
        eventJob = CaptureStateManager.events.onEach { event ->
            // Eğer MediaProjection servisi aktifse yakalamayı yüksek FPS'li ScreenCaptureService üstlenir
            val hasMediaProjection = CaptureStateManager.state.value.isServiceRunning &&
                CaptureStateManager.state.value.isProjectionReady

            when (event) {
                is CaptureEvent.TriggerScreenshot -> {
                    if (!hasMediaProjection) {
                        requestSingleSilentScreenshot()
                    }
                }
                is CaptureEvent.TriggerStartRecording -> {
                    if (!hasMediaProjection && !isAssistantBurstRunning) {
                        startAssistantBurstRecording()
                    }
                }
                is CaptureEvent.TriggerStopRecording -> {
                    if (isAssistantBurstRunning) {
                        stopAssistantBurstRecording()
                    }
                }
                is CaptureEvent.TriggerToggleRecording -> {
                    if (isAssistantBurstRunning) {
                        stopAssistantBurstRecording()
                    } else if (!hasMediaProjection) {
                        startAssistantBurstRecording()
                    }
                }
                else -> {}
            }
        }.launchIn(serviceScope)
    }

    private fun registerPowerButtonReceiver() {
        if (powerButtonReceiver != null) return
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        powerButtonReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val now = System.currentTimeMillis()
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        lastScreenOffTime = now
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        val diff = now - lastScreenOffTime
                        lastScreenOffTime = 0L
                        // Güç tuşuna hızlıca 2 kez basılınca ekran kapanıp hemen geri açılır (80ms..2000ms)
                        if (diff in 80..2000) {
                            Log.d(TAG, "⚡ Güç tuşuna 2 kez hızlı basıldı (${diff}ms) -> Kayıt Değiştir")
                            CaptureStateManager.triggerToggleRecording()
                        }
                    }
                }
            }
        }
        try {
            registerReceiver(powerButtonReceiver, filter)
        } catch (e: Exception) {
            Log.e(TAG, "PowerButtonReceiver kayıt hatası: ${e.message}")
        }
    }

    private fun unregisterPowerButtonReceiver() {
        powerButtonReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (ignored: Exception) {}
            powerButtonReceiver = null
        }
    }

    private fun requestSingleSilentScreenshot() {
        try {
            val args = Bundle().apply {
                putBoolean(GeminiVoiceSession.EXTRA_SINGLE_OVERLAY_SHOT, true)
            }
            showSession(args, VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
        } catch (e: Exception) {
            Log.e(TAG, "Asistan ekran görüntüsü tetiklenemedi: ${e.message}", e)
            CaptureStateManager.notifyCaptureResult(null)
            CaptureStateManager.showToast("Ekran görüntüsü alınamadı: ${e.message}")
        }
    }

    private fun startAssistantBurstRecording() {
        if (isAssistantBurstRunning || CaptureStateManager.state.value.isEncodingVideo) return
        isAssistantBurstRunning = true

        val tempDir = File(cacheDir, "assistant_burst_${System.currentTimeMillis()}").apply {
            if (!exists()) mkdirs()
        }
        burstTempDir = tempDir
        burstFrameIndex = 0
        consecutiveNullFrames = 0
        synchronized(burstFrames) { burstFrames.clear() }

        CaptureStateManager.updateRecording(isRecording = true, durationSec = 0, frameCount = 0)
        vibratePulse(longArrayOf(0, 80, 80, 80))
        CaptureStateManager.showToast("🎥 Sessiz Asistan Kaydı Başladı (Durdurmak için 2x Güç Tuşu)")

        burstLoopJob?.cancel()
        burstLoopJob = serviceScope.launch {
            val startTime = System.currentTimeMillis()
            var lastReportedSec = 0

            while (isActive && isAssistantBurstRunning) {
                val frameStart = System.currentTimeMillis()
                val deferred = CompletableDeferred<Boolean>()
                pendingFrameDeferred = deferred

                try {
                    val args = Bundle().apply {
                        putBoolean(GeminiVoiceSession.EXTRA_BURST_FRAME, true)
                    }
                    showSession(args, VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
                } catch (e: Exception) {
                    Log.e(TAG, "showSession hatası: ${e.message}")
                    deferred.complete(false)
                }

                withTimeoutOrNull(900) {
                    deferred.await()
                }
                pendingFrameDeferred = null

                val elapsedSec = ((System.currentTimeMillis() - startTime) / 1000).toInt()
                if (elapsedSec != lastReportedSec) {
                    lastReportedSec = elapsedSec
                    val count = synchronized(burstFrames) { burstFrames.size }
                    CaptureStateManager.updateRecording(
                        isRecording = true,
                        durationSec = elapsedSec,
                        frameCount = count
                    )
                }

                val spent = System.currentTimeMillis() - frameStart
                val waitMs = 300L - spent
                if (waitMs > 0) {
                    delay(waitMs)
                }
            }
        }
    }

    private fun handleConsecutiveNullFrames() {
        if (!isAssistantBurstRunning) return
        serviceScope.launch {
            CaptureStateManager.showToast("⚠️ Asistan ekran görüntüsü izni kapalı. Ayarlar > Varsayılan Asistan > Ekran görüntüsü kullan seçeneğini açın.")
            stopAssistantBurstRecording()
        }
    }

    private fun stopAssistantBurstRecording() {
        if (!isAssistantBurstRunning) return
        isAssistantBurstRunning = false
        burstLoopJob?.cancel()
        burstLoopJob = null
        pendingFrameDeferred?.complete(false)
        pendingFrameDeferred = null

        CaptureStateManager.updateRecording(isRecording = false, durationSec = 0, frameCount = 0)
        CaptureStateManager.updateEncodingVideo(true)
        vibratePulse(longArrayOf(0, 120))

        val recordedPairs = synchronized(burstFrames) {
            val copy = burstFrames.toList()
            burstFrames.clear()
            copy
        }
        val tempDir = burstTempDir
        burstTempDir = null

        if (recordedPairs.isEmpty()) {
            CaptureStateManager.updateEncodingVideo(false)
            tempDir?.deleteRecursively()
            CaptureStateManager.showToast("Kaydedilecek kare yakalanamadı. Asistan ekran görüntüsü ayarını kontrol edin.")
            return
        }

        CaptureStateManager.showToast("⏹ Kayıt bitti (${recordedPairs.size} kare), MP4 video oluşturuluyor...")

        serviceScope.launch {
            val capturesDir = File(filesDir, "captures").apply {
                if (!exists()) mkdirs()
            }
            val videoFile = File(capturesDir, "vid_${System.currentTimeMillis()}.mp4")

            val files = recordedPairs.map { it.first }
            val timestamps = recordedPairs.map { it.second }
            val durationSec = ((timestamps.last() - timestamps.first()).coerceAtLeast(1000L)) / 1000f
            val avgFps = (files.size / durationSec).toInt().coerceIn(2, 10)

            val success = withContext(Dispatchers.IO) {
                FrameVideoEncoder.encodeFramesToMp4(
                    frameFiles = files,
                    outputFile = videoFile,
                    fps = avgFps,
                    frameTimestampsMs = timestamps
                )
            }

            withContext(Dispatchers.IO) {
                tempDir?.deleteRecursively()
            }

            if (success && videoFile.exists() && videoFile.length() > 0L) {
                val authority = "$packageName.fileprovider"
                val uri = FileProvider.getUriForFile(applicationContext, authority, videoFile)
                CaptureStateManager.setLastCapturedVideo(uri)
                CaptureStateManager.showToast("🎬 Sessiz video galeriye (Sandbox) kaydedildi!")
            } else {
                CaptureStateManager.updateEncodingVideo(false)
                CaptureStateManager.showToast("Video oluşturulamadı.")
            }
        }
    }

    private fun vibratePulse(pattern: LongArray) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(pattern, -1)
            }
        } catch (ignored: Exception) {}
    }

    override fun onShutdown() {
        unregisterPowerButtonReceiver()
        if (isAssistantBurstRunning) {
            isAssistantBurstRunning = false
            burstLoopJob?.cancel()
            burstTempDir?.deleteRecursively()
            CaptureStateManager.updateRecording(false)
        }
        eventJob?.cancel()
        CaptureStateManager.updateAssistantActive(false)
        if (activeInstance === this) {
            activeInstance = null
        }
        serviceScope.cancel()
        super.onShutdown()
    }
}
