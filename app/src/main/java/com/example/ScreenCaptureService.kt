package com.example

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Surface
import android.view.WindowManager
import androidx.core.app.NotificationCompat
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

/**
 * ScreenCaptureService
 *
 * Yol A — Sıfır Kopya Donanım Surface Mimarisi (Android 14/15 Uyumlu):
 * - Her MediaProjection oturumunda YALNIZCA BİR adet VirtualDisplay oluşturulur.
 * - Video kaydı: VirtualDisplay -> SurfaceVideoEncoder.inputSurface -> MediaMuxer (MP4)
 *   (CPU kopyası yok, Bitmap yok, GC yok, minimum 30 FPS / cihaz destekliyorsa 60 FPS).
 * - Tekli SS: Aynı tekil VirtualDisplay üzerine setSurface(imageReader.surface) ile geçilir;
 *   ikinci bir createVirtualDisplay() çağrılmaz.
 * - Tüm başlat/durdur/yazım işlemleri Dispatchers.IO üzerinde yürütülür, UI/Ana thread bloklanmaz.
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "ScreenCaptureService"
        private const val CHANNEL_ID = "screen_capture_channel"
        private const val NOTIFICATION_ID = 2048

        const val ACTION_START = "com.example.action.START"
        const val ACTION_STOP = "com.example.action.STOP"
        const val ACTION_CAPTURE = "com.example.action.CAPTURE"
        const val ACTION_START_RECORD = "com.example.action.START_RECORD"
        const val ACTION_STOP_RECORD = "com.example.action.STOP_RECORD"

        const val EXTRA_RESULT_CODE = "extra_result_code"
        const val EXTRA_DATA = "extra_data"
        const val EXTRA_INCLUDE_AUDIO = "extra_include_audio"

        fun startService(context: Context, resultCode: Int, data: Intent, includeAudio: Boolean = false) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_RESULT_CODE, resultCode)
                putExtra(EXTRA_DATA, data)
                putExtra(EXTRA_INCLUDE_AUDIO, includeAudio)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stopService(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }

        fun captureScreenshot(context: Context) {
            val intent = Intent(context, ScreenCaptureService::class.java).apply {
                action = ACTION_CAPTURE
            }
            context.startService(intent)
        }
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val displayLock = Any()

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var vdWidth = 0
    private var vdHeight = 0
    private var vdDensity = 0

    private var screenshotReader: ImageReader? = null
    private var screenshotThread: HandlerThread? = null
    private var screenshotHandler: Handler? = null

    private var surfaceEncoder: SurfaceVideoEncoder? = null
    private var durationJob: Job? = null

    private var screenWidth: Int = 1080
    private var screenHeight: Int = 2400
    private var screenDensity: Int = 420
    private var includeAudio: Boolean = false

    private var powerButtonReceiver: BroadcastReceiver? = null
    private var lastScreenOffTime: Long = 0L

    @Volatile
    private var isStartingOrStopping = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        registerPowerButtonReceiver()

        // CaptureStateManager aksiyonlarını dinle (yalnızca MediaProjection aktifse)
        CaptureStateManager.events.onEach { event ->
            if (mediaProjection != null) {
                when (event) {
                    is CaptureEvent.TriggerScreenshot -> takeScreenshot()
                    is CaptureEvent.TriggerToggleRecording -> toggleRecording()
                    is CaptureEvent.TriggerStartRecording -> {
                        if (!CaptureStateManager.state.value.isRecording) startRecording()
                    }
                    is CaptureEvent.TriggerStopRecording -> {
                        if (CaptureStateManager.state.value.isRecording) stopRecording()
                    }
                    else -> {}
                }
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
                if (CaptureStateManager.state.value.isAssistantActive || mediaProjection == null) return

                val now = System.currentTimeMillis()
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> lastScreenOffTime = now
                    Intent.ACTION_SCREEN_ON -> {
                        val diff = now - lastScreenOffTime
                        lastScreenOffTime = 0L
                        if (diff in 80..2000) {
                            Log.d(TAG, "Güç tuşu çift basma algılandı (${diff}ms) -> Kayıt değiştir")
                            toggleRecording()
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
            } catch (_: Exception) {}
            powerButtonReceiver = null
        }
    }

    private fun vibrateFeedback(pattern: LongArray) {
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

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action ?: return START_NOT_STICKY

        when (action) {
            ACTION_START -> {
                val resultCode = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                val data = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(EXTRA_DATA, Intent::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(EXTRA_DATA)
                }
                includeAudio = intent.getBooleanExtra(EXTRA_INCLUDE_AUDIO, false)

                if (resultCode != 0 && data != null) {
                    startForegroundServiceWithNotification()
                    initMediaProjection(resultCode, data)
                } else if (CaptureStateManager.projectionResultCode != 0 && CaptureStateManager.projectionData != null) {
                    startForegroundServiceWithNotification()
                    initMediaProjection(
                        CaptureStateManager.projectionResultCode,
                        CaptureStateManager.projectionData!!
                    )
                } else {
                    Log.e(TAG, "MediaProjection izni bilgileri eksik.")
                    stopSelf()
                }
            }
            ACTION_CAPTURE -> takeScreenshot()
            ACTION_START_RECORD -> startRecording()
            ACTION_STOP_RECORD -> stopRecording()
            ACTION_STOP -> {
                cleanup()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }

        return START_STICKY
    }

    private fun startForegroundServiceWithNotification() {
        val notification = buildNotification("Ekran Yakalama Servisi Hazır (30/60 FPS)")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
        CaptureStateManager.updateServiceRunning(true)
    }

    private fun buildNotification(statusText: String): Notification {
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("Screen Overlay Capture")
            .setContentText(statusText)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()
    }

    private fun initMediaProjection(resultCode: Int, data: Intent) {
        if (mediaProjection != null) {
            Log.d(TAG, "Mevcut MediaProjection oturumu yeniden kullanılıyor.")
            return
        }
        val mpManager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val proj = mpManager.getMediaProjection(resultCode, data) ?: run {
            Log.e(TAG, "MediaProjection oluşturulamadı.")
            stopSelf()
            return
        }
        mediaProjection = proj

        // Android 14+ zorunlu callback kaydı (createVirtualDisplay'den önce!)
        proj.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                Log.d(TAG, "MediaProjection oturumu sistem tarafından durduruldu.")
                cleanup()
                stopSelf()
            }
        }, Handler(Looper.getMainLooper()))

        setupDisplayMetrics()
        CaptureStateManager.updateServiceRunning(true)
        Log.d(TAG, "MediaProjection hazır: ${screenWidth}x${screenHeight} @${screenDensity}dpi")
    }

    private fun setupDisplayMetrics() {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val metrics = wm.currentWindowMetrics
            screenWidth = metrics.bounds.width().coerceAtLeast(2)
            screenHeight = metrics.bounds.height().coerceAtLeast(2)
            screenDensity = resources.displayMetrics.densityDpi.coerceAtLeast(160)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            screenWidth = dm.widthPixels.coerceAtLeast(2)
            screenHeight = dm.heightPixels.coerceAtLeast(2)
            screenDensity = dm.densityDpi.coerceAtLeast(160)
        }
    }

    /**
     * Android 14/15 tek-oturum kuralı: aynı MediaProjection örneği üzerinden
     * YALNIZCA BİR KEZ createVirtualDisplay() çağrılır; sonraki boyut/hedef
     * değişiklikleri resize() ve setSurface() ile yapılır.
     */
    private fun attachSingleVirtualDisplay(
        proj: MediaProjection,
        targetWidth: Int,
        targetHeight: Int,
        targetDensity: Int,
        surface: Surface?
    ): VirtualDisplay? {
        synchronized(displayLock) {
            val existing = virtualDisplay
            if (existing == null) {
                val created = proj.createVirtualDisplay(
                    "ScreenCapture_SingleSession",
                    targetWidth,
                    targetHeight,
                    targetDensity,
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
                    surface,
                    null,
                    null
                )
                virtualDisplay = created
                vdWidth = targetWidth
                vdHeight = targetHeight
                vdDensity = targetDensity
                Log.d(TAG, "Tekil VirtualDisplay oluşturuldu: ${targetWidth}x${targetHeight} @${targetDensity}dpi")
                return created
            } else {
                if (vdWidth != targetWidth || vdHeight != targetHeight || vdDensity != targetDensity) {
                    existing.resize(targetWidth, targetHeight, targetDensity)
                    vdWidth = targetWidth
                    vdHeight = targetHeight
                    vdDensity = targetDensity
                }
                existing.surface = surface
                return existing
            }
        }
    }

    private fun ensureScreenshotReaderLocked(width: Int, height: Int): Pair<ImageReader, Handler> {
        val thread = screenshotThread ?: HandlerThread("ScreenshotReaderThread").apply {
            start()
            screenshotThread = this
        }
        val handler = screenshotHandler ?: Handler(thread.looper).also { screenshotHandler = it }

        val current = screenshotReader
        if (current != null && current.width == width && current.height == height) {
            return current to handler
        }
        try { current?.close() } catch (_: Exception) {}
        val created = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 3)
        screenshotReader = created
        return created to handler
    }

    private fun takeScreenshot() {
        val proj = mediaProjection ?: run {
            CaptureStateManager.notifyCaptureResult(null)
            CaptureStateManager.showToast("Ekran servisi aktif değil!")
            return
        }

        serviceScope.launch(Dispatchers.IO) {
            setupDisplayMetrics()
            val ssWidth = screenWidth
            val ssHeight = screenHeight
            val ssDensity = screenDensity

            val activeEncoder = surfaceEncoder
            val restoreSurface = activeEncoder?.inputSurface
            val restoreW = activeEncoder?.profile?.width ?: ssWidth
            val restoreH = activeEncoder?.profile?.height ?: ssHeight
            val restoreDensity = (ssDensity * restoreW / ssWidth.coerceAtLeast(1)).coerceAtLeast(120)

            val (reader, handler) = synchronized(displayLock) {
                ensureScreenshotReaderLocked(ssWidth, ssHeight)
            }

            // Eski tamponlanmış kare varsa temizle
            try {
                reader.acquireLatestImage()?.close()
            } catch (_: Exception) {}

            val deferredBitmap = CompletableDeferred<Bitmap?>()
            reader.setOnImageAvailableListener({ r ->
                var img: Image? = null
                try {
                    img = r.acquireLatestImage()
                    if (img != null && !deferredBitmap.isCompleted) {
                        val planes = img.planes
                        if (planes.isNotEmpty()) {
                            val buffer = planes[0].buffer
                            val pixelStride = planes[0].pixelStride
                            val rowStride = planes[0].rowStride
                            val rowPadding = rowStride - pixelStride * ssWidth
                            val bufferWidth = ssWidth + if (pixelStride > 0) rowPadding / pixelStride else 0

                            val rawBitmap = Bitmap.createBitmap(bufferWidth, ssHeight, Bitmap.Config.ARGB_8888)
                            rawBitmap.copyPixelsFromBuffer(buffer)
                            val cleanBitmap = if (rowPadding > 0 || bufferWidth != ssWidth) {
                                val cropped = Bitmap.createBitmap(rawBitmap, 0, 0, ssWidth, ssHeight)
                                rawBitmap.recycle()
                                cropped
                            } else {
                                rawBitmap
                            }
                            deferredBitmap.complete(cleanBitmap)
                        } else {
                            deferredBitmap.complete(null)
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "Tekli kare okuma hatası: ${e.message}")
                    if (!deferredBitmap.isCompleted) deferredBitmap.complete(null)
                } finally {
                    try { img?.close() } catch (_: Exception) {}
                }
            }, handler)

            try {
                // Tekil VirtualDisplay yüzeyini geçici olarak ImageReader'a yönlendir
                attachSingleVirtualDisplay(proj, ssWidth, ssHeight, ssDensity, reader.surface)
                val bitmap = withTimeoutOrNull(if (activeEncoder != null) 350L else 1200L) {
                    deferredBitmap.await()
                }
                reader.setOnImageAvailableListener(null, null)

                // Kayıt sürüyorsa derhal video Surface'ına geri dön
                synchronized(displayLock) {
                    if (restoreSurface != null && surfaceEncoder === activeEncoder) {
                        attachSingleVirtualDisplay(proj, restoreW, restoreH, restoreDensity, restoreSurface)
                    } else {
                        virtualDisplay?.surface = null
                    }
                }

                if (bitmap != null) {
                    val uri = FrameCaptureHelper.saveBitmapToPrivateStorage(applicationContext, bitmap)
                    if (CaptureStateManager.state.value.autoExportToGallery && uri != null) {
                        val fileName = uri.lastPathSegment
                        val file = fileName?.let { File(File(filesDir, "captures"), it) }
                        if (file != null && file.exists()) {
                            FrameCaptureHelper.exportToPublicGallery(applicationContext, file)
                        }
                    }
                    bitmap.recycle()
                    withContext(Dispatchers.Main) {
                        if (uri != null) {
                            CaptureStateManager.notifyCaptureResult(uri)
                            if (!CaptureStateManager.state.value.silentHapticOnly) {
                                CaptureStateManager.showToast("Ekran görüntüsü kaydedildi!")
                            }
                        } else {
                            CaptureStateManager.notifyCaptureResult(null)
                            CaptureStateManager.showToast("Ekran görüntüsü kaydedilemedi.")
                        }
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        CaptureStateManager.notifyCaptureResult(null)
                        CaptureStateManager.showToast("Ekran karesi zaman aşımına uğradı.")
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "takeScreenshot hatası: ${e.message}", e)
                withContext(Dispatchers.Main) {
                    CaptureStateManager.notifyCaptureResult(null)
                }
            }
        }
    }

    private fun toggleRecording() {
        if (CaptureStateManager.state.value.isRecording) {
            stopRecording()
        } else {
            startRecording()
        }
    }

    private fun startRecording() {
        val proj = mediaProjection ?: run {
            CaptureStateManager.showToast("Ekran izni aktif değil! Lütfen uygulamadan izin verin.")
            return
        }
        if (isStartingOrStopping || CaptureStateManager.state.value.isRecording || CaptureStateManager.state.value.isEncodingVideo) {
            return
        }
        isStartingOrStopping = true

        serviceScope.launch {
            try {
                setupDisplayMetrics()
                val state = CaptureStateManager.state.value
                val targetShortEdge = state.resolutionPreset.shortEdge
                val isPortrait = screenHeight >= screenWidth
                val aspect = screenHeight.toFloat() / screenWidth.coerceAtLeast(1).toFloat()

                val rawTargetW = if (isPortrait) {
                    minOf(targetShortEdge, screenWidth)
                } else {
                    (minOf(targetShortEdge, screenHeight) / aspect.coerceAtLeast(0.1f)).toInt()
                }
                val rawTargetH = if (isPortrait) {
                    (rawTargetW * aspect).toInt()
                } else {
                    minOf(targetShortEdge, screenHeight)
                }

                val requestedFps = state.burstFps.coerceIn(24, 60)

                val prepared = withContext(Dispatchers.IO) {
                    val capturesDir = File(filesDir, "captures").apply {
                        if (!exists()) mkdirs()
                    }
                    val outputFile = File(capturesDir, "vid_${System.currentTimeMillis()}.mp4")
                    val encoder = SurfaceVideoEncoder(
                        outputFile = outputFile,
                        requestedWidth = rawTargetW,
                        requestedHeight = rawTargetH,
                        requestedFps = requestedFps,
                        includeAudio = includeAudio
                    )
                    val surface = encoder.prepare()
                    encoder to surface
                }

                val encoder = prepared.first
                val surface = prepared.second
                val profile = encoder.profile
                val captureDensity = (screenDensity * profile.width / screenWidth.coerceAtLeast(1)).coerceAtLeast(120)

                surfaceEncoder = encoder
                attachSingleVirtualDisplay(proj, profile.width, profile.height, captureDensity, surface)
                encoder.start()

                CaptureStateManager.updateRecording(isRecording = true, durationSec = 0, frameCount = 0)
                updateNotification("Akıcı kayıt sürüyor (${profile.width}×${profile.height} @ ${profile.fps} FPS)")
                vibrateFeedback(longArrayOf(0, 70, 60, 70))
                if (!state.silentHapticOnly) {
                    CaptureStateManager.showToast(
                        "🎥 ${profile.width}×${profile.height} @ ${profile.fps} FPS kayıt başladı"
                    )
                }

                durationJob?.cancel()
                durationJob = serviceScope.launch(Dispatchers.Default) {
                    val startNs = System.nanoTime()
                    var lastSec = -1
                    while (isActive && CaptureStateManager.state.value.isRecording && surfaceEncoder === encoder) {
                        val elapsedSec = ((System.nanoTime() - startNs) / 1_000_000_000L).toInt()
                        val frames = encoder.getWrittenFrameCount()
                        if (elapsedSec != lastSec) {
                            lastSec = elapsedSec
                            CaptureStateManager.updateRecording(
                                isRecording = true,
                                durationSec = elapsedSec,
                                frameCount = frames
                            )
                        }
                        delay(400L)
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Sıfır-kopya video kaydı başlatılamadı: ${e.message}", e)
                surfaceEncoder?.releaseAll()
                surfaceEncoder = null
                synchronized(displayLock) {
                    virtualDisplay?.surface = null
                }
                CaptureStateManager.updateRecording(false)
                CaptureStateManager.showToast("Kayıt başlatılamadı: ${e.message}")
            } finally {
                isStartingOrStopping = false
            }
        }
    }

    private fun stopRecording() {
        val encoder = surfaceEncoder ?: return
        if (isStartingOrStopping) return
        isStartingOrStopping = true

        durationJob?.cancel()
        durationJob = null
        surfaceEncoder = null

        CaptureStateManager.updateRecording(isRecording = false, durationSec = 0, frameCount = 0)
        CaptureStateManager.updateEncodingVideo(true)
        updateNotification("Ekran Yakalama Servisi Hazır (30/60 FPS)")
        vibrateFeedback(longArrayOf(0, 110))

        // VirtualDisplay'i release etmiyoruz — Android 14+ tekil oturum için surface'ı boşaltıyoruz
        synchronized(displayLock) {
            try {
                virtualDisplay?.surface = null
            } catch (_: Exception) {}
        }

        serviceScope.launch {
            try {
                val uri = withContext(Dispatchers.IO) {
                    val ok = encoder.stopAndFinish()
                    if (ok && encoder.outputFile.exists() && encoder.outputFile.length() > 0L) {
                        if (CaptureStateManager.state.value.autoExportToGallery) {
                            FrameCaptureHelper.exportToPublicGallery(applicationContext, encoder.outputFile)
                        }
                        val authority = "$packageName.fileprovider"
                        FileProvider.getUriForFile(applicationContext, authority, encoder.outputFile)
                    } else {
                        null
                    }
                }

                if (uri != null) {
                    CaptureStateManager.setLastCapturedVideo(uri)
                    if (!CaptureStateManager.state.value.silentHapticOnly) {
                        CaptureStateManager.showToast("🎬 Video kaydedildi!")
                    }
                } else {
                    CaptureStateManager.updateEncodingVideo(false)
                    CaptureStateManager.showToast("Video kaydedilemedi (0 kare).")
                }
            } finally {
                isStartingOrStopping = false
            }
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIFICATION_ID, buildNotification(text))
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "Ekran Yakalama Servisi",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "Ekran görüntüsü ve video yakalama arka plan bildirimi"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun cleanup() {
        unregisterPowerButtonReceiver()
        durationJob?.cancel()
        durationJob = null

        val encoder = surfaceEncoder
        surfaceEncoder = null

        synchronized(displayLock) {
            try { virtualDisplay?.surface = null } catch (_: Exception) {}
            try { virtualDisplay?.release() } catch (_: Exception) {}
            virtualDisplay = null
            vdWidth = 0
            vdHeight = 0
            vdDensity = 0

            try { screenshotReader?.setOnImageAvailableListener(null, null) } catch (_: Exception) {}
            try { screenshotReader?.close() } catch (_: Exception) {}
            screenshotReader = null

            try { screenshotThread?.quitSafely() } catch (_: Exception) {}
            screenshotThread = null
            screenshotHandler = null
        }

        if (encoder != null) {
            Thread {
                try {
                    encoder.stopAndFinish()
                } catch (_: Exception) {
                    encoder.releaseAll()
                }
            }.start()
        }

        try {
            mediaProjection?.stop()
        } catch (_: Exception) {}
        mediaProjection = null

        CaptureStateManager.updateServiceRunning(false)
        CaptureStateManager.updateRecording(false)
        CaptureStateManager.updateEncodingVideo(false)
        PerfTelemetry.endSession()
    }

    override fun onDestroy() {
        cleanup()
        serviceScope.cancel()
        super.onDestroy()
    }
}
