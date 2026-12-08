package com.scanvl.app.camera

import android.hardware.camera2.CameraCharacteristics
import androidx.annotation.OptIn
import androidx.camera.camera2.interop.Camera2CameraInfo
import androidx.camera.camera2.interop.ExperimentalCamera2Interop
import androidx.camera.core.Camera
import androidx.camera.core.CameraFilter
import androidx.camera.core.CameraInfo
import androidx.camera.core.CameraSelector
import androidx.camera.lifecycle.ProcessCameraProvider
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Tùy chọn ống kính / mức zoom 1 chạm ngay trên màn hình Camera:
 * - Hỗ trợ cả 2 cơ chế góc siêu rộng (Ultra-Wide 0.5x/0.6x) trên Android:
 *   1. Logical Multi-Camera (`minZoomRatio < 0.95f` trên `DEFAULT_BACK_CAMERA`).
 *   2. Ống kính vật lý tách biệt (`physicalCameraId != null` có tiêu cự ngắn hơn & cảm biến ≥ 2000px để tránh nhầm ống macro 2MP).
 */
data class CameraLensOption(
    val id: String,
    val label: String,
    val zoomRatio: Float,
    val physicalCameraId: String? = null,
    val isUltraWide: Boolean = false
)

data class ViewportRectF(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
)

object CameraLensHelper {

    /**
     * Tính khung ảnh hiển thị chuẩn `FIT_CENTER` cho cảm biến [camW]×[camH] trong khung nhìn [viewW]×[viewH].
     * Giúp hiển thị trọn 100% trường nhìn 4:3 của cảm biến (không cắt 40% chiều ngang như `FILL_CENTER`).
     */
    fun computeFitCenterViewport(viewW: Float, viewH: Float, camW: Float, camH: Float): ViewportRectF {
        if (viewW <= 0f || viewH <= 0f || camW <= 0f || camH <= 0f) {
            return ViewportRectF(0f, 0f, viewW.coerceAtLeast(1f), viewH.coerceAtLeast(1f))
        }
        val scale = min(viewW / camW, viewH / camH)
        val scaledW = camW * scale
        val scaledH = camH * scale
        return ViewportRectF(
            left = (viewW - scaledW) * 0.5f,
            top = (viewH - scaledH) * 0.5f,
            width = scaledW,
            height = scaledH
        )
    }

    fun formatZoomLabel(ratio: Float): String {
        val rounded1 = (ratio * 10f).roundToInt() / 10f
        return if (kotlin.math.abs(rounded1 - rounded1.roundToInt()) < 0.05f) {
            "${rounded1.roundToInt()}×"
        } else {
            String.format(Locale.US, "%.1f×", rounded1)
        }
    }

    /**
     * Tự động phát hiện danh sách nút góc nhìn khả dụng trên thiết bị (VD: `0.6× | 1× | 2×` hoặc `1× | 1.5× | 2×`).
     */
    @OptIn(ExperimentalCamera2Interop::class)
    fun discoverLensOptions(
        provider: ProcessCameraProvider,
        mainCamera: Camera?
    ): List<CameraLensOption> {
        val result = mutableListOf<CameraLensOption>()
        val zoomState = mainCamera?.cameraInfo?.zoomState?.value
        val minZoom = zoomState?.minZoomRatio ?: 1f
        val maxZoom = zoomState?.maxZoomRatio ?: 1f

        // 1. Kiểm tra góc siêu rộng (Ultra-Wide) theo Logical Zoom trước (Samsung Flagship / Pixel / OnePlus / Android 11+)
        if (minZoom <= 0.92f) {
            val uwRatio = minZoom.coerceIn(0.5f, 0.8f)
            result.add(
                CameraLensOption(
                    id = "uw_logical",
                    label = formatZoomLabel(uwRatio),
                    zoomRatio = uwRatio,
                    physicalCameraId = null,
                    isUltraWide = true
                )
            )
        } else {
            // 2. Fallback: dò ống kính góc siêu rộng vật lý tách biệt qua Camera2 (rất phổ biến trên Xiaomi/Redmi/Oppo/Vivo)
            val physUw = findPhysicalUltraWideCamera(provider, mainCamera?.cameraInfo)
            if (physUw != null) {
                result.add(physUw)
            }
        }

        // 3. Ống kính chính 1× (nét nhất cho tài liệu thường)
        result.add(
            CameraLensOption(
                id = "main_1x",
                label = "1×",
                zoomRatio = 1f,
                physicalCameraId = null,
                isUltraWide = false
            )
        )

        // 4. Mức zoom cận cảnh cho CCCD / chữ nhỏ / bảng xa
        if (result.none { it.isUltraWide } && maxZoom >= 1.5f) {
            result.add(
                CameraLensOption(
                    id = "zoom_1_5x",
                    label = "1.5×",
                    zoomRatio = 1.5f,
                    physicalCameraId = null,
                    isUltraWide = false
                )
            )
        }
        if (maxZoom >= 2.0f) {
            result.add(
                CameraLensOption(
                    id = "zoom_2x",
                    label = "2×",
                    zoomRatio = 2f,
                    physicalCameraId = null,
                    isUltraWide = false
                )
            )
        }
        return result
    }

    @OptIn(ExperimentalCamera2Interop::class)
    private fun findPhysicalUltraWideCamera(
        provider: ProcessCameraProvider,
        mainInfo: CameraInfo?
    ): CameraLensOption? {
        return try {
            val mainC2 = mainInfo?.let { Camera2CameraInfo.from(it) }
            val mainId = mainC2?.cameraId
            val mainFocal = mainC2
                ?.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.firstOrNull()
                ?: return null

            var bestId: String? = null
            var bestFocal = mainFocal

            for (info in provider.availableCameraInfos) {
                val c2 = Camera2CameraInfo.from(info)
                val facing = c2.getCameraCharacteristic(CameraCharacteristics.LENS_FACING)
                if (facing != CameraCharacteristics.LENS_FACING_BACK) continue
                if (c2.cameraId == mainId) continue

                // Loại bỏ cảm biến phụ độ phân giải thấp (macro 2MP / depth sensor)
                val arraySize = c2.getCameraCharacteristic(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
                if (arraySize != null && arraySize.width < 2000) continue

                val focal = c2.getCameraCharacteristic(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                    ?.firstOrNull() ?: continue

                // Ống góc siêu rộng thực sự có tiêu cự ngắn hơn ít nhất 22% so với ống chính
                if (focal < mainFocal * 0.78f && focal < bestFocal) {
                    bestFocal = focal
                    bestId = c2.cameraId
                }
            }

            if (bestId != null) {
                val estRatio = (bestFocal / mainFocal).coerceIn(0.5f, 0.8f)
                CameraLensOption(
                    id = "uw_phys_$bestId",
                    label = formatZoomLabel(estRatio),
                    zoomRatio = 1f,
                    physicalCameraId = bestId,
                    isUltraWide = true
                )
            } else null
        } catch (_: Exception) {
            null
        }
    }

    @OptIn(ExperimentalCamera2Interop::class)
    fun buildCameraSelector(physicalCameraId: String?): CameraSelector {
        if (physicalCameraId == null) return CameraSelector.DEFAULT_BACK_CAMERA
        return CameraSelector.Builder()
            .requireLensFacing(CameraSelector.LENS_FACING_BACK)
            .addCameraFilter(CameraFilter { infos ->
                val matched = infos.filter { info ->
                    try {
                        Camera2CameraInfo.from(info).cameraId == physicalCameraId
                    } catch (_: Exception) {
                        false
                    }
                }
                if (matched.isNotEmpty()) matched else infos.take(1)
            })
            .build()
    }
}
