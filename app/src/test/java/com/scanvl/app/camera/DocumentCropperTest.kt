package com.scanvl.app.camera

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/**
 * Kiểm thử định lượng thuật toán nhận diện mép tài liệu Y-plane 0-allocation:
 * - Độ chính xác tọa độ 4 góc
 * - Loại bỏ vật thể sáng nhiễu ở góc bàn (Largest Connected Component)
 * - Không cắt lẹm / không báo giả trên nền đồng nhất
 * - Ánh xạ xoay cảm biến 90° CW (Landscape 640x480 -> Portrait 480x640)
 * - Tốc độ thực tế < 5ms/frame
 */
class DocumentCropperTest {

    @Test
    fun detectDocument_onDarkDesk_ignoresCornerNoise() {
        val sw = 120
        val sh = 160
        val gray = ByteArray(sw * sh) { 35.toByte() } // Nền bàn tối

        // Vẽ tờ giấy trắng ở vùng x in [20..100], y in [25..135]
        for (y in 25..135) {
            for (x in 20..100) {
                gray[y * sw + x] = 230.toByte()
            }
        }
        // Đặt thêm vật sáng nhiễu tách biệt ở góc trên-phải (ví dụ điện thoại / bóng đèn)
        for (y in 2..14) {
            for (x in 105..118) {
                gray[y * sw + x] = 245.toByte()
            }
        }

        val ws = DetectionWorkspace()
        val res = DocumentCropper.detectCornersFromLumaGrid(gray, sw, sh, 480, 640, ws)

        assertTrue("Phải nhận diện được tờ giấy", res.isDetected)
        assertEquals(20f / (sw - 1), res.topLeft.x, 0.04f)
        assertEquals(25f / (sh - 1), res.topLeft.y, 0.04f)
        assertEquals(100f / (sw - 1), res.topRight.x, 0.04f)
        assertEquals(25f / (sh - 1), res.topRight.y, 0.04f)
        assertEquals(100f / (sw - 1), res.bottomRight.x, 0.04f)
        assertEquals(135f / (sh - 1), res.bottomRight.y, 0.04f)
        assertEquals(20f / (sw - 1), res.bottomLeft.x, 0.04f)
        assertEquals(135f / (sh - 1), res.bottomLeft.y, 0.04f)
    }

    @Test
    fun uniformDesk_returnsNotDetected_noFalseCrop() {
        val sw = 120
        val sh = 160
        val gray = ByteArray(sw * sh) { i -> (118 + (i % 5)).toByte() }
        val res = DocumentCropper.detectCornersFromLumaGrid(gray, sw, sh, 480, 640)
        assertFalse("Mặt bàn đồng nhất không được báo giả", res.isDetected)
    }

    @Test
    fun yPlaneWith90DegRotation_mapsPortraitCoordinatesAndRunsFast() {
        // Cảm biến camera nằm ngang 640x480, xoay 90° CW -> Portrait 480x640
        val rawW = 640
        val rawH = 480
        val data = ByteArray(rawW * rawH) { 30.toByte() }

        // Tờ giấy ở màn hình Portrait: x' in [96..384] (20%..80%), y' in [96..544] (15%..85%)
        // Ánh xạ ngược về raw (u, v) với 90° CW: u = y', v = rawH - 1 - x'
        for (py in 96..544) {
            for (px in 96..384) {
                val u = py
                val v = rawH - 1 - px
                data[v * rawW + u] = 225.toByte()
            }
        }
        val buf = ByteBuffer.wrap(data)
        val ws = DetectionWorkspace()

        // Warm-up JIT
        repeat(20) {
            DocumentCropper.detectCornersFromYPlane(buf, rawW, rawH, rawW, 1, 90, ws)
        }

        val runs = 100
        val start = System.nanoTime()
        var last = DocumentCornersNorm.notDetected()
        repeat(runs) {
            last = DocumentCropper.detectCornersFromYPlane(buf, rawW, rawH, rawW, 1, 90, ws)
        }
        val avgMs = (System.nanoTime() - start) / (runs * 1_000_000.0)
        println(String.format("DocumentCropper Y-plane (640x480 rot90): %.3f ms/frame", avgMs))

        assertTrue("Phải phát hiện tờ giấy sau xoay 90°", last.isDetected)
        assertEquals(480, last.frameWidth)
        assertEquals(640, last.frameHeight)
        assertEquals(0.20f, last.topLeft.x, 0.04f)
        assertEquals(0.15f, last.topLeft.y, 0.04f)
        assertEquals(0.80f, last.bottomRight.x, 0.04f)
        assertEquals(0.85f, last.bottomRight.y, 0.04f)
        assertTrue("Phải chạy < 5ms/frame, thực tế %.2f ms".format(avgMs), avgMs < 5.0)
    }
}
