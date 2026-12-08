package com.scanvl.app.camera

import android.graphics.Bitmap
import com.scanvl.app.data.DocumentFilter
import com.scanvl.app.data.ExportQuality
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Chế độ Quét Sách mở 2 trang (Book Mode — 1 lần chụp tách thành 2 trang phẳng Trái & Phải):
 * 1. Tự tìm rãnh gáy sách tối nhất quanh vùng giữa (38%..62% theo trục tách — hỗ trợ cả chụp ngang & dọc).
 * 2. Tách ảnh thành 2 nửa độc lập (có phần chồng mép nhỏ 1.5% để không bao giờ mất chữ sát gáy).
 * 3. Tự nhận diện 4 góc từng trang + chạy lưới Coons 16×16 ([CurvedPageDewarper]) làm phẳng trang cong
 *    + Chroma-Protected Deshadow xóa sạch bóng tối gáy sách!
 */
object BookPageSplitter {

    data class SplitOutput(
        val leftRaw: File,
        val leftOut: File,
        val rightRaw: File,
        val rightOut: File
    )

    /**
     * Tìm tọa độ chuẩn hóa [0.38..0.62] của đường gáy sách (thung lũng tối dọc theo tâm sách).
     * Chạy thuần mảng ARGB -> dễ unit test trên JVM!
     */
    fun findSpineSplitRatioArgb(argb: IntArray, w: Int, h: Int, splitHorizontally: Boolean = false): Float {
        if (w < 32 || h < 32) return 0.5f
        if (!splitHorizontally) {
            // Sách mở ngang (Trái | Phải): tìm cột tối nhất từ 38% đến 62% chiều rộng
            val x0 = (w * 0.38f).roundToInt()
            val x1 = (w * 0.62f).roundToInt()
            val y0 = (h * 0.15f).roundToInt()
            val y1 = (h * 0.85f).roundToInt()
            var bestX = w / 2
            var bestScore = Float.MAX_VALUE
            val mid = w * 0.5f
            for (x in x0..x1) {
                var sum = 0L
                var cnt = 0
                for (y in y0..y1 step 2) {
                    val c = argb[y * w + x]
                    sum += (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) shr 8
                    cnt++
                }
                val meanL = sum.toFloat() / cnt.coerceAtLeast(1)
                // Ưu tiên nhẹ vùng gần tâm 50% để tránh bị cột bảng/lề chữ đánh lừa
                val centerBias = kotlin.math.abs(x - mid) / w * 24f
                val score = meanL + centerBias
                if (score < bestScore) {
                    bestScore = score
                    bestX = x
                }
            }
            return (bestX.toFloat() / (w - 1).coerceAtLeast(1)).coerceIn(0.40f, 0.60f)
        } else {
            // Sách mở dọc (Trên / Dưới): tìm hàng tối nhất từ 38% đến 62% chiều cao
            val y0 = (h * 0.38f).roundToInt()
            val y1 = (h * 0.62f).roundToInt()
            val x0 = (w * 0.15f).roundToInt()
            val x1 = (w * 0.85f).roundToInt()
            var bestY = h / 2
            var bestScore = Float.MAX_VALUE
            val mid = h * 0.5f
            for (y in y0..y1) {
                var sum = 0L
                var cnt = 0
                val row = y * w
                for (x in x0..x1 step 2) {
                    val c = argb[row + x]
                    sum += (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) shr 8
                    cnt++
                }
                val meanL = sum.toFloat() / cnt.coerceAtLeast(1)
                val centerBias = kotlin.math.abs(y - mid) / h * 24f
                val score = meanL + centerBias
                if (score < bestScore) {
                    bestScore = score
                    bestY = y
                }
            }
            return (bestY.toFloat() / (h - 1).coerceAtLeast(1)).coerceIn(0.40f, 0.60f)
        }
    }

    /**
     * Tách 1 ảnh chụp sách mở thành 2 file thô + 2 file thành phẩm đã làm phẳng cong & khử bóng gáy.
     */
    fun splitAndProcessBookSpread(
        spreadFile: File,
        cacheDir: File,
        filter: DocumentFilter
    ): SplitOutput? {
        val (src, _) = DocumentCropper.decodeBoundedBitmap(spreadFile, maxEdge = ExportQuality.HIGH.maxEdgePx)
        if (src == null) return null

        val ts = System.currentTimeMillis()
        val leftRaw = File(cacheDir, "BOOK_${ts}_L_raw.jpg")
        val rightRaw = File(cacheDir, "BOOK_${ts}_R_raw.jpg")
        val leftOut = File(cacheDir, "BOOK_${ts}_L_out.jpg")
        val rightOut = File(cacheDir, "BOOK_${ts}_R_out.jpg")

        return try {
            val w = src.width
            val h = src.height
            // Nếu ảnh chụp ngang (W > H) -> chia Trái/Phải; nếu chụp dọc (H >= W) -> chia Trên/Dưới!
            val splitHoriz = h >= w

            val sScale = min(1f, 320f / max(w, h).coerceAtLeast(1))
            val sw = (w * sScale).roundToInt().coerceAtLeast(32)
            val sh = (h * sScale).roundToInt().coerceAtLeast(32)
            val small = Bitmap.createScaledBitmap(src, sw, sh, true)
            val px = IntArray(sw * sh)
            small.getPixels(px, 0, sw, 0, 0, sw, sh)
            if (small !== src) small.recycle()

            val splitRatio = findSpineSplitRatioArgb(px, sw, sh, splitHorizontally = splitHoriz)

            val firstHalf: Bitmap
            val secondHalf: Bitmap
            if (!splitHoriz) {
                val splitX = (w * splitRatio).roundToInt().coerceIn(w / 4, (w * 3) / 4)
                val overlap = (w * 0.012f).roundToInt()
                firstHalf = Bitmap.createBitmap(src, 0, 0, min(w, splitX + overlap), h)
                val rx = max(0, splitX - overlap)
                secondHalf = Bitmap.createBitmap(src, rx, 0, w - rx, h)
            } else {
                val splitY = (h * splitRatio).roundToInt().coerceIn(h / 4, (h * 3) / 4)
                val overlap = (h * 0.012f).roundToInt()
                firstHalf = Bitmap.createBitmap(src, 0, 0, w, min(h, splitY + overlap))
                val ry = max(0, splitY - overlap)
                secondHalf = Bitmap.createBitmap(src, 0, ry, w, h - ry)
            }

            try {
                saveJpeg(firstHalf, leftRaw, 90)
                saveJpeg(secondHalf, rightRaw, 90)
            } finally {
                firstHalf.recycle()
                secondHalf.recycle()
            }

            // Chạy pipeline cắt phẳng + làm phẳng cong Coons 16x16 + khử bóng gáy cho cả 2 trang!
            DocumentCropper.renderFromRaw(
                rawFile = leftRaw,
                outFile = leftOut,
                autoCrop = true,
                filter = filter,
                dewarpCurved = true
            )
            DocumentCropper.renderFromRaw(
                rawFile = rightRaw,
                outFile = rightOut,
                autoCrop = true,
                filter = filter,
                dewarpCurved = true
            )

            SplitOutput(
                leftRaw = leftRaw,
                leftOut = if (leftOut.exists()) leftOut else leftRaw,
                rightRaw = rightRaw,
                rightOut = if (rightOut.exists()) rightOut else rightRaw
            )
        } catch (e: Exception) {
            e.printStackTrace()
            null
        } finally {
            src.recycle()
        }
    }

    private fun saveJpeg(bmp: Bitmap, dest: File, quality: Int) {
        FileOutputStream(dest).buffered(64 * 1024).use { os ->
            bmp.compress(Bitmap.CompressFormat.JPEG, quality, os)
        }
    }
}
