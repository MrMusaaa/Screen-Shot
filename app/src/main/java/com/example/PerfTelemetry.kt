package com.example

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Hafif ve kapatılabilir performans telemetri toplayıcısı.
 * Her 1 saniyede bir `ScreenCapturePerf` etiketiyle gerçek yakalama ve kodlama
 * metriklerini loglar ve geliştirici göstergesi için StateFlow günceller.
 */
object PerfTelemetry {
    const val TAG = "ScreenCapturePerf"

    const val BACKEND_SURFACE_MEDIACODEC = "SURFACE_MEDIACODEC"
    const val BACKEND_IMAGEREADER_NATIVE = "IMAGEREADER_NATIVE"
    const val BACKEND_TAKESHOT_FALLBACK = "TAKESHOT_FALLBACK"

    data class PerfSnapshot(
        val captureFps: Float = 0f,
        val encodedFps: Float = 0f,
        val droppedFrames: Int = 0,
        val avgFrameIntervalMs: Float = 0f,
        val maxFrameIntervalMs: Float = 0f,
        val encodeQueueMs: Float = 0f,
        val resolution: String = "0x0",
        val bitrateKbps: Int = 0,
        val activeBackend: String = BACKEND_SURFACE_MEDIACODEC,
        val isActive: Boolean = false
    )

    private val lock = Any()
    private val _snapshot = MutableStateFlow(PerfSnapshot())
    val snapshot = _snapshot.asStateFlow()

    @Volatile
    var enabled: Boolean = false

    private var windowStartNs: Long = 0L
    private var lastCaptureNs: Long = 0L
    private var captureCount: Int = 0
    private var encodedCount: Int = 0
    private var droppedCount: Int = 0
    private var totalIntervalMs: Double = 0.0
    private var intervalSamples: Int = 0
    private var maxIntervalMs: Float = 0f
    private var totalQueueMs: Double = 0.0
    private var queueSamples: Int = 0
    private var currentResolution: String = "0x0"
    private var currentBitrateKbps: Int = 0
    private var currentBackend: String = BACKEND_SURFACE_MEDIACODEC
    private var sessionActive: Boolean = false

    fun beginSession(resolution: String, bitrateBps: Int, backend: String) {
        synchronized(lock) {
            val now = System.nanoTime()
            windowStartNs = now
            lastCaptureNs = 0L
            captureCount = 0
            encodedCount = 0
            droppedCount = 0
            totalIntervalMs = 0.0
            intervalSamples = 0
            maxIntervalMs = 0f
            totalQueueMs = 0.0
            queueSamples = 0
            currentResolution = resolution
            currentBitrateKbps = bitrateBps / 1000
            currentBackend = backend
            sessionActive = true
        }
        _snapshot.value = PerfSnapshot(
            resolution = resolution,
            bitrateKbps = bitrateBps / 1000,
            activeBackend = backend,
            isActive = true
        )
        if (enabled) {
            Log.d(
                TAG,
                "sessionStart backend=$backend res=$resolution bitrateKbps=${bitrateBps / 1000}"
            )
        }
    }

    fun recordCaptureFrame(nowNs: Long = System.nanoTime()) {
        synchronized(lock) {
            if (!sessionActive) return
            captureCount++
            if (lastCaptureNs > 0L) {
                val intervalMs = (nowNs - lastCaptureNs) / 1_000_000f
                totalIntervalMs += intervalMs
                intervalSamples++
                if (intervalMs > maxIntervalMs) maxIntervalMs = intervalMs
            }
            lastCaptureNs = nowNs
            maybeFlushLocked(nowNs)
        }
    }

    fun recordEncodedFrame(queueLatencyMs: Float = 0f, nowNs: Long = System.nanoTime()) {
        synchronized(lock) {
            if (!sessionActive) return
            encodedCount++
            if (queueLatencyMs >= 0f) {
                totalQueueMs += queueLatencyMs
                queueSamples++
            }
            maybeFlushLocked(nowNs)
        }
    }

    fun recordDroppedFrame(nowNs: Long = System.nanoTime()) {
        synchronized(lock) {
            if (!sessionActive) return
            droppedCount++
            maybeFlushLocked(nowNs)
        }
    }

    fun endSession() {
        synchronized(lock) {
            if (sessionActive && enabled) {
                maybeFlushLocked(System.nanoTime(), force = true)
            }
            sessionActive = false
        }
        _snapshot.value = _snapshot.value.copy(isActive = false)
    }

    private fun maybeFlushLocked(nowNs: Long, force: Boolean = false) {
        val elapsedNs = nowNs - windowStartNs
        if (!force && elapsedNs < 1_000_000_000L) return
        val elapsedSec = (elapsedNs / 1_000_000_000f).coerceAtLeast(0.001f)

        val capFps = captureCount / elapsedSec
        val encFps = encodedCount / elapsedSec
        val avgInterval = if (intervalSamples > 0) (totalIntervalMs / intervalSamples).toFloat() else 0f
        val avgQueue = if (queueSamples > 0) (totalQueueMs / queueSamples).toFloat() else 0f

        val snap = PerfSnapshot(
            captureFps = capFps,
            encodedFps = encFps,
            droppedFrames = droppedCount,
            avgFrameIntervalMs = avgInterval,
            maxFrameIntervalMs = maxIntervalMs,
            encodeQueueMs = avgQueue,
            resolution = currentResolution,
            bitrateKbps = currentBitrateKbps,
            activeBackend = currentBackend,
            isActive = sessionActive
        )
        _snapshot.value = snap

        if (enabled) {
            Log.d(
                TAG,
                String.format(
                    java.util.Locale.US,
                    "captureFps=%.2f encodedFps=%.2f droppedFrames=%d avgFrameIntervalMs=%.1f maxFrameIntervalMs=%.1f encodeQueueMs=%.1f resolution=%s bitrateKbps=%d activeBackend=%s",
                    snap.captureFps,
                    snap.encodedFps,
                    snap.droppedFrames,
                    snap.avgFrameIntervalMs,
                    snap.maxFrameIntervalMs,
                    snap.encodeQueueMs,
                    snap.resolution,
                    snap.bitrateKbps,
                    snap.activeBackend
                )
            )
        }

        windowStartNs = nowNs
        captureCount = 0
        encodedCount = 0
        droppedCount = 0
        totalIntervalMs = 0.0
        intervalSamples = 0
        maxIntervalMs = 0f
        totalQueueMs = 0.0
        queueSamples = 0
    }
}
