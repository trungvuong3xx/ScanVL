package com.scanvl.app.camera

import android.graphics.Bitmap
import com.scanvl.app.nativecore.ScanVlNative
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * U8 — LÀM PHẲNG TRANG SÁCH CONG (Cylindrical Spline + 16×16 Coons Patch Mesh Dewarping):
 * 1. Dọc theo 4 cạnh từ 4 góc (TL, TR, BR, BL), dò biên ngoài thật của tờ giấy ở 17 vị trí theo phương vuông góc.
 * 2. Khớp đa thức bậc 3 (Cubic Curve) có neo 2 đầu mút (`offset(0)=0, offset(1)=0`, chỉ 2 bậc tự do `a*t*(1-t) + b*t^2*(1-t)`
 *    -> cực kỳ ổn định, không bao giờ dao động Runge và miễn nhiễu!).
 * 3. Tính độ võng cực đại (`bowRatio = max|offset| / pageHeight`) để tự nhận biết trang phẳng hay trang cong.
 * 4. Dựng lưới Coons Patch 16×16 ánh xạ chính xác vùng giấy cong thành hình chữ nhật phẳng hoàn toàn ->
 *    các dòng chữ cong trên sách mở được kéo thẳng hàng ngang, đồng thời loại bỏ hoàn toàn phần mặt bàn lọt ở đỉnh cung!
 */
object CurvedPageDewarper {

    private const val GRID_COLS = 16
    private const val GRID_ROWS = 16
    private const val EDGE_SAMPLES = 19

    data class CurvedMesh(
        val gridCols: Int,
        val gridRows: Int,
        val gridX: FloatArray,
        val gridY: FloatArray,
        val outWidth: Int,
        val outHeight: Int,
        val aspectRatio: Float,
        val maxBowRatio: Float
    )

    /**
     * Xây dựng lưới biến dạng Coons Patch 16×16 từ mảng ARGB độ phân giải trung bình (~640px) hoặc đầy đủ.
     * Trả về [CurvedMesh] có sẵn tọa độ nguồn quy đổi sang kích thước ảnh đầy đủ ([fullW] x [fullH]).
     */
    fun buildMeshFromArgb(
        sampleArgb: IntArray,
        sw: Int,
        sh: Int,
        cornersNorm: DocumentCornersNorm,
        fullW: Int,
        fullH: Int,
        maxOutputEdge: Int
    ): CurvedMesh {
        val tl = NormPoint(cornersNorm.topLeft.x * (sw - 1), cornersNorm.topLeft.y * (sh - 1))
        val tr = NormPoint(cornersNorm.topRight.x * (sw - 1), cornersNorm.topRight.y * (sh - 1))
        val br = NormPoint(cornersNorm.bottomRight.x * (sw - 1), cornersNorm.bottomRight.y * (sh - 1))
        val bl = NormPoint(cornersNorm.bottomLeft.x * (sw - 1), cornersNorm.bottomLeft.y * (sh - 1))

        val cx = (tl.x + tr.x + br.x + bl.x) * 0.25f
        val cy = (tl.y + tr.y + br.y + bl.y) * 0.25f

        val pageH = max(hypot(bl.x - tl.x, bl.y - tl.y), hypot(br.x - tr.x, br.y - tr.y)).coerceAtLeast(32f)
        val pageW = max(hypot(tr.x - tl.x, tr.y - tl.y), hypot(br.x - bl.x, br.y - bl.y)).coerceAtLeast(32f)

        // Ước lượng màu nền giấy bên trong (25%..75%) để phân biệt chắc chắn mép giấy vs nền bàn
        val paperRgb = estimatePaperColor(sampleArgb, sw, sh, tl, tr, br, bl)

        // Khớp đường cong cho cả 4 cạnh (Top & Bottom cho độ võng lớn ±14% chiều cao; Left & Right nhẹ ±7% chiều rộng)
        val topCurve = fitEdgeCurve(sampleArgb, sw, sh, tl, tr, cx, cy, pageH * 0.14f, paperRgb)
        val botCurve = fitEdgeCurve(sampleArgb, sw, sh, bl, br, cx, cy, pageH * 0.14f, paperRgb)
        val leftCurve = fitEdgeCurve(sampleArgb, sw, sh, tl, bl, cx, cy, pageW * 0.07f, paperRgb)
        val rightCurve = fitEdgeCurve(sampleArgb, sw, sh, tr, br, cx, cy, pageW * 0.07f, paperRgb)

        val maxBowPx = max(
            max(topCurve.maxAbsOffset, botCurve.maxAbsOffset),
            max(leftCurve.maxAbsOffset, rightCurve.maxAbsOffset)
        )
        val maxBowRatio = maxBowPx / pageH

        val fullTl = NormPoint(cornersNorm.topLeft.x * (fullW - 1), cornersNorm.topLeft.y * (fullH - 1))
        val fullTr = NormPoint(cornersNorm.topRight.x * (fullW - 1), cornersNorm.topRight.y * (fullH - 1))
        val fullBr = NormPoint(cornersNorm.bottomRight.x * (fullW - 1), cornersNorm.bottomRight.y * (fullH - 1))
        val fullBl = NormPoint(cornersNorm.bottomLeft.x * (fullW - 1), cornersNorm.bottomLeft.y * (fullH - 1))

        val outSize = PerspectiveRectifier.computeOutputSize(fullTl, fullTr, fullBr, fullBl, fullW, fullH, maxOutputEdge)

        // Dựng lưới Coons Patch 16×16 quy đổi sang tọa độ ảnh full-res
        val sxScale = (fullW - 1).toFloat() / (sw - 1).coerceAtLeast(1)
        val syScale = (fullH - 1).toFloat() / (sh - 1).coerceAtLeast(1)

        val stride = GRID_COLS + 1
        val gridX = FloatArray(stride * (GRID_ROWS + 1))
        val gridY = FloatArray(stride * (GRID_ROWS + 1))

        // Ánh xạ phối cảnh cơ sở theo u, v để không mất hiệu chỉnh phối cảnh 3D kết hợp độ cong!
        val hMat = PerspectiveRectifier.solveHomography(
            dstX = doubleArrayOf(0.0, 1.0, 1.0, 0.0),
            dstY = doubleArrayOf(0.0, 0.0, 1.0, 1.0),
            srcX = doubleArrayOf(tl.x.toDouble(), tr.x.toDouble(), br.x.toDouble(), bl.x.toDouble()),
            srcY = doubleArrayOf(tl.y.toDouble(), tr.y.toDouble(), br.y.toDouble(), bl.y.toDouble())
        )

        for (gy in 0..GRID_ROWS) {
            val v = gy.toFloat() / GRID_ROWS.toFloat()
            val pL = leftCurve.eval(v)
            val pR = rightCurve.eval(v)
            val chordLx = tl.x + (bl.x - tl.x) * v
            val chordLy = tl.y + (bl.y - tl.y) * v
            val chordRx = tr.x + (br.x - tr.x) * v
            val chordRy = tr.y + (br.y - tr.y) * v
            val dLx = pL.x - chordLx; val dLy = pL.y - chordLy
            val dRx = pR.x - chordRx; val dRy = pR.y - chordRy

            for (gx in 0..GRID_COLS) {
                val u = gx.toFloat() / GRID_COLS.toFloat()
                val pT = topCurve.eval(u)
                val pB = botCurve.eval(u)
                val chordTx = tl.x + (tr.x - tl.x) * u
                val chordTy = tl.y + (tr.y - tl.y) * u
                val chordBx = bl.x + (br.x - bl.x) * u
                val chordBy = bl.y + (br.y - bl.y) * u
                val dTx = pT.x - chordTx; val dTy = pT.y - chordTy
                val dBx = pB.x - chordBx; val dBy = pB.y - chordBy

                // Điểm nền phối cảnh chuẩn (Homography) + nội suy Coons phần độ lệch cong 4 biên!
                val baseX: Float
                val baseY: Float
                if (hMat != null) {
                    val den = hMat[6] * u + hMat[7] * v + hMat[8]
                    baseX = ((hMat[0] * u + hMat[1] * v + hMat[2]) / den).toFloat()
                    baseY = ((hMat[3] * u + hMat[4] * v + hMat[5]) / den).toFloat()
                } else {
                    baseX = (1 - u) * (1 - v) * tl.x + u * (1 - v) * tr.x + u * v * br.x + (1 - u) * v * bl.x
                    baseY = (1 - u) * (1 - v) * tl.y + u * (1 - v) * tr.y + u * v * br.y + (1 - u) * v * bl.y
                }

                // Coons blending của vector lệch cong (tại 4 góc d = 0 nên khớp 100% 4 đỉnh!)
                val curX = baseX + (1f - v) * dTx + v * dBx + (1f - u) * dLx + u * dRx
                val curY = baseY + (1f - v) * dTy + v * dBy + (1f - u) * dLy + u * dRy

                val idx = gy * stride + gx
                gridX[idx] = (curX * sxScale).coerceIn(0f, (fullW - 1).toFloat())
                gridY[idx] = (curY * syScale).coerceIn(0f, (fullH - 1).toFloat())
            }
        }

        return CurvedMesh(
            gridCols = GRID_COLS,
            gridRows = GRID_ROWS,
            gridX = gridX,
            gridY = gridY,
            outWidth = outSize.width,
            outHeight = outSize.height,
            aspectRatio = outSize.aspectRatio,
            maxBowRatio = maxBowRatio
        )
    }

    /**
     * Làm phẳng trang cong trên Android [Bitmap] (ưu tiên lõi C++ NDK đa luồng).
     */
    fun dewarpBitmap(
        source: Bitmap,
        cornersNorm: DocumentCornersNorm,
        maxOutputEdge: Int
    ): Pair<Bitmap, Float> {
        val w = source.width
        val h = source.height
        val sampleMax = 640
        val scale = minOf(1f, sampleMax.toFloat() / max(w, h))
        val sw = (w * scale).roundToInt().coerceAtLeast(64)
        val sh = (h * scale).roundToInt().coerceAtLeast(64)
        val small = if (scale < 0.99f) Bitmap.createScaledBitmap(source, sw, sh, true) else source
        val argb = IntArray(sw * sh)
        small.getPixels(argb, 0, sw, 0, 0, sw, sh)
        if (small !== source) small.recycle()

        val mesh = buildMeshFromArgb(argb, sw, sh, cornersNorm, w, h, maxOutputEdge)
        val dst = Bitmap.createBitmap(mesh.outWidth, mesh.outHeight, Bitmap.Config.ARGB_8888)
        if (ScanVlNative.warpMeshNative(source, dst, mesh.gridX, mesh.gridY, mesh.gridCols, mesh.gridRows)) {
            return dst to mesh.aspectRatio
        }

        // Pure Kotlin fallback on Bitmap
        val srcFull = IntArray(w * h)
        source.getPixels(srcFull, 0, w, 0, 0, w, h)
        val outPx = warpMeshArgb(srcFull, w, h, mesh)
        dst.setPixels(outPx, 0, mesh.outWidth, 0, 0, mesh.outWidth, mesh.outHeight)
        return dst to mesh.aspectRatio
    }

    /**
     * Làm phẳng trang cong thuần Kotlin trên mảng ARGB (dùng cho JVM Unit Test & đánh giá định lượng).
     */
    fun dewarpArgb(
        srcArgb: IntArray,
        srcW: Int,
        srcH: Int,
        cornersNorm: DocumentCornersNorm,
        maxOutputEdge: Int
    ): Triple<IntArray, Int, Int> {
        val mesh = buildMeshFromArgb(srcArgb, srcW, srcH, cornersNorm, srcW, srcH, maxOutputEdge)
        val outPx = warpMeshArgb(srcArgb, srcW, srcH, mesh)
        return Triple(outPx, mesh.outWidth, mesh.outHeight)
    }

    private fun warpMeshArgb(src: IntArray, srcW: Int, srcH: Int, mesh: CurvedMesh): IntArray {
        val dstW = mesh.outWidth
        val dstH = mesh.outHeight
        val dst = IntArray(dstW * dstH)
        val cols = mesh.gridCols
        val rows = mesh.gridRows
        val strideG = cols + 1
        val invW = cols.toFloat() / (dstW - 1).coerceAtLeast(1)
        val invH = rows.toFloat() / (dstH - 1).coerceAtLeast(1)
        val maxX = (srcW - 1).toFloat()
        val maxY = (srcH - 1).toFloat()

        var outIdx = 0
        for (v in 0 until dstH) {
            val gv = v * invH
            val gy = min(rows - 1, gv.toInt())
            val ty = gv - gy
            val gRow0 = gy * strideG
            val gRow1 = (gy + 1) * strideG

            for (u in 0 until dstW) {
                val gu = u * invW
                val gx = min(cols - 1, gu.toInt())
                val tx = gu - gx

                val gw00 = (1f - tx) * (1f - ty)
                val gw10 = tx * (1f - ty)
                val gw01 = (1f - tx) * ty
                val gw11 = tx * ty

                val i00 = gRow0 + gx; val i10 = i00 + 1
                val i01 = gRow1 + gx; val i11 = i01 + 1

                val sx = (mesh.gridX[i00] * gw00 + mesh.gridX[i10] * gw10 +
                    mesh.gridX[i01] * gw01 + mesh.gridX[i11] * gw11).coerceIn(0f, maxX)
                val sy = (mesh.gridY[i00] * gw00 + mesh.gridY[i10] * gw10 +
                    mesh.gridY[i01] * gw01 + mesh.gridY[i11] * gw11).coerceIn(0f, maxY)

                val x0 = sx.toInt(); val y0 = sy.toInt()
                val x1 = min(x0 + 1, srcW - 1); val y1 = min(y0 + 1, srcH - 1)
                val fx = sx - x0; val fy = sy - y0
                val w00 = (1f - fx) * (1f - fy); val w10 = fx * (1f - fy)
                val w01 = (1f - fx) * fy; val w11 = fx * fy

                val c00 = src[y0 * srcW + x0]; val c10 = src[y0 * srcW + x1]
                val c01 = src[y1 * srcW + x0]; val c11 = src[y1 * srcW + x1]

                val r = (((c00 shr 16) and 0xFF) * w00 + ((c10 shr 16) and 0xFF) * w10 +
                    ((c01 shr 16) and 0xFF) * w01 + ((c11 shr 16) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val g = (((c00 shr 8) and 0xFF) * w00 + ((c10 shr 8) and 0xFF) * w10 +
                    ((c01 shr 8) and 0xFF) * w01 + ((c11 shr 8) and 0xFF) * w11).roundToInt().coerceIn(0, 255)
                val b = ((c00 and 0xFF) * w00 + (c10 and 0xFF) * w10 +
                    (c01 and 0xFF) * w01 + (c11 and 0xFF) * w11).roundToInt().coerceIn(0, 255)

                dst[outIdx++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return dst
    }

    private data class EdgeCurve(
        val a: NormPoint,
        val b: NormPoint,
        val nx: Float, // Pháp tuyến hướng vào tâm tứ giác
        val ny: Float,
        val c1: Float, // Hệ số hàm cơ sở t*(1-t)
        val c2: Float, // Hệ số hàm cơ sở t^2*(1-t)
        val maxAbsOffset: Float
    ) {
        fun eval(t: Float): NormPoint {
            val d = c1 * t * (1f - t) + c2 * t * t * (1f - t)
            return NormPoint(
                a.x + (b.x - a.x) * t + nx * d,
                a.y + (b.y - a.y) * t + ny * d
            )
        }
    }

    private fun fitEdgeCurve(
        argb: IntArray, w: Int, h: Int,
        a: NormPoint, b: NormPoint,
        cx: Float, cy: Float,
        maxSearchPx: Float,
        paperRgb: FloatArray
    ): EdgeCurve {
        val dx = b.x - a.x
        val dy = b.y - a.y
        val len = hypot(dx, dy).coerceAtLeast(1f)
        var nx = -dy / len
        var ny = dx / len
        if (nx * (cx - (a.x + b.x) * 0.5f) + ny * (cy - (a.y + b.y) * 0.5f) < 0f) {
            nx = -nx; ny = -ny
        }

        val searchR = maxSearchPx.roundToInt().coerceIn(8, 90)
        val ts = ArrayList<Float>(EDGE_SAMPLES)
        val ds = ArrayList<Float>(EDGE_SAMPLES)

        for (i in 1 until EDGE_SAMPLES - 1) {
            val t = i.toFloat() / (EDGE_SAMPLES - 1)
            val sx = a.x + dx * t
            val sy = a.y + dy * t

            // Dò từ phía NGOÀI (-searchR) tiến vào TRONG (+searchR) để gặp biên ngoài thật của tờ giấy trước tiên!
            val profileLen = 2 * searchR + 1
            val grads = FloatArray(profileLen)
            var maxG = 0f

            for (idx in 0 until profileLen) {
                val d = idx - searchR
                val px = sx + nx * d
                val py = sy + ny * d
                val cIn = sampleRgb(argb, w, h, px + nx * 3f, py + ny * 3f) ?: continue
                val cOut = sampleRgb(argb, w, h, px - nx * 3f, py - ny * 3f) ?: continue
                // Yêu cầu phía trong (+3px) gần màu giấy hơn phía ngoài (-3px) để bám đúng mép giấy, không bám vào chữ/header!
                val distIn = rgbDist(cIn, paperRgb)
                val distOut = rgbDist(cOut, paperRgb)
                val edgeG = rgbDist(cIn, cOut)
                if (distOut > distIn + 14f && edgeG > 18f) {
                    grads[idx] = edgeG
                    if (edgeG > maxG) maxG = edgeG
                }
            }

            if (maxG < 20f) continue
            val thresh = max(20f, maxG * 0.40f)
            var bestD = Float.NaN
            for (idx in 1 until profileLen - 1) {
                val g = grads[idx]
                if (g >= thresh && g >= grads[idx - 1] && g >= grads[idx + 1]) {
                    bestD = (idx - searchR).toFloat()
                    break
                }
            }
            if (!bestD.isNaN()) {
                ts.add(t)
                ds.add(bestD)
            }
        }

        if (ts.size < 5) {
            return EdgeCurve(a, b, nx, ny, 0f, 0f, 0f)
        }

        // Hồi quy bình phương tối thiểu cho d(t) = c1 * phi1(t) + c2 * phi2(t) với 1 vòng loại ngoại lai IRLS
        var c1 = 0.0
        var c2 = 0.0
        val weights = DoubleArray(ts.size) { 1.0 }

        repeat(2) {
            var a11 = 1e-4; var a12 = 0.0; var a22 = 1e-4
            var b1 = 0.0; var b2 = 0.0
            for (k in ts.indices) {
                val t = ts[k].toDouble()
                val phi1 = t * (1.0 - t)
                val phi2 = t * t * (1.0 - t)
                val wk = weights[k]
                val y = ds[k].toDouble()
                a11 += wk * phi1 * phi1
                a12 += wk * phi1 * phi2
                a22 += wk * phi2 * phi2
                b1 += wk * phi1 * y
                b2 += wk * phi2 * y
            }
            val det = a11 * a22 - a12 * a12
            if (abs(det) > 1e-9) {
                c1 = (b1 * a22 - b2 * a12) / det
                c2 = (a11 * b2 - a12 * b1) / det
            }
            // Hạ trọng số điểm nhiễu (Huber-like)
            for (k in ts.indices) {
                val t = ts[k].toDouble()
                val pred = c1 * t * (1.0 - t) + c2 * t * t * (1.0 - t)
                val resid = abs(ds[k] - pred)
                weights[k] = if (resid <= 4.0) 1.0 else (4.0 / resid)
            }
        }

        var maxAbs = 0f
        for (step in 1..15) {
            val t = step / 16f
            val d = abs((c1 * t * (1f - t) + c2 * t * t * (1f - t)).toFloat())
            if (d > maxAbs) maxAbs = d
        }
        // Chặn độ cong vô lý (> maxSearchPx) -> an toàn tuyệt đối không bóp méo ảnh
        if (maxAbs > maxSearchPx * 1.05f) {
            return EdgeCurve(a, b, nx, ny, 0f, 0f, 0f)
        }
        return EdgeCurve(a, b, nx, ny, c1.toFloat(), c2.toFloat(), maxAbs)
    }

    private fun estimatePaperColor(
        argb: IntArray, w: Int, h: Int,
        tl: NormPoint, tr: NormPoint, br: NormPoint, bl: NormPoint
    ): FloatArray {
        val rs = ArrayList<Int>(49)
        val gs = ArrayList<Int>(49)
        val bs = ArrayList<Int>(49)
        for (iy in 1..7) {
            val v = iy / 8f
            for (ix in 1..7) {
                val u = ix / 8f
                val px = ((1 - u) * (1 - v) * tl.x + u * (1 - v) * tr.x + u * v * br.x + (1 - u) * v * bl.x).roundToInt()
                val py = ((1 - u) * (1 - v) * tl.y + u * (1 - v) * tr.y + u * v * br.y + (1 - u) * v * bl.y).roundToInt()
                if (px in 0 until w && py in 0 until h) {
                    val c = argb[py * w + px]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    val lum = (77 * r + 150 * g + 29 * b) shr 8
                    val mx = max(r, max(g, b))
                    val mn = min(r, min(g, b))
                    if (lum > 90 && (mx - mn) < 55) {
                        rs.add(r); gs.add(g); bs.add(b)
                    }
                }
            }
        }
        if (rs.isEmpty()) return floatArrayOf(220f, 220f, 220f)
        rs.sort(); gs.sort(); bs.sort()
        val p70 = (rs.size * 7) / 10
        return floatArrayOf(rs[p70].toFloat(), gs[p70].toFloat(), bs[p70].toFloat())
    }

    private fun sampleRgb(argb: IntArray, w: Int, h: Int, x: Float, y: Float): FloatArray? {
        val ix = x.roundToInt()
        val iy = y.roundToInt()
        if (ix !in 0 until w || iy !in 0 until h) return null
        val c = argb[iy * w + ix]
        return floatArrayOf(((c shr 16) and 0xFF).toFloat(), ((c shr 8) and 0xFF).toFloat(), (c and 0xFF).toFloat())
    }

    private fun rgbDist(a: FloatArray, b: FloatArray): Float {
        val dr = a[0] - b[0]; val dg = a[1] - b[1]; val db = a[2] - b[2]
        return sqrt(dr * dr + dg * dg + db * db)
    }
}
