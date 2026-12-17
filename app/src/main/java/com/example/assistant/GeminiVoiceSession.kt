package com.example.assistant

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.service.voice.VoiceInteractionSession
import android.util.Log
import android.view.View
import android.view.WindowManager
import com.example.AssistantTriggerMode
import com.example.CaptureStateManager
import com.example.FrameCaptureHelper

/**
 * GeminiVoiceSession
 *
 * Android Dijital Asistan oturumu:
 * - Tamamen saydam, 0x0 ve dokunmayı engellemeyen (onComputeInsets empty region) pencere.
 * - BURST_VIDEO modunda: 1 kez güç tuşuna basılı tutunca ilk kareyi alıp ardışık kare kaydını
 *   başlatır; tekrar basılı tutunca kaydı durdurup MP4 videoya dönüştürür.
 * - SINGLE_SHOT modunda: 1 kez basılı tutunca tek fotoğraf, arka arkaya tetiklemede video alır.
 */
class GeminiVoiceSession(context: Context) : VoiceInteractionSession(context) {

    companion object {
        private const val TAG = "GeminiVoiceSession"

        const val EXTRA_BURST_FRAME = "is_burst_frame"
        const val EXTRA_KEEP_SESSION_ALIVE = "keep_session_alive"
        const val EXTRA_SINGLE_OVERLAY_SHOT = "is_single_overlay_shot"

        private val mainHandler = Handler(Looper.getMainLooper())
        private var lastTriggerTime: Long = 0L
        private var pendingScreenshotRunnable: Runnable? = null

        private fun vibratePulse(context: Context, pattern: LongArray) {
            try {
                val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val vm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                    vm?.defaultVibrator
                } else {
                    @Suppress("DEPRECATION")
                    context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
                } ?: return

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(pattern, -1)
                }
            } catch (e: Exception) {
                Log.e(TAG, "Titreşim hatası: ${e.message}")
            }
        }
    }

    private var isBurstFrameSession = false
    private var keepSessionAlive = false
    private var isSingleOverlayShotSession = false
    private var handledScreenshot = false

    override fun onCreate() {
        setTheme(android.R.style.Theme_Translucent_NoTitleBar)
        setUiEnabled(false)
        super.onCreate()
        try {
            window?.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setDimAmount(0f)
                setWindowAnimations(0)
                attributes = attributes?.apply { alpha = 0f }
                addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                )
                setLayout(0, 0)
            }
        } catch (ignored: Exception) {}
    }

    override fun onPrepareShow(args: Bundle?, showFlags: Int) {
        setUiEnabled(false)
        super.onPrepareShow(args, showFlags)
    }

    override fun onCreateContentView(): View {
        return View(context).apply {
            alpha = 0f
            isClickable = false
            isFocusable = false
        }
    }

    override fun onComputeInsets(outInsets: Insets?) {
        super.onComputeInsets(outInsets)
        outInsets?.let {
            it.touchableInsets = Insets.TOUCHABLE_INSETS_REGION
            it.touchableRegion.setEmpty()
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        setUiEnabled(false)
        super.onShow(args, showFlags)

        handledScreenshot = false
        isBurstFrameSession = args?.getBoolean(EXTRA_BURST_FRAME, false) == true
        keepSessionAlive = args?.getBoolean(EXTRA_KEEP_SESSION_ALIVE, false) == true
        isSingleOverlayShotSession = args?.getBoolean(EXTRA_SINGLE_OVERLAY_SHOT, false) == true

        // Programatik kare yakalama oturumu: sessizce onHandleScreenshot'ı bekle
        if (isBurstFrameSession || isSingleOverlayShotSession) {
            return
        }

        CaptureStateManager.loadPrefs(context.applicationContext)

        val currentState = CaptureStateManager.state.value
        if (currentState.isRecording) {
            // İlk basılı tutmadan hemen sonraki (< 1000ms) olası çift tetiklemeyi yoksay
            val elapsedSinceStart = System.currentTimeMillis() - GeminiVoiceService.recordingStartedAtMs
            if (elapsedSinceStart >= 1000L) {
                CaptureStateManager.triggerStopRecording()
                vibratePulse(context, longArrayOf(0, 140))
            }
            finish()
            return
        }

        if (currentState.isEncodingVideo) {
            finish()
            return
        }

        // BURST_VIDEO modunda onHandleScreenshot() içinde ilk kare alınarak burst başlatılır
        if (currentState.assistantTriggerMode == AssistantTriggerMode.BURST_VIDEO) {
            return
        }

        // SINGLE_SHOT modunda kısa sürede 2. tetikleme video başlatır
        val now = System.currentTimeMillis()
        val timeSinceTrigger = now - lastTriggerTime
        if (timeSinceTrigger in 100..3500) {
            lastTriggerTime = 0L
            pendingScreenshotRunnable?.let { mainHandler.removeCallbacks(it) }
            pendingScreenshotRunnable = null

            CaptureStateManager.triggerStartRecording()
            vibratePulse(context, longArrayOf(0, 80, 80, 80))
            finish()
        } else {
            lastTriggerTime = now
        }
    }

    override fun onHandleScreenshot(screenshot: Bitmap?) {
        super.onHandleScreenshot(screenshot)
        handledScreenshot = true

        if (isBurstFrameSession) {
            if (screenshot != null) {
                GeminiVoiceService.onAssistantBurstFrame(context.applicationContext, screenshot)
            } else {
                GeminiVoiceService.onAssistantBurstNullFrame()
            }
            if (!keepSessionAlive) {
                finish()
            }
            return
        }

        if (isSingleOverlayShotSession) {
            if (screenshot != null) {
                val uri = FrameCaptureHelper.saveBitmapToPrivateStorage(context.applicationContext, screenshot)
                if (uri != null) {
                    vibratePulse(context, longArrayOf(0, 70))
                    CaptureStateManager.notifyCaptureResult(uri)
                    if (!CaptureStateManager.state.value.silentHapticOnly) {
                        CaptureStateManager.showToast("📸 Ekran görüntüsü gizlice kaydedildi!")
                    }
                } else {
                    CaptureStateManager.notifyCaptureResult(null)
                }
            } else {
                CaptureStateManager.notifyCaptureResult(null)
                CaptureStateManager.showToast("⚠️ Asistan ekran görüntüsü alamadı. Lütfen cihaz Asistan ayarlarından 'Ekran görüntüsü kullan' iznini açın.")
            }
            finish()
            return
        }

        if (screenshot == null) {
            if (CaptureStateManager.state.value.assistantTriggerMode == AssistantTriggerMode.BURST_VIDEO) {
                CaptureStateManager.showToast("⚠️ Asistan ekran görüntüsü alamadı. Ayarlar > Varsayılan Asistan > Ekran görüntüsü kullan iznini açın.")
            }
            finish()
            return
        }

        val currentState = CaptureStateManager.state.value
        if (currentState.isRecording) {
            GeminiVoiceService.onAssistantBurstFrame(context.applicationContext, screenshot)
            finish()
            return
        }

        // Basılı tutunca ardışık kare video modu: ilk kareyi alır almaz oturumu açık tutarak sessiz video kaydını başlat!
        if (currentState.assistantTriggerMode == AssistantTriggerMode.BURST_VIDEO) {
            GeminiVoiceService.registerActiveBurstSession(this)
            GeminiVoiceService.startBurstWithInitialFrame(context.applicationContext, screenshot)
            return
        }

        // Tek fotoğraf modu: güvenli kopya oluşturup 650ms içinde ikinci tetikleme gelmezse kaydet
        val appCtx = context.applicationContext
        val safeBitmap = screenshot.copy(screenshot.config ?: Bitmap.Config.ARGB_8888, false)
        pendingScreenshotRunnable?.let { mainHandler.removeCallbacks(it) }

        val runnable = Runnable {
            if (!CaptureStateManager.state.value.isRecording && !CaptureStateManager.state.value.isEncodingVideo) {
                val uri = FrameCaptureHelper.saveBitmapToPrivateStorage(appCtx, safeBitmap)
                if (uri != null) {
                    vibratePulse(appCtx, longArrayOf(0, 70))
                    CaptureStateManager.notifyCaptureResult(uri)
                    if (!CaptureStateManager.state.value.silentHapticOnly) {
                        CaptureStateManager.showToast("📸 Ekran görüntüsü gizlice kaydedildi!")
                    }
                }
            }
            safeBitmap.recycle()
            pendingScreenshotRunnable = null
        }

        pendingScreenshotRunnable = runnable
        mainHandler.postDelayed(runnable, 650)
        finish()
    }

    override fun onDestroy() {
        GeminiVoiceService.clearActiveBurstSession(this)
        GeminiVoiceService.notifySessionDestroyed(isBurstFrameSession, handledScreenshot)
        super.onDestroy()
    }
}

