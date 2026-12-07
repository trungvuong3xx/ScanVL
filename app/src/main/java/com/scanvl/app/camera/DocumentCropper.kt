package com.scanvl.app.camera

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
import android.os.SystemClock
import androidx.exifinterface.media.ExifInterface
import com.scanvl.app.data.DocumentFilter
import com.scanvl.app.data.ExportQuality
import com.scanvl.app.util.PerfMetrics
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.util.Arrays
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class DocumentCorners(
    val topLeft: PointF,
    val topRight: PointF,
    val bottomRight: PointF,
    val bottomLeft: PointF
) {
    companion object {
        fun full(w: Int, h: Int): DocumentCorners = DocumentCorners(
            topLeft = PointF(0f, 0f),
            topRight = PointF(w.toFloat(), 0f),
            bottomRight = PointF(w.toFloat(), h.toFloat()),
            bottomLeft = PointF(0f, h.toFloat())
        )
    }
}

/**
 * Điểm tọa độ chuẩn hóa (0f..1f) bất biến, thuần Kotlin -> tối ưu Compose skipping và chạy được JVM Unit Test.
 */
data class NormPoint(val x: Float, val y: Float)

/**
 * Tọa độ 4 góc chuẩn hóa (0f..1f) cùng kích thước khung ảnh sau xoay để khớp 1:1 lên PreviewView.
 */
data class DocumentCornersNorm(
    val topLeft: NormPoint,
    val topRight: NormPoint,
    val bottomRight: NormPoint,
    val bottomLeft: NormPoint,
    val frameWidth: Int = 480,
    val frameHeight: Int = 640,
    val isDetected: Boolean = false
) {
    companion object {
        fun notDetected(frameW: Int = 480, frameH: Int = 640): DocumentCornersNorm = DocumentCornersNorm(
            topLeft = NormPoint(0.08f, 0.12f),
            topRight = NormPoint(0.92f, 0.12f),
            bottomRight = NormPoint(0.92f, 0.88f),
            bottomLeft = NormPoint(0.08f, 0.88f),
            frameWidth = frameW.coerceAtLeast(1),
            frameHeight = frameH.coerceAtLeast(1),
            isDetected = false
        )
    }
}

/**
 * Bộ đệm tái sử dụng cho phân tích khung hình live camera (0 Bitmap, 0 GC churn mỗi frame).
 */
class DetectionWorkspace(maxDim: Int = 160) {
    private val maxPixels = maxDim * maxDim
    val gray = ByteArray(maxPixels)
    val blurred = ByteArray(maxPixels)
    val mask = ByteArray(maxPixels)
    val eroded = ByteArray(maxPixels)
    val labels = IntArray(maxPixels)
    val queue = IntArray(maxPixels)
    val hist = IntArray(256)

    // Mảng primitive top-4 góc cực trị (không cấp phát object)
    val tlScore = FloatArray(4); val tlX = FloatArray(4); val tlY = FloatArray(4)
    val trScore = FloatArray(4); val trX = FloatArray(4); val trY = FloatArray(4)
    val brScore = FloatArray(4); val brX = FloatArray(4); val brY = FloatArray(4)
    val blScore = FloatArray(4); val blX = FloatArray(4); val blY = FloatArray(4)
}

data class ProcessPhotoResult(
    val outputFile: File,
    val wasCropped: Boolean,
    val elapsedMs: Long
)

/**
 * Bộ nhận diện mép tài liệu, nắn phẳng (Perspective Transform) và lọc màu tốc độ cao:
 * - Live Camera: đọc trực tiếp Y-plane (YUV_420_888) vào [DetectionWorkspace], 0 cấp phát Bitmap, < 3ms/frame.
 * - Dùng Box Blur 3x3 + Otsu + Erosion 1px + Largest Connected Component + kiểm tra độ khớp chữ nhật
 *   để tránh bắt nhầm đèn/đồ vật ở rìa bàn và không bao giờ cắt lẹm tài liệu khi không thấy mép giấy.
 * - Hậu kỳ sau chụp: giải mã với inSampleSize ≤ 2560px + chuẩn hóa EXIF + gộp Warp và ColorFilter
 *   vào đúng 1 Bitmap đích duy nhất -> tiết kiệm 50% RAM, không bao giờ OOM.
 */
object DocumentCropper {

    private const val GRID_MAX_DIM = 160

    /**
     * Nhận diện 4 góc trực tiếp từ Y-plane (YUV_420_888) của CameraX ImageAnalysis.
     * Tự xử lý xoay 0°/90°/180°/270° bằng ánh xạ tọa độ -> không xoay Bitmap, 0 allocation.
     */
    fun detectCornersFromYPlane(
        yBuffer: ByteBuffer,
        width: Int,
        height: Int,
        rowStride: Int,
        pixelStride: Int,
        rotationDegrees: Int,
        workspace: DetectionWorkspace = DetectionWorkspace()
    ): DocumentCornersNorm {
        val rot = ((rotationDegrees % 360) + 360) % 360
        val rotW = if (rot == 90 || rot == 270) height else width
        val rotH = if (rot == 90 || rot == 270) width else height

        val scale = GRID_MAX_DIM.toFloat() / max(rotW, rotH)
        val sw = (rotW * scale).roundToInt().coerceIn(24, GRID_MAX_DIM)
        val sh = (rotH * scale).roundToInt().coerceIn(24, GRID_MAX_DIM)

        val gray = workspace.gray
        val limit = yBuffer.limit()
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
                val pos = srcY * rowStride + srcX * pixelStride
                gray[dstIdx++] = if (pos in 0 until limit) yBuffer.get(pos) else 0
            }
        }

        return detectCornersFromLumaGrid(gray, sw, sh, rotW, rotH, workspace)
    }

    /**
     * Nhận diện 4 góc trực tiếp từ mảng độ sáng 8-bit [gray] kích thước [sw] x [sh].
     * Tách riêng thuần JVM (không phụ thuộc Android Bitmap) để kiểm thử dễ dàng và siêu tốc.
     */
    fun detectCornersFromLumaGrid(
        gray: ByteArray,
        sw: Int,
        sh: Int,
        frameW: Int = sw,
        frameH: Int = sh,
        workspace: DetectionWorkspace = DetectionWorkspace()
    ): DocumentCornersNorm {
        val total = sw * sh
        if (sw < 16 || sh < 16 || gray.size < total) {
            return DocumentCornersNorm.notDetected(frameW, frameH)
        }

        val blurred = workspace.blurred
        val hist = workspace.hist
        Arrays.fill(hist, 0)

        // 1. Box Blur 3x3 làm phẳng chữ in & nhiễu hạt + dựng Histogram 256 mức trong 1 vòng lặp
        for (y in 0 until sh) {
            val yUp = if (y > 0) y - 1 else 0
            val yDn = if (y < sh - 1) y + 1 else sh - 1
            val rowUp = yUp * sw
            val rowMid = y * sw
            val rowDn = yDn * sw
            for (x in 0 until sw) {
                val xL = if (x > 0) x - 1 else 0
                val xR = if (x < sw - 1) x + 1 else sw - 1
                val sum =
                    (gray[rowUp + xL].toInt() and 0xFF) + (gray[rowUp + x].toInt() and 0xFF) + (gray[rowUp + xR].toInt() and 0xFF) +
                    (gray[rowMid + xL].toInt() and 0xFF) + (gray[rowMid + x].toInt() and 0xFF) + (gray[rowMid + xR].toInt() and 0xFF) +
                    (gray[rowDn + xL].toInt() and 0xFF) + (gray[rowDn + x].toInt() and 0xFF) + (gray[rowDn + xR].toInt() and 0xFF)
                val v = sum / 9
                blurred[rowMid + x] = v.toByte()
                hist[v]++
            }
        }

        // 2. Otsu tìm ngưỡng phân tách tối ưu giữa giấy và mặt bàn
        val totalF = total.toFloat()
        var sumAll = 0f
        for (i in 0..255) sumAll += i * hist[i]

        var sumB = 0f
        var wB = 0f
        var maxVar = 0f
        var threshold = 128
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
            val betweenVar = wB * wF * diff * diff
            if (betweenVar > maxVar) {
                maxVar = betweenVar
                threshold = t
                bestMB = mB
                bestMF = mF
            }
        }

        // Nếu chênh lệch độ sáng giữa nền và vật thể quá nhỏ (bàn trống / tường trắng) -> không phát hiện
        if (abs(bestMF - bestMB) < 22f) {
            return DocumentCornersNorm.notDetected(frameW, frameH)
        }

        // 3. Xác định xem tờ giấy sáng hơn nền hay sẫm hơn nền dựa trên viền ảnh
        var borderLumSum = 0L
        var borderCount = 0
        for (x in 0 until sw) {
            borderLumSum += (blurred[x].toInt() and 0xFF) + (blurred[(sh - 1) * sw + x].toInt() and 0xFF)
            borderCount += 2
        }
        for (y in 1 until sh - 1) {
            borderLumSum += (blurred[y * sw].toInt() and 0xFF) + (blurred[y * sw + sw - 1].toInt() and 0xFF)
            borderCount += 2
        }
        val borderMean = (borderLumSum / borderCount).toInt()
        val isPaperBright = borderMean < threshold

        // 4. Tạo mask nhị phân + Erosion 4-láng giềng 1px để tách rời tờ giấy khỏi vật sáng lân cận
        val mask = workspace.mask
        for (i in 0 until total) {
            val lum = blurred[i].toInt() and 0xFF
            mask[i] = if (if (isPaperBright) lum >= threshold else lum < threshold) 1 else 0
        }

        val eroded = workspace.eroded
        Arrays.fill(eroded, 0, total, 0.toByte())
        for (y in 1 until sh - 1) {
            val row = y * sw
            for (x in 1 until sw - 1) {
                val idx = row + x
                if (mask[idx].toInt() == 1 &&
                    mask[idx - 1].toInt() == 1 &&
                    mask[idx + 1].toInt() == 1 &&
                    mask[idx - sw].toInt() == 1 &&
                    mask[idx + sw].toInt() == 1
                ) {
                    eroded[idx] = 1
                }
            }
        }

        // 5. BFS tìm Thành phần liên thông lớn nhất (Largest Connected Component)
        val labels = workspace.labels
        val queue = workspace.queue
        Arrays.fill(labels, 0, total, 0)

        var currentLabel = 0
        var bestLabel = 0
        var bestScore = 0f
        var bestArea = 0
        val centerX = sw * 0.5f
        val centerY = sh * 0.5f
        val maxCenterDist = hypot(centerX, centerY).coerceAtLeast(1f)
        val minCompArea = (total * 0.10f).toInt()
        val maxCompArea = (total * 0.90f).toInt()

        for (i in 0 until total) {
            if (eroded[i].toInt() == 1 && labels[i] == 0) {
                currentLabel++
                var head = 0
                var tail = 0
                queue[tail++] = i
                labels[i] = currentLabel

                var compArea = 0
                var sumX = 0L
                var sumY = 0L

                while (head < tail) {
                    val cur = queue[head++]
                    compArea++
                    val cx = cur % sw
                    val cy = cur / sw
                    sumX += cx
                    sumY += cy

                    if (cx > 0) {
                        val n = cur - 1
                        if (eroded[n].toInt() == 1 && labels[n] == 0) {
                            labels[n] = currentLabel; queue[tail++] = n
                        }
                    }
                    if (cx < sw - 1) {
                        val n = cur + 1
                        if (eroded[n].toInt() == 1 && labels[n] == 0) {
                            labels[n] = currentLabel; queue[tail++] = n
                        }
                    }
                    if (cy > 0) {
                        val n = cur - sw
                        if (eroded[n].toInt() == 1 && labels[n] == 0) {
                            labels[n] = currentLabel; queue[tail++] = n
                        }
                    }
                    if (cy < sh - 1) {
                        val n = cur + sw
                        if (eroded[n].toInt() == 1 && labels[n] == 0) {
                            labels[n] = currentLabel; queue[tail++] = n
                        }
                    }
                }

                if (compArea in minCompArea..maxCompArea) {
                    val mx = sumX.toFloat() / compArea
                    val my = sumY.toFloat() / compArea
                    val distRatio = hypot(mx - centerX, my - centerY) / maxCenterDist
                    // Ưu tiên vùng lớn nhất và gần tâm kính ngắm
                    val score = compArea * (1.25f - distRatio * 0.5f)
                    if (score > bestScore) {
                        bestScore = score
                        bestLabel = currentLabel
                        bestArea = compArea
                    }
                }
            }
        }

        if (bestLabel == 0) {
            return DocumentCornersNorm.notDetected(frameW, frameH)
        }

        // 6. Tìm 4 góc cực trị từ các điểm biên của RIÊNG thành phần tốt nhất (0 allocation)
        val negInf = Float.NEGATIVE_INFINITY
        Arrays.fill(workspace.tlScore, negInf)
        Arrays.fill(workspace.trScore, negInf)
        Arrays.fill(workspace.brScore, negInf)
        Arrays.fill(workspace.blScore, negInf)

        fun pushTop4(scores: FloatArray, xs: FloatArray, ys: FloatArray, score: Float, px: Float, py: Float) {
            if (score <= scores[3]) return
            var pos = 3
            while (pos > 0 && score > scores[pos - 1]) {
                scores[pos] = scores[pos - 1]
                xs[pos] = xs[pos - 1]
                ys[pos] = ys[pos - 1]
                pos--
            }
            scores[pos] = score
            xs[pos] = px
            ys[pos] = py
        }

        var borderPoints = 0
        for (y in 1 until sh - 1) {
            val row = y * sw
            for (x in 1 until sw - 1) {
                val idx = row + x
                if (labels[idx] == bestLabel) {
                    val isEdge = labels[idx - 1] != bestLabel ||
                        labels[idx + 1] != bestLabel ||
                        labels[idx - sw] != bestLabel ||
                        labels[idx + sw] != bestLabel
                    if (isEdge) {
                        borderPoints++
                        val fx = x.toFloat()
                        val fy = y.toFloat()
                        pushTop4(workspace.tlScore, workspace.tlX, workspace.tlY, -fx - fy, fx, fy)
                        pushTop4(workspace.trScore, workspace.trX, workspace.trY, fx - fy, fx, fy)
                        pushTop4(workspace.brScore, workspace.brX, workspace.brY, fx + fy, fx, fy)
                        pushTop4(workspace.blScore, workspace.blX, workspace.blY, -fx + fy, fx, fy)
                    }
                }
            }
        }

        if (borderPoints < 16 || workspace.tlScore[0] == negInf || workspace.trScore[0] == negInf ||
            workspace.brScore[0] == negInf || workspace.blScore[0] == negInf
        ) {
            return DocumentCornersNorm.notDetected(frameW, frameH)
        }

        fun avgTop(scores: FloatArray, xs: FloatArray, ys: FloatArray, dxPad: Float, dyPad: Float): NormPoint {
            var count = 0
            var sx = 0f
            var sy = 0f
            for (k in 0..3) {
                if (scores[k] > negInf) {
                    sx += xs[k]
                    sy += ys[k]
                    count++
                }
            }
            // Bù 1px đã co ở bước erosion để ôm khít mép giấy thật
            return NormPoint(
                (sx / count + dxPad).coerceIn(0f, (sw - 1).toFloat()),
                (sy / count + dyPad).coerceIn(0f, (sh - 1).toFloat())
            )
        }

        val pTL = avgTop(workspace.tlScore, workspace.tlX, workspace.tlY, -1f, -1f)
        val pTR = avgTop(workspace.trScore, workspace.trX, workspace.trY, 1f, -1f)
        val pBR = avgTop(workspace.brScore, workspace.brX, workspace.brY, 1f, 1f)
        val pBL = avgTop(workspace.blScore, workspace.blX, workspace.blY, -1f, 1f)

        // 7. Kiểm tra tính hợp lệ hình học chặt chẽ (Lồi + Diện tích + Độ khớp hình chữ nhật + Tỉ lệ cạnh)
        val quadArea = 0.5f * abs(
            (pTL.x * pTR.y - pTR.x * pTL.y) +
            (pTR.x * pBR.y - pBR.x * pTR.y) +
            (pBR.x * pBL.y - pBL.x * pBR.y) +
            (pBL.x * pTL.y - pTL.x * pBL.y)
        )
        val quadAreaRatio = quadArea / totalF
        val fillRatio = if (quadArea > 1f) bestArea / quadArea else 0f

        val minEdge = min(sw, sh) * 0.18f
        val edgeTop = hypot(pTR.x - pTL.x, pTR.y - pTL.y)
        val edgeBottom = hypot(pBR.x - pBL.x, pBR.y - pBL.y)
        val edgeLeft = hypot(pBL.x - pTL.x, pBL.y - pTL.y)
        val edgeRight = hypot(pBR.x - pTR.x, pBR.y - pTR.y)

        val cp1 = (pTR.x - pTL.x) * (pBR.y - pTR.y) - (pTR.y - pTL.y) * (pBR.x - pTR.x)
        val cp2 = (pBR.x - pTR.x) * (pBL.y - pBR.y) - (pBR.y - pTR.y) * (pBL.x - pBR.x)
        val cp3 = (pBL.x - pBR.x) * (pTL.y - pBL.y) - (pBL.y - pBR.y) * (pTL.x - pBL.x)
        val cp4 = (pTL.x - pBL.x) * (pTR.y - pTL.y) - (pTL.y - pBL.y) * (pTR.x - pTL.x)

        val isConvex = (cp1 > 0 && cp2 > 0 && cp3 > 0 && cp4 > 0) || (cp1 < 0 && cp2 < 0 && cp3 < 0 && cp4 < 0)
        val validEdges = edgeTop > minEdge && edgeBottom > minEdge && edgeLeft > minEdge && edgeRight > minEdge
        val horizSym = min(edgeTop, edgeBottom) / max(edgeTop, edgeBottom).coerceAtLeast(1f) >= 0.45f
        val vertSym = min(edgeLeft, edgeRight) / max(edgeLeft, edgeRight).coerceAtLeast(1f) >= 0.45f
        val validArea = quadAreaRatio in 0.12f..0.92f
        val looksLikeRectangle = fillRatio >= 0.62f

        if (!isConvex || !validEdges || !horizSym || !vertSym || !validArea || !looksLikeRectangle) {
            return DocumentCornersNorm.notDetected(frameW, frameH)
        }

        val invSw = 1f / (sw - 1).toFloat()
        val invSh = 1f / (sh - 1).toFloat()

        return DocumentCornersNorm(
            topLeft = NormPoint((pTL.x * invSw).coerceIn(0f, 1f), (pTL.y * invSh).coerceIn(0f, 1f)),
            topRight = NormPoint((pTR.x * invSw).coerceIn(0f, 1f), (pTR.y * invSh).coerceIn(0f, 1f)),
            bottomRight = NormPoint((pBR.x * invSw).coerceIn(0f, 1f), (pBR.y * invSh).coerceIn(0f, 1f)),
            bottomLeft = NormPoint((pBL.x * invSw).coerceIn(0f, 1f), (pBL.y * invSh).coerceIn(0f, 1f)),
            frameWidth = frameW,
            frameHeight = frameH,
            isDetected = true
        )
    }

    /**
     * Dò 4 góc trực tiếp trên một [Bitmap] đã có.
     */
    fun detectCornersNorm(bitmap: Bitmap, workspace: DetectionWorkspace = DetectionWorkspace()): DocumentCornersNorm {
        val w = bitmap.width
        val h = bitmap.height
        val scale = GRID_MAX_DIM.toFloat() / max(w, h)
        val sw = (w * scale).roundToInt().coerceIn(24, GRID_MAX_DIM)
        val sh = (h * scale).roundToInt().coerceIn(24, GRID_MAX_DIM)
        val small = Bitmap.createScaledBitmap(bitmap, sw, sh, false)
        val pixels = IntArray(sw * sh)
        small.getPixels(pixels, 0, sw, 0, 0, sw, sh)
        if (small !== bitmap) small.recycle()

        val gray = workspace.gray
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            gray[i] = ((r * 299 + g * 587 + b * 114) / 1000).toByte()
        }
        return detectCornersFromLumaGrid(gray, sw, sh, w, h, workspace)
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

    private fun buildColorFilter(filter: DocumentFilter): ColorMatrixColorFilter? {
        return when (filter) {
            DocumentFilter.ORIGINAL -> null
            DocumentFilter.MAGIC_DOC -> {
                val contrast = 1.32f
                val brightness = 18f
                val translate = (1f - contrast) * 128f + brightness
                ColorMatrixColorFilter(
                    ColorMatrix(
                        floatArrayOf(
                            contrast, 0f, 0f, 0f, translate,
                            0f, contrast, 0f, 0f, translate,
                            0f, 0f, contrast, 0f, translate,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
            DocumentFilter.BW -> {
                val matrix = ColorMatrix()
                matrix.setSaturation(0f)
                val contrast = 1.85f
                val translate = (1f - contrast) * 128f - 5f
                val cmContrast = ColorMatrix(
                    floatArrayOf(
                        contrast, 0f, 0f, 0f, translate,
                        0f, contrast, 0f, 0f, translate,
                        0f, 0f, contrast, 0f, translate,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
                matrix.postConcat(cmContrast)
                ColorMatrixColorFilter(matrix)
            }
        }
    }

    /**
     * Gộp nắn phẳng (Perspective Transform) + Bộ lọc màu trong ĐÚNG 1 LẦN CẤP PHÁT BITMAP ĐÍCH.
     */
    private fun warpAndFilter(
        source: Bitmap,
        corners: DocumentCorners?,
        filter: DocumentFilter,
        maxOutputEdge: Int = ExportQuality.HIGH.maxEdgePx
    ): Bitmap {
        val colorFilter = buildColorFilter(filter)
        if (corners == null && colorFilter == null) return source

        val targetWidth: Int
        val targetHeight: Int
        val matrix = Matrix()

        if (corners != null) {
            val widthTop = hypot((corners.topRight.x - corners.topLeft.x).toDouble(), (corners.topRight.y - corners.topLeft.y).toDouble())
            val widthBottom = hypot((corners.bottomRight.x - corners.bottomLeft.x).toDouble(), (corners.bottomRight.y - corners.bottomLeft.y).toDouble())
            val heightLeft = hypot((corners.bottomLeft.x - corners.topLeft.x).toDouble(), (corners.bottomLeft.y - corners.topLeft.y).toDouble())
            val heightRight = hypot((corners.bottomRight.x - corners.topRight.x).toDouble(), (corners.bottomRight.y - corners.topRight.y).toDouble())

            var tw = max(widthTop, widthBottom).roundToInt().coerceAtLeast(200)
            var th = max(heightLeft, heightRight).roundToInt().coerceAtLeast(200)
            val longOut = max(tw, th)
            if (longOut > maxOutputEdge) {
                val s = maxOutputEdge.toFloat() / longOut
                tw = (tw * s).roundToInt().coerceAtLeast(200)
                th = (th * s).roundToInt().coerceAtLeast(200)
            }
            targetWidth = tw
            targetHeight = th

            val srcPoints = floatArrayOf(
                corners.topLeft.x, corners.topLeft.y,
                corners.topRight.x, corners.topRight.y,
                corners.bottomRight.x, corners.bottomRight.y,
                corners.bottomLeft.x, corners.bottomLeft.y
            )
            val dstPoints = floatArrayOf(
                0f, 0f,
                targetWidth.toFloat(), 0f,
                targetWidth.toFloat(), targetHeight.toFloat(),
                0f, targetHeight.toFloat()
            )
            matrix.setPolyToPoly(srcPoints, 0, dstPoints, 0, 4)
        } else {
            targetWidth = source.width
            targetHeight = source.height
        }

        val resultBitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(resultBitmap)
        val paint = Paint(Paint.FILTER_BITMAP_FLAG or Paint.ANTI_ALIAS_FLAG or Paint.DITHER_FLAG).apply {
            this.colorFilter = colorFilter
        }
        canvas.drawBitmap(source, matrix, paint)
        return resultBitmap
    }

    /**
     * Xử lý KHÔNG PHÁ HỦY (Non-Destructive) từ [rawFile] ra [outFile]:
     * 1. Giải mã [rawFile] với `inSampleSize` ≤ 2560px + chuẩn hóa EXIF (lưu lại `rawFile` đã chuẩn hóa
     *    để các lần đổi bộ lọc sau cực nhanh và không tốn RAM).
     * 2. Nếu [autoCrop] = true: nhận diện 4 góc. Nếu KHÔNG phát hiện được mép giấy (`!isDetected`)
     *    -> GIỮ NGUYÊN 100% KHUNG ẢNH (tuyệt đối không cắt lẹm vào nội dung).
     * 3. Gộp Warp + Filter trong 1 pass duy nhất rồi ghi ra [outFile].
     * 4. Nếu không crop và `filter == ORIGINAL`: dùng thẳng [rawFile] (không ghi dư file).
     */
    fun renderFromRaw(
        rawFile: File,
        outFile: File,
        autoCrop: Boolean,
        filter: DocumentFilter,
        jpegQuality: Int = 88
    ): ProcessPhotoResult? {
        val startMs = SystemClock.elapsedRealtime()
        if (!rawFile.exists()) return null

        val (source, normalizedRaw) = decodeBoundedBitmap(rawFile, ExportQuality.HIGH.maxEdgePx)
        if (source == null) return null

        try {
            // Nếu rawFile gốc chưa chuẩn hóa EXIF hoặc vượt 2560px -> lưu đè bản sạch chuẩn hóa vào rawFile
            if (normalizedRaw) {
                saveBitmapAtomic(source, rawFile, ExportQuality.HIGH.jpegQuality)
            }

            val detectedCorners: DocumentCorners? = if (autoCrop) {
                val norm = detectCornersNorm(source)
                if (norm.isDetected) {
                    val w = source.width.toFloat()
                    val h = source.height.toFloat()
                    DocumentCorners(
                        topLeft = PointF(norm.topLeft.x * w, norm.topLeft.y * h),
                        topRight = PointF(norm.topRight.x * w, norm.topRight.y * h),
                        bottomRight = PointF(norm.bottomRight.x * w, norm.bottomRight.y * h),
                        bottomLeft = PointF(norm.bottomLeft.x * w, norm.bottomLeft.y * h)
                    )
                } else {
                    // Không bắt được mép giấy chắc chắn -> giữ nguyên 100% khung ảnh, không cắt lẹm!
                    null
                }
            } else {
                null
            }

            val wasCropped = detectedCorners != null

            // Không cần crop và là ảnh gốc -> dùng thẳng rawFile, 0 chi phí ghi lại
            if (!wasCropped && filter == DocumentFilter.ORIGINAL) {
                if (outFile.absolutePath != rawFile.absolutePath && outFile.exists()) {
                    outFile.delete()
                }
                val elapsed = SystemClock.elapsedRealtime() - startMs
                PerfMetrics.logProcessPhoto(elapsed, cropped = false, filterName = filter.name)
                return ProcessPhotoResult(outputFile = rawFile, wasCropped = false, elapsedMs = elapsed)
            }

            val rendered = warpAndFilter(source, detectedCorners, filter, ExportQuality.HIGH.maxEdgePx)
            val saved = saveBitmapAtomic(rendered, outFile, jpegQuality)
            if (rendered !== source) rendered.recycle()

            val elapsed = SystemClock.elapsedRealtime() - startMs
            PerfMetrics.logProcessPhoto(elapsed, cropped = wasCropped, filterName = filter.name)
            return if (saved) {
                ProcessPhotoResult(outputFile = outFile, wasCropped = wasCropped, elapsedMs = elapsed)
            } else {
                ProcessPhotoResult(outputFile = rawFile, wasCropped = false, elapsedMs = elapsed)
            }
        } finally {
            source.recycle()
        }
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
