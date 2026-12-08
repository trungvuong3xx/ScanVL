package com.scanvl.app.pdf

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import com.scanvl.app.data.ExportQuality
import java.io.File
import java.io.FileOutputStream
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Xuất Ảnh dài (Long Image — nối tất cả các trang tài liệu thành 1 ảnh dọc duy nhất):
 * - Cực kỳ tiện khi gửi nhanh 2–8 trang qua Zalo/Messenger để người nhận cuộn đọc ngay không cần tải PDF.
 * - Tự động giới hạn chiều rộng & tổng chiều cao an toàn chống OOM (≤ 1200–1440px rộng, ≤ 18.000px cao).
 * - Giải mã từng trang lần lượt 1 ảnh/lần rồi recycle ngay lập tức -> RAM luôn rất thấp.
 */
object LongImageExporter {

    data class PageSource(val file: File, val rotation: Int)

    private const val MAX_TOTAL_HEIGHT_PX = 18_000
    private const val PAGE_GAP_PX = 14

    fun exportLongImage(
        output: File,
        pages: List<PageSource>,
        quality: ExportQuality
    ): File? {
        val valid = pages.filter { it.file.exists() }
        if (valid.isEmpty()) return null

        // 1. Đọc kích thước tất cả các trang chỉ qua header (0 decode bitmap!)
        val targetW = when (quality) {
            ExportQuality.SMALL -> 1080
            ExportQuality.BALANCED -> 1280
            ExportQuality.HIGH -> 1440
        }

        data class PageLayout(val src: PageSource, val origW: Int, val origH: Int, val drawH: Int)

        val layouts = ArrayList<PageLayout>(valid.size)
        var totalRawH = 0
        for (p in valid) {
            val info = JpegInfo.read(p.file) ?: continue
            val rot = ((p.rotation % 360) + 360) % 360
            val w = if (rot == 90 || rot == 270) info.height else info.width
            val h = if (rot == 90 || rot == 270) info.width else info.height
            if (w <= 0 || h <= 0) continue
            val dh = ((h.toLong() * targetW) / w).toInt().coerceAtLeast(100)
            layouts.add(PageLayout(p, w, h, dh))
            totalRawH += dh
        }
        if (layouts.isEmpty()) return null

        val gapsTotal = PAGE_GAP_PX * (layouts.size - 1)
        val scaleDown = if (totalRawH + gapsTotal > MAX_TOTAL_HEIGHT_PX) {
            (MAX_TOTAL_HEIGHT_PX - gapsTotal).toFloat() / totalRawH.coerceAtLeast(1)
        } else 1f

        val finalW = (targetW * scaleDown).roundToInt().coerceAtLeast(480)
        val finalHeights = layouts.map { (it.drawH * scaleDown).roundToInt().coerceAtLeast(80) }
        val finalH = finalHeights.sum() + PAGE_GAP_PX * (layouts.size - 1)

        val outBitmap = try {
            Bitmap.createBitmap(finalW, finalH, Bitmap.Config.ARGB_8888)
        } catch (_: OutOfMemoryError) {
            return null
        }

        try {
            val canvas = Canvas(outBitmap)
            canvas.drawColor(Color.rgb(236, 238, 242)) // khe phân cách xám dịu giữa các trang
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

            var curY = 0
            layouts.forEachIndexed { idx, layout ->
                val dh = finalHeights[idx]
                val pageBmp = decodeRotatedBounded(layout.src.file, layout.src.rotation, maxOf(finalW, dh))
                if (pageBmp != null) {
                    canvas.drawBitmap(pageBmp, null, RectF(0f, curY.toFloat(), finalW.toFloat(), (curY + dh).toFloat()), paint)
                    pageBmp.recycle()
                }
                curY += dh + PAGE_GAP_PX
            }

            FileOutputStream(output).buffered(64 * 1024).use { os ->
                outBitmap.compress(Bitmap.CompressFormat.JPEG, quality.jpegQuality, os)
            }
            return if (output.exists() && output.length() > 0L) output else null
        } catch (e: Exception) {
            e.printStackTrace()
            return null
        } finally {
            outBitmap.recycle()
        }
    }

    private fun decodeRotatedBounded(file: File, rotation: Int, maxEdge: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        val rw = bounds.outWidth
        val rh = bounds.outHeight
        if (rw <= 0 || rh <= 0) return null
        val longEdge = maxOf(rw, rh)
        var sample = 1
        while (longEdge / (sample * 2) >= maxEdge) sample *= 2
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val decoded = BitmapFactory.decodeFile(file.absolutePath, opts) ?: return null
        val rot = ((rotation % 360) + 360) % 360
        if (rot == 0) return decoded
        val rotated = Bitmap.createBitmap(
            decoded, 0, 0, decoded.width, decoded.height,
            Matrix().apply { postRotate(rot.toFloat()) }, true
        )
        if (rotated !== decoded) decoded.recycle()
        return rotated
    }
}
