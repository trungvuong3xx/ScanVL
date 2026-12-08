package com.scanvl.app.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.SystemClock
import androidx.exifinterface.media.ExifInterface
import com.scanvl.app.data.DocumentFilter
import com.scanvl.app.data.ExportQuality
import com.scanvl.app.nativecore.ScanVlNative
import com.scanvl.app.util.PerfMetrics
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.roundToInt

data class ProcessPhotoResult(
    val outputFile: File,
    val resolvedCorners: DocumentCornersNorm?,
    val wasCropped: Boolean,
    val confidence: Float,
    val aspectRatio3d: Float,
    val elapsedMs: Long,
    val suggestedRotationDeg: Int = 0
)

/**
 * Facade điều phối toàn bộ pipeline hậu kỳ sau khi chụp / nhập ảnh (P0 + P1 + P2):
 * 1. Giải mã JPEG an toàn chống OOM (`inSampleSize` ≤ 2560px) + chuẩn hóa EXIF orientation.
 * 2. Cấp 1 (U1 — Hybrid Neural DocAligner LCNet100 + Fallback Heuristic): phát hiện 4 góc tin cậy cao.
 * 3. Cấp 2 (U2 + U7 + U8): tinh chỉnh biên sub-pixel + Adaptive Rim-Trim +
 *    Zhang & He 3D Aspect + Homography NEON (hoặc làm phẳng trang cong lưới Coons 16×16).
 * 4. Cache trung gian (`trimmedFile`) giúp chuyển qua lại 4 bộ lọc tức thì mà không phải warp lại.
 * 5. Hậu kỳ đầu ra (U2 — Chroma-Protected Multi-Scale Deshadow & Enhance NEON).
 * 6. Tùy chọn tự nhận diện hướng văn bản 0°/90°/180°/270° (U8).
 */
object DocumentCropper {

    private const val REFINE_MAX_DIM = 800

    /**
     * Phát hiện 4 góc trên một [Bitmap] bất kỳ (ưu tiên Neural DocAligner -> tinh chỉnh sub-pixel).
     */
    fun detectCornersOnBitmap(bitmap: Bitmap): DocumentCornersNorm {
        val w = bitmap.width
        val h = bitmap.height

        // U1: Ưu tiên mô hình Neural DocAligner trên lõi C++ NEON (nhận diện tốt giấy trắng/nền sáng & giữ trọn băng tiêu đề màu!)
        if (ScanVlNative.isNeuralReady) {
            val neural = ScanVlNative.detectNeuralFromBitmap(bitmap)
            if (neural != null) {
                if (neural.isDetected) {
                    val ordered = DocumentBoundaryDetector.orderNormalizedQuad(
                        neural.topLeft, neural.topRight, neural.bottomRight, neural.bottomLeft
                    )
                    if (ordered != null) {
                        val coarse = DocumentCornersNorm(
                            topLeft = ordered[0],
                            topRight = ordered[1],
                            bottomRight = ordered[2],
                            bottomLeft = ordered[3],
                            frameWidth = w,
                            frameHeight = h,
                            isDetected = true,
                            confidence = neural.confidence
                        )
                        return refineOnBitmap(bitmap, coarse)
                    }
                } else if (neural.confidence < 0.22f) {
                    return DocumentCornersNorm.notDetected(w, h)
                }
            }
        }

        // Fallback cổ điển (dùng cho JVM hoặc khi model chưa kịp nạp xong)
        val ws = DetectionWorkspace(maxDim = 220)
        val scale = ws.maxDim.toFloat() / max(w, h)
        val sw = (w * scale).roundToInt().coerceIn(32, ws.maxDim)
        val sh = (h * scale).roundToInt().coerceIn(32, ws.maxDim)
        val small = Bitmap.createScaledBitmap(bitmap, sw, sh, true)
        val pixels = IntArray(sw * sh)
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        if (small !== bitmap) small.recycle()

        val coarse = DocumentBoundaryDetector.detectFromArgb(pixels, sw, sh, ws)
            .copy(frameWidth = w, frameHeight = h)
        if (!coarse.isDetected) return coarse

        return refineOnBitmap(bitmap, coarse)
    }

    /**
     * Giải mã JPEG an toàn chống OOM:
     * - Giới hạn cạnh dài ≤ [maxEdge] ngay trong decoder (`inSampleSize` + `inDensity`).
     * - Đọc EXIF orientation và xoay về đúng chiều hiển thị chuẩn.
     */
    fun decodeBoundedBitmap(file: File, maxEdge: Int = ExportQuality.HIGH.maxEdgePx): Pair<Bitmap?, Boolean> {
        if (!file.exists()) return null to false

        val exifRot = try {
            when (ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) {
            0
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        if (rawW <= 0 || rawH <= 0) return null to false

        val longEdge = max(rawW, rawH)
        var sample = 1
        while (longEdge / (sample * 2) >= maxEdge) sample *= 2
        val sampledEdge = longEdge / sample
        val neededDownscale = longEdge > maxEdge

        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            if (sampledEdge > maxEdge) {
                inScaled = true
                inDensity = sampledEdge
                inTargetDensity = maxEdge
            }
        }

        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null to false
        val oriented = if (exifRot != 0) {
            val m = Matrix().apply { postRotate(exifRot.toFloat()) }
            val rotated = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, m, true)
            if (rotated !== decoded) decoded.recycle()
            rotated
        } else {
            decoded
        }

        return oriented to (exifRot != 0 || neededDownscale)
    }

    /**
     * Xử lý KHÔNG PHÁ HỦY (Non-Destructive) từ [rawFile] ra [outFile]:
     * - Hỗ trợ cache tầng trung gian [trimmedFile] khi chỉ đổi bộ lọc (không phải warp lại!).
     * - Hỗ trợ [dewarpCurved] = true để làm phẳng trang sách cong bằng lưới Coons 16×16.
     * - Hỗ trợ [detectOrientation] = true để tự đề xuất xoay 0°/90°/180°/270° theo chiều chữ.
     */
    fun renderFromRaw(
        rawFile: File,
        outFile: File,
        autoCrop: Boolean,
        filter: DocumentFilter,
        manualCorners: DocumentCornersNorm? = null,
        lockedLiveCorners: DocumentCornersNorm? = null,
        dewarpCurved: Boolean = false,
        trimmedFile: File? = null,
        reuseTrimmedIfValid: Boolean = false,
        detectOrientation: Boolean = false,
        jpegQuality: Int = 88
    ): ProcessPhotoResult? {
        val startMs = SystemClock.elapsedRealtime()
        if (!rawFile.exists()) return null

        // Fast-path đổi bộ lọc: nếu đã có ảnh trung gian `_trimmed` hợp lệ -> chỉ chạy enhancer (< 80ms)!
        if (reuseTrimmedIfValid && trimmedFile != null && trimmedFile.exists()) {
            val (trimmedBmp, _) = decodeBoundedBitmap(trimmedFile, ExportQuality.HIGH.maxEdgePx)
            if (trimmedBmp != null) {
                try {
                    val aspect = trimmedBmp.width.toFloat() / trimmedBmp.height.coerceAtLeast(1).toFloat()
                    val enhanced = if (filter != DocumentFilter.ORIGINAL) {
                        DocumentEnhancer.enhanceBitmap(trimmedBmp, filter)
                    } else {
                        trimmedBmp
                    }
                    val saved = saveBitmapAtomic(enhanced, outFile, jpegQuality)
                    if (enhanced !== trimmedBmp) enhanced.recycle()
                    val elapsed = SystemClock.elapsedRealtime() - startMs
                    PerfMetrics.logProcessPhoto(elapsed, cropped = manualCorners != null && !manualCorners.isFullFrame(), filterName = filter.name, confidence = 1f, aspect3d = aspect)
                    return ProcessPhotoResult(
                        outputFile = if (saved) outFile else rawFile,
                        resolvedCorners = manualCorners?.takeUnless { it.isFullFrame() },
                        wasCropped = manualCorners != null && !manualCorners.isFullFrame(),
                        confidence = 1f,
                        aspectRatio3d = aspect,
                        elapsedMs = elapsed
                    )
                } finally {
                    trimmedBmp.recycle()
                }
            }
        }

        val (source, normalizedRaw) = decodeBoundedBitmap(rawFile, ExportQuality.HIGH.maxEdgePx)
        if (source == null) return null

        try {
            if (normalizedRaw) {
                saveBitmapAtomic(source, rawFile, ExportQuality.HIGH.jpegQuality)
            }

            val resolvedCorners: DocumentCornersNorm?
            val confidence: Float

            if (manualCorners != null) {
                if (manualCorners.isFullFrame()) {
                    resolvedCorners = null
                    confidence = 1f
                } else {
                    resolvedCorners = manualCorners.copy(
                        frameWidth = source.width,
                        frameHeight = source.height,
                        isDetected = true
                    )
                    confidence = 1f
                }
            } else if (autoCrop) {
                val detected = detectCornersOnBitmap(source)
                if (detected.isDetected) {
                    resolvedCorners = detected
                    confidence = detected.confidence
                } else if (lockedLiveCorners != null && lockedLiveCorners.isDetected && lockedLiveCorners.confidence >= 0.56f) {
                    val refinedLive = refineOnBitmap(source, lockedLiveCorners)
                    resolvedCorners = refinedLive
                    confidence = lockedLiveCorners.confidence
                } else {
                    resolvedCorners = null
                    confidence = detected.confidence
                }
            } else {
                resolvedCorners = null
                confidence = 0f
            }

            val wasCropped = resolvedCorners != null && !resolvedCorners.isFullFrame()

            if (!wasCropped && filter == DocumentFilter.ORIGINAL) {
                trimmedFile?.takeIf { it.exists() }?.delete()
                if (outFile.absolutePath != rawFile.absolutePath && outFile.exists()) {
                    outFile.delete()
                }
                val suggestedRot = if (detectOrientation) {
                    DocumentOrientationDetector.detectBitmap(source).takeIf { it.confidence >= 0.55f }?.suggestedRotationDeg ?: 0
                } else 0
                val elapsed = SystemClock.elapsedRealtime() - startMs
                val rawAspect = source.width.toFloat() / source.height.coerceAtLeast(1).toFloat()
                PerfMetrics.logProcessPhoto(elapsed, cropped = false, filterName = filter.name, confidence = confidence, aspect3d = rawAspect)
                return ProcessPhotoResult(
                    outputFile = rawFile,
                    resolvedCorners = null,
                    wasCropped = false,
                    confidence = confidence,
                    aspectRatio3d = rawAspect,
                    elapsedMs = elapsed,
                    suggestedRotationDeg = suggestedRot
                )
            }

            // Cấp 2: Làm phẳng phối cảnh 3D (hoặc làm phẳng trang cong lưới Coons 16×16 khi bật dewarpCurved)
            val (warped, aspect3d) = if (wasCropped) {
                if (dewarpCurved) {
                    CurvedPageDewarper.dewarpBitmap(source, resolvedCorners!!, ExportQuality.HIGH.maxEdgePx)
                } else {
                    PerspectiveRectifier.warpBitmap(source, resolvedCorners!!, ExportQuality.HIGH.maxEdgePx)
                }
            } else {
                source to (source.width.toFloat() / source.height.coerceAtLeast(1).toFloat())
            }

            // Lưu tầng trung gian `_trimmed` để các lần chuyển bộ lọc sau chạy < 80ms không cần warp lại
            if (trimmedFile != null) {
                saveBitmapAtomic(warped, trimmedFile, 90)
            }

            // Nhận diện hướng văn bản trên ảnh đã nắn phẳng (nếu được yêu cầu)
            val suggestedRot = if (detectOrientation) {
                DocumentOrientationDetector.detectBitmap(warped).takeIf { it.confidence >= 0.55f }?.suggestedRotationDeg ?: 0
            } else 0

            // Nâng cao chất lượng đầu ra (Chroma-Protected Multi-Scale Deshadow + Enhance NEON)
            val enhanced = if (filter != DocumentFilter.ORIGINAL) {
                DocumentEnhancer.enhanceBitmap(warped, filter)
            } else {
                warped
            }

            val saved = saveBitmapAtomic(enhanced, outFile, jpegQuality)
            if (enhanced !== warped && enhanced !== source) enhanced.recycle()
            if (warped !== source) warped.recycle()

            val elapsed = SystemClock.elapsedRealtime() - startMs
            PerfMetrics.logProcessPhoto(elapsed, cropped = wasCropped, filterName = filter.name, confidence = confidence, aspect3d = aspect3d)
            return ProcessPhotoResult(
                outputFile = if (saved) outFile else rawFile,
                resolvedCorners = resolvedCorners,
                wasCropped = wasCropped,
                confidence = confidence,
                aspectRatio3d = aspect3d,
                elapsedMs = elapsed,
                suggestedRotationDeg = suggestedRot
            )
        } finally {
            source.recycle()
        }
    }

    /**
     * Tạo nhanh bộ ảnh xem trước cho 4 bộ lọc từ ảnh đã cắt ([trimmedFile] nếu có, hoặc [rawFile]).
     */
    fun generateFilterThumbnails(trimmedFile: File?, rawFile: File): Map<DocumentFilter, Bitmap> {
        val target = trimmedFile?.takeIf { it.exists() } ?: rawFile
        val (bmp, _) = decodeBoundedBitmap(target, maxEdge = 220)
        if (bmp == null) return emptyMap()
        return try {
            DocumentEnhancer.generateFilterThumbnails(bmp, maxEdge = 160)
        } finally {
            bmp.recycle()
        }
    }

    private fun refineOnBitmap(source: Bitmap, coarse: DocumentCornersNorm): DocumentCornersNorm {
        val w = source.width
        val h = source.height
        val scale = minOf(1f, REFINE_MAX_DIM.toFloat() / max(w, h))
        val rw = (w * scale).roundToInt().coerceAtLeast(64)
        val rh = (h * scale).roundToInt().coerceAtLeast(64)
        val med = if (scale < 0.99f) Bitmap.createScaledBitmap(source, rw, rh, true) else source
        val argb = IntArray(rw * rh)
        med.getPixels(argb, 0, rw, 0, 0, rw, rh)
        if (med !== source) med.recycle()

        return PerspectiveRectifier.refineCornersOnArgb(
            argb = argb,
            w = rw,
            h = rh,
            coarse = coarse,
            safetyExpandRatio = 0.0025f
        ).copy(frameWidth = w, frameHeight = h)
    }

    private fun saveBitmapAtomic(bitmap: Bitmap, dest: File, jpegQuality: Int): Boolean {
        return try {
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, dest.name + ".tmp")
            FileOutputStream(tmp).buffered(64 * 1024).use {
                bitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, it)
            }
            if (!tmp.renameTo(dest)) {
                tmp.copyTo(dest, overwrite = true)
                tmp.delete()
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }
}
