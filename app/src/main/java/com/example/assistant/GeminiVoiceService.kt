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
 *    kaydı yapabilir — ekran paylaşımı bildirimi tetiklenmez.
 * 2. Kareleri ana iş parçacığını (UI) yormadan arka planda IO thread üzerinde 720p JPEG
 *    olarak diske yazar ve durdurulduğunda akıcı H.264 MP4 videoya dönüştürür.
 * 3. Güç tuşuna basılı tutma (Asistan tetikleme) veya hızlıca 2x basma ile kayıt
 *    başlatılıp durdurulabilir.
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

        @Volatile
        private var sessionDestroyedDeferred: CompletableDeferred<Unit>? = null

        @Volatile
        private var activeBurstSession: GeminiVoiceSession? = null

        @Volatile
        var recordingStartedAtMs: Long = 0L
            private set

        private val burstFrames = mutableListOf<Pair<File, Long>>()
        private val pendingWriteJobs = mutableListOf<Job>()
        @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
        private val ioScope = CoroutineScope(Dispatchers.IO.limitedParallelism(2) + SupervisorJob())

        fun registerActiveBurstSession(session: GeminiVoiceSession) {
            activeBurstSession = session
        }

        fun clearActiveBurstSession(session: GeminiVoiceSession) {
            if (activeBurstSession === session) {
                activeBurstSession = null
            }
        }

        fun isAssistantDefault(context: Context): Boolean {
            return try {
                isActiveService(context, ComponentName(context, GeminiVoiceService::class.java))
            } catch (e: Exception) {
                activeInstance != null
            }
        }

        fun prepareForNextSession(): CompletableDeferred<Unit> {
            val d = CompletableDeferred<Unit>()
            sessionDestroyedDeferred = d
            return d
        }

        fun notifySessionDestroyed(isBurstFrame: Boolean, handledScreenshot: Boolean) {
            sessionDestroyedDeferred?.complete(Unit)
            sessionDestroyedDeferred = null
            if (isBurstFrame && !handledScreenshot) {
                pendingFrameDeferred?.complete(false)
            }
        }

        fun startBurstWithInitialFrame(context: Context, initialBitmap: Bitmap) {
            val scaledCopy = createScaledCopy(initialBitmap)
            val service = activeInstance
            if (service != null) {
                service.startAssistantBurstRecording(scaledCopy)
            } else {
                scaledCopy?.recycle()
                CaptureStateManager.triggerStartRecording()
            }
        }

        private fun createScaledCopy(bitmap: Bitmap): Bitmap? {
            return try {
                val maxShortEdge = 1080
                if (bitmap.width <= maxShortEdge) {
                    bitmap.copy(Bitmap.Config.ARGB_8888, false)
                } else {
                    val targetW = maxShortEdge
                    val targetH = ((targetW.toFloat() * bitmap.height / bitmap.width).toInt())
                        .let { if (it % 2 == 0) it else it - 1 }
                        .coerceAtLeast(2)
                    Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Bitmap ölçekleme hatası: ${e.message}", e)
                null
            }
        }

        private fun enqueueFrameSave(dir: File, ownedScaledBitmap: Bitmap, timestampMs: Long) {
            val idx = burstFrameIndex++
            val frameFile = File(dir, String.format(Locale.US, "assist_%05d.jpg", idx))
            synchronized(burstFrames) {
                burstFrames.add(frameFile to timestampMs)
            }
            val writeJob = ioScope.launch {
                try {
                    FileOutputStream(frameFile).use { out ->
                        ownedScaledBitmap.compress(Bitmap.CompressFormat.JPEG, 93, out)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Kare diske yazılamadı: ${e.message}", e)
                } finally {
                    ownedScaledBitmap.recycle()
                }
            }
            synchronized(pendingWriteJobs) {
                pendingWriteJobs.removeAll { !it.isActive }
                pendingWriteJobs.add(writeJob)
            }

            val totalCount = synchronized(burstFrames) { burstFrames.size }
            val currentSec = CaptureStateManager.state.value.recordingDurationSec
            CaptureStateManager.updateRecording(
                isRecording = true,
                durationSec = currentSec,
                frameCount = totalCount
            )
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
            val scaledCopy = createScaledCopy(bitmap)
            if (scaledCopy == null) {
                pendingFrameDeferred?.complete(false)
                return
            }

            enqueueFrameSave(dir, scaledCopy, System.currentTimeMillis())
            pendingFrameDeferred?.complete(true)
        }

        fun onAssistantBurstNullFrame() {
            consecutiveNullFrames++
            pendingFrameDeferred?.complete(false)
            Log.w(TAG, "Asistan karesi null döndü (ardışık=$consecutiveNullFrames)")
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
        // Sistem Asistan kenar/köşe parlama efektini kapat (Android 16+ / destekleyen cihazlar)
        try {
            javaClass.getMethod("setInvocationEffectEnabled", Boolean::class.javaPrimitiveType)
                .invoke(this, false)
        } catch (_: Throwable) {}
        CaptureStateManager.loadPrefs(applicationContext)
        CaptureStateManager.updateAssistantActive(true)
        registerPowerButtonReceiver()
        observeCaptureEvents()
        Log.d(TAG, "GeminiVoiceService hazır (Varsayılan Dijital Asistan aktif).")
    }

    private fun observeCaptureEvents() {
        eventJob?.cancel()
        eventJob = CaptureStateManager.events.onEach { event ->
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
                        startAssistantBurstRecording(initialOwnedBitmap = null)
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
                        startAssistantBurstRecording(initialOwnedBitmap = null)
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
            showSession(
                args,
                VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT
            )
        } catch (e: Exception) {
            Log.e(TAG, "Asistan ekran görüntüsü tetiklenemedi: ${e.message}", e)
            CaptureStateManager.notifyCaptureResult(null)
            CaptureStateManager.showToast("Ekran görüntüsü alınamadı: ${e.message}")
        }
    }

    private fun startAssistantBurstRecording(initialOwnedBitmap: Bitmap?) {
        if (isAssistantBurstRunning || CaptureStateManager.state.value.isEncodingVideo) {
            initialOwnedBitmap?.recycle()
            return
        }
        isAssistantBurstRunning = true
        recordingStartedAtMs = System.currentTimeMillis()

        val tempDir = File(cacheDir, "assistant_burst_${System.currentTimeMillis()}").apply {
            if (!exists()) mkdirs()
        }
        burstTempDir = tempDir
        burstFrameIndex = 0
        consecutiveNullFrames = 0
        synchronized(burstFrames) { burstFrames.clear() }

        CaptureStateManager.updateRecording(isRecording = true, durationSec = 0, frameCount = 0)
        if (initialOwnedBitmap != null) {
            enqueueFrameSave(tempDir, initialOwnedBitmap, System.currentTimeMillis())
        }

        vibratePulse(longArrayOf(0, 60, 60, 60))
        if (!CaptureStateManager.state.value.silentHapticOnly) {
            CaptureStateManager.showToast("🎥 Sessiz kare kaydı başladı")
        }

        burstLoopJob?.cancel()
        burstLoopJob = serviceScope.launch {
            val startTime = System.currentTimeMillis()
            var lastReportedSec = 0

            // Önce varsa kapanmakta olan önceki oturumu bekle
            val pendingDestroy = sessionDestroyedDeferred
            if (pendingDestroy != null) {
                withTimeoutOrNull(250) { pendingDestroy.await() }
            }
            delay(15)

            // 1) Mevcut açık Asistan oturumunu yeniden kullanmayı dene -> Yeni oturum açma animasyonu (kenar beyazlıkları) oluşmaz!
            // 2) Cihaz yeniden kullanımda kare döndürmezse otomatik klasik showSession'a düşer.
            var canReuseActiveSession = activeBurstSession != null
            var useAssistFlag = false
            var screenshotOnlyFailures = 0

            while (isActive && isAssistantBurstRunning) {
                val frameStart = System.currentTimeMillis()
                val deferred = CompletableDeferred<Boolean>()
                pendingFrameDeferred = deferred

                val reusable = if (canReuseActiveSession) activeBurstSession else null
                var gotFrame = false

                if (reusable != null) {
                    try {
                        val args = Bundle().apply {
                            putBoolean(GeminiVoiceSession.EXTRA_BURST_FRAME, true)
                            putBoolean(GeminiVoiceSession.EXTRA_KEEP_SESSION_ALIVE, true)
                        }
                        reusable.show(args, VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
                        gotFrame = withTimeoutOrNull(450) { deferred.await() } ?: false
                    } catch (e: Exception) {
                        Log.w(TAG, "Oturum yeniden kullanım hatası, showSession'a geçiliyor: ${e.message}")
                        gotFrame = false
                    }
                    pendingFrameDeferred = null

                    if (!gotFrame) {
                        canReuseActiveSession = false
                        val destroyWaiter = prepareForNextSession()
                        try {
                            reusable.finish()
                        } catch (_: Exception) {
                            destroyWaiter.complete(Unit)
                        }
                        if (activeBurstSession === reusable) {
                            activeBurstSession = null
                        }
                        withTimeoutOrNull(250) { destroyWaiter.await() }
                        // Beklemeden hemen showSession fallback ile ilk kareyi dene
                        continue
                    }
                } else {
                    val destroyWaiter = prepareForNextSession()
                    val showFlags = if (useAssistFlag) {
                        VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT
                    } else {
                        VoiceInteractionSession.SHOW_WITH_SCREENSHOT
                    }

                    try {
                        val args = Bundle().apply {
                            putBoolean(GeminiVoiceSession.EXTRA_BURST_FRAME, true)
                            putBoolean(GeminiVoiceSession.EXTRA_KEEP_SESSION_ALIVE, false)
                        }
                        showSession(args, showFlags)
                    } catch (e: Exception) {
                        Log.e(TAG, "showSession hatası: ${e.message}")
                        deferred.complete(false)
                        destroyWaiter.complete(Unit)
                    }

                    gotFrame = withTimeoutOrNull(650) {
                        deferred.await()
                    } ?: false
                    pendingFrameDeferred = null

                    if (!gotFrame && !useAssistFlag) {
                        screenshotOnlyFailures++
                        if (screenshotOnlyFailures >= 2) {
                            useAssistFlag = true
                            consecutiveNullFrames = 0
                        }
                    } else if (gotFrame) {
                        screenshotOnlyFailures = 0
                    }

                    // Bir sonraki showSession öncesi oturumun tamamen kapanmasını bekle
                    withTimeoutOrNull(250) { destroyWaiter.await() }
                }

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

                // Kullanıcı tekrar basılı tutana kadar ASLA otomatik durdurma!
                val targetFps = CaptureStateManager.state.value.burstFps.coerceIn(6, 24)
                val targetIntervalMs = if (!gotFrame && consecutiveNullFrames >= 3) {
                    700L
                } else {
                    1000L / targetFps
                }
                val spent = System.currentTimeMillis() - frameStart
                val waitMs = targetIntervalMs - spent
                if (waitMs > 0) {
                    delay(waitMs)
                }
            }
        }
    }

    private fun stopAssistantBurstRecording() {
        if (!isAssistantBurstRunning) return
        isAssistantBurstRunning = false
        recordingStartedAtMs = 0L
        burstLoopJob?.cancel()
        burstLoopJob = null
        pendingFrameDeferred?.complete(false)
        pendingFrameDeferred = null

        try {
            activeBurstSession?.finish()
        } catch (_: Exception) {}
        activeBurstSession = null

        CaptureStateManager.updateRecording(isRecording = false, durationSec = 0, frameCount = 0)
        CaptureStateManager.updateEncodingVideo(true)
        vibratePulse(longArrayOf(0, 140))

        val silentOnly = CaptureStateManager.state.value.silentHapticOnly
        val tempDir = burstTempDir
        burstTempDir = null

        serviceScope.launch {
            val jobsToWait = synchronized(pendingWriteJobs) { pendingWriteJobs.toList() }
            for (job in jobsToWait) {
                try {
                    job.join()
                } catch (ignored: Exception) {}
            }

            val recordedPairs = synchronized(burstFrames) {
                val copy = burstFrames.toList()
                burstFrames.clear()
                copy
            }

            if (recordedPairs.isEmpty()) {
                CaptureStateManager.updateEncodingVideo(false)
                withContext(Dispatchers.IO) { tempDir?.deleteRecursively() }
                CaptureStateManager.showToast("Kaydedilecek kare yakalanamadı. Asistan ekran görüntüsü iznini kontrol edin.")
                return@launch
            }

            if (!silentOnly) {
                CaptureStateManager.showToast("⏹ ${recordedPairs.size} kare MP4 videoya dönüştürülüyor...")
            }

            val capturesDir = File(filesDir, "captures").apply {
                if (!exists()) mkdirs()
            }
            val videoFile = File(capturesDir, "vid_${System.currentTimeMillis()}.mp4")

            val files = recordedPairs.map { it.first }
            val timestamps = recordedPairs.map { it.second }
            val durationSec = ((timestamps.last() - timestamps.first()).coerceAtLeast(1000L)) / 1000f
            val avgFps = (files.size / durationSec).toInt().coerceIn(2, 30)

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
                vibratePulse(longArrayOf(0, 50, 50, 50))
                if (!silentOnly) {
                    CaptureStateManager.showToast("🎬 Sessiz video galeriye kaydedildi!")
                }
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

