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

enum class RecordingSource {
    NONE,
    ASSISTANT,
    PROJECTION,
    ACCESSIBILITY
}

data class CaptureState(
    val isProjectionReady: Boolean = false,
    val isServiceRunning: Boolean = false,
    val isAssistantActive: Boolean = false,
    val isAccessibilityActive: Boolean = false,
    val isOverlayActive: Boolean = false,
    val isRecording: Boolean = false,
    val recordingSource: RecordingSource = RecordingSource.NONE,
    val isEncodingVideo: Boolean = false,
    val recordingDurationSec: Int = 0,
    val recordingFrameCount: Int = 0,
    val assistantTriggerMode: AssistantTriggerMode = AssistantTriggerMode.BURST_VIDEO,
    val burstFps: Int = 30,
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
    object TriggerAccessibilityScreenshot : CaptureEvent
    object TriggerAccessibilityToggleRecording : CaptureEvent
    data class ShowToast(val message: String) : CaptureEvent
    data class CaptureResult(val uri: Uri?) : CaptureEvent
    data class VideoResult(val uri: Uri?) : CaptureEvent
}

object CaptureStateManager {
    private const val PREFS_NAME = "assistant_capture_prefs"
    private const val KEY_TRIGGER_MODE = "trigger_mode"
    private const val KEY_BURST_FPS = "burst_fps_v3"
    private const val KEY_SILENT_HAPTIC = "silent_haptic_only"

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
        val fps = prefs.getInt(KEY_BURST_FPS, 30).coerceIn(6, 60)
        val silentHaptic = prefs.getBoolean(KEY_SILENT_HAPTIC, true)
        _state.value = _state.value.copy(
            assistantTriggerMode = mode,
            burstFps = fps,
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
        val safeFps = fps.coerceIn(6, 60)
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_BURST_FPS, safeFps)
            .apply()
        _state.value = _state.value.copy(burstFps = safeFps)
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

    fun updateAccessibilityActive(active: Boolean) {
        _state.value = _state.value.copy(isAccessibilityActive = active)
    }

    fun updateOverlayActive(active: Boolean) {
        _state.value = _state.value.copy(isOverlayActive = active)
    }

    fun updateRecording(
        isRecording: Boolean,
        durationSec: Int = 0,
        frameCount: Int = 0,
        source: RecordingSource? = null
    ) {
        val resolvedSource = if (!isRecording) {
            RecordingSource.NONE
        } else {
            source ?: _state.value.recordingSource
        }
        _state.value = _state.value.copy(
            isRecording = isRecording,
            recordingSource = resolvedSource,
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
            recordingSource = RecordingSource.NONE,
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

    fun triggerAccessibilityScreenshot() {
        _events.tryEmit(CaptureEvent.TriggerAccessibilityScreenshot)
    }

    fun triggerAccessibilityToggleRecording() {
        _events.tryEmit(CaptureEvent.TriggerAccessibilityToggleRecording)
    }

    fun showToast(message: String) {
        _events.tryEmit(CaptureEvent.ShowToast(message))
    }
}

