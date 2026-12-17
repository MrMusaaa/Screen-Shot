package com.example

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import androidx.annotation.RequiresApi
import androidx.core.content.FileProvider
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
import java.util.concurrent.Executors

/**
 * ScreenAccessibilityService
 *
 * Kullanıcı onaylı alternatif yakalama servisi:
 * - Android 11+ (API 30) AccessibilityService.takeScreenshot API'sini kullanarak
 *   MediaProjection ekran paylaşımı uyarısı/ikonu çıkarmadan ve Asistan oturum penceresi
 *   açmadan sessiz tekli kare veya ardışık kare (LiveVideoEncoder -> MP4) video kaydı alır.
 * - Ekran içeriğindeki metin, düğüm veya tuş vuruşlarını KESİNLİKLE okumaz; yalnızca
 *   kullanıcı kayıt/çekim butonuna bastığında ekran karesi alır.
 */
class ScreenAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "ScreenA11yService"

        @Volatile
        private var activeInstance: ScreenAccessibilityService? = null

        fun isServiceEnabled(context: Context): Boolean {
            if (activeInstance != null) return true
            return try {
                val expectedComponent = ComponentName(context, ScreenAccessibilityService::class.java)
                val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
                val enabledList = am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                val inManager = enabledList?.any { info ->
                    val serviceInfo = info.resolveInfo?.serviceInfo
                    serviceInfo?.packageName == context.packageName &&
                        serviceInfo.name == ScreenAccessibilityService::class.java.name
                } == true
                if (inManager) return true

                val enabledSetting = Settings.Secure.getString(
                    context.contentResolver,
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
                ) ?: ""
                enabledSetting.contains(expectedComponent.flattenToString()) ||
                    enabledSetting.contains(expectedComponent.flattenToShortString())
            } catch (_: Exception) {
                false
            }
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val captureExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "A11yScreenshotThread").apply { priority = Thread.NORM_PRIORITY + 1 }
    }

    private var eventJob: Job? = null
    private var recordingJob: Job? = null

    @Volatile
    private var isAccessibilityRecording = false

    @Volatile
    private var activeLiveEncoder: LiveVideoEncoder? = null

    @Volatile
    private var activeOutputFile: File? = null

    @Volatile
    private var lastUiUpdateMs: Long = 0L

    override fun onServiceConnected() {
        super.onServiceConnected()
        activeInstance = this
        CaptureStateManager.updateAccessibilityActive(true)
        observeEvents()
        Log.d(TAG, "ScreenAccessibilityService bağlandı ve hazır.")
    }

    private fun observeEvents() {
        eventJob?.cancel()
        eventJob = CaptureStateManager.events.onEach { event ->
            val currentState = CaptureStateManager.state.value
            val hasProjection = currentState.isServiceRunning && currentState.isProjectionReady

            when (event) {
                is CaptureEvent.TriggerAccessibilityScreenshot -> {
                    captureSingleScreenshot()
                }
                is CaptureEvent.TriggerAccessibilityToggleRecording -> {
                    if (isAccessibilityRecording) {
                        stopAccessibilityRecording()
                    } else {
                        startAccessibilityRecording()
                    }
                }
                is CaptureEvent.TriggerScreenshot -> {
                    if (!hasProjection && !currentState.isAssistantActive) {
                        captureSingleScreenshot()
                    }
                }
                is CaptureEvent.TriggerToggleRecording -> {
                    if (isAccessibilityRecording) {
                        stopAccessibilityRecording()
                    } else if (!hasProjection && !currentState.isAssistantActive && !currentState.isRecording) {
                        startAccessibilityRecording()
                    }
                }
                is CaptureEvent.TriggerStopRecording -> {
                    if (isAccessibilityRecording) {
                        stopAccessibilityRecording()
                    }
                }
                else -> {}
            }
        }.launchIn(serviceScope)
    }

    private fun captureSingleScreenshot() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            CaptureStateManager.notifyCaptureResult(null)
            CaptureStateManager.showToast("Erişilebilirlik ekran yakalama için Android 11 veya üzeri gerekir.")
            return
        }

        serviceScope.launch {
            val outcome = takeScreenshotOnce()
            when (outcome) {
                is A11yFrameOutcome.Success -> {
                    val savedUri = withContext(Dispatchers.IO) {
                        try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(outcome.result.hardwareBuffer, outcome.result.colorSpace)
                            if (hwBitmap != null) {
                                val swBitmap = hwBitmap.copy(Bitmap.Config.ARGB_8888, false)
                                hwBitmap.recycle()
                                if (swBitmap != null) {
                                    val uri = FrameCaptureHelper.saveBitmapToPrivateStorage(applicationContext, swBitmap)
                                    swBitmap.recycle()
                                    uri
                                } else null
                            } else null
                        } catch (e: Exception) {
                            Log.e(TAG, "Erişilebilirlik tekli kare kaydedilemedi: ${e.message}", e)
                            null
                        } finally {
                            try { outcome.result.hardwareBuffer.close() } catch (_: Exception) {}
                        }
                    }

                    if (savedUri != null) {
                        vibratePulse(longArrayOf(0, 45))
                        CaptureStateManager.notifyCaptureResult(savedUri)
                        if (!CaptureStateManager.state.value.silentHapticOnly) {
                            CaptureStateManager.showToast("✓ Erişilebilirlik ile sessiz kare kaydedildi!")
                        }
                    } else {
                        CaptureStateManager.notifyCaptureResult(null)
                        CaptureStateManager.showToast("Kare kaydedilemedi.")
                    }
                }
                is A11yFrameOutcome.Failure -> {
                    CaptureStateManager.notifyCaptureResult(null)
                    val msg = if (outcome.errorCode == ERROR_TAKE_SCREENSHOT_SECURE_WINDOW) {
                        "Güvenli (DRM/korumalı) pencere nedeniyle kare alınamadı."
                    } else {
                        "Erişilebilirlik ekran görüntüsü alınamadı (kod: ${outcome.errorCode})."
                    }
                    CaptureStateManager.showToast(msg)
                }
            }
        }
    }

    private fun startAccessibilityRecording() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            CaptureStateManager.showToast("Erişilebilirlik video kaydı için Android 11 veya üzeri gerekir.")
            return
        }
        if (isAccessibilityRecording || CaptureStateManager.state.value.isEncodingVideo) return
        if (CaptureStateManager.state.value.isRecording) {
            CaptureStateManager.showToast("Başka bir kayıt zaten aktif; önce onu durdurun.")
            return
        }

        isAccessibilityRecording = true
        val startNow = System.currentTimeMillis()
        lastUiUpdateMs = startNow

        val capturesDir = File(filesDir, "captures").apply {
            if (!exists()) mkdirs()
        }
        val videoFile = File(capturesDir, "a11y_vid_$startNow.mp4")
        activeOutputFile = videoFile

        val (rawW, rawH) = resolveScreenDimensions()
        val targetFps = CaptureStateManager.state.value.burstFps.coerceIn(6, 60)
        val liveEncoder = LiveVideoEncoder(
            outputFile = videoFile,
            rawWidth = rawW,
            rawHeight = rawH,
            targetFps = targetFps
        )
        activeLiveEncoder = liveEncoder
        liveEncoder.startAsync(null, startNow)

        CaptureStateManager.updateRecording(
            isRecording = true,
            durationSec = 0,
            frameCount = 0,
            source = RecordingSource.ACCESSIBILITY
        )
        vibratePulse(longArrayOf(0, 60, 60, 60))
        if (!CaptureStateManager.state.value.silentHapticOnly) {
            CaptureStateManager.showToast("🎥 Erişilebilirlik kaydı başladı")
        }

        recordingJob?.cancel()
        recordingJob = serviceScope.launch {
            val encoderReady = liveEncoder.awaitReady()
            if (!encoderReady) {
                isAccessibilityRecording = false
                activeLiveEncoder = null
                try { videoFile.delete() } catch (_: Exception) {}
                activeOutputFile = null
                CaptureStateManager.updateRecording(false)
                CaptureStateManager.showToast("Video kodlayıcı başlatılamadı.")
                return@launch
            }

            val loopStart = System.currentTimeMillis()
            var lastReportedSec = 0

            while (isActive && isAccessibilityRecording) {
                val frameStart = System.currentTimeMillis()
                when (val outcome = takeScreenshotOnce()) {
                    is A11yFrameOutcome.Success -> {
                        val pushed = try {
                            val hwBitmap = Bitmap.wrapHardwareBuffer(
                                outcome.result.hardwareBuffer,
                                outcome.result.colorSpace
                            )
                            if (hwBitmap != null) {
                                val ok = liveEncoder.pushFrame(hwBitmap, System.currentTimeMillis())
                                try { hwBitmap.recycle() } catch (_: Exception) {}
                                ok
                            } else {
                                false
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "Erişilebilirlik karesi işlenemedi: ${e.message}")
                            false
                        } finally {
                            try { outcome.result.hardwareBuffer.close() } catch (_: Exception) {}
                        }

                        val now = System.currentTimeMillis()
                        val elapsedSec = ((now - loopStart) / 1000).toInt()
                        if (pushed && (now - lastUiUpdateMs >= 250L || elapsedSec != lastReportedSec)) {
                            lastUiUpdateMs = now
                            lastReportedSec = elapsedSec
                            CaptureStateManager.updateRecording(
                                isRecording = true,
                                durationSec = elapsedSec,
                                frameCount = liveEncoder.getSubmittedFrameCount(),
                                source = RecordingSource.ACCESSIBILITY
                            )
                        }

                        val currentTargetFps = CaptureStateManager.state.value.burstFps.coerceIn(6, 60)
                        if (currentTargetFps < 30) {
                            val waitMs = (1000L / currentTargetFps) - (System.currentTimeMillis() - frameStart)
                            if (waitMs > 0) delay(waitMs)
                        } else {
                            delay(2L)
                        }
                    }
                    is A11yFrameOutcome.Failure -> {
                        val now = System.currentTimeMillis()
                        val elapsedSec = ((now - loopStart) / 1000).toInt()
                        if (elapsedSec != lastReportedSec) {
                            lastReportedSec = elapsedSec
                            CaptureStateManager.updateRecording(
                                isRecording = true,
                                durationSec = elapsedSec,
                                frameCount = liveEncoder.getSubmittedFrameCount(),
                                source = RecordingSource.ACCESSIBILITY
                            )
                        }

                        when (outcome.errorCode) {
                            ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> delay(120L)
                            ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> delay(300L)
                            else -> delay(200L)
                        }
                    }
                }
            }
        }
    }

    private fun stopAccessibilityRecording() {
        if (!isAccessibilityRecording) return
        isAccessibilityRecording = false
        recordingJob?.cancel()
        recordingJob = null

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
                CaptureStateManager.showToast("Erişilebilirlik modunda kare yakalanamadı.")
                return@launch
            }

            val success = encoder.stopAndFinish()
            if (success && videoFile.exists() && videoFile.length() > 0L) {
                val authority = "$packageName.fileprovider"
                val uri = FileProvider.getUriForFile(applicationContext, authority, videoFile)
                CaptureStateManager.setLastCapturedVideo(uri)
                vibratePulse(longArrayOf(0, 50, 50, 50))
                if (!silentOnly) {
                    CaptureStateManager.showToast("🎬 Erişilebilirlik videosu galeriye kaydedildi!")
                }
            } else {
                try { videoFile.delete() } catch (_: Exception) {}
                CaptureStateManager.updateEncodingVideo(false)
                CaptureStateManager.showToast("Erişilebilirlik videosu oluşturulamadı.")
            }
        }
    }

    private sealed interface A11yFrameOutcome {
        data class Success(val result: ScreenshotResult) : A11yFrameOutcome
        data class Failure(val errorCode: Int) : A11yFrameOutcome
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun takeScreenshotOnce(): A11yFrameOutcome {
        val deferred = CompletableDeferred<A11yFrameOutcome>()
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                captureExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        if (!deferred.complete(A11yFrameOutcome.Success(screenshot))) {
                            try { screenshot.hardwareBuffer.close() } catch (_: Exception) {}
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        deferred.complete(A11yFrameOutcome.Failure(errorCode))
                    }
                }
            )
        } catch (e: Exception) {
            Log.e(TAG, "takeScreenshot çağrısı başarısız: ${e.message}")
            deferred.complete(A11yFrameOutcome.Failure(-1))
        }

        return withTimeoutOrNull(1200L) { deferred.await() } ?: A11yFrameOutcome.Failure(-2)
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
        } catch (_: Exception) {}
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Sadece isteğe bağlı ekran yakalama kullanılır; erişilebilirlik olayları izlenmez.
    }

    override fun onInterrupt() {
        if (isAccessibilityRecording) {
            stopAccessibilityRecording()
        }
    }

    override fun onUnbind(intent: Intent?): Boolean {
        cleanupService()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        cleanupService()
        try { captureExecutor.shutdown() } catch (_: Exception) {}
        super.onDestroy()
    }

    private fun cleanupService() {
        if (isAccessibilityRecording) {
            isAccessibilityRecording = false
            recordingJob?.cancel()
            recordingJob = null
            activeLiveEncoder?.cancelAndRelease()
            activeLiveEncoder = null
            try { activeOutputFile?.delete() } catch (_: Exception) {}
            activeOutputFile = null
            CaptureStateManager.updateRecording(false)
        }
        eventJob?.cancel()
        CaptureStateManager.updateAccessibilityActive(false)
        if (activeInstance === this) {
            activeInstance = null
        }
        serviceScope.cancel()
    }
}
