package com.scanvl.app.camera

import android.graphics.Bitmap
import com.scanvl.app.data.DocumentFilter
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Bộ nâng cao chất lượng ảnh tài liệu đầu ra chuyên nghiệp (4 chế độ chuẩn):
 * - Sử dụng Background Illumination Surface Normalization (ước lượng bề mặt chiếu sáng cục bộ trên lưới ~1/16
 *   bằng Separable Morphological Closing + 2-pass Box Blur rồi nội suy song tuyến ngược về kích thước gốc)
 *   -> khử sạch bóng đổ bàn tay, ánh đèn vàng văn phòng và tối 4 góc (vignetting) mà KHÔNG làm mất màu con dấu/chữ ký.
 * - Tích hợp 4 chế độ:
 *   1. [DocumentFilter.ORIGINAL]:  Giữ màu sắc ảnh gốc sau khi nắn phẳng.
 *   2. [DocumentFilter.DOCUMENT]:  Khử bóng + cân bằng trắng mềm + S-curve làm rõ chữ + Edge-aware Unsharp Mask nhẹ (không halo).
 *   3. [DocumentFilter.GRAYSCALE]: Khử bóng + thang xám Rec.709 mượt mà, giữ sắc độ ảnh/con dấu.
 *   4. [DocumentFilter.BW]:        Khử bóng + Soft Adaptive Threshold giữ nét chữ mảnh anti-aliasing, nền trắng tinh tuyệt đối.
 */
object DocumentEnhancer {

    /**
     * Nâng cao chất lượng trực tiếp trên mảng ARGB [pixels] (chạy được cả Android lẫn JVM Unit Test).
     */
    fun enhanceArgbInPlace(pixels: IntArray, width: Int, height: Int, filter: DocumentFilter) {
        if (filter == DocumentFilter.ORIGINAL || width <= 4 || height <= 4) return

        // 1. Ước lượng bản đồ chiếu sáng nền Bg(x, y) ở độ phân giải thu nhỏ ~160px
        val bgMaxDim = 160
        val scale = bgMaxDim.toFloat() / max(width, height)
        val bw = (width * scale).roundToInt().coerceIn(16, bgMaxDim)
        val bh = (height * scale).roundToInt().coerceIn(16, bgMaxDim)
        val bgSize = bw * bh

        val bgR = FloatArray(bgSize)
        val bgG = FloatArray(bgSize)
        val bgB = FloatArray(bgSize)

        // Lấy mẫu sáng đại diện theo ô (max nhẹ trong mỗi ô để bỏ qua chữ đen ngay từ bước thu nhỏ)
        for (by in 0 until bh) {
            val sy0 = (by * height) / bh
            val sy1 = min(height - 1, ((by + 1) * height) / bh)
            val syMid = (sy0 + sy1) shr 1
            for (bx in 0 until bw) {
                val sx0 = (bx * width) / bw
                val sx1 = min(width - 1, ((bx + 1) * width) / bw)
                val sxMid = (sx0 + sx1) shr 1

                var bestR = 0; var bestG = 0; var bestB = 0; var bestLum = -1
                val pts = intArrayOf(
                    syMid * width + sxMid,
                    sy0 * width + sx0,
                    sy0 * width + sx1,
                    sy1 * width + sx0,
                    sy1 * width + sx1
                )
                for (p in pts) {
                    val c = pixels[p]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val lum = (77 * r + 150 * g + 29 * b) shr 8
                    if (lum > bestLum) {
                        bestLum = lum; bestR = r; bestG = g; bestB = b
                    }
                }
                val idx = by * bw + bx
                bgR[idx] = bestR.toFloat()
                bgG[idx] = bestG.toFloat()
                bgB[idx] = bestB.toFloat()
            }
        }

        val tmp = FloatArray(bgSize)
        // True Morphological Closing (Dilate -> Erode cùng bán kính 2):
        // - Dilate xóa sạch nét chữ đậm, thanh kẻ, con dấu
        // - Erode kéo đường ranh bóng đổ về ĐÚNG vị trí pixel gốc (triệt tiêu hoàn toàn vệt quầng tối dọc mép bóng đổ!)
        dilateSeparable(bgR, tmp, bw, bh, 2)
        erodeSeparable(bgR, tmp, bw, bh, 2)
        dilateSeparable(bgG, tmp, bw, bh, 2)
        erodeSeparable(bgG, tmp, bw, bh, 2)
        dilateSeparable(bgB, tmp, bw, bh, 2)
        erodeSeparable(bgB, tmp, bw, bh, 2)
        // Làm mượt nhẹ 3x3 (radius 1) để khử nhiễu lượng tử lưới mà không làm lem mép bóng đổ
        boxBlurSeparable(bgR, tmp, bw, bh, 1)
        boxBlurSeparable(bgG, tmp, bw, bh, 1)
        boxBlurSeparable(bgB, tmp, bw, bh, 1)

        val invScaleX = (bw - 1).toFloat() / (width - 1).coerceAtLeast(1)
        val invScaleY = (bh - 1).toFloat() / (height - 1).coerceAtLeast(1)

        when (filter) {
            DocumentFilter.DOCUMENT -> {
                applyDocumentMode(pixels, width, height, bgR, bgG, bgB, bw, bh, invScaleX, invScaleY)
            }
            DocumentFilter.GRAYSCALE -> {
                applyGrayscaleMode(pixels, width, height, bgR, bgG, bgB, bw, bh, invScaleX, invScaleY)
            }
            DocumentFilter.BW -> {
                applyBlackWhiteMode(pixels, width, height, bgR, bgG, bgB, bw, bh, invScaleX, invScaleY)
            }
            DocumentFilter.ORIGINAL -> Unit
        }
    }

    /**
     * Nâng cao chất lượng trực tiếp trên Android [Bitmap] (tái sử dụng nếu mutable để tránh cấp phát thừa).
     */
    fun enhanceBitmap(source: Bitmap, filter: DocumentFilter): Bitmap {
        if (filter == DocumentFilter.ORIGINAL) return source
        val w = source.width
        val h = source.height
        val target = if (source.isMutable && source.config == Bitmap.Config.ARGB_8888) {
            source
        } else {
            source.copy(Bitmap.Config.ARGB_8888, true)
        }
        val pixels = IntArray(w * h)
        target.getPixels(pixels, 0, w, 0, 0, w, h)
        enhanceArgbInPlace(pixels, w, h, filter)
        target.setPixels(pixels, 0, w, 0, 0, w, h)
        return target
    }

    private fun applyDocumentMode(
        pixels: IntArray,
        w: Int,
        h: Int,
        bgR: FloatArray,
        bgG: FloatArray,
        bgB: FloatArray,
        bw: Int,
        bh: Int,
        invScaleX: Float,
        invScaleY: Float
    ) {
        // Bảng tra S-curve mềm: đẩy nền > 232 lên trắng sạch, giữ chi tiết hình màu & làm đậm nét chữ
        val lut = IntArray(256) { v ->
            when {
                v >= 234 -> 255
                v <= 18 -> (v * 0.65f).roundToInt()
                else -> {
                    val t = (v - 18f) / (234f - 18f)
                    // Contrast nhẹ nhàng giữ tự nhiên màu sắc
                    val curved = if (t < 0.5f) {
                        0.5f * Math.pow((2f * t).toDouble(), 1.15).toFloat()
                    } else {
                        1f - 0.5f * Math.pow((2f * (1f - t)).toDouble(), 1.25).toFloat()
                    }
                    (curved * 255f).roundToInt().coerceIn(0, 255)
                }
            }
        }

        // Bước 1: Illumination Normalization (khử bóng + cân bằng trắng + trị tối 4 góc)
        var idx = 0
        for (y in 0 until h) {
            val fy = y * invScaleY
            val y0 = fy.toInt()
            val y1 = min(y0 + 1, bh - 1)
            val wy = fy - y0
            val r0 = y0 * bw
            val r1 = y1 * bw

            for (x in 0 until w) {
                val fx = x * invScaleX
                val x0 = fx.toInt()
                val x1 = min(x0 + 1, bw - 1)
                val wx = fx - x0

                val w00 = (1f - wx) * (1f - wy)
                val w10 = wx * (1f - wy)
                val w01 = (1f - wx) * wy
                val w11 = wx * wy

                val bR = (bgR[r0 + x0] * w00 + bgR[r0 + x1] * w10 + bgR[r1 + x0] * w01 + bgR[r1 + x1] * w11).coerceAtLeast(36f)
                val bG = (bgG[r0 + x0] * w00 + bgG[r0 + x1] * w10 + bgG[r1 + x0] * w01 + bgG[r1 + x1] * w11).coerceAtLeast(36f)
                val bB = (bgB[r0 + x0] * w00 + bgB[r0 + x1] * w10 + bgB[r1 + x0] * w01 + bgB[r1 + x1] * w11).coerceAtLeast(36f)

                val c = pixels[idx]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF

                // Chuẩn hóa chiếu sáng từng kênh RGB -> tự động cân bằng trắng đèn vàng & giữ nguyên màu con dấu đỏ/xanh
                val nr = ((r * 250f) / bR).roundToInt().coerceIn(0, 255)
                val ng = ((g * 250f) / bG).roundToInt().coerceIn(0, 255)
                val nb = ((b * 250f) / bB).roundToInt().coerceIn(0, 255)

                pixels[idx++] = (0xFF shl 24) or (lut[nr] shl 16) or (lut[ng] shl 8) or lut[nb]
            }
        }

        // Bước 2: Edge-aware Unsharp Mask nhẹ (chỉ tăng nét ở cạnh chữ |diff| > 10, không tạo halo hay nhiễu nền)
        applyGentleUnsharpMask(pixels, w, h, amount = 0.32f, threshold = 10)
    }

    private fun applyGrayscaleMode(
        pixels: IntArray,
        w: Int,
        h: Int,
        bgR: FloatArray,
        bgG: FloatArray,
        bgB: FloatArray,
        bw: Int,
        bh: Int,
        invScaleX: Float,
        invScaleY: Float
    ) {
        var idx = 0
        for (y in 0 until h) {
            val fy = y * invScaleY
            val y0 = fy.toInt()
            val y1 = min(y0 + 1, bh - 1)
            val wy = fy - y0
            val r0 = y0 * bw
            val r1 = y1 * bw

            for (x in 0 until w) {
                val fx = x * invScaleX
                val x0 = fx.toInt()
                val x1 = min(x0 + 1, bw - 1)
                val wx = fx - x0

                val w00 = (1f - wx) * (1f - wy)
                val w10 = wx * (1f - wy)
                val w01 = (1f - wx) * wy
                val w11 = wx * wy

                val bR = bgR[r0 + x0] * w00 + bgR[r0 + x1] * w10 + bgR[r1 + x0] * w01 + bgR[r1 + x1] * w11
                val bG = bgG[r0 + x0] * w00 + bgG[r0 + x1] * w10 + bgG[r1 + x0] * w01 + bgG[r1 + x1] * w11
                val bB = bgB[r0 + x0] * w00 + bgB[r0 + x1] * w10 + bgB[r1 + x0] * w01 + bgB[r1 + x1] * w11
                val bgY = (0.299f * bR + 0.587f * bG + 0.114f * bB).coerceAtLeast(36f)

                val c = pixels[idx]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = 0.2126f * r + 0.7152f * g + 0.0722f * b

                var norm = (lum * 252f / bgY).coerceIn(0f, 255f)
                // Kéo dãn mượt điểm trắng > 236 về 255
                norm = ((norm - 14f) * (255f / (236f - 14f))).coerceIn(0f, 255f)
                val gv = norm.roundToInt()
                pixels[idx++] = (0xFF shl 24) or (gv shl 16) or (gv shl 8) or gv
            }
        }
    }

    private fun applyBlackWhiteMode(
        pixels: IntArray,
        w: Int,
        h: Int,
        bgR: FloatArray,
        bgG: FloatArray,
        bgB: FloatArray,
        bw: Int,
        bh: Int,
        invScaleX: Float,
        invScaleY: Float
    ) {
        var idx = 0
        for (y in 0 until h) {
            val fy = y * invScaleY
            val y0 = fy.toInt()
            val y1 = min(y0 + 1, bh - 1)
            val wy = fy - y0
            val r0 = y0 * bw
            val r1 = y1 * bw

            for (x in 0 until w) {
                val fx = x * invScaleX
                val x0 = fx.toInt()
                val x1 = min(x0 + 1, bw - 1)
                val wx = fx - x0

                val w00 = (1f - wx) * (1f - wy)
                val w10 = wx * (1f - wy)
                val w01 = (1f - wx) * wy
                val w11 = wx * wy

                val bR = bgR[r0 + x0] * w00 + bgR[r0 + x1] * w10 + bgR[r1 + x0] * w01 + bgR[r1 + x1] * w11
                val bG = bgG[r0 + x0] * w00 + bgG[r0 + x1] * w10 + bgG[r1 + x0] * w01 + bgG[r1 + x1] * w11
                val bB = bgB[r0 + x0] * w00 + bgB[r0 + x1] * w10 + bgB[r1 + x0] * w01 + bgB[r1 + x1] * w11
                val bgY = (0.299f * bR + 0.587f * bG + 0.114f * bB).coerceAtLeast(36f)

                val c = pixels[idx]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = 0.299f * r + 0.587f * g + 0.114f * b

                // Bước 1: Triệt tiêu bóng đổ bằng chuẩn hóa chiếu sáng cục bộ
                val norm = (lum * 255f / bgY).coerceIn(0f, 255f)

                // Bước 2: Soft Adaptive Smoothstep -> giữ nét chữ mảnh sắc nét anti-aliased, nền trắng tuyệt đối
                val out = when {
                    norm >= 214f -> 255
                    norm <= 132f -> (norm * 0.18f).roundToInt().coerceIn(0, 28)
                    else -> {
                        val t = (norm - 132f) / (214f - 132f)
                        val smooth = t * t * (3f - 2f * t)
                        (24f + smooth * 231f).roundToInt().coerceIn(0, 255)
                    }
                }
                pixels[idx++] = (0xFF shl 24) or (out shl 16) or (out shl 8) or out
            }
        }
    }

    /**
     * Unsharp Mask 3x3 nhẹ có ngưỡng (Thresholded USM): tăng độ sắc nét chữ không gây viền halo hay khuếch đại nhiễu nền.
     * Chỉ cần 3 dòng bộ đệm xoay vòng -> tốn < 30KB RAM!
     */
    private fun applyGentleUnsharpMask(pixels: IntArray, w: Int, h: Int, amount: Float, threshold: Int) {
        if (w < 3 || h < 3) return
        val prevRow = IntArray(w)
        val curRow = IntArray(w)
        System.arraycopy(pixels, 0, prevRow, 0, w)
        System.arraycopy(pixels, w, curRow, 0, w)

        for (y in 1 until h - 1) {
            val rowOff = y * w
            val nextOff = (y + 1) * w
            for (x in 1 until w - 1) {
                val c = curRow[x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                // Bỏ qua vùng nền trắng tinh để giữ tốc độ & tránh nhiễu nền
                if (r >= 248 && g >= 248 && b >= 248) continue

                val up = prevRow[x]
                val dn = pixels[nextOff + x]
                val lf = curRow[x - 1]
                val rt = curRow[x + 1]

                val blurR = (r * 4 + ((up shr 16) and 0xFF) + ((dn shr 16) and 0xFF) + ((lf shr 16) and 0xFF) + ((rt shr 16) and 0xFF)) shr 3
                val blurG = (g * 4 + ((up shr 8) and 0xFF) + ((dn shr 8) and 0xFF) + ((lf shr 8) and 0xFF) + ((rt shr 8) and 0xFF)) shr 3
                val blurB = (b * 4 + (up and 0xFF) + (dn and 0xFF) + (lf and 0xFF) + (rt and 0xFF)) shr 3

                val dr = r - blurR
                val dg = g - blurG
                val db = b - blurB
                if (abs(dr) > threshold || abs(dg) > threshold || abs(db) > threshold) {
                    val nr = (r + dr * amount).roundToInt().coerceIn(0, 255)
                    val ng = (g + dg * amount).roundToInt().coerceIn(0, 255)
                    val nb = (b + db * amount).roundToInt().coerceIn(0, 255)
                    pixels[rowOff + x] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
                }
            }
            System.arraycopy(curRow, 0, prevRow, 0, w)
            System.arraycopy(pixels, nextOff, curRow, 0, w)
        }
    }

    private fun dilateSeparable(data: FloatArray, tmp: FloatArray, w: Int, h: Int, radius: Int) {
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var m = 0f
                val x0 = max(0, x - radius)
                val x1 = min(w - 1, x + radius)
                for (k in x0..x1) {
                    val v = data[row + k]
                    if (v > m) m = v
                }
                tmp[row + x] = m
            }
        }
        for (y in 0 until h) {
            val y0 = max(0, y - radius)
            val y1 = min(h - 1, y + radius)
            val row = y * w
            for (x in 0 until w) {
                var m = 0f
                for (k in y0..y1) {
                    val v = tmp[k * w + x]
                    if (v > m) m = v
                }
                data[row + x] = m
            }
        }
    }

    private fun erodeSeparable(data: FloatArray, tmp: FloatArray, w: Int, h: Int, radius: Int) {
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var m = 255f
                val x0 = max(0, x - radius)
                val x1 = min(w - 1, x + radius)
                for (k in x0..x1) {
                    val v = data[row + k]
                    if (v < m) m = v
                }
                tmp[row + x] = m
            }
        }
        for (y in 0 until h) {
            val y0 = max(0, y - radius)
            val y1 = min(h - 1, y + radius)
            val row = y * w
            for (x in 0 until w) {
                var m = 255f
                for (k in y0..y1) {
                    val v = tmp[k * w + x]
                    if (v < m) m = v
                }
                data[row + x] = m
            }
        }
    }

    private fun boxBlurSeparable(data: FloatArray, tmp: FloatArray, w: Int, h: Int, radius: Int) {
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                val x0 = max(0, x - radius)
                val x1 = min(w - 1, x + radius)
                var sum = 0f
                for (k in x0..x1) sum += data[row + k]
                tmp[row + x] = sum / (x1 - x0 + 1)
            }
        }
        for (y in 0 until h) {
            val y0 = max(0, y - radius)
            val y1 = min(h - 1, y + radius)
            val count = (y1 - y0 + 1).toFloat()
            val row = y * w
            for (x in 0 until w) {
                var sum = 0f
                for (k in y0..y1) sum += tmp[k * w + x]
                data[row + x] = sum / count
            }
        }
    }
}
