package com.example

import android.content.Context
import android.content.Intent
import android.net.Uri
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AssistantTriggerMode {
    BURST_VIDEO,
    SINGLE_SHOT
}

enum class RecordingResolutionPreset(val shortEdge: Int, val label: String) {
    HD_720(720, "720×1600 (Önerilen)"),
    FHD_1080(1080, "1080×2400 (FHD)")
}

data class CaptureState(
    val isProjectionReady: Boolean = false,
    val isServiceRunning: Boolean = false,
    val isAssistantActive: Boolean = false,
    val isOverlayActive: Boolean = false,
    val isRecording: Boolean = false,
    val isEncodingVideo: Boolean = false,
    val recordingDurationSec: Int = 0,
    val recordingFrameCount: Int = 0,
    val assistantTriggerMode: AssistantTriggerMode = AssistantTriggerMode.BURST_VIDEO,
    val burstFps: Int = 30,
    val resolutionPreset: RecordingResolutionPreset = RecordingResolutionPreset.HD_720,
    val hideOverlayDuringRecording: Boolean = false,
    val enablePerfTelemetry: Boolean = false,
    val autoExportToGallery: Boolean = false,
    val silentHapticOnly: Boolean = true,
    val lastCapturedImageUri: Uri? = null,
    val lastCapturedVideoUri: Uri? = null,
    val statusMessage: String? = null
)

sealed interface CaptureEvent {
    object TriggerScreenshot : CaptureEvent
    object TriggerToggleRecording : CaptureEvent
    object TriggerStartRecording : CaptureEvent
    object TriggerStopRecording : CaptureEvent
    data class ShowToast(val message: String) : CaptureEvent
    data class CaptureResult(val uri: Uri?) : CaptureEvent
    data class VideoResult(val uri: Uri?) : CaptureEvent
}

object CaptureStateManager {
    private const val PREFS_NAME = "assistant_capture_prefs"
    private const val KEY_TRIGGER_MODE = "trigger_mode"
    private const val KEY_BURST_FPS = "burst_fps_v4"
    private const val KEY_SILENT_HAPTIC = "silent_haptic_only"
    private const val KEY_RESOLUTION_PRESET = "resolution_preset"
    private const val KEY_HIDE_OVERLAY = "hide_overlay_during_recording"
    private const val KEY_PERF_TELEMETRY = "enable_perf_telemetry"
    private const val KEY_AUTO_EXPORT = "auto_export_to_gallery"

    private val _state = MutableStateFlow(CaptureState())
    val state = _state.asStateFlow()

    private val _events = MutableSharedFlow<CaptureEvent>(extraBufferCapacity = 16)
    val events = _events.asSharedFlow()

    // Store the MediaProjection permission result token
    var projectionResultCode: Int = 0
    var projectionData: Intent? = null

    fun loadPrefs(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val modeName = prefs.getString(KEY_TRIGGER_MODE, AssistantTriggerMode.BURST_VIDEO.name)
        val mode = try {
            AssistantTriggerMode.valueOf(modeName ?: AssistantTriggerMode.BURST_VIDEO.name)
        } catch (e: Exception) {
            AssistantTriggerMode.BURST_VIDEO
        }
        val resName = prefs.getString(KEY_RESOLUTION_PRESET, RecordingResolutionPreset.HD_720.name)
        val resPreset = try {
            RecordingResolutionPreset.valueOf(resName ?: RecordingResolutionPreset.HD_720.name)
        } catch (e: Exception) {
            RecordingResolutionPreset.HD_720
        }
        val fps = prefs.getInt(KEY_BURST_FPS, 30).coerceIn(12, 60)
        val silentHaptic = prefs.getBoolean(KEY_SILENT_HAPTIC, true)
        val hideOverlay = prefs.getBoolean(KEY_HIDE_OVERLAY, false)
        val perfEnabled = prefs.getBoolean(KEY_PERF_TELEMETRY, false)
        val autoExport = prefs.getBoolean(KEY_AUTO_EXPORT, false)
        PerfTelemetry.enabled = perfEnabled
        _state.value = _state.value.copy(
            assistantTriggerMode = mode,
            burstFps = fps,
            resolutionPreset = resPreset,
            hideOverlayDuringRecording = hideOverlay,
            enablePerfTelemetry = perfEnabled,
            autoExportToGallery = autoExport,
            silentHapticOnly = silentHaptic
        )
    }

    fun setAssistantTriggerMode(context: Context, mode: AssistantTriggerMode) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_TRIGGER_MODE, mode.name)
            .apply()
        _state.value = _state.value.copy(assistantTriggerMode = mode)
    }

    fun setBurstFps(context: Context, fps: Int) {
        val safeFps = fps.coerceIn(12, 60)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_BURST_FPS, safeFps)
            .apply()
        _state.value = _state.value.copy(burstFps = safeFps)
    }

    fun setResolutionPreset(context: Context, preset: RecordingResolutionPreset) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_RESOLUTION_PRESET, preset.name)
            .apply()
        _state.value = _state.value.copy(resolutionPreset = preset)
    }

    fun setHideOverlayDuringRecording(context: Context, hide: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_HIDE_OVERLAY, hide)
            .apply()
        _state.value = _state.value.copy(hideOverlayDuringRecording = hide)
    }

    fun setEnablePerfTelemetry(context: Context, enabled: Boolean) {
        PerfTelemetry.enabled = enabled
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_PERF_TELEMETRY, enabled)
            .apply()
        _state.value = _state.value.copy(enablePerfTelemetry = enabled)
    }

    fun setAutoExportToGallery(context: Context, autoExport: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_AUTO_EXPORT, autoExport)
            .apply()
        _state.value = _state.value.copy(autoExportToGallery = autoExport)
    }

    fun setSilentHapticOnly(context: Context, silentOnly: Boolean) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_SILENT_HAPTIC, silentOnly)
            .apply()
        _state.value = _state.value.copy(silentHapticOnly = silentOnly)
    }

    fun setProjectionPermission(resultCode: Int, data: Intent?) {
        projectionResultCode = resultCode
        projectionData = data
        _state.value = _state.value.copy(
            isProjectionReady = resultCode != 0 && data != null
        )
    }

    fun updateServiceRunning(running: Boolean) {
        _state.value = _state.value.copy(isServiceRunning = running)
    }

    fun updateAssistantActive(active: Boolean) {
        _state.value = _state.value.copy(isAssistantActive = active)
    }

    fun updateOverlayActive(active: Boolean) {
        _state.value = _state.value.copy(isOverlayActive = active)
    }

    fun updateRecording(isRecording: Boolean, durationSec: Int = 0, frameCount: Int = 0) {
        _state.value = _state.value.copy(
            isRecording = isRecording,
            recordingDurationSec = durationSec,
            recordingFrameCount = frameCount
        )
    }

    fun updateEncodingVideo(encoding: Boolean) {
        _state.value = _state.value.copy(isEncodingVideo = encoding)
    }

    fun setLastCapturedImage(uri: Uri?) {
        _state.value = _state.value.copy(
            lastCapturedImageUri = uri,
            statusMessage = if (uri != null) "Ekran görüntüsü kaydedildi!" else null
        )
    }

    fun notifyCaptureResult(uri: Uri?) {
        setLastCapturedImage(uri)
        _events.tryEmit(CaptureEvent.CaptureResult(uri))
    }

    fun setLastCapturedVideo(uri: Uri?) {
        _state.value = _state.value.copy(
            lastCapturedVideoUri = uri,
            isEncodingVideo = false,
            statusMessage = if (uri != null) "Video kaydı kaydedildi!" else null
        )
        _events.tryEmit(CaptureEvent.VideoResult(uri))
    }

    fun triggerScreenshot() {
        _events.tryEmit(CaptureEvent.TriggerScreenshot)
    }

    fun triggerToggleRecording() {
        _events.tryEmit(CaptureEvent.TriggerToggleRecording)
    }

    fun triggerStartRecording() {
        if (!_state.value.isRecording && !_state.value.isEncodingVideo) {
            _events.tryEmit(CaptureEvent.TriggerStartRecording)
        }
    }

    fun triggerStopRecording() {
        if (_state.value.isRecording) {
            _events.tryEmit(CaptureEvent.TriggerStopRecording)
        }
    }

    fun showToast(message: String) {
        _events.tryEmit(CaptureEvent.ShowToast(message))
    }
}

