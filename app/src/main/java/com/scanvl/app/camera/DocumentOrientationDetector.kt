package com.scanvl.app.camera

import android.graphics.Bitmap
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * U8 — TỰ ĐỘNG NHẬN DIỆN HƯỚNG CHỮ TÀI LIỆU (0° / 90° / 180° / 270°) SIÊU NHẸ (0 KB model, < 10 ms):
 * 1. Bước 1 (Ngang vs Dọc): Tính phương sai hình chiếu mực (Ink Projection Profile Variance) theo hàng và theo cột.
 *    Văn bản nằm ngang tạo chuỗi đỉnh-đáy rõ rệt theo hàng (`varRow >> varCol`); văn bản xoay ±90° tạo đỉnh-đáy theo cột.
 * 2. Bước 2 (Thuận vs Ngược 180°): Khi xác định được trục dòng chữ, đo bất đối xứng vùng trên/dưới của các dòng chữ
 *    (chữ hoa + dấu thanh tiếng Việt tập trung dày ở nửa trên dòng chữ hơn nét thõng dưới `g, p, q, y`) + kiểm tra lề tiêu đề.
 *    Chỉ đề xuất xoay khi độ chênh lệch vượt ngưỡng tin cậy để tránh xoay nhầm tài liệu bảng/hình ảnh.
 */
object DocumentOrientationDetector {

    data class OrientationResult(
        /** Góc cần xoay theo chiều kim đồng hồ (0, 90, 180, 270) để đưa tài liệu về đúng chiều đọc. */
        val suggestedRotationDeg: Int,
        val confidence: Float
    )

    fun detectBitmap(bitmap: Bitmap): OrientationResult {
        val maxDim = 320
        val w = bitmap.width
        val h = bitmap.height
        val scale = minOf(1f, maxDim.toFloat() / max(w, h).coerceAtLeast(1))
        val sw = (w * scale).roundToInt().coerceAtLeast(32)
        val sh = (h * scale).roundToInt().coerceAtLeast(32)
        val small = if (scale < 0.99f) Bitmap.createScaledBitmap(bitmap, sw, sh, true) else bitmap
        val argb = IntArray(sw * sh)
        small.getPixels(argb, 0, sw, 0, 0, sw, sh)
        if (small !== bitmap) small.recycle()
        return detectArgb(argb, sw, sh)
    }

    fun detectArgb(argb: IntArray, w: Int, h: Int): OrientationResult {
        if (w < 40 || h < 40) return OrientationResult(0, 0f)

        // Bỏ lề 12% xung quanh để tránh viền ảnh/bàn/gáy sách làm nhiễu hình chiếu
        val x0 = (w * 0.12f).roundToInt()
        val x1 = (w * 0.88f).roundToInt()
        val y0 = (h * 0.12f).roundToInt()
        val y1 = (h * 0.88f).roundToInt()
        val rw = (x1 - x0).coerceAtLeast(16)
        val rh = (y1 - y0).coerceAtLeast(16)

        // Tính ngưỡng mực đơn giản bằng phân vị sáng cục bộ (pixel tối hơn nền 35 mức = mực)
        val luma = IntArray(rw * rh)
        val hist = IntArray(256)
        for (y in 0 until rh) {
            val srcRow = (y0 + y) * w + x0
            val dstRow = y * rw
            for (x in 0 until rw) {
                val c = argb[srcRow + x]
                val l = (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) shr 8
                luma[dstRow + x] = l
                hist[l]++
            }
        }

        // Tìm phân vị 80% làm độ sáng giấy
        val total = rw * rh
        var acc = 0
        var paperL = 220
        val target = (total * 80) / 100
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= target) { paperL = v; break }
        }
        val inkThresh = (paperL - 36).coerceIn(40, 210)

        val ink = ByteArray(total)
        val rowProj = IntArray(rh)
        val colProj = IntArray(rw)
        var inkTotal = 0
        for (y in 0 until rh) {
            val rOff = y * rw
            for (x in 0 until rw) {
                if (luma[rOff + x] < inkThresh) {
                    ink[rOff + x] = 1
                    rowProj[y]++
                    colProj[x]++
                    inkTotal++
                }
            }
        }

        // Quá ít chữ (< 0.8% diện tích) hoặc toàn đen (> 55%) -> không đoán bừa
        val inkRatio = inkTotal.toFloat() / total
        if (inkRatio < 0.008f || inkRatio > 0.55f) return OrientationResult(0, 0f)

        // Tính năng lượng biến thiên bậc 1 (tổng |proj[i] - proj[i-1]| chuẩn hóa) -> cực nhạy với dòng chữ tuần hoàn!
        val rowScore = projectionLineScore(rowProj, rw)
        val colScore = projectionLineScore(colProj, rh)

        val ratio = rowScore / colScore.coerceAtLeast(1e-4f)
        if (ratio >= 1.38f) {
            // Dòng chữ nằm ngang -> kiểm tra thuận (0°) hay ngược (180°)
            val flipConf = checkUpsideDownHorizontal(ink, rowProj, rw, rh)
            return if (flipConf > 0.65f) {
                OrientationResult(180, flipConf)
            } else {
                OrientationResult(0, min(1f, (ratio - 1f) * 0.5f))
            }
        } else if (ratio <= 1f / 1.38f) {
            // Dòng chữ nằm dọc -> kiểm tra xoay +90° hay 270° (mặc định xoay +90° đưa đầu trang bên trái lên trên)
            val cwScore = checkVerticalDirection(ink, colProj, rw, rh)
            val rot = if (cwScore >= 0f) 90 else 270
            val conf = min(1f, ((1f / ratio) - 1f) * 0.5f)
            return OrientationResult(rot, conf)
        }

        return OrientationResult(0, 0f)
    }

    private fun projectionLineScore(proj: IntArray, crossLen: Int): Float {
        if (proj.size < 4) return 0f
        var diffSum = 0.0
        var mean = 0.0
        for (v in proj) mean += v
        mean /= proj.size
        var varSum = 0.0
        for (i in proj.indices) {
            val dv = proj[i] - mean
            varSum += dv * dv
            if (i > 0) diffSum += kotlin.math.abs(proj[i] - proj[i - 1])
        }
        val norm = crossLen.toDouble().coerceAtLeast(1.0)
        val std = kotlin.math.sqrt(varSum / proj.size) / norm
        val grad = (diffSum / proj.size) / norm
        return (std * 0.65 + grad * 0.35).toFloat()
    }

    /**
     * Trả về độ tin cậy [0..1] rằng trang ngang đang bị LỘN NGƯỢC 180°:
     * - Trong chữ viết Latin/Việt xuôi chiều (0°), phần thân x-height + đường chân chữ (baseline) tập trung dày đặc
     *   ở nửa dưới dòng chữ, còn vùng đỉnh (ascender + dấu) thưa hơn -> dòng xuôi chiều có `botSum > topSum`.
     * - Khi trang bị lộn ngược 180°, mật độ đảo ngược (`topSum > botSum` trên đại đa số dòng).
     * - Đồng thời kết hợp kiểm tra phân bố tiêu đề (nếu 25% đầu trang giàu nội dung hơn 25% cuối trang thì giữ 0° an toàn).
     */
    private fun checkUpsideDownHorizontal(ink: ByteArray, rowProj: IntArray, rw: Int, rh: Int): Float {
        // Nếu vùng đầu trang (25% trên) có mật độ mực/tiêu đề cao hơn rõ rệt so với cuối trang -> rất khó là trang lộn ngược
        val quarter = max(1, rh / 4)
        var headInk = 0L
        var tailInk = 0L
        for (y in 0 until quarter) headInk += rowProj[y]
        for (y in rh - quarter until rh) tailInk += rowProj[y]
        if (headInk > tailInk * 1.25f) return 0f

        val minRowInk = max(3, (rw * 0.025f).roundToInt())
        var topHeavyLines = 0
        var botHeavyLines = 0

        var y = 0
        while (y < rh) {
            if (rowProj[y] < minRowInk) { y++; continue }
            val startY = y
            while (y < rh && rowProj[y] >= minRowInk) y++
            val endY = y - 1
            val lineH = endY - startY + 1
            // Chỉ xét dòng chữ thật (cao 6..24 px trên ảnh 320px), bỏ qua băng tiêu đề lớn hoặc kẻ bảng 1-2px
            if (lineH in 6..24) {
                val band = max(1, lineH / 3)
                var topSum = 0
                var botSum = 0
                for (k in 0 until band) {
                    topSum += rowProj[startY + k]
                    botSum += rowProj[endY - k]
                }
                if (topSum > botSum * 1.18f) topHeavyLines++
                else if (botSum > topSum * 1.18f) botHeavyLines++
            }
        }

        val total = topHeavyLines + botHeavyLines
        if (total < 8) return 0f
        val upsideDownRatio = topHeavyLines.toFloat() / total.toFloat()
        return if (upsideDownRatio >= 0.80f) upsideDownRatio else 0f
    }

    private fun checkVerticalDirection(ink: ByteArray, colProj: IntArray, rw: Int, rh: Int): Float {
        val minColInk = max(3, (rh * 0.025f).roundToInt())
        var leftHeavy = 0
        var rightHeavy = 0
        var x = 0
        while (x < rw) {
            if (colProj[x] < minColInk) { x++; continue }
            val sx = x
            while (x < rw && colProj[x] >= minColInk) x++
            val ex = x - 1
            val lineW = ex - sx + 1
            if (lineW in 5..26) {
                val band = max(1, lineW / 3)
                var lSum = 0; var rSum = 0
                for (k in 0 until band) {
                    lSum += colProj[sx + k]
                    rSum += colProj[ex - k]
                }
                if (lSum > rSum * 1.12f) leftHeavy++
                else if (rSum > lSum * 1.12f) rightHeavy++
            }
        }
        // Khi đỉnh dòng chữ nằm bên trái -> xoay +90° (clockwise) sẽ đưa đỉnh lên trên!
        return (leftHeavy - rightHeavy).toFloat()
    }
}
