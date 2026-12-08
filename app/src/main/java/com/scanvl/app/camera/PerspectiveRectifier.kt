package com.scanvl.app.camera

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import com.scanvl.app.nativecore.ScanVlNative
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * CẤP ĐỘ 2 — HIỆU CHỈNH PHỐI CẢNH CHUẨN HÌNH HỌC 3D (Homography + Zhang & He 3D Aspect Ratio + Sub-pixel Refinement):
 * 1. Khôi phục chính xác tỷ lệ chiều rộng/chiều cao thực (W/H) của tài liệu trong không gian 3D theo công thức
 *    Zhang & He (2004, Microsoft Research) -> chụp nghiêng 20°–50° không bị kéo giãn hay bẹt lùn chữ.
 * 2. Tinh chỉnh 4 cạnh & 4 đỉnh ở độ phân giải cao (Sub-pixel Orthogonal Edge Line Fitting) + lề an toàn 0.35%
 *    để không cắt mất chữ sát mép giấy.
 * 3. Cung cấp cả biến đổi Homography phần cứng ([warpBitmap]) cho Android lẫn Homography thuần Kotlin ([warpArgb])
 *    để kiểm thử trực quan Before/After trên JVM.
 */
object PerspectiveRectifier {

    data class OutputSize(val width: Int, val height: Int, val aspectRatio: Float)

    /**
     * Ước lượng chính xác tỷ lệ thực W / H của hình chữ nhật 3D nhìn dưới góc phối cảnh (Zhang & He 2004).
     * Quy ước đỉnh theo chiều kim đồng hồ: [tl], [tr], [br], [bl] tính bằng pixel trên ảnh kích thước [imgW] x [imgH].
     */
    fun estimateTrueAspectRatio(
        tl: NormPoint,
        tr: NormPoint,
        br: NormPoint,
        bl: NormPoint,
        imgW: Float,
        imgH: Float
    ): Float {
        // Chuyển về hệ tâm quang học (u0, v0)
        val u0 = imgW * 0.5
        val v0 = imgH * 0.5

        // Ánh xạ sang ký hiệu bài báo Zhang & He: m1 = TL, m2 = TR, m3 = BL, m4 = BR
        val m1x = tl.x - u0; val m1y = tl.y - v0
        val m2x = tr.x - u0; val m2y = tr.y - v0
        val m3x = bl.x - u0; val m3y = bl.y - v0
        val m4x = br.x - u0; val m4y = br.y - v0

        // Tỷ lệ 2D dự phòng (khi chụp gần thẳng góc)
        val wTop = hypot(tr.x - tl.x, tr.y - tl.y).toDouble()
        val wBot = hypot(br.x - bl.x, br.y - bl.y).toDouble()
        val hLeft = hypot(bl.x - tl.x, bl.y - tl.y).toDouble()
        val hRight = hypot(br.x - tr.x, br.y - tr.y).toDouble()
        val fallback2d = ((wTop + wBot) / (hLeft + hRight).coerceAtLeast(1.0)).toFloat().coerceIn(0.22f, 4.5f)

        // Giải k2, k3 từ v1 + k4*v4 = k2*v2 + k3*v3 với v_i = (m_ix, m_iy, 1)
        val denK2 = det3(m2x, m2y, 1.0, m3x, m3y, 1.0, m4x, m4y, 1.0)
        val denK3 = det3(m3x, m3y, 1.0, m2x, m2y, 1.0, m4x, m4y, 1.0)
        if (abs(denK2) < 1e-3 || abs(denK3) < 1e-3) return fallback2d

        val k2 = det3(m1x, m1y, 1.0, m3x, m3y, 1.0, m4x, m4y, 1.0) / denK2
        val k3 = det3(m1x, m1y, 1.0, m2x, m2y, 1.0, m4x, m4y, 1.0) / denK3

        if (k2 <= 0.1 || k3 <= 0.1 || !k2.isFinite() || !k3.isFinite()) return fallback2d

        val dk2 = k2 - 1.0
        val dk3 = k3 - 1.0

        // Gần như chụp thẳng song song -> tỷ lệ 2D đã chính xác tuyệt đối
        if (abs(dk2) < 0.015 && abs(dk3) < 0.015) return fallback2d

        val maxDim = max(imgW, imgH).toDouble()
        // Tiêu cự mặc định đặc trưng camera chính smartphone (~FOV 66°–72° -> f ≈ 0.85 * maxDim)
        val defaultF = maxDim * 0.85
        val defaultFSq = defaultF * defaultF

        val dx2 = k2 * m2x - m1x
        val dy2 = k2 * m2y - m1y
        val dx3 = k3 * m3x - m1x
        val dy3 = k3 * m3y - m1y

        // Khi nghiêng cả 2 trục đủ lớn -> giải f² trực tiếp từ phương trình trực giao (M2-M1)·(M3-M1) = 0
        val fSq = if (abs(dk2 * dk3) > 0.0025) {
            val solved = -(dx2 * dx3 + dy2 * dy3) / (dk2 * dk3)
            val minFSq = (maxDim * 0.35) * (maxDim * 0.35)
            val maxFSq = (maxDim * 3.0) * (maxDim * 3.0)
            if (solved.isFinite() && solved in minFSq..maxFSq) solved else defaultFSq
        } else {
            // Chụp nghiêng 1 trục thuần (rất phổ biến: thẳng cạnh ngang, nghiêng lên/xuống 20°–50°)
            defaultFSq
        }

        val wSq = dx2 * dx2 + dy2 * dy2 + dk2 * dk2 * fSq
        val hSq = dx3 * dx3 + dy3 * dy3 + dk3 * dk3 * fSq
        if (wSq <= 1.0 || hSq <= 1.0) return fallback2d

        val ratio3d = sqrt(wSq / hSq).toFloat()
        if (!ratio3d.isFinite()) return fallback2d

        return ratio3d.coerceIn(0.22f, 4.5f)
    }

    /**
     * Tính kích thước đầu ra sắc nét nhất theo tỷ lệ thực 3D (không nén mất chi tiết cạnh xa).
     */
    fun computeOutputSize(
        tl: NormPoint,
        tr: NormPoint,
        br: NormPoint,
        bl: NormPoint,
        imgW: Int,
        imgH: Int,
        maxOutputEdge: Int
    ): OutputSize {
        val ratio = estimateTrueAspectRatio(tl, tr, br, bl, imgW.toFloat(), imgH.toFloat())

        val maxW = max(hypot(tr.x - tl.x, tr.y - tl.y), hypot(br.x - bl.x, br.y - bl.y))
        val maxH = max(hypot(bl.x - tl.x, bl.y - tl.y), hypot(br.x - tr.x, br.y - tr.y))

        // Đảm bảo cả 2 trục giữ nguyên độ phân giải tối đa của vùng giấy gốc, bù trục bị co ngắn 3D
        val desiredLongEdge = if (ratio >= 1f) {
            max(maxW, maxH * ratio)
        } else {
            max(maxH, maxW / ratio)
        }.roundToInt().coerceIn(320, maxOutputEdge)

        val outW: Int
        val outH: Int
        if (ratio >= 1f) {
            outW = desiredLongEdge
            outH = (desiredLongEdge / ratio).roundToInt().coerceAtLeast(240)
        } else {
            outH = desiredLongEdge
            outW = (desiredLongEdge * ratio).roundToInt().coerceAtLeast(240)
        }

        return OutputSize(outW, outH, ratio)
    }

    /**
     * Tinh chỉnh 4 cạnh ở độ phân giải cao (Sub-pixel Orthogonal Edge Line Fitting)
     * và cộng thêm lề bảo toàn siêu nhỏ [safetyExpandRatio] để tuyệt đối không xén chữ sát mép.
     */
    fun refineCornersOnArgb(
        argb: IntArray,
        w: Int,
        h: Int,
        coarse: DocumentCornersNorm,
        safetyExpandRatio: Float = 0.0035f
    ): DocumentCornersNorm {
        val pts = arrayOf(
            NormPoint(coarse.topLeft.x * (w - 1), coarse.topLeft.y * (h - 1)),
            NormPoint(coarse.topRight.x * (w - 1), coarse.topRight.y * (h - 1)),
            NormPoint(coarse.bottomRight.x * (w - 1), coarse.bottomRight.y * (h - 1)),
            NormPoint(coarse.bottomLeft.x * (w - 1), coarse.bottomLeft.y * (h - 1))
        )
        val cx = (pts[0].x + pts[1].x + pts[2].x + pts[3].x) * 0.25f
        val cy = (pts[0].y + pts[1].y + pts[2].y + pts[3].y) * 0.25f

        // Bán kính dò tinh gọn (±1.2% cạnh ngắn): đủ khóa chính xác sub-pixel nhưng KHÔNG nhảy sâu vào thanh tiêu đề/chữ sát mép
        val searchRadius = (min(w, h) * 0.012f).roundToInt().coerceIn(3, 12)
        val refinedLines = Array(4) { DoubleArray(3) } // [nx, ny, rho]
        var refinedCount = 0

        for (e in 0..3) {
            val a = pts[e]
            val b = pts[(e + 1) % 4]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy).coerceAtLeast(1f)
            // Pháp tuyến hướng vào tâm
            var nx = -dy / len
            var ny = dx / len
            if (nx * (cx - (a.x + b.x) * 0.5f) + ny * (cy - (a.y + b.y) * 0.5f) < 0f) {
                nx = -nx; ny = -ny
            }
            val origRho = (nx * a.x + ny * a.y).toDouble()
            refinedLines[e] = doubleArrayOf(nx.toDouble(), ny.toDouble(), origRho)

            // Cạnh sát mép ảnh -> không dịch lung tung
            val nearBorder =
                (a.x <= 3f && b.x <= 3f) || (a.x >= w - 4f && b.x >= w - 4f) ||
                    (a.y <= 3f && b.y <= 3f) || (a.y >= h - 4f && b.y >= h - 4f)
            if (nearBorder) continue

            // Đo dấu chuyển pha chủ đạo giữa bên trong (+6px) và bên ngoài (-6px)
            val offsets = ArrayList<Pair<Float, Float>>(36) // (t along edge, best offset d)
            var sumInOut = 0f
            var cntInOut = 0
            for (s in 3..32 step 3) {
                val t = s / 35f
                val sx = a.x + dx * t
                val sy = a.y + dy * t
                val lIn = sampleLuma(argb, w, h, sx + nx * 6f, sy + ny * 6f)
                val lOut = sampleLuma(argb, w, h, sx - nx * 6f, sy - ny * 6f)
                if (lIn >= 0f && lOut >= 0f) {
                    sumInOut += (lIn - lOut)
                    cntInOut++
                }
            }
            val signPref = if (cntInOut > 0 && abs(sumInOut / cntInOut) > 8f) {
                if (sumInOut > 0f) 1f else -1f
            } else 0f

            val profileSize = searchRadius * 2 + 1
            val gradProfile = FloatArray(profileSize)

            for (s in 3..32) {
                val t = s / 35f
                val sx = a.x + dx * t
                val sy = a.y + dy * t
                var maxGrad = 0f
                for (i in 0 until profileSize) {
                    val d = i - searchRadius
                    val px = sx + nx * d
                    val py = sy + ny * d
                    val cPlus = sampleColor(argb, w, h, px + nx * 1.5f, py + ny * 1.5f)
                    val cMinus = sampleColor(argb, w, h, px - nx * 1.5f, py - ny * 1.5f)
                    if (cPlus == null || cMinus == null) {
                        gradProfile[i] = 0f
                        continue
                    }
                    val dY = cPlus[0] - cMinus[0]
                    val dU = cPlus[1] - cMinus[1]
                    val dV = cPlus[2] - cMinus[2]
                    if (signPref != 0f && abs(dY) >= max(abs(dU), abs(dV)) && dY * signPref < 0f) {
                        gradProfile[i] = 0f
                        continue
                    }
                    val g = sqrt(dY * dY + 2.2f * dU * dU + 2.2f * dV * dV)
                    gradProfile[i] = g
                    if (g > maxGrad) maxGrad = g
                }

                if (maxGrad <= 12f) continue

                // Chọn cực đại cục bộ NGOÀI CÙNG (từ -searchRadius vào +searchRadius) đủ mạnh (>= 30% đỉnh lớn nhất và >= 14f)
                // -> bám đúng mép giấy ngoài cùng, KHÔNG bị hút vào đường kẻ bảng hoặc thanh chữ đen nằm sát lề bên trong!
                val acceptThresh = max(14f, maxGrad * 0.30f)
                var chosenD = Float.NaN
                for (i in 0 until profileSize) {
                    val g = gradProfile[i]
                    if (g < acceptThresh) continue
                    val gPrev = if (i > 0) gradProfile[i - 1] else 0f
                    val gNext = if (i < profileSize - 1) gradProfile[i + 1] else 0f
                    if (g >= gPrev && g >= gNext) {
                        chosenD = (i - searchRadius).toFloat()
                        break
                    }
                }
                if (!chosenD.isNaN()) {
                    offsets.add(t to chosenD)
                }
            }

            if (offsets.size >= 14) {
                // Lọc ngoại lai theo trung vị (MAD filtering) rồi hồi quy tuyến tính d(t) = b0 + b1 * t
                val sortedD = offsets.map { it.second }.sorted()
                val medianD = sortedD[sortedD.size / 2]
                val inliers = offsets.filter { abs(it.second - medianD) <= max(3.5f, searchRadius * 0.35f) }
                if (inliers.size >= 10) {
                    var sT = 0.0; var sD = 0.0; var sTT = 0.0; var sTD = 0.0
                    for ((t, d) in inliers) {
                        sT += t; sD += d; sTT += t * t; sTD += t * d
                    }
                    val nIn = inliers.size.toDouble()
                    val denom = nIn * sTT - sT * sT
                    val slope = if (abs(denom) > 1e-5) (nIn * sTD - sT * sD) / denom else 0.0
                    val intercept = (sD - slope * sT) / nIn

                    // Hai đầu đoạn mới sau dịch chuyển vuông góc
                    val d0 = intercept.toFloat().coerceIn(-searchRadius.toFloat(), searchRadius.toFloat())
                    val d1 = (intercept + slope).toFloat().coerceIn(-searchRadius.toFloat(), searchRadius.toFloat())
                    val naX = a.x + nx * d0
                    val naY = a.y + ny * d0
                    val nbX = b.x + nx * d1
                    val nbY = b.y + ny * d1
                    val ndx = nbX - naX
                    val ndy = nbY - naY
                    val nLen = hypot(ndx, ndy).coerceAtLeast(1f)
                    var rnx = (-ndy / nLen).toDouble()
                    var rny = (ndx / nLen).toDouble()
                    if (rnx * nx + rny * ny < 0.0) {
                        rnx = -rnx; rny = -rny
                    }
                    val rRho = rnx * naX + rny * naY
                    refinedLines[e] = doubleArrayOf(rnx, rny, rRho)
                    refinedCount++
                }
            }
        }

        // Giao điểm 4 đường thẳng tinh chỉnh (e=0 Top, e=1 Right, e=2 Bottom, e=3 Left)
        val outPts = Array(4) { pts[it] }
        if (refinedCount > 0) {
            val inter = arrayOf(
                intersectLine(refinedLines[3], refinedLines[0]), // TL = Left ∩ Top
                intersectLine(refinedLines[0], refinedLines[1]), // TR = Top ∩ Right
                intersectLine(refinedLines[1], refinedLines[2]), // BR = Right ∩ Bottom
                intersectLine(refinedLines[2], refinedLines[3])  // BL = Bottom ∩ Left
            )
            val maxShift = hypot(w.toFloat(), h.toFloat()) * 0.035f
            var allValid = true
            for (i in 0..3) {
                val p = inter[i]
                if (p == null || hypot(p.x - pts[i].x, p.y - pts[i].y) > maxShift) {
                    allValid = false
                    break
                }
            }
            if (allValid) {
                for (i in 0..3) outPts[i] = inter[i]!!
            }
        }

        // D3: Adaptive Edge-Color Rim-Trim — kiểm màu sát 4 mép:
        // nếu mép ngoài dính nền bàn tối rõ rệt và sát bên trong là lề giấy trống sạch -> thu vào ~1.5px để sạch hoàn toàn viền bàn;
        // nếu sát mép có chữ/vạch đánh dấu sát biên -> giữ nguyên lề bảo toàn an toàn!
        val paperLuma = estimateInteriorPaperLuma(argb, w, h, outPts)
        val rcx = (outPts[0].x + outPts[1].x + outPts[2].x + outPts[3].x) * 0.25f
        val rcy = (outPts[0].y + outPts[1].y + outPts[2].y + outPts[3].y) * 0.25f

        val edgeAdjustedLines = Array(4) { e ->
            val a = outPts[e]
            val b = outPts[(e + 1) % 4]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy).coerceAtLeast(1f)
            var nx = -dy / len
            var ny = dx / len
            if (nx * (rcx - (a.x + b.x) * 0.5f) + ny * (rcy - (a.y + b.y) * 0.5f) < 0f) {
                nx = -nx; ny = -ny
            }
            var darkOuterHits = 0
            var cleanInnerHits = 0
            var totalChecks = 0
            for (s in 3..18) {
                val t = s / 21f
                val sx = a.x + dx * t
                val sy = a.y + dy * t
                val lOut = sampleLuma(argb, w, h, sx - nx * 2.5f, sy - ny * 2.5f)
                val lEdge = sampleLuma(argb, w, h, sx + nx * 0.5f, sy + ny * 0.5f)
                val lIn = sampleLuma(argb, w, h, sx + nx * 4.5f, sy + ny * 4.5f)
                val lIn2 = sampleLuma(argb, w, h, sx + nx * 8.5f, sy + ny * 8.5f)
                if (lOut >= 0f && lEdge >= 0f && lIn >= 0f && lIn2 >= 0f) {
                    totalChecks++
                    // So sánh cục bộ lIn vs lOut (hoạt động chính xác kể cả khi mép giấy nằm trong vùng bóng đổ nặng!)
                    if ((lIn - lOut > 34f || paperLuma - lOut > 42f) && (lIn - lEdge > 10f || paperLuma - lEdge > 18f)) {
                        darkOuterHits++
                    }
                    if (lIn > 75f && abs(lIn - lIn2) < 28f) cleanInnerHits++
                }
            }
            // Nếu viền ngoài tối hơn giấy mạnh và 4..8px bên trong là lề giấy trống sạch -> thu nhẹ ~2-3px vào trong; ngược lại giữ lề an toàn
            val shiftPx = if (totalChecks >= 8 && darkOuterHits >= totalChecks * 0.62f && cleanInnerHits >= totalChecks * 0.72f) {
                max(1.8f, min(w, h) * 0.0024f)
            } else {
                -min(w, h) * safetyExpandRatio
            }
            val rho = (nx * a.x + ny * a.y + shiftPx).toDouble()
            doubleArrayOf(nx.toDouble(), ny.toDouble(), rho)
        }

        val finalPts = arrayOf(
            intersectLine(edgeAdjustedLines[3], edgeAdjustedLines[0]) ?: outPts[0],
            intersectLine(edgeAdjustedLines[0], edgeAdjustedLines[1]) ?: outPts[1],
            intersectLine(edgeAdjustedLines[1], edgeAdjustedLines[2]) ?: outPts[2],
            intersectLine(edgeAdjustedLines[2], edgeAdjustedLines[3]) ?: outPts[3]
        )

        val invW = 1f / (w - 1).toFloat()
        val invH = 1f / (h - 1).toFloat()

        fun toNorm(p: NormPoint): NormPoint = NormPoint(
            p.x.coerceIn(0f, (w - 1).toFloat()) * invW,
            p.y.coerceIn(0f, (h - 1).toFloat()) * invH
        )

        return coarse.copy(
            topLeft = toNorm(finalPts[0]),
            topRight = toNorm(finalPts[1]),
            bottomRight = toNorm(finalPts[2]),
            bottomLeft = toNorm(finalPts[3]),
            frameWidth = w,
            frameHeight = h
        )
    }

    private fun estimateInteriorPaperLuma(argb: IntArray, w: Int, h: Int, pts: Array<NormPoint>): Float {
        val samples = ArrayList<Float>(25)
        for (iy in 1..5) {
            val v = iy / 6f
            for (ix in 1..5) {
                val u = ix / 6f
                val px = (1 - u) * (1 - v) * pts[0].x + u * (1 - v) * pts[1].x + u * v * pts[2].x + (1 - u) * v * pts[3].x
                val py = (1 - u) * (1 - v) * pts[0].y + u * (1 - v) * pts[1].y + u * v * pts[2].y + (1 - u) * v * pts[3].y
                val l = sampleLuma(argb, w, h, px, py)
                if (l >= 0f) samples.add(l)
            }
        }
        if (samples.isEmpty()) return 220f
        samples.sort()
        return samples[(samples.size * 75) / 100]
    }

    /**
     * Biến đổi phối cảnh Homography phần cứng của Android (Matrix.setPolyToPoly + Bilinear filtering).
     */
    fun warpBitmap(
        source: Bitmap,
        cornersNorm: DocumentCornersNorm,
        maxOutputEdge: Int
    ): Pair<Bitmap, Float> {
        val w = source.width
        val h = source.height
        val tl = NormPoint(cornersNorm.topLeft.x * (w - 1), cornersNorm.topLeft.y * (h - 1))
        val tr = NormPoint(cornersNorm.topRight.x * (w - 1), cornersNorm.topRight.y * (h - 1))
        val br = NormPoint(cornersNorm.bottomRight.x * (w - 1), cornersNorm.bottomRight.y * (h - 1))
        val bl = NormPoint(cornersNorm.bottomLeft.x * (w - 1), cornersNorm.bottomLeft.y * (h - 1))

        val outSize = computeOutputSize(tl, tr, br, bl, w, h, maxOutputEdge)

        // U7: Ưu tiên lõi C++ NDK đa luồng trực tiếp qua AndroidBitmap_lockPixels (nhanh & sắc nét)
        val result = Bitmap.createBitmap(outSize.width, outSize.height, Bitmap.Config.ARGB_8888)
        val invH = solveHomography(
            dstX = doubleArrayOf(0.0, (outSize.width - 1).toDouble(), (outSize.width - 1).toDouble(), 0.0),
            dstY = doubleArrayOf(0.0, 0.0, (outSize.height - 1).toDouble(), (outSize.height - 1).toDouble()),
            srcX = doubleArrayOf(tl.x.toDouble(), tr.x.toDouble(), br.x.toDouble(), bl.x.toDouble()),
            srcY = doubleArrayOf(tl.y.toDouble(), tr.y.toDouble(), br.y.toDouble(), bl.y.toDouble())
        )
        if (invH != null && ScanVlNative.warpPerspectiveNative(source, result, invH)) {
            return result to outSize.aspectRatio
        }

        val srcPts = floatArrayOf(
            tl.x, tl.y,
            tr.x, tr.y,
            br.x, br.y,
            bl.x, bl.y
        )
        val dstPts = floatArrayOf(
            0f, 0f,
            outSize.width.toFloat(), 0f,
            outSize.width.toFloat(), outSize.height.toFloat(),
            0f, outSize.height.toFloat()
        )

        val matrix = Matrix()
        matrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)

        val canvas = Canvas(result)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(source, matrix, paint)
        return result to outSize.aspectRatio
    }

    /**
     * Biến đổi phối cảnh Homography thuần Kotlin (Inverse Homography 3x3 + Nội suy song tuyến Bilinear).
     * Chạy được 100% trên JVM để kiểm thử hình ảnh thực tế Before/After không cần Android Runtime.
     */
    fun warpArgb(
        srcArgb: IntArray,
        srcW: Int,
        srcH: Int,
        cornersNorm: DocumentCornersNorm,
        maxOutputEdge: Int
    ): Triple<IntArray, Int, Int> {
        val tl = NormPoint(cornersNorm.topLeft.x * (srcW - 1), cornersNorm.topLeft.y * (srcH - 1))
        val tr = NormPoint(cornersNorm.topRight.x * (srcW - 1), cornersNorm.topRight.y * (srcH - 1))
        val br = NormPoint(cornersNorm.bottomRight.x * (srcW - 1), cornersNorm.bottomRight.y * (srcH - 1))
        val bl = NormPoint(cornersNorm.bottomLeft.x * (srcW - 1), cornersNorm.bottomLeft.y * (srcH - 1))

        val outSize = computeOutputSize(tl, tr, br, bl, srcW, srcH, maxOutputEdge)
        val dstW = outSize.width
        val dstH = outSize.height

        // Giải ma trận ánh xạ ngược H: đích (u, v) -> nguồn (x, y)
        val hMat = solveHomography(
            dstX = doubleArrayOf(0.0, (dstW - 1).toDouble(), (dstW - 1).toDouble(), 0.0),
            dstY = doubleArrayOf(0.0, 0.0, (dstH - 1).toDouble(), (dstH - 1).toDouble()),
            srcX = doubleArrayOf(tl.x.toDouble(), tr.x.toDouble(), br.x.toDouble(), bl.x.toDouble()),
            srcY = doubleArrayOf(tl.y.toDouble(), tr.y.toDouble(), br.y.toDouble(), bl.y.toDouble())
        ) ?: return Triple(srcArgb.copyOf(), srcW, srcH)

        val dst = IntArray(dstW * dstH)
        val h00 = hMat[0]; val h01 = hMat[1]; val h02 = hMat[2]
        val h10 = hMat[3]; val h11 = hMat[4]; val h12 = hMat[5]
        val h20 = hMat[6]; val h21 = hMat[7]; val h22 = hMat[8]

        var idx = 0
        for (v in 0 until dstH) {
            val baseX = h01 * v + h02
            val baseY = h11 * v + h12
            val baseW = h21 * v + h22
            for (u in 0 until dstW) {
                val denom = h20 * u + baseW
                val sx = ((h00 * u + baseX) / denom).toFloat()
                val sy = ((h10 * u + baseY) / denom).toFloat()
                dst[idx++] = bilinearSampleArgb(srcArgb, srcW, srcH, sx, sy)
            }
        }
        return Triple(dst, dstW, dstH)
    }

    /**
     * Giải ma trận Homography 3x3 (h22 = 1) ánh xạ (dstX, dstY) -> (srcX, srcY) bằng khử Gauss có chọn trụ.
     */
    fun solveHomography(
        dstX: DoubleArray,
        dstY: DoubleArray,
        srcX: DoubleArray,
        srcY: DoubleArray
    ): DoubleArray? {
        val a = Array(8) { DoubleArray(9) }
        for (i in 0..3) {
            val x = dstX[i]; val y = dstY[i]
            val xp = srcX[i]; val yp = srcY[i]
            val r1 = 2 * i
            a[r1][0] = x; a[r1][1] = y; a[r1][2] = 1.0
            a[r1][3] = 0.0; a[r1][4] = 0.0; a[r1][5] = 0.0
            a[r1][6] = -xp * x; a[r1][7] = -xp * y; a[r1][8] = xp

            val r2 = r1 + 1
            a[r2][0] = 0.0; a[r2][1] = 0.0; a[r2][2] = 0.0
            a[r2][3] = x; a[r2][4] = y; a[r2][5] = 1.0
            a[r2][6] = -yp * x; a[r2][7] = -yp * y; a[r2][8] = yp
        }

        // Gaussian elimination with partial pivoting
        for (col in 0 until 8) {
            var pivot = col
            var maxVal = abs(a[col][col])
            for (r in col + 1 until 8) {
                val v = abs(a[r][col])
                if (v > maxVal) {
                    maxVal = v
                    pivot = r
                }
            }
            if (maxVal < 1e-9) return null
            if (pivot != col) {
                val tmp = a[col]; a[col] = a[pivot]; a[pivot] = tmp
            }
            val div = a[col][col]
            for (j in col..8) a[col][j] /= div
            for (r in 0 until 8) {
                if (r == col) continue
                val f = a[r][col]
                if (abs(f) < 1e-12) continue
                for (j in col..8) a[r][j] -= f * a[col][j]
            }
        }

        return doubleArrayOf(
            a[0][8], a[1][8], a[2][8],
            a[3][8], a[4][8], a[5][8],
            a[6][8], a[7][8], 1.0
        )
    }

    private fun bilinearSampleArgb(src: IntArray, w: Int, h: Int, x: Float, y: Float): Int {
        val cx = x.coerceIn(0f, (w - 1).toFloat())
        val cy = y.coerceIn(0f, (h - 1).toFloat())
        val x0 = cx.toInt()
        val y0 = cy.toInt()
        val x1 = min(x0 + 1, w - 1)
        val y1 = min(y0 + 1, h - 1)
        val fx = cx - x0
        val fy = cy - y0
        val w00 = (1f - fx) * (1f - fy)
        val w10 = fx * (1f - fy)
        val w01 = (1f - fx) * fy
        val w11 = fx * fy

        val c00 = src[y0 * w + x0]
        val c10 = src[y0 * w + x1]
        val c01 = src[y1 * w + x0]
        val c11 = src[y1 * w + x1]

        val r = (((c00 shr 16) and 0xFF) * w00 + ((c10 shr 16) and 0xFF) * w10 +
            ((c01 shr 16) and 0xFF) * w01 + ((c11 shr 16) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
        val g = (((c00 shr 8) and 0xFF) * w00 + ((c10 shr 8) and 0xFF) * w10 +
            ((c01 shr 8) and 0xFF) * w01 + ((c11 shr 8) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
        val b = ((c00 and 0xFF) * w00 + (c10 and 0xFF) * w10 +
            (c01 and 0xFF) * w01 + (c11 and 0xFF) * w11).roundToInt().coerceIn(0, 255)

        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    private fun det3(
        a11: Double, a12: Double, a13: Double,
        a21: Double, a22: Double, a23: Double,
        a31: Double, a32: Double, a33: Double
    ): Double =
        a11 * (a22 * a33 - a23 * a32) -
            a12 * (a21 * a33 - a23 * a31) +
            a13 * (a21 * a32 - a22 * a31)

    private fun intersectLine(l1: DoubleArray, l2: DoubleArray): NormPoint? {
        val det = l1[0] * l2[1] - l1[1] * l2[0]
        if (abs(det) < 1e-4) return null
        val x = (l1[2] * l2[1] - l1[1] * l2[2]) / det
        val y = (l1[0] * l2[2] - l1[2] * l2[0]) / det
        return NormPoint(x.toFloat(), y.toFloat())
    }

    private fun sampleLuma(argb: IntArray, w: Int, h: Int, x: Float, y: Float): Float {
        val ix = x.roundToInt()
        val iy = y.roundToInt()
        if (ix !in 0 until w || iy !in 0 until h) return -1f
        val c = argb[iy * w + ix]
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        return (0.299f * r + 0.587f * g + 0.114f * b)
    }

    private fun sampleColor(argb: IntArray, w: Int, h: Int, x: Float, y: Float): FloatArray? {
        val ix = x.roundToInt()
        val iy = y.roundToInt()
        if (ix !in 0 until w || iy !in 0 until h) return null
        val c = argb[iy * w + ix]
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        val yVal = 0.299f * r + 0.587f * g + 0.114f * b
        val uVal = -0.169f * r - 0.331f * g + 0.500f * b + 128f
        val vVal = 0.500f * r - 0.419f * g - 0.081f * b + 128f
        return floatArrayOf(yVal, uVal, vVal)
    }
}
