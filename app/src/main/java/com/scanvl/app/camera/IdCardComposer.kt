package com.scanvl.app.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import com.scanvl.app.data.DocumentFilter
import java.io.File
import java.io.FileOutputStream
import kotlin.math.roundToInt

/**
 * Chế độ quét CCCD / CMND / Thẻ 2 mặt tự ghép chuẩn khổ A4 (tỉ lệ kích thước thật 85,6 × 54,0 mm khi in A4!):
 * - Tự cắt phẳng từng mặt bằng DocAligner + PerspectiveRectifier.
 * - Tự xoay ngang chuẩn thẻ (width > height) cho cả Mặt trước & Mặt sau.
 * - Áp bộ lọc dịu (`LIGHTEN` mặc định) giữ tự nhiên ảnh chân dung, màu nền thẻ và mã QR/chip.
 * - Ghép 2 mặt căn giữa cân đối trên trang A4 trắng chuẩn (`1654 × 2339 px` @ 200 DPI) sẵn sàng in/gửi Zalo.
 */
object IdCardComposer {

    // A4 @ 200 DPI: 210mm x 297mm -> 1654 x 2339 px
    private const val A4_W = 1654
    private const val A4_H = 2339

    // Thẻ ISO/IEC 7810 ID-1 (CCCD Việt Nam / thẻ ngân hàng / bằng lái): 85.6mm x 54.0mm
    // Chiếm tỉ lệ 85.6 / 210 = 0.4076 bề rộng A4 -> phóng nhẹ 1.15x (~98mm x 62mm) để đọc cực rõ & vẫn rất cân đối trên A4!
    private const val CARD_W_PX = 860f
    private const val CARD_H_PX = 542f

    /**
     * Cắt phẳng 1 mặt thẻ từ ảnh chụp thô [rawFile], tự xoay ngang chuẩn thẻ.
     */
    fun extractCardSide(rawFile: File, filter: DocumentFilter = DocumentFilter.LIGHTEN): Bitmap? {
        val (src, _) = DocumentCropper.decodeBoundedBitmap(rawFile, maxEdge = 1800)
        if (src == null) return null
        return try {
            val corners = DocumentCropper.detectCornersOnBitmap(src)
            val cropped = if (corners.isDetected && !corners.isFullFrame()) {
                PerspectiveRectifier.warpBitmap(src, corners, maxOutputEdge = 1200).first
            } else {
                // Nếu không bắt được viền thẻ -> cắt theo khung ngắm 80% trung tâm tỉ lệ 1.585:1
                val w = src.width
                val h = src.height
                val cropW = (w * 0.84f).roundToInt().coerceAtLeast(64)
                val cropH = (cropW / 1.585f).roundToInt().coerceIn(64, h)
                val x0 = ((w - cropW) / 2).coerceIn(0, w - 1)
                val y0 = ((h - cropH) / 2).coerceIn(0, h - 1)
                Bitmap.createBitmap(src, x0, y0, cropW.coerceAtMost(w - x0), cropH.coerceAtMost(h - y0))
            }

            val landscape = if (cropped.height > cropped.width) {
                val rot = Bitmap.createBitmap(
                    cropped, 0, 0, cropped.width, cropped.height,
                    Matrix().apply { postRotate(90f) }, true
                )
                if (rot !== cropped) cropped.recycle()
                rot
            } else {
                cropped
            }

            if (filter != DocumentFilter.ORIGINAL) {
                val enh = DocumentEnhancer.enhanceBitmap(landscape, filter)
                if (enh !== landscape) landscape.recycle()
                enh
            } else {
                landscape
            }
        } finally {
            src.recycle()
        }
    }

    /**
     * Ghép ảnh Mặt trước + Mặt sau thành 1 trang A4 trắng chuẩn, lưu ra [outFile].
     */
    fun composeTwoSidesOnA4(
        frontRaw: File,
        backRaw: File,
        outFile: File,
        filter: DocumentFilter = DocumentFilter.LIGHTEN
    ): Boolean {
        val front = extractCardSide(frontRaw, filter) ?: return false
        val back = extractCardSide(backRaw, filter)
        if (back == null) {
            front.recycle()
            return false
        }

        val canvasBmp = Bitmap.createBitmap(A4_W, A4_H, Bitmap.Config.ARGB_8888)
        return try {
            val canvas = Canvas(canvasBmp)
            canvas.drawColor(Color.WHITE)
            val imgPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                color = Color.rgb(210, 214, 222)
                strokeWidth = 2.5f
            }

            val left = (A4_W - CARD_W_PX) * 0.5f
            val gap = 160f
            val totalH = CARD_H_PX * 2f + gap
            val topFront = (A4_H - totalH) * 0.44f
            val topBack = topFront + CARD_H_PX + gap

            val frontRect = fitCardInside(front.width, front.height, left, topFront, CARD_W_PX, CARD_H_PX)
            val backRect = fitCardInside(back.width, back.height, left, topBack, CARD_W_PX, CARD_H_PX)

            canvas.drawBitmap(front, null, frontRect, imgPaint)
            canvas.drawRoundRect(frontRect, 14f, 14f, borderPaint)

            canvas.drawBitmap(back, null, backRect, imgPaint)
            canvas.drawRoundRect(backRect, 14f, 14f, borderPaint)

            val tmp = File(outFile.parentFile, outFile.name + ".tmp")
            val ok = FileOutputStream(tmp).buffered(64 * 1024).use { os ->
                canvasBmp.compress(Bitmap.CompressFormat.JPEG, 90, os)
            }
            if (ok) {
                if (outFile.exists()) outFile.delete()
                if (!tmp.renameTo(outFile)) tmp.copyTo(outFile, overwrite = true)
                tmp.delete()
                true
            } else {
                tmp.delete()
                false
            }
        } catch (e: Exception) {
            e.printStackTrace()
            false
        } finally {
            front.recycle()
            back.recycle()
            canvasBmp.recycle()
        }
    }

    private fun fitCardInside(srcW: Int, srcH: Int, boxX: Float, boxY: Float, boxW: Float, boxH: Float): RectF {
        val aspect = srcW.toFloat() / srcH.coerceAtLeast(1).toFloat()
        val dw: Float
        val dh: Float
        if (boxW / boxH > aspect) {
            dh = boxH
            dw = boxH * aspect
        } else {
            dw = boxW
            dh = boxW / aspect
        }
        val ox = boxX + (boxW - dw) * 0.5f
        val oy = boxY + (boxH - dh) * 0.5f
        return RectF(ox, oy, ox + dw, oy + dh)
    }
}
