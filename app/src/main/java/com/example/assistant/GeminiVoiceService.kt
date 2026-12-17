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
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import androidx.core.content.FileProvider
import com.example.CaptureEvent
import com.example.CaptureStateManager
import com.example.LiveVideoEncoder
import com.example.RecordingSource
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
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File

/**
 * GeminiVoiceService
 *
 * Cihazın Varsayılan Dijital Asistanı (Digital Assistant) olarak çalışır.
 *
 * 1. MediaProjection / Ekran Paylaşımı izni gerektirmeden doğrudan Android Asistan
 *    mimarisi üzerinden sessiz tekli ekran görüntüsü ve ardışık kare (burst) video
 *    kaydı yapabilir — ekran paylaşımı bildirimi tetiklenmez.
 * 2. Kareleri diske JPEG olarak yazıp CPU'yu yormak yerine doğrudan LiveVideoEncoder ile
 *    GPU üzerinden donanımsal H.264 MediaCodec yüzeyine aktarır; böylece arka planda
 *    video oynarken dahi akıcılık ve görüntü kalitesi korunur.
 * 3. Güç tuşuna basılı tutma (Asistan tetikleme) veya hızlıca 2x basma ile kayıt
 *    başlatılıp durdurulabilir.
 */
class GeminiVoiceService : VoiceInteractionService() {

    companion object {
        private const val TAG = "GeminiVoiceService"

        @Volatile
        private var activeInstance: GeminiVoiceService? = null

        @Volatile
        private var activeLiveEncoder: LiveVideoEncoder? = null

        @Volatile
        private var activeOutputFile: File? = null

        @Volatile
        private var consecutiveNullFrames: Int = 0

        @Volatile
        private var lastUiUpdateMs: Long = 0L

        @Volatile
        private var pendingFrameDeferred: CompletableDeferred<Boolean>? = null

        @Volatile
        private var sessionDestroyedDeferred: CompletableDeferred<Unit>? = null

        @Volatile
        private var activeBurstSession: GeminiVoiceSession? = null

        @Volatile
        var recordingStartedAtMs: Long = 0L
            private set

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
            val safeCopy = try {
                initialBitmap.copy(initialBitmap.config ?: Bitmap.Config.ARGB_8888, false)
            } catch (_: Throwable) {
                try {
                    initialBitmap.copy(Bitmap.Config.ARGB_8888, false)
                } catch (_: Throwable) {
                    null
                }
            }
            val service = activeInstance
            if (service != null) {
                service.startAssistantBurstRecording(
                    initialOwnedBitmap = safeCopy,
                    hintWidth = initialBitmap.width,
                    hintHeight = initialBitmap.height
                )
            } else {
                safeCopy?.recycle()
                CaptureStateManager.triggerStartRecording()
            }
        }

        fun onAssistantBurstFrame(context: Context, bitmap: Bitmap) {
            val encoder = activeLiveEncoder ?: run {
                pendingFrameDeferred?.complete(false)
                return
            }
            if (!CaptureStateManager.state.value.isRecording) {
                pendingFrameDeferred?.complete(false)
                return
            }

            consecutiveNullFrames = 0
            val now = System.currentTimeMillis()
            val pushed = encoder.pushFrame(bitmap, now)
            if (pushed) {
                val count = encoder.getSubmittedFrameCount()
                if (now - lastUiUpdateMs >= 250L || count <= 2) {
                    lastUiUpdateMs = now
                    val currentSec = CaptureStateManager.state.value.recordingDurationSec
                    CaptureStateManager.updateRecording(
                        isRecording = true,
                        durationSec = currentSec,
                        frameCount = count,
                        source = RecordingSource.ASSISTANT
                    )
                }
                pendingFrameDeferred?.complete(true)
            } else {
                pendingFrameDeferred?.complete(false)
            }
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
            val currentState = CaptureStateManager.state.value
            val hasMediaProjection = currentState.isServiceRunning && currentState.isProjectionReady
            val otherSourceRecording = currentState.isRecording &&
                currentState.recordingSource != RecordingSource.NONE &&
                currentState.recordingSource != RecordingSource.ASSISTANT

            when (event) {
                is CaptureEvent.TriggerScreenshot -> {
                    if (!hasMediaProjection) {
                        requestSingleSilentScreenshot()
                    }
                }
                is CaptureEvent.TriggerStartRecording -> {
                    if (!hasMediaProjection && !isAssistantBurstRunning && !otherSourceRecording) {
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
                    } else if (!hasMediaProjection && !otherSourceRecording) {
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

    private fun resolveScreenDimensions(): Pair<Int, Int> {
        return try {
            val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                bounds.width() to bounds.height()
            } else {
                val dm = DisplayMetrics()
                @Suppress("DEPRECATION")
                wm.defaultDisplay.getRealMetrics(dm)
                dm.widthPixels to dm.heightPixels
            }
        } catch (_: Exception) {
            1080 to 2400
        }
    }

    private fun startAssistantBurstRecording(
        initialOwnedBitmap: Bitmap?,
        hintWidth: Int = 0,
        hintHeight: Int = 0
    ) {
        if (isAssistantBurstRunning || CaptureStateManager.state.value.isEncodingVideo) {
            initialOwnedBitmap?.recycle()
            return
        }
        isAssistantBurstRunning = true
        val startNow = System.currentTimeMillis()
        recordingStartedAtMs = startNow
        lastUiUpdateMs = startNow
        consecutiveNullFrames = 0

        val capturesDir = File(filesDir, "captures").apply {
            if (!exists()) mkdirs()
        }
        val videoFile = File(capturesDir, "vid_$startNow.mp4")
        activeOutputFile = videoFile

        val (rawW, rawH) = if (hintWidth > 0 && hintHeight > 0) {
            hintWidth to hintHeight
        } else {
            resolveScreenDimensions()
        }

        val targetFps = CaptureStateManager.state.value.burstFps.coerceIn(6, 60)
        val liveEncoder = LiveVideoEncoder(
            outputFile = videoFile,
            rawWidth = rawW,
            rawHeight = rawH,
            targetFps = targetFps
        )
        activeLiveEncoder = liveEncoder
        liveEncoder.startAsync(initialOwnedBitmap, startNow)

        CaptureStateManager.updateRecording(
            isRecording = true,
            durationSec = 0,
            frameCount = if (initialOwnedBitmap != null) 1 else 0,
            source = RecordingSource.ASSISTANT
        )

        vibratePulse(longArrayOf(0, 60, 60, 60))
        if (!CaptureStateManager.state.value.silentHapticOnly) {
            CaptureStateManager.showToast("🎥 Sessiz HD video kaydı başladı")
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
            delay(10)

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
                        gotFrame = withTimeoutOrNull(200) { deferred.await() } ?: false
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
                        withTimeoutOrNull(180) { destroyWaiter.await() }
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

                    gotFrame = withTimeoutOrNull(550) {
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

                    withTimeoutOrNull(180) { destroyWaiter.await() }
                }

                val elapsedSec = ((System.currentTimeMillis() - startTime) / 1000).toInt()
                if (elapsedSec != lastReportedSec) {
                    lastReportedSec = elapsedSec
                    val count = activeLiveEncoder?.getSubmittedFrameCount() ?: 0
                    CaptureStateManager.updateRecording(
                        isRecording = true,
                        durationSec = elapsedSec,
                        frameCount = count,
                        source = RecordingSource.ASSISTANT
                    )
                }

                // Kullanıcı tekrar basılı tutana kadar ASLA otomatik durdurma!
                val currentTargetFps = CaptureStateManager.state.value.burstFps.coerceIn(6, 60)
                if (!gotFrame && consecutiveNullFrames >= 3) {
                    delay(600L)
                } else if (currentTargetFps < 30) {
                    val targetIntervalMs = 1000L / currentTargetFps
                    val spent = System.currentTimeMillis() - frameStart
                    val waitMs = targetIntervalMs - spent
                    if (waitMs > 0) {
                        delay(waitMs)
                    }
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
        val encoder = activeLiveEncoder
        val videoFile = activeOutputFile
        activeLiveEncoder = null
        activeOutputFile = null

        serviceScope.launch {
            if (encoder == null || videoFile == null || encoder.getSubmittedFrameCount() == 0) {
                encoder?.cancelAndRelease()
                try { videoFile?.delete() } catch (_: Exception) {}
                CaptureStateManager.updateEncodingVideo(false)
                CaptureStateManager.showToast("Kaydedilecek kare yakalanamadı. Asistan ekran görüntüsü iznini kontrol edin.")
                return@launch
            }

            val success = encoder.stopAndFinish()

            if (success && videoFile.exists() && videoFile.length() > 0L) {
                val authority = "$packageName.fileprovider"
                val uri = FileProvider.getUriForFile(applicationContext, authority, videoFile)
                CaptureStateManager.setLastCapturedVideo(uri)
                vibratePulse(longArrayOf(0, 50, 50, 50))
                if (!silentOnly) {
                    CaptureStateManager.showToast("🎬 Sessiz HD video galeriye kaydedildi!")
                }
            } else {
                try { videoFile.delete() } catch (_: Exception) {}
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
            activeLiveEncoder?.cancelAndRelease()
            activeLiveEncoder = null
            try { activeOutputFile?.delete() } catch (_: Exception) {}
            activeOutputFile = null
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

