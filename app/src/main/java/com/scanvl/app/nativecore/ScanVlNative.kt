package com.scanvl.app.nativecore

import android.content.Context
import android.graphics.Bitmap
import com.scanvl.app.camera.DocumentCornersNorm
import com.scanvl.app.camera.NormPoint
import com.scanvl.app.data.DocumentFilter
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Cầu nối JNI tới lõi C++17 NDK NEON căn lề 16 KB (`libscanvl_native.so`):
 * - Suy luận mạng neural DocAligner (`docaligner_lcnet100.bin`, 1.33 MB, Apache-2.0) ở 256×256.
 * - Khử bóng đổ đa tỉ lệ bảo vệ màu đặc (Chroma-Protected Multi-Scale Deshadow) trực tiếp trên AndroidBitmap (0 IntArray copy).
 * - Biến đổi phối cảnh & làm phẳng lưới trang cong Coons 16×16 đa luồng native.
 * - Đo độ sắc nét (Laplacian std) trực tiếp trên mặt phẳng Y độ phân giải cao (480–640px).
 *
 * Tự động fallback an toàn sang thuật toán Kotlin thuần khi chạy JVM Unit Test.
 */
object ScanVlNative {

    private const val MODEL_ASSET = "docaligner_lcnet100.bin"

    val isLibraryLoaded: Boolean = try {
        System.loadLibrary("scanvl_native")
        true
    } catch (_: Throwable) {
        false
    }

    private val modelInitAttempted = AtomicBoolean(false)

    @Volatile
    var isNeuralReady: Boolean = false
        private set

    /**
     * Nạp mô hình DocAligner từ assets một lần duy nhất (chạy trên luồng IO, không chặn UI hay mở Camera).
     */
    fun ensureModelLoaded(context: Context): Boolean {
        if (!isLibraryLoaded) return false
        if (isNeuralReady) return true
        if (!modelInitAttempted.compareAndSet(false, true)) {
            return nativeIsModelLoaded()
        }
        return try {
            val bytes = context.applicationContext.assets.open(MODEL_ASSET).use { it.readBytes() }
            val ok = nativeInitDocAligner(bytes)
            isNeuralReady = ok
            ok
        } catch (e: Throwable) {
            e.printStackTrace()
            modelInitAttempted.set(false)
            false
        }
    }

    /**
     * Nhận diện 4 góc tài liệu trực tiếp từ 3 ByteBuffer YUV_420_888 của CameraX (0 Bitmap allocation).
     * Trả về null nếu thư viện/mô hình chưa sẵn sàng để caller fallback sang thuật toán cổ điển.
     */
    fun detectNeuralFromYuv(
        yBuffer: ByteBuffer,
        uBuffer: ByteBuffer?,
        vBuffer: ByteBuffer?,
        width: Int,
        height: Int,
        yRowStride: Int,
        yPixelStride: Int,
        uvRowStride: Int,
        uvPixelStride: Int,
        rotationDegrees: Int
    ): NeuralQuadOutput? {
        if (!isLibraryLoaded || !isNeuralReady || !yBuffer.isDirect) return null
        val out = FloatArray(10)
        val ok = nativeDetectYuv(
            yBuffer, yRowStride, yPixelStride,
            uBuffer?.takeIf { it.isDirect }, uvRowStride, uvPixelStride,
            vBuffer?.takeIf { it.isDirect },
            width, height, rotationDegrees,
            out
        )
        if (!ok) return null
        return parseNeuralOutput(out)
    }

    /**
     * Nhận diện 4 góc trực tiếp trên Android Bitmap (ARGB_8888, zero-copy qua AndroidBitmap_lockPixels).
     */
    fun detectNeuralFromBitmap(bitmap: Bitmap): NeuralQuadOutput? {
        if (!isLibraryLoaded || !isNeuralReady || bitmap.config != Bitmap.Config.ARGB_8888) return null
        val out = FloatArray(10)
        val ok = nativeDetectBitmap(bitmap, out)
        if (!ok) return null
        return parseNeuralOutput(out)
    }

    fun enhanceBitmapNative(
        bitmap: Bitmap,
        filter: DocumentFilter,
        brightness: Int = 0,
        contrast: Int = 0,
        detail: Int = 50
    ): Boolean {
        if (!isLibraryLoaded || bitmap.config != Bitmap.Config.ARGB_8888 || !bitmap.isMutable) return false
        val mode = when (filter) {
            DocumentFilter.ORIGINAL -> 0
            DocumentFilter.DOCUMENT -> 1
            DocumentFilter.GRAYSCALE -> 2
            DocumentFilter.BW -> 3
            DocumentFilter.LIGHTEN -> 4
            DocumentFilter.SUPER -> 5
        }
        return nativeEnhanceBitmap(bitmap, mode, brightness, contrast, detail)
    }

    fun inpaintMaskNative(bitmap: Bitmap, mask: ByteArray, maskW: Int, maskH: Int): Boolean {
        if (!isLibraryLoaded || bitmap.config != Bitmap.Config.ARGB_8888 || !bitmap.isMutable) return false
        if (mask.size < maskW * maskH || maskW <= 0 || maskH <= 0) return false
        return nativeInpaintMaskBitmap(bitmap, mask, maskW, maskH)
    }

    fun warpPerspectiveNative(src: Bitmap, dst: Bitmap, hMat: DoubleArray): Boolean {
        if (!isLibraryLoaded || src.config != Bitmap.Config.ARGB_8888 || dst.config != Bitmap.Config.ARGB_8888) return false
        return nativeWarpPerspectiveBitmap(src, dst, hMat)
    }

    fun warpMeshNative(
        src: Bitmap,
        dst: Bitmap,
        gridX: FloatArray,
        gridY: FloatArray,
        gridCols: Int,
        gridRows: Int
    ): Boolean {
        if (!isLibraryLoaded || src.config != Bitmap.Config.ARGB_8888 || dst.config != Bitmap.Config.ARGB_8888) return false
        return nativeWarpMeshBitmap(src, dst, gridX, gridY, gridCols, gridRows)
    }

    /**
     * Đo độ nét Laplacian std ở độ phân giải cao (480–640px) trên vùng trung tâm Y-plane.
     */
    fun computeBlurScoreYuv(
        yBuffer: ByteBuffer,
        width: Int,
        height: Int,
        yRowStride: Int,
        yPixelStride: Int
    ): Float? {
        if (!isLibraryLoaded || !yBuffer.isDirect) return null
        return nativeComputeBlurYuv(yBuffer, width, height, yRowStride, yPixelStride)
    }

    data class NeuralQuadOutput(
        val isDetected: Boolean,
        val confidence: Float,
        val topLeft: NormPoint,
        val topRight: NormPoint,
        val bottomRight: NormPoint,
        val bottomLeft: NormPoint
    ) {
        fun toCornersNorm(frameW: Int, frameH: Int, blurScore: Float): DocumentCornersNorm =
            DocumentCornersNorm(
                topLeft = topLeft,
                topRight = topRight,
                bottomRight = bottomRight,
                bottomLeft = bottomLeft,
                frameWidth = frameW,
                frameHeight = frameH,
                isDetected = isDetected,
                confidence = confidence,
                blurScore = blurScore
            )
    }

    private fun parseNeuralOutput(out: FloatArray): NeuralQuadOutput {
        val detected = out[0] >= 0.5f
        val conf = out[1].coerceIn(0f, 1f)
        return NeuralQuadOutput(
            isDetected = detected,
            confidence = conf,
            topLeft = NormPoint(out[2].coerceIn(0f, 1f), out[3].coerceIn(0f, 1f)),
            topRight = NormPoint(out[4].coerceIn(0f, 1f), out[5].coerceIn(0f, 1f)),
            bottomRight = NormPoint(out[6].coerceIn(0f, 1f), out[7].coerceIn(0f, 1f)),
            bottomLeft = NormPoint(out[8].coerceIn(0f, 1f), out[9].coerceIn(0f, 1f))
        )
    }

    private external fun nativeInitDocAligner(modelBytes: ByteArray): Boolean
    private external fun nativeIsModelLoaded(): Boolean
    private external fun nativeDetectYuv(
        yBuf: ByteBuffer, yRowStride: Int, yPixelStride: Int,
        uBuf: ByteBuffer?, uvRowStride: Int, uvPixelStride: Int,
        vBuf: ByteBuffer?,
        width: Int, height: Int, rotationDegrees: Int,
        outResult: FloatArray
    ): Boolean

    private external fun nativeDetectBitmap(bitmap: Bitmap, outResult: FloatArray): Boolean
    private external fun nativeEnhanceBitmap(
        bitmap: Bitmap, filterMode: Int, brightness: Int, contrast: Int, detail: Int
    ): Boolean
    private external fun nativeInpaintMaskBitmap(
        bitmap: Bitmap, mask: ByteArray, maskW: Int, maskH: Int
    ): Boolean
    private external fun nativeWarpPerspectiveBitmap(src: Bitmap, dst: Bitmap, hMat: DoubleArray): Boolean
    private external fun nativeWarpMeshBitmap(
        src: Bitmap, dst: Bitmap,
        gridX: FloatArray, gridY: FloatArray,
        gridCols: Int, gridRows: Int
    ): Boolean

    private external fun nativeComputeBlurYuv(
        yBuf: ByteBuffer, width: Int, height: Int, yRowStride: Int, yPixelStride: Int
    ): Float
}
