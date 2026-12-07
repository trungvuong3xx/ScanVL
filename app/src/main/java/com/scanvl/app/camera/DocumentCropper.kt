package com.scanvl.app.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.os.SystemClock
import androidx.exifinterface.media.ExifInterface
import com.scanvl.app.data.DocumentFilter
import com.scanvl.app.data.ExportQuality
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
    val elapsedMs: Long
)

/**
 * Facade điều phối toàn bộ pipeline hậu kỳ sau khi chụp ảnh:
 * 1. Giải mã JPEG an toàn chống OOM (`inSampleSize` ≤ 2560px) + chuẩn hóa EXIF orientation.
 * 2. Cấp 1 ([DocumentBoundaryDetector]): phát hiện 4 cạnh/góc đa kênh + chấm điểm tin cậy; hoặc nhận 4 góc chỉnh tay.
 * 3. Cấp 2 ([PerspectiveRectifier]): tinh chỉnh biên sub-pixel trên ảnh 800px + lề bảo toàn 0.35%
 *    + khôi phục tỷ lệ 3D Zhang & He + Homography Warp.
 * 4. Hậu kỳ đầu ra ([DocumentEnhancer]): khử bóng đổ + cân bằng trắng theo 4 chế độ chuẩn.
 */
object DocumentCropper {

    private const val REFINE_MAX_DIM = 800

    /**
     * Phát hiện 4 góc trên một [Bitmap] bất kỳ (dùng cho nút "Tự động" trong màn hình Chỉnh 4 góc).
     */
    fun detectCornersOnBitmap(bitmap: Bitmap): DocumentCornersNorm {
        val w = bitmap.width
        val h = bitmap.height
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
     * - Nếu [manualCorners] != null: sử dụng chính xác 4 góc người dùng đã chỉnh tay (nếu fullFrame -> bỏ cắt).
     * - Ngược lại nếu [autoCrop] = true: chạy Cấp 1 trên ảnh chụp (hoặc tinh chỉnh từ [lockedLiveCorners])
     *   -> chỉ cắt khi đạt độ tin cậy cao (`isDetected == true`), nếu không chắc chắn -> giữ toàn khung!
     * - Chạy Cấp 2 (Zhang & He 3D Aspect Ratio + Homography) -> Chạy DocumentEnhancer 4 chế độ.
     */
    fun renderFromRaw(
        rawFile: File,
        outFile: File,
        autoCrop: Boolean,
        filter: DocumentFilter,
        manualCorners: DocumentCornersNorm? = null,
        lockedLiveCorners: DocumentCornersNorm? = null,
        jpegQuality: Int = 88
    ): ProcessPhotoResult? {
        val startMs = SystemClock.elapsedRealtime()
        if (!rawFile.exists()) return null

        val (source, normalizedRaw) = decodeBoundedBitmap(rawFile, ExportQuality.HIGH.maxEdgePx)
        if (source == null) return null

        try {
            // Chuẩn hóa bản gốc 1 lần duy nhất (EXIF + ≤ 2560px) để các lần chỉnh tay/đổi lọc sau siêu nhanh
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
                    // Dự phòng bằng khung đã khóa ổn định trên live camera kèm tinh chỉnh sub-pixel
                    val refinedLive = refineOnBitmap(source, lockedLiveCorners)
                    resolvedCorners = refinedLive
                    confidence = lockedLiveCorners.confidence
                } else {
                    // Không chắc chắn -> KHÔNG tự cắt sai tài liệu!
                    resolvedCorners = null
                    confidence = detected.confidence
                }
            } else {
                resolvedCorners = null
                confidence = 0f
            }

            val wasCropped = resolvedCorners != null && !resolvedCorners.isFullFrame()

            // Nếu không cắt và chọn ảnh Gốc -> dùng thẳng rawFile, 0 chi phí ghi lại
            if (!wasCropped && filter == DocumentFilter.ORIGINAL) {
                if (outFile.absolutePath != rawFile.absolutePath && outFile.exists()) {
                    outFile.delete()
                }
                val elapsed = SystemClock.elapsedRealtime() - startMs
                val rawAspect = source.width.toFloat() / source.height.coerceAtLeast(1).toFloat()
                PerfMetrics.logProcessPhoto(elapsed, cropped = false, filterName = filter.name, confidence = confidence, aspect3d = rawAspect)
                return ProcessPhotoResult(
                    outputFile = rawFile,
                    resolvedCorners = null,
                    wasCropped = false,
                    confidence = confidence,
                    aspectRatio3d = rawAspect,
                    elapsedMs = elapsed
                )
            }

            // Cấp 2: Làm phẳng phối cảnh 3D chuẩn tỷ lệ (Zhang & He)
            val (warped, aspect3d) = if (wasCropped) {
                PerspectiveRectifier.warpBitmap(source, resolvedCorners!!, ExportQuality.HIGH.maxEdgePx)
            } else {
                source to (source.width.toFloat() / source.height.coerceAtLeast(1).toFloat())
            }

            // Nâng cao chất lượng đầu ra (4 chế độ: Original / Document / Grayscale / B&W)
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
                elapsedMs = elapsed
            )
        } finally {
            source.recycle()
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
            safetyExpandRatio = 0.0035f
        ).copy(frameWidth = w, frameHeight = h)
    }

    private fun saveBitmapAtomic(bitmap: Bitmap, dest: File, jpegQuality: Int): Boolean {
        return try {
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
