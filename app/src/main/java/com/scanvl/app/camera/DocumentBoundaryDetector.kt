package com.scanvl.app.camera

import com.scanvl.app.nativecore.ScanVlNative
import java.nio.ByteBuffer
import java.util.Arrays
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Điểm tọa độ chuẩn hóa (0f..1f) bất biến, thuần Kotlin -> tối ưu Compose skipping và chạy được JVM Unit Test.
 */
data class NormPoint(val x: Float, val y: Float)

/**
 * Hướng dẫn góc chụp / trạng thái chất lượng khung ngắm trên Live Camera.
 */
enum class ScanGuidance(val message: String?) {
    NONE(null),
    SEARCHING("Đặt tài liệu gọn trong khung hình"),
    TOO_CLOSE("Đưa máy ra xa hơn để không mất mép giấy"),
    TOO_FAR("Đưa máy lại gần tài liệu hơn"),
    TOO_TILTED("Giữ máy thẳng hơn để giảm méo góc"),
    BLURRY("Giữ yên máy để lấy nét rõ hơn"),
    READY("Đã khóa 4 góc — giữ yên để chụp")
}

/**
 * Kết quả nhận diện khung tài liệu Cấp 1 kèm độ tin cậy (0f..1f) và đánh giá chất lượng khung ngắm.
 */
data class DocumentCornersNorm(
    val topLeft: NormPoint,
    val topRight: NormPoint,
    val bottomRight: NormPoint,
    val bottomLeft: NormPoint,
    val frameWidth: Int = 480,
    val frameHeight: Int = 640,
    val isDetected: Boolean = false,
    val confidence: Float = 0f,
    val blurScore: Float = 100f,
    val guidance: ScanGuidance = ScanGuidance.SEARCHING
) {
    fun isFullFrame(eps: Float = 0.015f): Boolean =
        topLeft.x <= eps && topLeft.y <= eps &&
            topRight.x >= 1f - eps && topRight.y <= eps &&
            bottomRight.x >= 1f - eps && bottomRight.y >= 1f - eps &&
            bottomLeft.x <= eps && bottomLeft.y >= 1f - eps

    companion object {
        fun fullFrame(frameW: Int = 480, frameH: Int = 640): DocumentCornersNorm = DocumentCornersNorm(
            topLeft = NormPoint(0f, 0f),
            topRight = NormPoint(1f, 0f),
            bottomRight = NormPoint(1f, 1f),
            bottomLeft = NormPoint(0f, 1f),
            frameWidth = frameW.coerceAtLeast(1),
            frameHeight = frameH.coerceAtLeast(1),
            isDetected = false,
            confidence = 0f,
            guidance = ScanGuidance.NONE
        )

        fun notDetected(
            frameW: Int = 480,
            frameH: Int = 640,
            blurScore: Float = 100f,
            guidance: ScanGuidance = ScanGuidance.SEARCHING
        ): DocumentCornersNorm = DocumentCornersNorm(
            topLeft = NormPoint(0.08f, 0.12f),
            topRight = NormPoint(0.92f, 0.12f),
            bottomRight = NormPoint(0.92f, 0.88f),
            bottomLeft = NormPoint(0.08f, 0.88f),
            frameWidth = frameW.coerceAtLeast(1),
            frameHeight = frameH.coerceAtLeast(1),
            isDetected = false,
            confidence = 0f,
            blurScore = blurScore,
            guidance = guidance
        )
    }
}

/**
 * Bộ đệm tái sử dụng cho phân tích khung hình live camera (0 Bitmap, 0 GC churn mỗi frame).
 */
class DetectionWorkspace(val maxDim: Int = 180) {
    private val maxPixels = maxDim * maxDim
    val yPlane = ByteArray(maxPixels)
    val uPlane = ByteArray(maxPixels)
    val vPlane = ByteArray(maxPixels)

    val closedY = ByteArray(maxPixels)
    val logY = ByteArray(maxPixels)
    val smoothLogY = ByteArray(maxPixels)
    val tempMorph = ByteArray(maxPixels)
    val smoothU = ByteArray(maxPixels)
    val smoothV = ByteArray(maxPixels)

    val gradMag = FloatArray(maxPixels)
    val gradGx = FloatArray(maxPixels)
    val gradGy = FloatArray(maxPixels)
    val nmsMag = FloatArray(maxPixels)
    val edges = ByteArray(maxPixels)
    val queue = IntArray(maxPixels)

    // Bộ đệm Hough Polar (180 độ x (2 * maxRho + 1))
    val maxRho = ceil(hypot(maxDim.toDouble(), maxDim.toDouble())).toInt() + 2
    val numRho = 2 * maxRho + 1
    val houghAccum = IntArray(180 * numRho)

    // Bộ đệm nhánh 2 (Region-based Connected Component fallback)
    val hist = IntArray(256)
    val mask = ByteArray(maxPixels)
    val labels = IntArray(maxPixels)
}

/**
 * CẤP ĐỘ 1 — BỘ NHẬN DIỆN BIÊN TÀI LIỆU ĐA TÍN HIỆU (Multi-Channel Edge + Hough 4-Line + Region Quad + Confidence Scorer):
 * 1. Đọc đa kênh Y + U + V (nhận diện tốt cả hóa đơn màu trên bàn xám lẫn giấy trắng trên bàn sáng).
 * 2. Morphological Closing 5x5 tách 1D trên Y -> xóa sạch chữ viết & đường kẻ bảng trước khi dò biên.
 * 3. Multi-channel Canny Edge (Sobel đa kênh + NMS + Hysteresis theo phân vị tự thích ứng).
 * 4. Hai nhánh sinh ứng viên tứ giác bổ trợ nhau:
 *    - Nhánh 1: Gradient-Guided Polar Hough + Least-Squares Line Refinement -> tìm chính xác 4 giao điểm cạnh
 *      (hoạt động tốt khi chụp nghiêng sâu 45-50°, khi có bóng đổ cắt ngang giấy, hoặc khi 1 góc bị che nhẹ).
 *    - Nhánh 2: Adaptive Otsu Connected Component + Convex Hull + Optimal 4-Edge Collapse.
 * 5. Chấm điểm độ tin cậy 4 tiêu chí (KHÔNG mặc định lấy hình chữ nhật lớn nhất):
 *    Edge Support (45%) + Inside/Outside Contrast Consistency (25%) + Hình học (20%) + Đồng nhất nền trong (10%).
 * 6. Đo độ sắc nét (Laplacian Variance) và hướng dẫn góc chụp thời gian thực.
 */
object DocumentBoundaryDetector {

    private const val NUM_THETA = 180
    private const val CONFIDENCE_ACCEPT = 0.54f
    private const val BLUR_THRESHOLD = 14f

    private val COS_TABLE = FloatArray(NUM_THETA) { deg -> cos(deg * PI / 180.0).toFloat() }
    private val SIN_TABLE = FloatArray(NUM_THETA) { deg -> sin(deg * PI / 180.0).toFloat() }

    /**
     * Bảng tra Log-Luminance (Retinex): I = Reflectance * Illumination -> log(I) = log(R) + log(L).
     * Giúp biên giấy trong vùng bóng đổ có cường độ ngang bằng vùng sáng và triệt tiêu đường bóng mềm cắt ngang trang.
     */
    private val LOG_LUT = ByteArray(256) { v ->
        val num = ln((v + 12.0) / 12.0)
        val den = ln(267.0 / 12.0)
        ((num / den) * 255.0).roundToInt().coerceIn(0, 255).toByte()
    }

    private data class PolarLine(
        val nx: Float, // Pháp tuyến đơn vị (cos theta)
        val ny: Float, // (sin theta)
        val rho: Float, // Khoảng cách signed từ gốc (nx * x + ny * y = rho)
        val thetaDeg: Int,
        val votes: Float,
        val isBorderFallback: Boolean = false
    )

    private data class QuadCandidate(
        val tl: NormPoint,
        val tr: NormPoint,
        val br: NormPoint,
        val bl: NormPoint
    )

    /**
     * Nhận diện trực tiếp từ 3 mặt phẳng YUV_420_888 của CameraX ImageAnalysis (0 Bitmap allocation).
     */
    fun detectFromYuv(
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer?,
        vBuffer: ByteBuffer?,
        width: Int,
        height: Int,
        yRowStride: Int,
        yPixelStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        rotationDegrees: Int,
        workspace: DetectionWorkspace = DetectionWorkspace()
    ): DocumentCornersNorm {
        val rot = ((rotationDegrees % 360) + 360) % 360
        val rotW = if (rot == 90 || rot == 270) height else width
        val rotH = if (rot == 90 || rot == 270) width else height

        // U4: Đo độ mờ sắc nét trên vùng trung tâm độ phân giải gốc (480–640px) thay vì thu nhỏ 180px
        val hiResBlur = ScanVlNative.computeBlurScoreYuv(yBuffer, width, height, yRowStride, yPixelStride)
            ?: computeBlurScoreYuvNative(yBuffer, width, height, yRowStride, yPixelStride)

        // U1: Ưu tiên mô hình Neural DocAligner (LCNet100 + BiFPN, Apache-2.0) chạy trên lõi C++ NEON
        if (ScanVlNative.isNeuralReady) {
            val neural = ScanVlNative.detectNeuralFromYuv(
                yBuffer, uBuffer, vBuffer,
                width, height, yRowStride, yPixelStride, uvRowStride, uvPixelStride, rot
            )
            if (neural != null) {
                if (neural.isDetected) {
                    val ordered = orderNormalizedQuad(neural.topLeft, neural.topRight, neural.bottomRight, neural.bottomLeft)
                    if (ordered != null) {
                        val guide = evaluateGuidance(ordered[0], ordered[1], ordered[2], ordered[3], neural.confidence, hiResBlur)
                        return DocumentCornersNorm(
                            topLeft = ordered[0],
                            topRight = ordered[1],
                            bottomRight = ordered[2],
                            bottomLeft = ordered[3],
                            frameWidth = rotW,
                            frameHeight = rotH,
                            isDetected = true,
                            confidence = neural.confidence,
                            blurScore = hiResBlur,
                            guidance = guide
                        )
                    }
                } else if (neural.confidence < 0.22f) {
                    // Mạng neural khẳng định chắc chắn không có tài liệu (tránh nhận nhầm kệ sách/bàn trống)
                    val guide = if (hiResBlur < BLUR_THRESHOLD) ScanGuidance.BLURRY else ScanGuidance.SEARCHING
                    return DocumentCornersNorm.notDetected(rotW, rotH, hiResBlur, guide)
                }
            }
        }

        val maxDim = workspace.maxDim
        val scale = maxDim.toFloat() / max(rotW, rotH)
        val sw = (rotW * scale).roundToInt().coerceIn(32, maxDim)
        val sh = (rotH * scale).roundToInt().coerceIn(32, maxDim)

        val yArr = workspace.yPlane
        val uArr = workspace.uPlane
        val vArr = workspace.vPlane
        val yLimit = yBuffer.limit()
        val uLimit = uBuffer?.limit() ?: 0
        val vLimit = vBuffer?.limit() ?: 0
        val hasUv = uBuffer != null && vBuffer != null && uvRowStride > 0 && uvPixelStride > 0

        var dstIdx = 0
        for (dy in 0 until sh) {
            val ry = (dy * rotH) / sh
            for (dx in 0 until sw) {
                val rx = (dx * rotW) / sw
                val srcX: Int
                val srcY: Int
                when (rot) {
                    90 -> {
                        srcX = ry
                        srcY = height - 1 - rx
                    }
                    180 -> {
                        srcX = width - 1 - rx
                        srcY = height - 1 - ry
                    }
                    270 -> {
                        srcX = width - 1 - ry
                        srcY = rx
                    }
                    else -> {
                        srcX = rx
                        srcY = ry
                    }
                }
                val yPos = srcY * yRowStride + srcX * yPixelStride
                yArr[dstIdx] = if (yPos in 0 until yLimit) yBuffer.get(yPos) else 0

                if (hasUv) {
                    val uvPos = (srcY shr 1) * uvRowStride + (srcX shr 1) * uvPixelStride
                    uArr[dstIdx] = if (uvPos in 0 until uLimit) uBuffer!!.get(uvPos) else 128.toByte()
                    vArr[dstIdx] = if (uvPos in 0 until vLimit) vBuffer!!.get(uvPos) else 128.toByte()
                } else {
                    uArr[dstIdx] = 128.toByte()
                    vArr[dstIdx] = 128.toByte()
                }
                dstIdx++
            }
        }

        val fallback = detectFromYuvGrid(yArr, uArr, vArr, sw, sh, rotW, rotH, workspace)
        return fallback.copy(
            blurScore = hiResBlur,
            guidance = if (fallback.isDetected) {
                evaluateGuidance(fallback.topLeft, fallback.topRight, fallback.bottomRight, fallback.bottomLeft, fallback.confidence, hiResBlur)
            } else if (hiResBlur < BLUR_THRESHOLD) {
                ScanGuidance.BLURRY
            } else {
                fallback.guidance
            }
        )
    }

    /**
     * Sắp xếp & kiểm tra tính lồi cho 4 đỉnh tọa độ chuẩn hóa [0..1] (dùng cho kết quả Neural DocAligner).
     */
    fun orderNormalizedQuad(p1: NormPoint, p2: NormPoint, p3: NormPoint, p4: NormPoint): Array<NormPoint>? {
        val ordered = orderQuadPoints(
            NormPoint(p1.x * 1000f, p1.y * 1000f),
            NormPoint(p2.x * 1000f, p2.y * 1000f),
            NormPoint(p3.x * 1000f, p3.y * 1000f),
            NormPoint(p4.x * 1000f, p4.y * 1000f),
            1001, 1001
        ) ?: return null
        if (!isPlausibleQuad(ordered, minEdge = 110f)) return null
        return arrayOf(
            NormPoint((ordered.tl.x / 1000f).coerceIn(0f, 1f), (ordered.tl.y / 1000f).coerceIn(0f, 1f)),
            NormPoint((ordered.tr.x / 1000f).coerceIn(0f, 1f), (ordered.tr.y / 1000f).coerceIn(0f, 1f)),
            NormPoint((ordered.br.x / 1000f).coerceIn(0f, 1f), (ordered.br.y / 1000f).coerceIn(0f, 1f)),
            NormPoint((ordered.bl.x / 1000f).coerceIn(0f, 1f), (ordered.bl.y / 1000f).coerceIn(0f, 1f))
        )
    }

    fun evaluateGuidanceFor(
        tl: NormPoint,
        tr: NormPoint,
        br: NormPoint,
        bl: NormPoint,
        confidence: Float,
        blurScore: Float
    ): ScanGuidance = evaluateGuidance(tl, tr, br, bl, confidence, blurScore)

    private fun computeBlurScoreYuvNative(
        yBuffer: ByteBuffer, width: Int, height: Int, yRowStride: Int, yPixelStride: Int
    ): Float {
        if (width < 16 || height < 16) return 100f
        val limit = yBuffer.limit()
        val x0 = max(1, (width * 20) / 100)
        val x1 = min(width - 2, (width * 80) / 100)
        val y0 = max(1, (height * 20) / 100)
        val y1 = min(height - 2, (height * 80) / 100)
        var sum = 0.0
        var sumSq = 0.0
        var cnt = 0
        for (py in y0..y1 step 3) {
            val rUp = (py - 1) * yRowStride
            val rMid = py * yRowStride
            val rDn = (py + 1) * yRowStride
            if (rDn + (x1 + 1) * yPixelStride >= limit) break
            for (px in x0..x1 step 3) {
                val xo = px * yPixelStride
                val lap = 4 * (yBuffer.get(rMid + xo).toInt() and 0xFF) -
                    (yBuffer.get(rMid + xo - yPixelStride).toInt() and 0xFF) -
                    (yBuffer.get(rMid + xo + yPixelStride).toInt() and 0xFF) -
                    (yBuffer.get(rUp + xo).toInt() and 0xFF) -
                    (yBuffer.get(rDn + xo).toInt() and 0xFF)
                sum += lap
                sumSq += lap * lap
                cnt++
            }
        }
        if (cnt <= 1) return 100f
        val mean = sum / cnt
        return sqrt(max(0.0, sumSq / cnt - mean * mean)).toFloat()
    }

    /**
     * Nhận diện trực tiếp từ mảng pixel ARGB (dùng cho ảnh chụp sau khi giải mã và Unit Test JVM).
     */
    fun detectFromArgb(
        argb: IntArray,
        width: Int,
        height: Int,
        workspace: DetectionWorkspace = DetectionWorkspace()
    ): DocumentCornersNorm {
        val maxDim = workspace.maxDim
        val scale = maxDim.toFloat() / max(width, height)
        val sw = (width * scale).roundToInt().coerceIn(32, maxDim)
        val sh = (height * scale).roundToInt().coerceIn(32, maxDim)

        val yArr = workspace.yPlane
        val uArr = workspace.uPlane
        val vArr = workspace.vPlane

        var dstIdx = 0
        for (dy in 0 until sh) {
            val sy = (dy * height) / sh
            val rowOff = sy * width
            for (dx in 0 until sw) {
                val sx = (dx * width) / sw
                val c = argb[rowOff + sx]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val y = ((77 * r + 150 * g + 29 * b) shr 8).coerceIn(0, 255)
                val u = (((-43 * r - 85 * g + 128 * b) shr 8) + 128).coerceIn(0, 255)
                val v = (((128 * r - 107 * g - 21 * b) shr 8) + 128).coerceIn(0, 255)
                yArr[dstIdx] = y.toByte()
                uArr[dstIdx] = u.toByte()
                vArr[dstIdx] = v.toByte()
                dstIdx++
            }
        }

        return detectFromYuvGrid(yArr, uArr, vArr, sw, sh, width, height, workspace)
    }

    /**
     * Lõi nhận diện thuần JVM hoạt động trực tiếp trên lưới đa kênh (Y, U, V) kích thước [sw] x [sh].
     */
    fun detectFromYuvGrid(
        yArr: ByteArray,
        uArr: ByteArray,
        vArr: ByteArray,
        sw: Int,
        sh: Int,
        frameW: Int = sw,
        frameH: Int = sh,
        workspace: DetectionWorkspace = DetectionWorkspace()
    ): DocumentCornersNorm {
        val total = sw * sh
        if (sw < 24 || sh < 24 || yArr.size < total) {
            return DocumentCornersNorm.notDetected(frameW, frameH)
        }

        // Đo độ sắc nét (Laplacian Variance) trên vùng giữa của Y gốc (chưa làm mờ)
        val blurScore = computeBlurScore(yArr, sw, sh)

        // 1. Morphological Closing 5x5 tách 1D trên Y để xóa chữ viết & bảng kẻ, giữ nguyên mép giấy
        morphClose5x5(yArr, workspace.tempMorph, workspace.closedY, sw, sh)
        // Chuyển sang miền Log-Luminance để cân bằng biên giấy trong vùng bóng đổ và vùng sáng
        val closedY = workspace.closedY
        val logY = workspace.logY
        for (i in 0 until total) {
            logY[i] = LOG_LUT[closedY[i].toInt() and 0xFF]
        }
        // Làm mịn Gaussian 3x3 trên Log-Y để khử bậc thang pixel ở cạnh nghiêng (cho góc Sobel liên tục 0..180°)
        gaussianBlur3x3(logY, workspace.tempMorph, workspace.smoothLogY, sw, sh)
        // Làm mịn nhẹ 3x3 cho kênh màu U, V (khử nhiễu ánh sáng yếu)
        boxBlur3x3(uArr, workspace.smoothU, sw, sh)
        boxBlur3x3(vArr, workspace.smoothV, sw, sh)

        val smoothLogY = workspace.smoothLogY
        val smoothU = workspace.smoothU
        val smoothV = workspace.smoothV

        // 2. Tính Sobel Gradient đa kênh (Log-Y + 1.6*U + 1.6*V) + Non-Maximum Suppression + Adaptive Canny
        val gradMag = workspace.gradMag
        val gradGx = workspace.gradGx
        val gradGy = workspace.gradGy
        val nmsMag = workspace.nmsMag
        val edges = workspace.edges

        val edgeCount = computeMultiChannelCanny(
            smoothLogY, smoothU, smoothV, sw, sh,
            gradMag, gradGx, gradGy, nmsMag, edges, workspace.queue
        )

        val candidates = ArrayList<QuadCandidate>(48)

        // 3. Nhánh 1: Gradient-Guided Polar Hough Transform -> tìm 4 đường thẳng cạnh giấy & 4 giao điểm
        if (edgeCount >= 40) {
            val houghLines = detectGradientHoughLines(edges, gradGx, gradGy, gradMag, sw, sh, workspace)
            generateQuadsFromLines(houghLines, sw, sh, candidates)
        }

        // 4. Nhánh 2: Region-Based Adaptive Otsu trên Log-Y (kháng bóng đổ) + Convex Hull + 4-Edge Collapse
        generateRegionQuadCandidate(logY, sw, sh, workspace)?.let { candidates.add(it) }

        if (candidates.isEmpty()) {
            val guide = if (blurScore < BLUR_THRESHOLD) ScanGuidance.BLURRY else ScanGuidance.SEARCHING
            return DocumentCornersNorm.notDetected(frameW, frameH, blurScore, guide)
        }

        // 5. Chấm điểm độ tin cậy 4 tiêu chí — KHÔNG mặc định lấy hình chữ nhật lớn nhất
        var bestQuad: QuadCandidate? = null
        var bestScore = 0f

        for (q in candidates) {
            val score = scoreCandidate(q, logY, closedY, smoothU, smoothV, gradMag, gradGx, gradGy, edges, sw, sh)
            if (score > bestScore) {
                bestScore = score
                bestQuad = q
            }
        }

        if (bestQuad == null || bestScore < CONFIDENCE_ACCEPT) {
            val guide = if (blurScore < BLUR_THRESHOLD) ScanGuidance.BLURRY else ScanGuidance.SEARCHING
            return DocumentCornersNorm.notDetected(frameW, frameH, blurScore, guide)
        }

        val invW = 1f / (sw - 1).toFloat()
        val invH = 1f / (sh - 1).toFloat()
        val tl = NormPoint((bestQuad.tl.x * invW).coerceIn(0f, 1f), (bestQuad.tl.y * invH).coerceIn(0f, 1f))
        val tr = NormPoint((bestQuad.tr.x * invW).coerceIn(0f, 1f), (bestQuad.tr.y * invH).coerceIn(0f, 1f))
        val br = NormPoint((bestQuad.br.x * invW).coerceIn(0f, 1f), (bestQuad.br.y * invH).coerceIn(0f, 1f))
        val bl = NormPoint((bestQuad.bl.x * invW).coerceIn(0f, 1f), (bestQuad.bl.y * invH).coerceIn(0f, 1f))

        val guidance = evaluateGuidance(tl, tr, br, bl, bestScore, blurScore)

        return DocumentCornersNorm(
            topLeft = tl,
            topRight = tr,
            bottomRight = br,
            bottomLeft = bl,
            frameWidth = frameW,
            frameHeight = frameH,
            isDetected = true,
            confidence = bestScore.coerceIn(0f, 1f),
            blurScore = blurScore,
            guidance = guidance
        )
    }

    // -------------------------------------------------------------------------
    // Bước 1: Morphological Closing 5x5 tách 1D (O(N), 0 allocation) & Box Blur 3x3
    // -------------------------------------------------------------------------
    private fun morphClose5x5(src: ByteArray, tmp: ByteArray, dst: ByteArray, sw: Int, sh: Int) {
        // Dilate 1D ngang (radius 2)
        for (y in 0 until sh) {
            val row = y * sw
            for (x in 0 until sw) {
                var m = 0
                val x0 = max(0, x - 2)
                val x1 = min(sw - 1, x + 2)
                for (k in x0..x1) {
                    val v = src[row + k].toInt() and 0xFF
                    if (v > m) m = v
                }
                tmp[row + x] = m.toByte()
            }
        }
        // Dilate 1D dọc (radius 2) -> dst
        for (y in 0 until sh) {
            val y0 = max(0, y - 2)
            val y1 = min(sh - 1, y + 2)
            val row = y * sw
            for (x in 0 until sw) {
                var m = 0
                for (k in y0..y1) {
                    val v = tmp[k * sw + x].toInt() and 0xFF
                    if (v > m) m = v
                }
                dst[row + x] = m.toByte()
            }
        }
        // Erode 1D ngang (radius 2) -> tmp
        for (y in 0 until sh) {
            val row = y * sw
            for (x in 0 until sw) {
                var m = 255
                val x0 = max(0, x - 2)
                val x1 = min(sw - 1, x + 2)
                for (k in x0..x1) {
                    val v = dst[row + k].toInt() and 0xFF
                    if (v < m) m = v
                }
                tmp[row + x] = m.toByte()
            }
        }
        // Erode 1D dọc (radius 2) + làm mịn nhẹ 3x3 -> dst
        for (y in 0 until sh) {
            val y0 = max(0, y - 2)
            val y1 = min(sh - 1, y + 2)
            val row = y * sw
            for (x in 0 until sw) {
                var m = 255
                for (k in y0..y1) {
                    val v = tmp[k * sw + x].toInt() and 0xFF
                    if (v < m) m = v
                }
                dst[row + x] = m.toByte()
            }
        }
    }

    private fun gaussianBlur3x3(src: ByteArray, tmp: ByteArray, dst: ByteArray, sw: Int, sh: Int) {
        // Tách 1D [1, 2, 1] / 4 theo ngang -> tmp
        for (y in 0 until sh) {
            val row = y * sw
            for (x in 0 until sw) {
                val xL = if (x > 0) x - 1 else 0
                val xR = if (x < sw - 1) x + 1 else sw - 1
                val v = (src[row + xL].toInt() and 0xFF) +
                    ((src[row + x].toInt() and 0xFF) shl 1) +
                    (src[row + xR].toInt() and 0xFF)
                tmp[row + x] = ((v + 2) shr 2).toByte()
            }
        }
        // Tách 1D [1, 2, 1] / 4 theo dọc -> dst
        for (y in 0 until sh) {
            val rUp = (if (y > 0) y - 1 else 0) * sw
            val rMid = y * sw
            val rDn = (if (y < sh - 1) y + 1 else sh - 1) * sw
            for (x in 0 until sw) {
                val v = (tmp[rUp + x].toInt() and 0xFF) +
                    ((tmp[rMid + x].toInt() and 0xFF) shl 1) +
                    (tmp[rDn + x].toInt() and 0xFF)
                dst[rMid + x] = ((v + 2) shr 2).toByte()
            }
        }
    }

    private fun boxBlur3x3(src: ByteArray, dst: ByteArray, sw: Int, sh: Int) {
        for (y in 0 until sh) {
            val yUp = if (y > 0) y - 1 else 0
            val yDn = if (y < sh - 1) y + 1 else sh - 1
            val rUp = yUp * sw
            val rMid = y * sw
            val rDn = yDn * sw
            for (x in 0 until sw) {
                val xL = if (x > 0) x - 1 else 0
                val xR = if (x < sw - 1) x + 1 else sw - 1
                val s =
                    (src[rUp + xL].toInt() and 0xFF) + (src[rUp + x].toInt() and 0xFF) + (src[rUp + xR].toInt() and 0xFF) +
                    (src[rMid + xL].toInt() and 0xFF) + (src[rMid + x].toInt() and 0xFF) + (src[rMid + xR].toInt() and 0xFF) +
                    (src[rDn + xL].toInt() and 0xFF) + (src[rDn + x].toInt() and 0xFF) + (src[rDn + xR].toInt() and 0xFF)
                dst[rMid + x] = (s / 9).toByte()
            }
        }
    }

    // -------------------------------------------------------------------------
    // Bước 2: Multi-Channel Sobel + NMS + Adaptive Hysteresis Canny
    // -------------------------------------------------------------------------
    private fun computeMultiChannelCanny(
        y: ByteArray,
        u: ByteArray,
        v: ByteArray,
        sw: Int,
        sh: Int,
        gradMag: FloatArray,
        gradGx: FloatArray,
        gradGy: FloatArray,
        nmsMag: FloatArray,
        edges: ByteArray,
        queue: IntArray
    ): Int {
        val total = sw * sh
        Arrays.fill(gradMag, 0, total, 0f)
        Arrays.fill(nmsMag, 0, total, 0f)
        Arrays.fill(edges, 0, total, 0.toByte())

        val magHist = IntArray(256)
        var nonZero = 0

        for (py in 1 until sh - 1) {
            val rUp = (py - 1) * sw
            val rMid = py * sw
            val rDn = (py + 1) * sw
            for (px in 1 until sw - 1) {
                val idx = rMid + px

                // Sobel trên Y
                val yTL = y[rUp + px - 1].toInt() and 0xFF
                val yTC = y[rUp + px].toInt() and 0xFF
                val yTR = y[rUp + px + 1].toInt() and 0xFF
                val yML = y[rMid + px - 1].toInt() and 0xFF
                val yMR = y[rMid + px + 1].toInt() and 0xFF
                val yBL = y[rDn + px - 1].toInt() and 0xFF
                val yBC = y[rDn + px].toInt() and 0xFF
                val yBR = y[rDn + px + 1].toInt() and 0xFF

                var bestGx = (-yTL + yTR - 2 * yML + 2 * yMR - yBL + yBR).toFloat()
                var bestGy = (-yTL - 2 * yTC - yTR + yBL + 2 * yBC + yBR).toFloat()
                var bestMag = hypot(bestGx, bestGy)

                // Sobel trên U (nhân trọng số 1.6 để nhạy với biên hóa đơn màu/bàn gỗ)
                val uTL = u[rUp + px - 1].toInt() and 0xFF
                val uTC = u[rUp + px].toInt() and 0xFF
                val uTR = u[rUp + px + 1].toInt() and 0xFF
                val uML = u[rMid + px - 1].toInt() and 0xFF
                val uMR = u[rMid + px + 1].toInt() and 0xFF
                val uBL = u[rDn + px - 1].toInt() and 0xFF
                val uBC = u[rDn + px].toInt() and 0xFF
                val uBR = u[rDn + px + 1].toInt() and 0xFF

                val gxU = (-uTL + uTR - 2 * uML + 2 * uMR - uBL + uBR) * 1.6f
                val gyU = (-uTL - 2 * uTC - uTR + uBL + 2 * uBC + uBR) * 1.6f
                val magU = hypot(gxU, gyU)
                if (magU > bestMag) {
                    bestMag = magU
                    bestGx = gxU
                    bestGy = gyU
                }

                // Sobel trên V
                val vTL = v[rUp + px - 1].toInt() and 0xFF
                val vTC = v[rUp + px].toInt() and 0xFF
                val vTR = v[rUp + px + 1].toInt() and 0xFF
                val vML = v[rMid + px - 1].toInt() and 0xFF
                val vMR = v[rMid + px + 1].toInt() and 0xFF
                val vBL = v[rDn + px - 1].toInt() and 0xFF
                val vBC = v[rDn + px].toInt() and 0xFF
                val vBR = v[rDn + px + 1].toInt() and 0xFF

                val gxV = (-vTL + vTR - 2 * vML + 2 * vMR - vBL + vBR) * 1.6f
                val gyV = (-vTL - 2 * vTC - vTR + vBL + 2 * vBC + vBR) * 1.6f
                val magV = hypot(gxV, gyV)
                if (magV > bestMag) {
                    bestMag = magV
                    bestGx = gxV
                    bestGy = gyV
                }

                gradGx[idx] = bestGx
                gradGy[idx] = bestGy
                gradMag[idx] = bestMag
            }
        }

        // Non-Maximum Suppression (mỏng biên còn 1 pixel)
        for (py in 1 until sh - 1) {
            val rMid = py * sw
            for (px in 1 until sw - 1) {
                val idx = rMid + px
                val m = gradMag[idx]
                if (m < 14f) continue
                val gx = gradGx[idx]
                val gy = gradGy[idx]
                var angle = atan2(gy, gx) * (180f / PI.toFloat())
                if (angle < 0f) angle += 180f

                val m1: Float
                val m2: Float
                when {
                    angle < 22.5f || angle >= 157.5f -> {
                        m1 = gradMag[idx - 1]; m2 = gradMag[idx + 1]
                    }
                    angle < 67.5f -> {
                        m1 = gradMag[idx - sw - 1]; m2 = gradMag[idx + sw + 1]
                    }
                    angle < 112.5f -> {
                        m1 = gradMag[idx - sw]; m2 = gradMag[idx + sw]
                    }
                    else -> {
                        m1 = gradMag[idx - sw + 1]; m2 = gradMag[idx + sw - 1]
                    }
                }
                if (m >= m1 && m >= m2) {
                    nmsMag[idx] = m
                    val bin = (m * 0.25f).toInt().coerceIn(0, 255)
                    magHist[bin]++
                    nonZero++
                }
            }
        }

        if (nonZero < 30) return 0

        // Chọn ngưỡng tự thích ứng theo phân vị top 25% của pixel biên NMS (nhạy cả giấy trắng/bàn sáng)
        val targetStrong = max(35, (nonZero * 0.24f).toInt())
        var acc = 0
        var highBin = 255
        for (b in 255 downTo 0) {
            acc += magHist[b]
            if (acc >= targetStrong) {
                highBin = b
                break
            }
        }
        val highThresh = max(24f, highBin * 4f)
        val lowThresh = max(14f, highThresh * 0.42f)

        // Hysteresis BFS
        var head = 0
        var tail = 0
        for (py in 1 until sh - 1) {
            val row = py * sw
            for (px in 1 until sw - 1) {
                val idx = row + px
                val m = nmsMag[idx]
                if (m >= highThresh) {
                    edges[idx] = 2
                    queue[tail++] = idx
                } else if (m >= lowThresh) {
                    edges[idx] = 1
                }
            }
        }

        while (head < tail) {
            val cur = queue[head++]
            val cx = cur % sw
            val cy = cur / sw
            for (dy in -1..1) {
                val ny = cy + dy
                if (ny <= 0 || ny >= sh - 1) continue
                val nRow = ny * sw
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = cx + dx
                    if (nx <= 0 || nx >= sw - 1) continue
                    val nIdx = nRow + nx
                    if (edges[nIdx].toInt() == 1) {
                        edges[nIdx] = 2
                        queue[tail++] = nIdx
                    }
                }
            }
        }

        // Xóa weak edges không nối vào strong edges
        var strongCount = 0
        for (i in 0 until total) {
            if (edges[i].toInt() == 2) {
                edges[i] = 1
                strongCount++
            } else {
                edges[i] = 0
            }
        }
        return strongCount
    }

    // -------------------------------------------------------------------------
    // Bước 3: Gradient-Guided Polar Hough Transform + Least-Squares Line Refinement
    // -------------------------------------------------------------------------
    private fun detectGradientHoughLines(
        edges: ByteArray,
        gradGx: FloatArray,
        gradGy: FloatArray,
        gradMag: FloatArray,
        sw: Int,
        sh: Int,
        ws: DetectionWorkspace
    ): List<PolarLine> {
        val maxRho = ws.maxRho
        val numRho = ws.numRho
        val accum = ws.houghAccum
        Arrays.fill(accum, 0, NUM_THETA * numRho, 0)

        // Vote theo hướng pháp tuyến gradient ±6 độ -> nhanh 15x & gom đủ phiếu cho cả cạnh nghiêng sâu 8°..50°
        for (y in 2 until sh - 2) {
            val row = y * sw
            for (x in 2 until sw - 2) {
                val idx = row + x
                if (edges[idx].toInt() == 0) continue
                var theta = (atan2(gradGy[idx], gradGx[idx]) * (180f / PI.toFloat())).roundToInt()
                theta = ((theta % NUM_THETA) + NUM_THETA) % NUM_THETA

                for (dt in -6..6) {
                    val t = (theta + dt + NUM_THETA) % NUM_THETA
                    val rho = (x * COS_TABLE[t] + y * SIN_TABLE[t]).roundToInt() + maxRho
                    if (rho in 0 until numRho) {
                        accum[t * numRho + rho]++
                    }
                }
            }
        }

        // Thu thập các cực đại cục bộ mạnh trong không gian Hough (xử lý đúng khớp wrap 0° <-> 179° đảo dấu rho)
        val minVotes = max(10, (min(sw, sh) * 0.11f).toInt())
        val peaks = ArrayList<IntArray>(96) // [theta, rhoIdx, votes]

        for (t in 0 until NUM_THETA) {
            val tOff = t * numRho
            for (r in 2 until numRho - 2) {
                val v = accum[tOff + r]
                if (v < minVotes) continue

                var isMax = true
                for (dt in -1..1) {
                    val wrapped = (t + dt < 0) || (t + dt >= NUM_THETA)
                    val nt = (t + dt + NUM_THETA) % NUM_THETA
                    val ntOff = nt * numRho
                    val baseR = if (wrapped) (2 * maxRho - r) else r
                    for (dr in -1..1) {
                        if (dt == 0 && dr == 0) continue
                        val nr = baseR + dr
                        if (nr in 0 until numRho && accum[ntOff + nr] > v) {
                            isMax = false
                            break
                        }
                    }
                    if (!isMax) break
                }
                if (isMax) {
                    peaks.add(intArrayOf(t, r, v))
                }
            }
        }

        peaks.sortByDescending { it[2] }

        // Chọn đỉnh phân tầng theo 12 nhóm góc (mỗi nhóm 15°, tối đa 4 đường/nhóm) để lưới caro 0°/90° không lấn át cạnh giấy nghiêng
        val minRhoSep = min(sw, sh) * 0.07f
        val bucketCounts = IntArray(12)
        val selected = ArrayList<PolarLine>(22)

        for (p in peaks) {
            if (selected.size >= 22) break
            val t = p[0]
            val bucket = (t / 15).coerceIn(0, 11)
            if (bucketCounts[bucket] >= 4) continue

            val rho = (p[1] - maxRho).toFloat()
            val nx = COS_TABLE[t]
            val ny = SIN_TABLE[t]

            var duplicate = false
            for (existing in selected) {
                val dot = nx * existing.nx + ny * existing.ny
                val angDiff = acos(abs(dot).coerceIn(0f, 1f)) * (180f / PI.toFloat())
                if (angDiff < 9f) {
                    val alignedRho = if (dot >= 0f) existing.rho else -existing.rho
                    if (abs(rho - alignedRho) < minRhoSep) {
                        duplicate = true
                        break
                    }
                }
            }
            if (!duplicate) {
                // Tinh chỉnh sub-pixel bằng Weighted Total Least Squares trên các pixel cạnh khớp hướng
                val refined = refineLineLeastSquares(nx, ny, rho, t, p[2].toFloat(), edges, gradGx, gradGy, gradMag, sw, sh)
                selected.add(refined)
                bucketCounts[bucket]++
            }
        }

        return selected
    }

    /**
     * Khớp lại đường thẳng chính xác sub-pixel bằng PCA 2D có trọng số trên các pixel cạnh dọc theo dải ±2.2px.
     */
    private fun refineLineLeastSquares(
        nx: Float,
        ny: Float,
        rho: Float,
        thetaDeg: Int,
        votes: Float,
        edges: ByteArray,
        gradGx: FloatArray,
        gradGy: FloatArray,
        gradMag: FloatArray,
        sw: Int,
        sh: Int
    ): PolarLine {
        var sumW = 0.0
        var sumX = 0.0
        var sumY = 0.0
        var sumXX = 0.0
        var sumXY = 0.0
        var sumYY = 0.0
        var count = 0

        for (y in 2 until sh - 2) {
            val row = y * sw
            val yNy = y * ny
            for (x in 2 until sw - 2) {
                val idx = row + x
                if (edges[idx].toInt() == 0) continue
                val dist = abs(x * nx + yNy - rho)
                if (dist > 2.2f) continue

                val mag = gradMag[idx]
                if (mag < 1f) continue
                val dot = abs((gradGx[idx] * nx + gradGy[idx] * ny) / mag)
                if (dot < 0.88f) continue // Khớp hướng pháp tuyến ≤ 28°

                val w = mag.toDouble()
                sumW += w
                sumX += w * x
                sumY += w * y
                sumXX += w * x * x
                sumXY += w * x * y
                sumYY += w * y * y
                count++
            }
        }

        if (count < 10 || sumW <= 1.0) {
            return PolarLine(nx, ny, rho, thetaDeg, votes)
        }

        val mx = sumX / sumW
        val my = sumY / sumW
        val cxx = sumXX / sumW - mx * mx
        val cxy = sumXY / sumW - mx * my
        val cyy = sumYY / sumW - my * my

        // Vector riêng ứng với giá trị riêng NHỎ NHẤT của ma trận hiệp phương sai chính là pháp tuyến (nx', ny')
        val phi = 0.5 * atan2(2.0 * cxy, cxx - cyy)
        // Hai ứng viên pháp tuyến trực giao: chọn ứng viên gần với (nx, ny) ban đầu hơn
        var rnx = (-sin(phi)).toFloat()
        var rny = cos(phi).toFloat()
        val trace = cxx + cyy
        val disc = hypot(cxx - cyy, 2.0 * cxy)
        val lambda1 = 0.5 * (trace + disc) // hướng dọc theo đoạn thẳng
        val lambda2 = 0.5 * (trace - disc) // hướng pháp tuyến
        if (lambda1 <= lambda2 * 4.0) {
            // Đám điểm không tạo thành đường thẳng rõ -> giữ nguyên kết quả Hough
            return PolarLine(nx, ny, rho, thetaDeg, votes)
        }
        // Kiểm tra xem (cos phi, sin phi) hay (-sin phi, cos phi) có phương sai nhỏ hơn
        val varA = cxx * cos(phi) * cos(phi) + 2.0 * cxy * cos(phi) * sin(phi) + cyy * sin(phi) * sin(phi)
        val varB = cxx * sin(phi) * sin(phi) - 2.0 * cxy * cos(phi) * sin(phi) + cyy * cos(phi) * cos(phi)
        if (varA < varB) {
            rnx = cos(phi).toFloat()
            rny = sin(phi).toFloat()
        }
        if (rnx * nx + rny * ny < 0f) {
            rnx = -rnx
            rny = -rny
        }
        val rRho = (rnx * mx + rny * my).toFloat()
        var rDeg = (atan2(rny, rnx) * (180f / PI.toFloat())).roundToInt()
        rDeg = ((rDeg % NUM_THETA) + NUM_THETA) % NUM_THETA

        return PolarLine(rnx, rny, rRho, rDeg, votes)
    }

    /**
     * Ghép các bộ 4 đường thẳng (2 nhóm giao nhau 36°..144°) thành ứng viên tứ giác hợp lệ.
     * Ưu tiên tuyệt đối tứ giác tạo bởi 4 cạnh thật (Pass 1) trước khi xét fallback 1 cạnh viền ảnh (Pass 2).
     */
    private fun generateQuadsFromLines(
        detectedLines: List<PolarLine>,
        sw: Int,
        sh: Int,
        out: MutableList<QuadCandidate>
    ) {
        val realN = detectedLines.size
        if (realN < 3) return

        val allLines = ArrayList<PolarLine>(realN + 4)
        allLines.addAll(detectedLines)
        allLines.add(PolarLine(0f, 1f, 1f, 90, 1f, isBorderFallback = true))
        allLines.add(PolarLine(0f, 1f, (sh - 2).toFloat(), 90, 1f, isBorderFallback = true))
        allLines.add(PolarLine(1f, 0f, 1f, 0, 1f, isBorderFallback = true))
        allLines.add(PolarLine(1f, 0f, (sw - 2).toFloat(), 0, 1f, isBorderFallback = true))

        val minEdge = min(sw, sh) * 0.14f
        val totalArea = (sw * sh).toFloat()
        val marginX = sw * 0.06f
        val marginY = sh * 0.06f
        val cx = sw * 0.5f
        val cy = sh * 0.5f

        data class LinePair(val i: Int, val j: Int, val score: Float, val hasBorder: Boolean)

        val realPairs = ArrayList<LinePair>(64)
        val borderPairs = ArrayList<LinePair>(32)

        for (i in 0 until allLines.size) {
            for (j in i + 1 until allLines.size) {
                val l1 = allLines[i]
                val l2 = allLines[j]
                if (l1.isBorderFallback && l2.isBorderFallback) continue
                val dot = l1.nx * l2.nx + l1.ny * l2.ny
                val ang = acos(abs(dot).coerceIn(0f, 1f)) * (180f / PI.toFloat())
                if (ang > 54f) continue
                val d1 = l1.nx * cx + l1.ny * cy - l1.rho
                val d2 = l2.nx * cx + l2.ny * cy - l2.rho
                val sep = if (dot >= 0f) abs(d1 - d2) else abs(d1 + d2)
                if (sep < minEdge) continue

                val hasBorder = l1.isBorderFallback || l2.isBorderFallback
                val pair = LinePair(i, j, l1.votes + l2.votes, hasBorder)
                if (hasBorder) borderPairs.add(pair) else realPairs.add(pair)
            }
        }

        realPairs.sortByDescending { it.score }
        borderPairs.sortByDescending { it.score }

        fun tryAddQuad(pA: LinePair, pB: LinePair): Boolean {
            if (pB.i == pA.i || pB.i == pA.j || pB.j == pA.i || pB.j == pA.j) return false
            val lA1 = allLines[pA.i]
            val lA2 = allLines[pA.j]
            val lB1 = allLines[pB.i]
            val lB2 = allLines[pB.j]

            val crossAng = acos(abs(lA1.nx * lB1.nx + lA1.ny * lB1.ny).coerceIn(0f, 1f)) * (180f / PI.toFloat())
            if (crossAng < 36f) return false

            val p1 = intersect(lA1, lB1) ?: return false
            val p2 = intersect(lA1, lB2) ?: return false
            val p3 = intersect(lA2, lB2) ?: return false
            val p4 = intersect(lA2, lB1) ?: return false

            if (!inBounds(p1, sw, sh, marginX, marginY) ||
                !inBounds(p2, sw, sh, marginX, marginY) ||
                !inBounds(p3, sw, sh, marginX, marginY) ||
                !inBounds(p4, sw, sh, marginX, marginY)
            ) return false

            val ordered = orderQuadPoints(p1, p2, p3, p4, sw, sh) ?: return false
            val ratio = quadArea(ordered) / totalArea
            if (ratio < 0.09f || ratio > 0.96f) return false
            if (!isPlausibleQuad(ordered, minEdge)) return false

            out.add(ordered)
            return true
        }

        // Pass 1: 4 cạnh thật từ Hough (không bị đường viền ảnh chiếm chỗ)
        val maxRealPairs = min(realPairs.size, 48)
        outer@ for (a in 0 until maxRealPairs) {
            for (b in a + 1 until maxRealPairs) {
                if (tryAddQuad(realPairs[a], realPairs[b]) && out.size >= 60) break@outer
            }
        }

        // Pass 2: Fallback 3 cạnh thật + 1 cạnh viền ảnh (chỉ cho tài liệu sát mép màn hình)
        val maxRealForBorder = min(realPairs.size, 24)
        val maxBorderPairs = min(borderPairs.size, 16)
        val borderCap = out.size + 16
        outer2@ for (a in 0 until maxRealForBorder) {
            for (b in 0 until maxBorderPairs) {
                if (tryAddQuad(realPairs[a], borderPairs[b]) && out.size >= borderCap) break@outer2
            }
        }
    }

    private fun intersect(a: PolarLine, b: PolarLine): NormPoint? {
        val det = a.nx * b.ny - a.ny * b.nx
        if (abs(det) < 0.15f) return null
        val x = (a.rho * b.ny - a.ny * b.rho) / det
        val y = (a.nx * b.rho - a.rho * b.nx) / det
        return NormPoint(x, y)
    }

    private fun inBounds(p: NormPoint, sw: Int, sh: Int, mx: Float, my: Float): Boolean =
        p.x >= -mx && p.x <= sw - 1 + mx && p.y >= -my && p.y <= sh - 1 + my

    // -------------------------------------------------------------------------
    // Bước 4: Nhánh 2 — Region Connected Component + Convex Hull + Optimal 4-Edge Collapse
    // -------------------------------------------------------------------------
    private fun generateRegionQuadCandidate(
        closedY: ByteArray,
        sw: Int,
        sh: Int,
        ws: DetectionWorkspace
    ): QuadCandidate? {
        val total = sw * sh
        val hist = ws.hist
        Arrays.fill(hist, 0)
        for (i in 0 until total) hist[closedY[i].toInt() and 0xFF]++

        val totalF = total.toFloat()
        var sumAll = 0f
        for (i in 0..255) sumAll += i * hist[i]

        var sumB = 0f
        var wB = 0f
        var maxVar = 0f
        var tFirst = 128
        var tLast = 128
        var bestMB = 0f
        var bestMF = 0f

        for (t in 0..255) {
            wB += hist[t]
            if (wB == 0f) continue
            val wF = totalF - wB
            if (wF == 0f) break
            sumB += t * hist[t]
            val mB = sumB / wB
            val mF = (sumAll - sumB) / wF
            val diff = mB - mF
            val v = wB * wF * diff * diff
            if (v > maxVar * 1.0001f) {
                maxVar = v
                tFirst = t
                tLast = t
                bestMB = mB
                bestMF = mF
            } else if (v >= maxVar * 0.9999f) {
                // Lấy trung điểm của cả dải thung lũng đạt cực đại Otsu (chống kẹt biên khi nền bàn đồng màu tuyệt đối)
                tLast = t
            }
        }

        if (abs(bestMF - bestMB) < 10f) return null
        val threshold = ((tFirst + tLast + 1) / 2).coerceIn(1, 254)

        // Kiểm tra màu viền ảnh để xác định giấy sáng hay giấy tối hơn nền
        var borderSum = 0L
        var borderCnt = 0
        for (x in 0 until sw) {
            borderSum += (closedY[x].toInt() and 0xFF) + (closedY[(sh - 1) * sw + x].toInt() and 0xFF)
            borderCnt += 2
        }
        for (y in 1 until sh - 1) {
            borderSum += (closedY[y * sw].toInt() and 0xFF) + (closedY[y * sw + sw - 1].toInt() and 0xFF)
            borderCnt += 2
        }
        val isPaperBright = (borderSum / borderCnt).toInt() < threshold

        val mask = ws.mask
        for (i in 0 until total) {
            val lum = closedY[i].toInt() and 0xFF
            mask[i] = if (if (isPaperBright) lum >= threshold else lum < threshold) 1 else 0
        }

        val labels = ws.labels
        val queue = ws.queue
        Arrays.fill(labels, 0, total, 0)

        var currentLabel = 0
        var bestLabel = 0
        var bestScore = 0f
        val minArea = (total * 0.10f).toInt()
        val maxArea = (total * 0.92f).toInt()
        val cx0 = sw * 0.5f
        val cy0 = sh * 0.5f
        val maxDist = hypot(cx0, cy0).coerceAtLeast(1f)

        for (i in 0 until total) {
            if (mask[i].toInt() == 1 && labels[i] == 0) {
                currentLabel++
                var head = 0
                var tail = 0
                queue[tail++] = i
                labels[i] = currentLabel
                var compArea = 0
                var sx = 0L
                var sy = 0L

                while (head < tail) {
                    val cur = queue[head++]
                    compArea++
                    val cx = cur % sw
                    val cy = cur / sw
                    sx += cx; sy += cy
                    if (cx > 0 && mask[cur - 1].toInt() == 1 && labels[cur - 1] == 0) {
                        labels[cur - 1] = currentLabel; queue[tail++] = cur - 1
                    }
                    if (cx < sw - 1 && mask[cur + 1].toInt() == 1 && labels[cur + 1] == 0) {
                        labels[cur + 1] = currentLabel; queue[tail++] = cur + 1
                    }
                    if (cy > 0 && mask[cur - sw].toInt() == 1 && labels[cur - sw] == 0) {
                        labels[cur - sw] = currentLabel; queue[tail++] = cur - sw
                    }
                    if (cy < sh - 1 && mask[cur + sw].toInt() == 1 && labels[cur + sw] == 0) {
                        labels[cur + sw] = currentLabel; queue[tail++] = cur + sw
                    }
                }

                if (compArea in minArea..maxArea) {
                    val distRatio = hypot(sx.toFloat() / compArea - cx0, sy.toFloat() / compArea - cy0) / maxDist
                    val sc = compArea * (1.25f - distRatio * 0.45f)
                    if (sc > bestScore) {
                        bestScore = sc
                        bestLabel = currentLabel
                    }
                }
            }
        }

        if (bestLabel == 0) return null

        // Thu thập các điểm biên của thành phần tốt nhất
        val boundary = ArrayList<NormPoint>(512)
        for (y in 0 until sh) {
            val row = y * sw
            for (x in 0 until sw) {
                val idx = row + x
                if (labels[idx] == bestLabel) {
                    val isEdge = x == 0 || x == sw - 1 || y == 0 || y == sh - 1 ||
                        labels[idx - 1] != bestLabel || labels[idx + 1] != bestLabel ||
                        labels[idx - sw] != bestLabel || labels[idx + sw] != bestLabel
                    if (isEdge) boundary.add(NormPoint(x.toFloat(), y.toFloat()))
                }
            }
        }
        if (boundary.size < 16) return null

        val hull = convexHull(boundary)
        if (hull.size < 4) return null

        // Rút gọn Convex Hull về đúng 4 đỉnh thật (bất biến với mọi góc xoay 0..360°)
        val quadPts = reduceHullToQuad(hull) ?: return null
        val ordered = orderQuadPoints(quadPts[0], quadPts[1], quadPts[2], quadPts[3], sw, sh) ?: return null
        return if (isPlausibleQuad(ordered, min(sw, sh) * 0.14f)) ordered else null
    }

    /**
     * Andrew's Monotone Chain Convex Hull (O(N log N), trả về các đỉnh theo thứ tự ngược chiều kim đồng hồ).
     */
    private fun convexHull(points: List<NormPoint>): List<NormPoint> {
        val sorted = points.sortedWith(compareBy<NormPoint> { it.x }.thenBy { it.y })
        val n = sorted.size
        if (n <= 3) return sorted

        val hull = ArrayList<NormPoint>(n * 2)
        fun cross(o: NormPoint, a: NormPoint, b: NormPoint): Float =
            (a.x - o.x) * (b.y - o.y) - (a.y - o.y) * (b.x - o.x)

        for (p in sorted) {
            while (hull.size >= 2 && cross(hull[hull.size - 2], hull[hull.size - 1], p) <= 0f) {
                hull.removeAt(hull.lastIndex)
            }
            hull.add(p)
        }
        val lowerSize = hull.size + 1
        for (i in n - 2 downTo 0) {
            val p = sorted[i]
            while (hull.size >= lowerSize && cross(hull[hull.size - 2], hull[hull.size - 1], p) <= 0f) {
                hull.removeAt(hull.lastIndex)
            }
            hull.add(p)
        }
        hull.removeAt(hull.lastIndex)
        return hull
    }

    /**
     * Rút gọn đa giác lồi về đúng 4 đỉnh bằng cách gộp lần lượt cạnh gây sai số diện tích tam giác nhỏ nhất.
     * Tìm chính xác 4 đỉnh thật ngay cả khi tờ giấy xoay nghiêng 30°–45°.
     */
    private fun reduceHullToQuad(hull: List<NormPoint>): List<NormPoint>? {
        val poly = hull.toMutableList()
        while (poly.size > 4) {
            val m = poly.size
            var minTriArea = Float.MAX_VALUE
            var removeIdx = -1

            for (i in 0 until m) {
                val prev = poly[(i - 1 + m) % m]
                val cur = poly[i]
                val next = poly[(i + 1) % m]
                val triArea = 0.5f * abs(
                    (cur.x - prev.x) * (next.y - prev.y) - (cur.y - prev.y) * (next.x - prev.x)
                )
                if (triArea < minTriArea) {
                    minTriArea = triArea
                    removeIdx = i
                }
            }
            if (removeIdx < 0) break
            poly.removeAt(removeIdx)
        }
        return if (poly.size == 4) poly else null
    }

    // -------------------------------------------------------------------------
    // Bước 5: Chấm điểm độ tin cậy 4 tiêu chí (Confidence Scorer)
    // -------------------------------------------------------------------------
    private fun scoreCandidate(
        q: QuadCandidate,
        logY: ByteArray,
        closedY: ByteArray,
        smoothU: ByteArray,
        smoothV: ByteArray,
        gradMag: FloatArray,
        gradGx: FloatArray,
        gradGy: FloatArray,
        edges: ByteArray,
        sw: Int,
        sh: Int
    ): Float {
        val pts = arrayOf(q.tl, q.tr, q.br, q.bl)
        val cx = (q.tl.x + q.tr.x + q.br.x + q.bl.x) * 0.25f
        val cy = (q.tl.y + q.tr.y + q.br.y + q.bl.y) * 0.25f

        // Ước lượng màu nền trung bình và độ đồng nhất bên trong tứ giác trên Log-Y (kháng bóng đổ, phạt mạnh nền bàn hoa văn)
        var inSumLogY = 0.0
        var inSumLogYSq = 0.0
        var inSumU = 0.0
        var inSumV = 0.0
        var inSmoothPts = 0
        var inCnt = 0
        for (iy in 1..5) {
            val v = iy / 6f
            for (ix in 1..5) {
                val u = ix / 6f
                val px = ((1 - u) * (1 - v) * q.tl.x + u * (1 - v) * q.tr.x + u * v * q.br.x + (1 - u) * v * q.bl.x).roundToInt()
                val py = ((1 - u) * (1 - v) * q.tl.y + u * (1 - v) * q.tr.y + u * v * q.br.y + (1 - u) * v * q.bl.y).roundToInt()
                if (px in 0 until sw && py in 0 until sh) {
                    val idx = py * sw + px
                    val ly = (logY[idx].toInt() and 0xFF).toDouble()
                    inSumLogY += ly
                    inSumLogYSq += ly * ly
                    inSumU += (smoothU[idx].toInt() and 0xFF).toDouble()
                    inSumV += (smoothV[idx].toInt() and 0xFF).toDouble()
                    if (gradMag[idx] < 36f) inSmoothPts++
                    inCnt++
                }
            }
        }
        val inMeanLogY = if (inCnt > 0) (inSumLogY / inCnt).toFloat() else 180f
        val inMeanU = if (inCnt > 0) (inSumU / inCnt).toFloat() else 128f
        val inMeanV = if (inCnt > 0) (inSumV / inCnt).toFloat() else 128f
        val inStdLogY = if (inCnt >= 9) {
            sqrt(max(0.0, inSumLogYSq / inCnt - inMeanLogY * inMeanLogY)).toFloat()
        } else 30f
        val stdScore = (1f - ((inStdLogY - 26f) / 48f)).coerceIn(0.15f, 1f)
        val smoothInteriorRatio = if (inCnt > 0) inSmoothPts.toFloat() / inCnt else 0.5f
        val interiorScore = (stdScore * 0.55f + smoothInteriorRatio * 0.45f).coerceIn(0.10f, 1f)

        var edgeSupportSum = 0f
        var minEdgeSupport = 1f
        var strongEdgeCount = 0
        var contrastConsistencySum = 0f
        var tJunctionPenalty = 0f

        fun edgeContinuesPastVertex(from: NormPoint, vertex: NormPoint): Boolean {
            val vx = vertex.x - from.x
            val vy = vertex.y - from.y
            val vLen = hypot(vx, vy)
            if (vLen < 8f) return false
            val ux = vx / vLen
            val uy = vy / vLen
            val enx = -uy
            val eny = ux
            var hits = 0
            var tested = 0
            for (step in 1..4) {
                val dist = 4f + step * 4f // 8, 12, 16, 20 px vượt qua đỉnh giả
                val tx = vertex.x + ux * dist
                val ty = vertex.y + uy * dist
                if (tx < 2f || tx > sw - 3f || ty < 2f || ty > sh - 3f) break
                tested++
                var found = false
                for (off in -2..2) {
                    val px = (tx + enx * off).roundToInt()
                    val py = (ty + eny * off).roundToInt()
                    if (px !in 1 until sw - 1 || py !in 1 until sh - 1) continue
                    val idx = py * sw + px
                    val mag = gradMag[idx]
                    if (mag >= 22f) {
                        val align = abs((gradGx[idx] * enx + gradGy[idx] * eny) / mag)
                        if (align >= 0.85f) {
                            found = true
                            break
                        }
                    }
                }
                if (found) hits++
            }
            return tested >= 3 && hits >= 3
        }

        val samplesPerEdge = 28
        for (e in 0..3) {
            val a = pts[e]
            val b = pts[(e + 1) % 4]
            val pPrev = pts[(e + 3) % 4]
            val pNext = pts[(e + 2) % 4]
            val dx = b.x - a.x
            val dy = b.y - a.y
            val len = hypot(dx, dy).coerceAtLeast(1f)
            // Pháp tuyến đơn vị hướng VÀO TRONG tâm tứ giác
            var nx = -dy / len
            var ny = dx / len
            val midX = (a.x + b.x) * 0.5f
            val midY = (a.y + b.y) * 0.5f
            if (nx * (cx - midX) + ny * (cy - midY) < 0f) {
                nx = -nx
                ny = -ny
            }

            // Kiểm tra T-Junction: nếu CẢ 2 cạnh kề đều tiếp tục chạy thẳng qua 2 đỉnh của cạnh e
            // -> cạnh e là vệt bóng đổ / nếp gấp / đường kẻ bảng cắt ngang giữa trang chứ KHÔNG phải mép ngoài của giấy!
            if (edgeContinuesPastVertex(pPrev, a) && edgeContinuesPastVertex(pNext, b)) {
                tJunctionPenalty += 0.22f
            }

            val nearImageBorder =
                (a.x <= 2.5f && b.x <= 2.5f) || (a.x >= sw - 3.5f && b.x >= sw - 3.5f) ||
                    (a.y <= 2.5f && b.y <= 2.5f) || (a.y >= sh - 3.5f && b.y >= sh - 3.5f)

            var edgeHits = 0f
            var posContrast = 0
            var negContrast = 0
            var validContrastSamples = 0
            var contrastMagSum = 0f
            var borderPaperMatches = 0
            var borderSamples = 0

            for (s in 2 until samplesPerEdge - 2) {
                val t = s.toFloat() / (samplesPerEdge - 1)
                val sx = a.x + dx * t
                val sy = a.y + dy * t

                // 1. Edge support + kiểm tra độ sắc cạnh (giảm điểm cạnh bóng đổ mềm có dải penumbra rộng ±3px)
                var bestHit = 0f
                var bestOff = 0
                var bestPeakMag = 0f
                for (off in -2..2) {
                    val px = (sx + nx * off).roundToInt()
                    val py = (sy + ny * off).roundToInt()
                    if (px !in 1 until sw - 1 || py !in 1 until sh - 1) continue
                    val idx = py * sw + px
                    val mag = gradMag[idx]
                    if (mag < 16f) continue
                    val dirAlign = abs((gradGx[idx] * nx + gradGy[idx] * ny) / mag)
                    if (dirAlign >= 0.78f) {
                        val hitVal = if (edges[idx].toInt() == 1) 1.0f else (mag / 60f).coerceIn(0f, 0.75f)
                        if (hitVal > bestHit || (hitVal == bestHit && mag > bestPeakMag)) {
                            bestHit = hitVal
                            bestOff = off
                            bestPeakMag = mag
                        }
                    }
                }
                if (bestHit > 0f && bestPeakMag > 0f) {
                    val pL_x = (sx + nx * (bestOff - 3)).roundToInt()
                    val pL_y = (sy + ny * (bestOff - 3)).roundToInt()
                    val pR_x = (sx + nx * (bestOff + 3)).roundToInt()
                    val pR_y = (sy + ny * (bestOff + 3)).roundToInt()
                    if (pL_x in 1 until sw - 1 && pL_y in 1 until sh - 1 && pR_x in 1 until sw - 1 && pR_y in 1 until sh - 1) {
                        val mL = gradMag[pL_y * sw + pL_x]
                        val mR = gradMag[pR_y * sw + pR_x]
                        if (mL > bestPeakMag * 0.35f && mR > bestPeakMag * 0.35f) {
                            bestHit *= 0.60f
                        }
                    }
                }
                edgeHits += bestHit

                // Nếu cạnh chạm viền ảnh: chỉ công nhận khi pixel sát mép thật sự thuộc mặt giấy (không phải mặt bàn!)
                if (nearImageBorder) {
                    val bx = (sx + nx * 3f).roundToInt().coerceIn(0, sw - 1)
                    val by = (sy + ny * 3f).roundToInt().coerceIn(0, sh - 1)
                    val bIdx = by * sw + bx
                    val dLY = abs((logY[bIdx].toInt() and 0xFF) - inMeanLogY)
                    val dU = abs((smoothU[bIdx].toInt() and 0xFF) - inMeanU)
                    val dV = abs((smoothV[bIdx].toInt() and 0xFF) - inMeanV)
                    if (dLY < 28f && dU < 18f && dV < 18f) borderPaperMatches++
                    borderSamples++
                }

                // 2. Inside/Outside contrast consistency (±4px vuông góc cạnh trên Log-Y + U + V)
                val inX = (sx + nx * 4f).roundToInt()
                val inY = (sy + ny * 4f).roundToInt()
                val outX = (sx - nx * 4f).roundToInt()
                val outY = (sy - ny * 4f).roundToInt()
                if (inX in 0 until sw && inY in 0 until sh && outX in 0 until sw && outY in 0 until sh) {
                    val iIdx = inY * sw + inX
                    val oIdx = outY * sw + outX
                    val dLogY = (logY[iIdx].toInt() and 0xFF) - (logY[oIdx].toInt() and 0xFF)
                    val dLinY = (closedY[iIdx].toInt() and 0xFF) - (closedY[oIdx].toInt() and 0xFF)
                    val dU = (smoothU[iIdx].toInt() and 0xFF) - (smoothU[oIdx].toInt() and 0xFF)
                    val dV = (smoothV[iIdx].toInt() and 0xFF) - (smoothV[oIdx].toInt() and 0xFF)
                    val dYBest = if (abs(dLogY) >= abs(dLinY)) dLogY else dLinY
                    val colorDist = sqrt((dYBest * dYBest + 2.2f * dU * dU + 2.2f * dV * dV).toDouble()).toFloat()
                    if (colorDist >= 10f) {
                        contrastMagSum += (colorDist / 45f).coerceIn(0f, 1f)
                        val signed = if (abs(dYBest) >= max(abs(dU), abs(dV))) dYBest else if (abs(dU) >= abs(dV)) dU else dV
                        if (signed >= 0) posContrast++ else negContrast++
                    }
                    validContrastSamples++
                }
            }

            val totalSamples = (samplesPerEdge - 4).toFloat()
            val rawSupport = edgeHits / totalSamples
            val borderPaperRatio = if (borderSamples > 0) borderPaperMatches.toFloat() / borderSamples else 0f
            val support = if (nearImageBorder && borderPaperRatio >= 0.78f) {
                max(rawSupport, 0.46f)
            } else {
                rawSupport
            }

            val edgeConsistency = if (validContrastSamples > 0) {
                // Hiệu phân cực có dấu: đường kẻ bàn cờ đổi dấu liên tục (+/-/+) -> polarity ≈ 0; mép giấy thật -> polarity ≈ 1
                val polarity = (max(posContrast, negContrast) - min(posContrast, negContrast)).toFloat() / validContrastSamples
                val avgMag = contrastMagSum / validContrastSamples
                (polarity * 0.72f + avgMag * 0.28f).coerceIn(0f, 1f)
            } else if (nearImageBorder && borderPaperRatio >= 0.78f) {
                0.55f
            } else {
                0.0f
            }

            // Phạt cạnh có phân cực đảo chiều (hoa văn caro / sọc bàn)
            val polarityFactor = if (validContrastSamples >= 8) {
                val p = (max(posContrast, negContrast) - min(posContrast, negContrast)).toFloat() / validContrastSamples
                (0.45f + 0.55f * (p / 0.65f).coerceIn(0f, 1f))
            } else 1f
            val effectiveSupport = support * polarityFactor

            edgeSupportSum += effectiveSupport
            if (effectiveSupport < minEdgeSupport) minEdgeSupport = effectiveSupport
            if (effectiveSupport >= 0.36f) strongEdgeCount++
            contrastConsistencySum += edgeConsistency
        }

        // Bắt buộc ít nhất 3 cạnh có biên mạnh và không có cạnh nào gần bằng 0 (chặn hình chữ nhật giả)
        if (strongEdgeCount < 3 || minEdgeSupport < 0.16f) return 0f

        val edgeScore = (0.60f * (edgeSupportSum * 0.25f) + 0.40f * minEdgeSupport).coerceIn(0f, 1f)
        val contrastScore = (contrastConsistencySum * 0.25f).coerceIn(0f, 1f)

        // 3. Điểm hình học (góc nội giác, diện tích hợp lý không thiên vị mù quáng hình lớn nhất)
        val angles = quadAnglesDeg(q)
        var sumAngleDev = 0f
        for (ang in angles) {
            sumAngleDev += abs(ang - 90f)
        }
        val angleScore = (1f - (sumAngleDev / 4f) / 50f).coerceIn(0f, 1f)
        val areaRatio = quadArea(q) / (sw * sh).toFloat()
        val areaScore = when {
            areaRatio in 0.16f..0.85f -> 1.0f
            areaRatio < 0.16f -> ((areaRatio - 0.08f) / 0.08f).coerceIn(0.2f, 1f)
            else -> (1f - (areaRatio - 0.85f) * 2.5f).coerceIn(0.45f, 1f)
        }
        val geoScore = angleScore * 0.65f + areaScore * 0.35f

        return (0.45f * edgeScore + 0.27f * contrastScore + 0.14f * geoScore + 0.14f * interiorScore - tJunctionPenalty)
            .coerceIn(0f, 1f)
    }

    // -------------------------------------------------------------------------
    // Bước 6: Đo độ sắc nét (Laplacian Variance) & Đánh giá hướng dẫn góc chụp
    // -------------------------------------------------------------------------
    private fun computeBlurScore(y: ByteArray, sw: Int, sh: Int): Float {
        val x0 = (sw * 0.20f).toInt().coerceAtLeast(1)
        val x1 = (sw * 0.80f).toInt().coerceAtMost(sw - 2)
        val y0 = (sh * 0.20f).toInt().coerceAtLeast(1)
        val y1 = (sh * 0.80f).toInt().coerceAtMost(sh - 2)
        var sum = 0.0
        var sumSq = 0.0
        var cnt = 0
        for (py in y0..y1 step 2) {
            val row = py * sw
            for (px in x0..x1 step 2) {
                val idx = row + px
                val lap = 4 * (y[idx].toInt() and 0xFF) -
                    (y[idx - 1].toInt() and 0xFF) -
                    (y[idx + 1].toInt() and 0xFF) -
                    (y[idx - sw].toInt() and 0xFF) -
                    (y[idx + sw].toInt() and 0xFF)
                sum += lap
                sumSq += lap * lap
                cnt++
            }
        }
        if (cnt <= 1) return 100f
        val mean = sum / cnt
        return sqrt(max(0.0, sumSq / cnt - mean * mean)).toFloat()
    }

    private fun evaluateGuidance(
        tl: NormPoint,
        tr: NormPoint,
        br: NormPoint,
        bl: NormPoint,
        confidence: Float,
        blurScore: Float
    ): ScanGuidance {
        if (blurScore < BLUR_THRESHOLD) return ScanGuidance.BLURRY

        val eps = 0.015f
        val clipped = tl.x < eps || tl.y < eps || tr.x > 1f - eps || tr.y < eps ||
            br.x > 1f - eps || br.y > 1f - eps || bl.x < eps || bl.y > 1f - eps
        if (clipped) return ScanGuidance.TOO_CLOSE

        val area = 0.5f * abs(
            (tl.x * tr.y - tr.x * tl.y) +
                (tr.x * br.y - br.x * tr.y) +
                (br.x * bl.y - bl.x * br.y) +
                (bl.x * tl.y - tl.x * bl.y)
        )
        if (area < 0.14f) return ScanGuidance.TOO_FAR

        val angles = quadAnglesDeg(QuadCandidate(tl, tr, br, bl))
        if (angles.any { it < 50f || it > 130f }) return ScanGuidance.TOO_TILTED

        return if (confidence >= 0.62f) ScanGuidance.READY else ScanGuidance.SEARCHING
    }

    // -------------------------------------------------------------------------
    // Hình học phụ trợ: sắp xếp 4 đỉnh (TL, TR, BR, BL), kiểm tra lồi & góc
    // -------------------------------------------------------------------------
    private fun orderQuadPoints(p1: NormPoint, p2: NormPoint, p3: NormPoint, p4: NormPoint, sw: Int, sh: Int): QuadCandidate? {
        val raw = listOf(p1, p2, p3, p4).map {
            NormPoint(it.x.coerceIn(0f, (sw - 1).toFloat()), it.y.coerceIn(0f, (sh - 1).toFloat()))
        }
        val cx = raw.sumOf { it.x.toDouble() }.toFloat() * 0.25f
        val cy = raw.sumOf { it.y.toDouble() }.toFloat() * 0.25f

        // Sắp theo góc cực chiều kim đồng hồ (trên hệ tọa độ màn hình y hướng xuống: atan2 tăng theo chiều kim đồng hồ)
        val cw = raw.sortedBy { atan2(it.y - cy, it.x - cx) }

        // Tìm đỉnh có tổng (x + y) nhỏ nhất làm Top-Left để đảm bảo định hướng ổn định
        var tlIdx = 0
        var minSum = Float.MAX_VALUE
        for (i in 0..3) {
            val s = cw[i].x + cw[i].y
            if (s < minSum) {
                minSum = s
                tlIdx = i
            }
        }
        val tl = cw[tlIdx]
        val tr = cw[(tlIdx + 1) % 4]
        val br = cw[(tlIdx + 2) % 4]
        val bl = cw[(tlIdx + 3) % 4]

        val q = QuadCandidate(tl, tr, br, bl)
        return if (isConvex(q)) q else null
    }

    private fun isConvex(q: QuadCandidate): Boolean {
        val pts = arrayOf(q.tl, q.tr, q.br, q.bl)
        var sign = 0
        for (i in 0..3) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            val c = pts[(i + 2) % 4]
            val cp = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
            if (abs(cp) < 1e-3f) return false
            val s = if (cp > 0f) 1 else -1
            if (sign == 0) sign = s else if (sign != s) return false
        }
        return true
    }

    private fun quadArea(q: QuadCandidate): Float = 0.5f * abs(
        (q.tl.x * q.tr.y - q.tr.x * q.tl.y) +
            (q.tr.x * q.br.y - q.br.x * q.tr.y) +
            (q.br.x * q.bl.y - q.bl.x * q.br.y) +
            (q.bl.x * q.tl.y - q.tl.x * q.bl.y)
    )

    private fun quadAnglesDeg(q: QuadCandidate): FloatArray {
        val pts = arrayOf(q.tl, q.tr, q.br, q.bl)
        val out = FloatArray(4)
        for (i in 0..3) {
            val prev = pts[(i + 3) % 4]
            val cur = pts[i]
            val next = pts[(i + 1) % 4]
            val v1x = prev.x - cur.x
            val v1y = prev.y - cur.y
            val v2x = next.x - cur.x
            val v2y = next.y - cur.y
            val denom = (hypot(v1x, v1y) * hypot(v2x, v2y)).coerceAtLeast(1e-4f)
            val cosA = ((v1x * v2x + v1y * v2y) / denom).coerceIn(-1f, 1f)
            out[i] = acos(cosA) * (180f / PI.toFloat())
        }
        return out
    }

    private fun isPlausibleQuad(q: QuadCandidate, minEdge: Float): Boolean {
        val eTop = hypot(q.tr.x - q.tl.x, q.tr.y - q.tl.y)
        val eRight = hypot(q.br.x - q.tr.x, q.br.y - q.tr.y)
        val eBottom = hypot(q.bl.x - q.br.x, q.bl.y - q.br.y)
        val eLeft = hypot(q.tl.x - q.bl.x, q.tl.y - q.bl.y)
        if (eTop < minEdge || eRight < minEdge || eBottom < minEdge || eLeft < minEdge) return false

        // Cho phép chụp nghiêng sâu tới ~50° (cạnh đối diện có thể ngắn tới 25% cạnh kia)
        val hSym = min(eTop, eBottom) / max(eTop, eBottom).coerceAtLeast(1f)
        val vSym = min(eLeft, eRight) / max(eLeft, eRight).coerceAtLeast(1f)
        if (hSym < 0.25f || vSym < 0.25f) return false

        // Chặn dải quá hẹp không phải tài liệu (ví dụ kệ sách/khung cửa aspect 0.22 trên live cam)
        val avgW = (eTop + eBottom) * 0.5f
        val avgH = (eLeft + eRight) * 0.5f
        val aspectMin = min(avgW, avgH) / max(avgW, avgH).coerceAtLeast(1f)
        if (aspectMin < 0.28f) return false

        val angles = quadAnglesDeg(q)
        return angles.all { it in 34f..146f }
    }
}
