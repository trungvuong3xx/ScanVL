package com.scanvl.app.util

import android.os.SystemClock
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Móc đo hiệu suất siêu nhẹ (không giữ state nặng trong RAM, chỉ ghi 1 dòng Logcat theo mốc).
 * Dùng để đối chiếu định lượng trước/sau nâng cấp trên máy thật qua:
 *   adb logcat -s ScanVL_Perf
 */
object PerfMetrics {
    private const val TAG = "ScanVL_Perf"

    private val appCreateMs = AtomicLong(0L)
    private val firstComposeLogged = AtomicBoolean(false)
    private val cameraReadyLogged = AtomicBoolean(false)

    private var frameCount = 0
    private var frameDetectTotalNs = 0L

    fun markAppCreate() {
        appCreateMs.set(SystemClock.elapsedRealtime())
        firstComposeLogged.set(false)
        cameraReadyLogged.set(false)
    }

    fun markFirstCompose() {
        val start = appCreateMs.get()
        if (start > 0L && firstComposeLogged.compareAndSet(false, true)) {
            val elapsed = SystemClock.elapsedRealtime() - start
            Log.i(TAG, "first_compose_ms=$elapsed")
        }
    }

    fun markCameraStreaming() {
        val start = appCreateMs.get()
        if (start > 0L && cameraReadyLogged.compareAndSet(false, true)) {
            val elapsed = SystemClock.elapsedRealtime() - start
            Log.i(TAG, "camera_ready_ms=$elapsed")
        }
    }

    fun recordFrameDetectNs(ns: Long) {
        frameDetectTotalNs += ns
        frameCount++
        if (frameCount >= 30) {
            val avgMs = (frameDetectTotalNs / frameCount) / 1_000_000.0
            Log.i(TAG, String.format("frame_detect_avg_ms=%.2f (samples=%d)", avgMs, frameCount))
            frameDetectTotalNs = 0L
            frameCount = 0
        }
    }

    fun logCaptureSaved(ms: Long) {
        Log.i(TAG, "capture_saved_ms=$ms")
    }

    fun logProcessPhoto(ms: Long, cropped: Boolean, filterName: String, confidence: Float = -1f, aspect3d: Float = -1f) {
        if (confidence >= 0f) {
            Log.i(
                TAG,
                String.format(
                    "process_photo_ms=%d cropped=%s filter=%s conf=%.2f aspect=%.2f",
                    ms, cropped, filterName, confidence, aspect3d
                )
            )
        } else {
            Log.i(TAG, "process_photo_ms=$ms cropped=$cropped filter=$filterName")
        }
    }

    fun logPdfExport(pages: Int, ms: Long, sizeBytes: Long, qualityName: String) {
        Log.i(TAG, "export_pdf_ms=$ms pages=$pages size_kb=${sizeBytes / 1024} quality=$qualityName")
    }
}
