package com.scanvl.app.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import com.scanvl.app.data.MarkupStroke
import com.scanvl.app.data.MarkupTool
import com.scanvl.app.data.SignaturePlacement
import com.scanvl.app.data.WatermarkSpec
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Bộ dựng lớp phủ KHÔNG PHÁ HỦY (Smart Erase Inpainting, Highlight, Pen, Redact Box, Chữ ký điện tử, Watermark):
 * - Thứ tự lớp chuẩn:
 *   1. Smart Erase (`MarkupTool.ERASE`) chạy Push-Pull Inpainting C++ trước/sau lọc để lấp nền giấy sạch tuyệt đối.
 *   2. Highlight (`MULTIPLY` blend giữ rõ nét chữ bên dưới!), Pen, và Redact Box (che thông tin nhạy cảm).
 *   3. Chữ ký điện tử PNG trong suốt (kéo thả, phóng to, xoay góc tùy ý).
 *   4. Dấu chìm bảo mật (Watermark phủ chéo toàn trang hoặc 1 dòng giữa trang).
 */
object PageAnnotationRenderer {

    /**
     * Áp các nét Tẩy thông minh (`MarkupTool.ERASE`) trực tiếp lên [bitmap] bằng Multi-Scale Push-Pull Inpainting C++.
     */
    fun applySmartEraseStrokes(bitmap: Bitmap, markups: List<MarkupStroke>): Bitmap {
        val erases = markups.filter { it.tool == MarkupTool.ERASE && it.points.isNotEmpty() }
        if (erases.isEmpty()) return bitmap

        val w = bitmap.width
        val h = bitmap.height
        val maskScale = min(1f, 640f / max(w, h).coerceAtLeast(1))
        val mw = (w * maskScale).roundToInt().coerceAtLeast(32)
        val mh = (h * maskScale).roundToInt().coerceAtLeast(32)

        val maskBmp = Bitmap.createBitmap(mw, mh, Bitmap.Config.ALPHA_8)
        val canvas = Canvas(maskBmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = Color.WHITE
        }

        val minDim = min(mw, mh).toFloat()
        for (stroke in erases) {
            paint.strokeWidth = (stroke.widthNorm * minDim).coerceAtLeast(4f)
            if (stroke.points.size == 1) {
                val p = stroke.points[0]
                paint.style = Paint.Style.FILL
                canvas.drawCircle(p.x * mw, p.y * mh, paint.strokeWidth * 0.5f, paint)
                paint.style = Paint.Style.STROKE
            } else {
                val path = Path()
                path.moveTo(stroke.points[0].x * mw, stroke.points[0].y * mh)
                for (i in 1 until stroke.points.size) {
                    val prev = stroke.points[i - 1]
                    val cur = stroke.points[i]
                    val mx = (prev.x + cur.x) * 0.5f * mw
                    val my = (prev.y + cur.y) * 0.5f * mh
                    path.quadTo(prev.x * mw, prev.y * mh, mx, my)
                }
                val last = stroke.points.last()
                path.lineTo(last.x * mw, last.y * mh)
                canvas.drawPath(path, paint)
            }
        }

        // Trích mặt nạ alpha -> ByteArray (giữ biên mềm 1..255 giúp ghép nền cực tự nhiên)
        val alphaBuf = java.nio.ByteBuffer.allocate(mw * mh)
        maskBmp.copyPixelsToBuffer(alphaBuf)
        maskBmp.recycle()

        return DocumentEnhancer.inpaintMaskBitmap(bitmap, alphaBuf.array(), mw, mh)
    }

    /**
     * Vẽ toàn bộ chú thích (Highlight, Pen, Redact), Chữ ký điện tử và Dấu chìm (Watermark) lên [bitmap].
     */
    fun applyOverlaysInPlace(
        bitmap: Bitmap,
        markups: List<MarkupStroke>,
        signatures: List<SignaturePlacement>,
        watermark: WatermarkSpec?,
        signatureDir: File?
    ): Bitmap {
        val visibleMarkups = markups.filter { it.tool != MarkupTool.ERASE && it.points.isNotEmpty() }
        if (visibleMarkups.isEmpty() && signatures.isEmpty() && (watermark == null || watermark.text.isBlank())) {
            return bitmap
        }

        val target = if (bitmap.isMutable && bitmap.config == Bitmap.Config.ARGB_8888) {
            bitmap
        } else {
            bitmap.copy(Bitmap.Config.ARGB_8888, true)
        }
        val canvas = Canvas(target)
        val w = target.width.toFloat()
        val h = target.height.toFloat()
        val minDim = min(w, h)

        // 1. Highlight (Multiply blend -> chữ đen bên dưới vẫn rõ 100%), Pen, và Redact Box
        for (stroke in visibleMarkups) {
            when (stroke.tool) {
                MarkupTool.HIGHLIGHT -> {
                    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeCap = Paint.Cap.SQUARE
                        strokeJoin = Paint.Join.ROUND
                        color = stroke.colorArgb
                        alpha = 115
                        strokeWidth = (stroke.widthNorm * minDim).coerceAtLeast(10f)
                        xfermode = PorterDuffXfermode(PorterDuff.Mode.MULTIPLY)
                    }
                    drawSmoothPath(canvas, stroke.points, w, h, p)
                }
                MarkupTool.PEN -> {
                    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        style = Paint.Style.STROKE
                        strokeCap = Paint.Cap.ROUND
                        strokeJoin = Paint.Join.ROUND
                        color = stroke.colorArgb
                        strokeWidth = (stroke.widthNorm * minDim).coerceAtLeast(3f)
                    }
                    drawSmoothPath(canvas, stroke.points, w, h, p)
                }
                MarkupTool.REDACT_BOX -> {
                    if (stroke.points.size >= 2) {
                        val a = stroke.points.first()
                        val b = stroke.points.last()
                        val rect = RectF(
                            min(a.x, b.x) * w,
                            min(a.y, b.y) * h,
                            max(a.x, b.x) * w,
                            max(a.y, b.y) * h
                        )
                        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            style = Paint.Style.FILL
                            color = stroke.colorArgb
                        }
                        canvas.drawRoundRect(rect, minDim * 0.006f, minDim * 0.006f, p)
                    }
                }
                MarkupTool.ERASE -> Unit
            }
        }

        // 2. Chữ ký điện tử PNG trong suốt
        if (signatures.isNotEmpty() && signatureDir != null) {
            val sigPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
            for (sig in signatures) {
                val f = File(signatureDir, sig.signatureFileName)
                if (!f.exists()) continue
                val bmp = BitmapFactory.decodeFile(f.absolutePath) ?: continue
                try {
                    val drawW = (sig.widthNorm.coerceIn(0.08f, 0.85f) * w)
                    val aspect = bmp.height.toFloat() / bmp.width.coerceAtLeast(1).toFloat()
                    val drawH = drawW * aspect
                    val cx = sig.cxNorm * w
                    val cy = sig.cyNorm * h
                    canvas.save()
                    canvas.translate(cx, cy)
                    canvas.rotate(sig.rotationDeg)
                    val dst = RectF(-drawW * 0.5f, -drawH * 0.5f, drawW * 0.5f, drawH * 0.5f)
                    canvas.drawBitmap(bmp, null, dst, sigPaint)
                    canvas.restore()
                } finally {
                    bmp.recycle()
                }
            }
        }

        // 3. Dấu chìm bảo mật (Watermark)
        if (watermark != null && watermark.text.isNotBlank()) {
            drawWatermark(canvas, w, h, watermark)
        }

        return target
    }

    private fun drawSmoothPath(canvas: Canvas, pts: List<NormPoint>, w: Float, h: Float, paint: Paint) {
        if (pts.isEmpty()) return
        if (pts.size == 1) {
            val fill = Paint(paint).apply { style = Paint.Style.FILL }
            canvas.drawCircle(pts[0].x * w, pts[0].y * h, paint.strokeWidth * 0.5f, fill)
            return
        }
        val path = Path()
        path.moveTo(pts[0].x * w, pts[0].y * h)
        for (i in 1 until pts.size) {
            val prev = pts[i - 1]
            val cur = pts[i]
            val mx = (prev.x + cur.x) * 0.5f * w
            val my = (prev.y + cur.y) * 0.5f * h
            path.quadTo(prev.x * w, prev.y * h, mx, my)
        }
        path.lineTo(pts.last().x * w, pts.last().y * h)
        canvas.drawPath(path, paint)
    }

    private fun drawWatermark(canvas: Canvas, w: Float, h: Float, spec: WatermarkSpec) {
        val text = spec.text.trim()
        val minDim = min(w, h)
        val textSize = if (spec.tiled) (minDim * 0.044f).coerceIn(22f, 96f) else (minDim * 0.072f).coerceIn(32f, 140f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = spec.colorArgb
            alpha = (spec.alpha.coerceIn(0.06f, 0.75f) * 255f).roundToInt()
            this.textSize = textSize
            isFakeBoldText = true
            textAlign = Paint.Align.CENTER
        }

        canvas.save()
        if (spec.tiled) {
            canvas.rotate(-32f, w * 0.5f, h * 0.5f)
            val textW = paint.measureText(text).coerceAtLeast(minDim * 0.25f)
            val stepX = textW + minDim * 0.16f
            val stepY = textSize * 4.2f
            val diag = hypot(w, h)
            var y = -diag * 0.35f
            var rowIdx = 0
            while (y < diag * 1.35f) {
                var x = -diag * 0.35f + (if (rowIdx % 2 == 1) stepX * 0.5f else 0f)
                while (x < diag * 1.35f) {
                    canvas.drawText(text, x, y, paint)
                    x += stepX
                }
                y += stepY
                rowIdx++
            }
        } else {
            canvas.rotate(-28f, w * 0.5f, h * 0.5f)
            canvas.drawText(text, w * 0.5f, h * 0.52f, paint)
        }
        canvas.restore()
    }

    /**
     * Tách nền trắng tự động cho ảnh chụp chữ ký trên giấy -> PNG trong suốt sắc nét + cắt gọn khung bao.
     */
    fun extractTransparentSignature(source: Bitmap, inkTintArgb: Int? = null): Bitmap? {
        val maxDim = 900
        val scale = min(1f, maxDim.toFloat() / max(source.width, source.height).coerceAtLeast(1))
        val w = (source.width * scale).roundToInt().coerceAtLeast(32)
        val h = (source.height * scale).roundToInt().coerceAtLeast(32)
        val work = if (scale < 0.99f) Bitmap.createScaledBitmap(source, w, h, true) else source.copy(Bitmap.Config.ARGB_8888, true)
        val px = IntArray(w * h)
        work.getPixels(px, 0, w, 0, 0, w, h)
        if (work !== source) work.recycle()

        // Tìm phân vị 80% độ sáng làm màu nền giấy
        val hist = IntArray(256)
        for (c in px) {
            val lum = (77 * ((c shr 16) and 0xFF) + 150 * ((c shr 8) and 0xFF) + 29 * (c and 0xFF)) shr 8
            hist[lum]++
        }
        var acc = 0
        var paperL = 225
        val target = (px.size * 78) / 100
        for (v in 0..255) {
            acc += hist[v]
            if (acc >= target) { paperL = v; break }
        }
        val cutHi = (paperL - 22).coerceIn(90, 235)
        val cutLo = (cutHi - 65).coerceIn(20, cutHi - 12)

        var minX = w; var minY = h; var maxX = -1; var maxY = -1
        val out = IntArray(w * h)
        val tintR = inkTintArgb?.let { (it shr 16) and 0xFF }
        val tintG = inkTintArgb?.let { (it shr 8) and 0xFF }
        val tintB = inkTintArgb?.let { it and 0xFF }

        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val c = px[row + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = (77 * r + 150 * g + 29 * b) shr 8
                val sat = max(r, max(g, b)) - min(r, min(g, b))
                // Điểm mực: tối hơn nền giấy rõ rệt HOẶC có sắc độ mực xanh/đỏ rõ
                val darkness = (cutHi - lum) + (if (sat > 35) sat / 2 else 0)
                if (darkness <= 0) {
                    out[row + x] = 0
                } else {
                    val alpha = ((darkness * 255f) / max(1, cutHi - cutLo)).roundToInt().coerceIn(0, 255)
                    if (alpha < 24) {
                        out[row + x] = 0
                    } else {
                        val rr = tintR ?: (r * 0.72f).roundToInt().coerceIn(0, 255)
                        val gg = tintG ?: (g * 0.72f).roundToInt().coerceIn(0, 255)
                        val bb = tintB ?: (b * 0.72f).roundToInt().coerceIn(0, 255)
                        out[row + x] = (alpha shl 24) or (rr shl 16) or (gg shl 8) or bb
                        if (x < minX) minX = x; if (x > maxX) maxX = x
                        if (y < minY) minY = y; if (y > maxY) maxY = y
                    }
                }
            }
        }
        if (maxX <= minX || maxY <= minY) return null

        val pad = 14
        val cx0 = max(0, minX - pad); val cy0 = max(0, minY - pad)
        val cx1 = min(w - 1, maxX + pad); val cy1 = min(h - 1, maxY + pad)
        val cw = cx1 - cx0 + 1; val ch = cy1 - cy0 + 1
        val cropped = IntArray(cw * ch)
        for (y in 0 until ch) {
            System.arraycopy(out, (cy0 + y) * w + cx0, cropped, y * cw, cw)
        }
        return Bitmap.createBitmap(cropped, cw, ch, Bitmap.Config.ARGB_8888)
    }

    /**
     * Render nét vẽ tay chữ ký từ màn hình ký tên -> PNG trong suốt tự cắt gọn khung.
     */
    fun renderHandwrittenSignaturePng(
        strokes: List<List<NormPoint>>,
        colorArgb: Int,
        strokeWidthPx: Float = 10f,
        canvasW: Int = 900,
        canvasH: Int = 420
    ): Bitmap? {
        val valid = strokes.filter { it.isNotEmpty() }
        if (valid.isEmpty()) return null
        val bmp = Bitmap.createBitmap(canvasW, canvasH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = colorArgb
            strokeWidth = strokeWidthPx
        }
        for (s in valid) {
            drawSmoothPath(canvas, s, canvasW.toFloat(), canvasH.toFloat(), paint)
        }

        // Cắt sát khung bao chữ ký để kéo thả chính xác
        val px = IntArray(canvasW * canvasH)
        bmp.getPixels(px, 0, canvasW, 0, 0, canvasW, canvasH)
        var minX = canvasW; var minY = canvasH; var maxX = -1; var maxY = -1
        for (y in 0 until canvasH) {
            val row = y * canvasW
            for (x in 0 until canvasW) {
                if ((px[row + x] ushr 24) > 10) {
                    if (x < minX) minX = x; if (x > maxX) maxX = x
                    if (y < minY) minY = y; if (y > maxY) maxY = y
                }
            }
        }
        if (maxX <= minX || maxY <= minY) { bmp.recycle(); return null }
        val pad = 16
        val x0 = max(0, minX - pad); val y0 = max(0, minY - pad)
        val x1 = min(canvasW - 1, maxX + pad); val y1 = min(canvasH - 1, maxY + pad)
        val trimmed = Bitmap.createBitmap(bmp, x0, y0, x1 - x0 + 1, y1 - y0 + 1)
        bmp.recycle()
        return trimmed
    }
}
