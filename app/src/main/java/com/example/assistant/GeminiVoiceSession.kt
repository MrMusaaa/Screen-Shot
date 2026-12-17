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
import com.example.CaptureStateManager
import com.example.FrameCaptureHelper

/**
 * GeminiVoiceSession
 *
 * Android Dijital Asistan oturumu:
 * - Tamamen saydam, 0x0 ve dokunmayı engellemeyen pencere ile ekranda parlama yapmaz.
 * - Asistan burst video kaydı modunda yakalanan her kareyi sessizce GeminiVoiceService'e aktarır.
 * - Manuel asistan tetiklemesinde:
 *   - 1 kez tetikleme -> Sessiz ekran görüntüsü
 *   - Kayıt sırasında tetikleme veya kısa sürede 2. tetikleme -> Sessiz video kaydını başlat/durdur
 */
class GeminiVoiceSession(context: Context) : VoiceInteractionSession(context) {

    companion object {
        private const val TAG = "GeminiVoiceSession"

        const val EXTRA_BURST_FRAME = "is_burst_frame"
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
    private var isSingleOverlayShotSession = false

    override fun onCreate() {
        super.onCreate()
        setTheme(android.R.style.Theme_Translucent_NoTitleBar)
        try {
            window?.window?.apply {
                setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
                setDimAmount(0f)
                setWindowAnimations(0)
                addFlags(
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                )
                setLayout(0, 0)
            }
        } catch (ignored: Exception) {}
    }

    override fun onCreateContentView(): View {
        return View(context).apply {
            alpha = 0f
            isClickable = false
            isFocusable = false
        }
    }

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        isBurstFrameSession = args?.getBoolean(EXTRA_BURST_FRAME, false) == true
        isSingleOverlayShotSession = args?.getBoolean(EXTRA_SINGLE_OVERLAY_SHOT, false) == true

        // Programatik kare yakalama oturumu: sessizce onHandleScreenshot'ı bekle
        if (isBurstFrameSession || isSingleOverlayShotSession) {
            return
        }

        val now = System.currentTimeMillis()
        val isRecording = CaptureStateManager.state.value.isRecording

        if (isRecording) {
            CaptureStateManager.triggerStopRecording()
            vibratePulse(context, longArrayOf(0, 100, 80, 100))
            finish()
            return
        }

        val timeSinceTrigger = now - lastTriggerTime
        if (timeSinceTrigger in 100..3500) {
            // Kısa sürede 2. tetikleme -> Sessiz Asistan Video Kaydını Başlat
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

        if (isBurstFrameSession) {
            if (screenshot != null) {
                GeminiVoiceService.onAssistantBurstFrame(context.applicationContext, screenshot)
            } else {
                GeminiVoiceService.onAssistantBurstNullFrame()
            }
            finish()
            return
        }

        if (isSingleOverlayShotSession) {
            if (screenshot != null) {
                val uri = FrameCaptureHelper.saveBitmapToPrivateStorage(context.applicationContext, screenshot)
                if (uri != null) {
                    vibratePulse(context, longArrayOf(0, 70))
                    CaptureStateManager.notifyCaptureResult(uri)
                    CaptureStateManager.showToast("📸 Ekran görüntüsü gizlice kaydedildi!")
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
            finish()
            return
        }

        if (CaptureStateManager.state.value.isRecording) {
            GeminiVoiceService.onAssistantBurstFrame(context.applicationContext, screenshot)
            finish()
            return
        }

        // Güvenli kopya oluşturup 750ms içinde ikinci tetikleme gelmezse kaydet
        val appCtx = context.applicationContext
        val safeBitmap = screenshot.copy(screenshot.config ?: Bitmap.Config.ARGB_8888, false)
        pendingScreenshotRunnable?.let { mainHandler.removeCallbacks(it) }

        val runnable = Runnable {
            if (!CaptureStateManager.state.value.isRecording && !CaptureStateManager.state.value.isEncodingVideo) {
                val uri = FrameCaptureHelper.saveBitmapToPrivateStorage(appCtx, safeBitmap)
                if (uri != null) {
                    vibratePulse(appCtx, longArrayOf(0, 70))
                    CaptureStateManager.notifyCaptureResult(uri)
                    CaptureStateManager.showToast("📸 Ekran görüntüsü gizlice kaydedildi!")
                }
            }
            safeBitmap.recycle()
            pendingScreenshotRunnable = null
        }

        pendingScreenshotRunnable = runnable
        mainHandler.postDelayed(runnable, 750)
        finish()
    }
}
