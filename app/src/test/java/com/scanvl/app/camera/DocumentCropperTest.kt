package com.scanvl.app.camera

import com.scanvl.app.data.DocumentFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Bộ kiểm thử toàn diện 11 tình huống thực tế cho Pipeline Scan Tài Liệu (Cấp 1 + Cấp 2 + Enhancer 4 chế độ):
 * - Tải trực tiếp ảnh tài liệu A4 thật (page_a4.jpg) + vẽ thêm nội dung kiểm tra sát 4 mép, con dấu đỏ, chữ ký xanh.
 * - Chiếu qua mô hình camera 3D Pinhole thật (f = 0.85 * maxDim) tạo hình thang phối cảnh chuẩn vật lý.
 * - Đo định lượng: sai số 4 góc, sai số tỷ lệ 3D Zhang & He, độ tin cậy, khử bóng B&W, tốc độ xử lý.
 * - Nếu truyền -Dscanvl.visualOut=<dir>: xuất ảnh PNG ghép Before (vẽ khung 4 góc xanh) vs After (đã làm phẳng + lọc)
 *   bằng bộ ghi PNG thuần JVM để kiểm chứng trực quan bằng mắt từng góc và nội dung sát mép giấy.
 */
class DocumentCropperTest {

    companion object {
        private lateinit var realDocArgb: IntArray
        private var realDocW: Int = 707
        private var realDocH: Int = 1000
        private var visualOutDir: File? = null

        @BeforeClass
        @JvmStatic
        fun setUpClass() {
            System.setProperty("java.awt.headless", "true")
            val stream = DocumentCropperTest::class.java.classLoader!!.getResourceAsStream("page_a4.jpg")
            val loaded = if (stream != null) tryLoadJpegViaJdk(stream, realDocW, realDocH) else null
            realDocArgb = loaded ?: generateRichA4Fallback(realDocW, realDocH)

            // Vẽ thêm các dấu mốc sát 4 mép (cách mép 12px), con dấu đỏ tròn & chữ ký xanh để kiểm tra chống cắt lẹm + bảo toàn màu
            overlayEdgeMarkersAndStamp(realDocArgb, realDocW, realDocH)

            val outProp = System.getProperty("scanvl.visualOut")
            if (!outProp.isNullOrBlank()) {
                visualOutDir = File(outProp).apply { mkdirs() }
            }
        }

        private fun tryLoadJpegViaJdk(stream: InputStream, targetW: Int, targetH: Int): IntArray? {
            return try {
                val imageIoClass = Class.forName("javax.imageio.ImageIO")
                val readMethod = imageIoClass.getMethod("read", InputStream::class.java)
                val img = readMethod.invoke(null, stream) ?: return null
                val imgClass = img.javaClass
                val srcW = imgClass.getMethod("getWidth").invoke(img) as Int
                val srcH = imgClass.getMethod("getHeight").invoke(img) as Int
                val getRgb = imgClass.getMethod(
                    "getRGB",
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType, Int::class.javaPrimitiveType,
                    IntArray::class.java, Int::class.javaPrimitiveType, Int::class.javaPrimitiveType
                )
                val full = getRgb.invoke(img, 0, 0, srcW, srcH, null, 0, srcW) as IntArray

                // Thu nhỏ song tuyến về 707x1000
                val out = IntArray(targetW * targetH)
                for (y in 0 until targetH) {
                    val sy = (y * srcH) / targetH
                    val rowSrc = sy * srcW
                    val rowDst = y * targetW
                    for (x in 0 until targetW) {
                        val sx = (x * srcW) / targetW
                        out[rowDst + x] = full[rowSrc + sx] or (0xFF shl 24)
                    }
                }
                out
            } catch (_: Exception) {
                null
            }
        }

        private fun generateRichA4Fallback(w: Int, h: Int): IntArray {
            val out = IntArray(w * h) { (0xFF shl 24) or (246 shl 16) or (246 shl 8) or 244 }
            val ink = (0xFF shl 24) or (32 shl 16) or (34 shl 8) or 38
            // Tiêu đề & các dòng văn bản dày đặc mô phỏng trang hợp đồng
            drawRect(out, w, h, 80, 60, w - 80, 78, ink)
            for (line in 0 until 26) {
                val y = 120 + line * 30
                val lineEnd = if (line % 5 == 4) w - 180 else w - 70
                var x = 65
                while (x < lineEnd) {
                    val wordW = 28 + ((x * 7 + line * 13) % 45)
                    drawRect(out, w, h, x, y, min(x + wordW, lineEnd), y + 9, ink)
                    x += wordW + 12
                }
            }
            return out
        }

        private fun overlayEdgeMarkersAndStamp(argb: IntArray, w: Int, h: Int) {
            val darkInk = (0xFF shl 24) or (24 shl 16) or (24 shl 8) or 28
            // 4 thanh đánh dấu sát 4 mép giấy (chỉ cách mép 10px -> nếu thuật toán cắt lẹm sẽ mất ngay!)
            drawRect(argb, w, h, 24, 10, w - 24, 18, darkInk)
            drawRect(argb, w, h, 24, h - 18, w - 24, h - 10, darkInk)
            drawRect(argb, w, h, 10, 40, 16, 160, darkInk)
            drawRect(argb, w, h, w - 16, 40, w - 10, 160, darkInk)

            // Con dấu tròn đỏ góc dưới-phải
            val redStamp = (0xFF shl 24) or (205 shl 16) or (32 shl 8) or 32
            val scx = w - 135
            val scy = h - 145
            val rOuter = 58
            for (y in scy - rOuter - 2..scy + rOuter + 2) {
                for (x in scx - rOuter - 2..scx + rOuter + 2) {
                    val d = hypot((x - scx).toDouble(), (y - scy).toDouble())
                    if (d in 52.0..58.0 || d in 36.0..39.0) {
                        if (x in 0 until w && y in 0 until h) argb[y * w + x] = redStamp
                    }
                }
            }
            drawRect(argb, w, h, scx - 32, scy - 5, scx + 32, scy + 5, redStamp)

            // Chữ ký xanh bên cạnh con dấu
            val bluePen = (0xFF shl 24) or (22 shl 16) or (72 shl 8) or 200
            for (t in 0..160) {
                val x = (w - 250 + t).coerceIn(0, w - 1)
                val y = (h - 115 + (sin(t * 0.14) * 18.0 - t * 0.18).roundToInt()).coerceIn(0, h - 1)
                drawRect(argb, w, h, x - 2, y - 2, x + 2, y + 2, bluePen)
            }
        }

        private fun drawRect(argb: IntArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int, color: Int) {
            val sx = max(0, x0); val ex = min(w - 1, x1)
            val sy = max(0, y0); val ey = min(h - 1, y1)
            for (y in sy..ey) {
                val row = y * w
                for (x in sx..ex) argb[row + x] = color
            }
        }
    }

    private data class ProjectedScene(
        val argb: IntArray,
        val w: Int,
        val h: Int,
        val gtTl: NormPoint,
        val gtTr: NormPoint,
        val gtBr: NormPoint,
        val gtBl: NormPoint,
        val trueAspect: Float
    )

    private fun renderSyntheticScene(
        sceneW: Int = 900,
        sceneH: Int = 1200,
        docW: Int = realDocW,
        docH: Int = realDocH,
        docArgb: IntArray = realDocArgb,
        tiltXDeg: Double = 0.0,
        tiltYDeg: Double = 0.0,
        rollDeg: Double = 0.0,
        scaleFactor: Double = 0.72,
        offsetX: Double = 0.0,
        offsetY: Double = 0.0,
        bgRenderer: (x: Int, y: Int, w: Int, h: Int) -> Int,
        postEffect: ((pixels: IntArray, w: Int, h: Int) -> Unit)? = null
    ): ProjectedScene {
        val f = max(sceneW, sceneH) * 0.85
        val u0 = sceneW * 0.5
        val v0 = sceneH * 0.5

        val z0 = f * 1.45
        val halfH = (sceneH * scaleFactor * 0.5) * (z0 / f)
        val aspect = docW.toDouble() / docH.toDouble()
        val halfW = halfH * aspect

        val rx = tiltXDeg * PI / 180.0
        val ry = tiltYDeg * PI / 180.0
        val rz = rollDeg * PI / 180.0

        fun projectCorner(x3: Double, y3: Double): NormPoint {
            val x1 = x3 * cos(rz) - y3 * sin(rz)
            val y1 = x3 * sin(rz) + y3 * cos(rz)
            val z1 = 0.0

            val y2 = y1 * cos(rx) - z1 * sin(rx)
            val z2 = y1 * sin(rx) + z1 * cos(rx)
            val x2 = x1

            val xf = x2 * cos(ry) + z2 * sin(ry)
            val zf = -x2 * sin(ry) + z2 * cos(ry) + z0
            val yf = y2

            val u = u0 + f * (xf / zf) + offsetX * sceneW
            val v = v0 + f * (yf / zf) + offsetY * sceneH
            return NormPoint(u.toFloat(), v.toFloat())
        }

        val tl = projectCorner(-halfW, -halfH)
        val tr = projectCorner(halfW, -halfH)
        val br = projectCorner(halfW, halfH)
        val bl = projectCorner(-halfW, halfH)

        val pixels = IntArray(sceneW * sceneH)
        for (y in 0 until sceneH) {
            val row = y * sceneW
            for (x in 0 until sceneW) {
                pixels[row + x] = bgRenderer(x, y, sceneW, sceneH)
            }
        }

        val invH = PerspectiveRectifier.solveHomography(
            dstX = doubleArrayOf(tl.x.toDouble(), tr.x.toDouble(), br.x.toDouble(), bl.x.toDouble()),
            dstY = doubleArrayOf(tl.y.toDouble(), tr.y.toDouble(), br.y.toDouble(), bl.y.toDouble()),
            srcX = doubleArrayOf(0.0, (docW - 1).toDouble(), (docW - 1).toDouble(), 0.0),
            srcY = doubleArrayOf(0.0, 0.0, (docH - 1).toDouble(), (docH - 1).toDouble())
        )!!

        val minX = max(0, min(min(tl.x, tr.x), min(br.x, bl.x)).toInt() - 2)
        val maxX = min(sceneW - 1, max(max(tl.x, tr.x), max(br.x, bl.x)).toInt() + 2)
        val minY = max(0, min(min(tl.y, tr.y), min(br.y, bl.y)).toInt() - 2)
        val maxY = min(sceneH - 1, max(max(tl.y, tr.y), max(br.y, bl.y)).toInt() + 2)

        for (y in minY..maxY) {
            val row = y * sceneW
            for (x in minX..maxX) {
                val denom = invH[6] * x + invH[7] * y + invH[8]
                val dx = ((invH[0] * x + invH[1] * y + invH[2]) / denom).toFloat()
                val dy = ((invH[3] * x + invH[4] * y + invH[5]) / denom).toFloat()
                if (dx >= 0f && dx <= docW - 1 && dy >= 0f && dy <= docH - 1) {
                    val ix = dx.roundToInt().coerceIn(0, docW - 1)
                    val iy = dy.roundToInt().coerceIn(0, docH - 1)
                    pixels[row + x] = docArgb[iy * docW + ix]
                }
            }
        }

        postEffect?.invoke(pixels, sceneW, sceneH)

        return ProjectedScene(
            argb = pixels,
            w = sceneW,
            h = sceneH,
            gtTl = NormPoint(tl.x / (sceneW - 1), tl.y / (sceneH - 1)),
            gtTr = NormPoint(tr.x / (sceneW - 1), tr.y / (sceneH - 1)),
            gtBr = NormPoint(br.x / (sceneW - 1), br.y / (sceneH - 1)),
            gtBl = NormPoint(bl.x / (sceneW - 1), bl.y / (sceneH - 1)),
            trueAspect = aspect.toFloat()
        )
    }

    private fun runPipelineAndVerify(
        caseName: String,
        scene: ProjectedScene,
        filter: DocumentFilter = DocumentFilter.DOCUMENT,
        maxCornerErr: Float = 0.035f,
        maxAspectRelErr: Float = 0.12f
    ): DocumentCornersNorm {
        val ws = DetectionWorkspace(maxDim = 180)
        val coarse = DocumentBoundaryDetector.detectFromArgb(scene.argb, scene.w, scene.h, ws)
        assertTrue("[$caseName] Phải nhận diện được tài liệu (conf=${coarse.confidence})", coarse.isDetected)

        val refined = PerspectiveRectifier.refineCornersOnArgb(scene.argb, scene.w, scene.h, coarse)

        val e1 = hypot(refined.topLeft.x - scene.gtTl.x, refined.topLeft.y - scene.gtTl.y)
        val e2 = hypot(refined.topRight.x - scene.gtTr.x, refined.topRight.y - scene.gtTr.y)
        val e3 = hypot(refined.bottomRight.x - scene.gtBr.x, refined.bottomRight.y - scene.gtBr.y)
        val e4 = hypot(refined.bottomLeft.x - scene.gtBl.x, refined.bottomLeft.y - scene.gtBl.y)
        val meanErr = (e1 + e2 + e3 + e4) * 0.25f

        val (warped, outW, outH) = PerspectiveRectifier.warpArgb(scene.argb, scene.w, scene.h, refined, maxOutputEdge = 1000)
        val outAspect = outW.toFloat() / outH.toFloat()
        val aspectRelErr = abs(outAspect - scene.trueAspect) / scene.trueAspect

        DocumentEnhancer.enhanceArgbInPlace(warped, outW, outH, filter)

        println(
            String.format(
                "[%s] conf=%.2f meanCornerErr=%.3f (max=%.3f) out=%dx%d aspect=%.3f (true=%.3f, err=%.1f%%) guide=%s",
                caseName, coarse.confidence, meanErr, max(max(e1, e2), max(e3, e4)),
                outW, outH, outAspect, scene.trueAspect, aspectRelErr * 100f, coarse.guidance
            )
        )

        saveBeforeAfterPng(caseName, scene, refined, warped, outW, outH)

        assertTrue("[$caseName] Sai số góc trung bình phải <= $maxCornerErr, thực tế $meanErr", meanErr <= maxCornerErr)
        assertTrue("[$caseName] Sai số tỷ lệ 3D phải <= ${maxAspectRelErr * 100}%, thực tế ${aspectRelErr * 100}%", aspectRelErr <= maxAspectRelErr)
        return refined
    }

    /**
     * Xuất ảnh PNG ghép cạnh nhau [BEFORE (có vẽ 4 cạnh & 4 đỉnh xanh lá) | AFTER (đã làm phẳng + lọc)]
     * hoàn toàn thuần Kotlin + java.util.zip (không phụ thuộc java.awt).
     */
    private fun saveBeforeAfterPng(
        caseName: String,
        scene: ProjectedScene,
        corners: DocumentCornersNorm,
        afterArgb: IntArray,
        afterW: Int,
        afterH: Int
    ) {
        val dir = visualOutDir ?: return
        val before = scene.argb.copyOf()
        val green = (0xFF shl 24) or (0 shl 16) or (235 shl 8) or 118
        val pts = arrayOf(
            (corners.topLeft.x * (scene.w - 1)).roundToInt() to (corners.topLeft.y * (scene.h - 1)).roundToInt(),
            (corners.topRight.x * (scene.w - 1)).roundToInt() to (corners.topRight.y * (scene.h - 1)).roundToInt(),
            (corners.bottomRight.x * (scene.w - 1)).roundToInt() to (corners.bottomRight.y * (scene.h - 1)).roundToInt(),
            (corners.bottomLeft.x * (scene.w - 1)).roundToInt() to (corners.bottomLeft.y * (scene.h - 1)).roundToInt()
        )
        for (i in 0..3) {
            val (x0, y0) = pts[i]
            val (x1, y1) = pts[(i + 1) % 4]
            drawThickLine(before, scene.w, scene.h, x0, y0, x1, y1, 4, green)
            drawRect(before, scene.w, scene.h, x0 - 9, y0 - 9, x0 + 9, y0 + 9, green)
        }

        val targetH = 720
        val bwScaled = (scene.w * targetH) / scene.h
        val awScaled = (afterW * targetH) / afterH
        val outW = bwScaled + awScaled + 24
        val outH = targetH + 16
        val combined = IntArray(outW * outH) { (0xFF shl 24) or (28 shl 16) or (28 shl 8) or 30 }

        blitScaled(before, scene.w, scene.h, combined, outW, outH, 8, 8, bwScaled, targetH)
        blitScaled(afterArgb, afterW, afterH, combined, outW, outH, bwScaled + 16, 8, awScaled, targetH)

        writePng(File(dir, "$caseName.png"), combined, outW, outH)
    }

    private fun drawThickLine(argb: IntArray, w: Int, h: Int, x0: Int, y0: Int, x1: Int, y1: Int, halfThick: Int, color: Int) {
        val steps = max(abs(x1 - x0), abs(y1 - y0)).coerceAtLeast(1)
        for (s in 0..steps) {
            val x = x0 + ((x1 - x0) * s) / steps
            val y = y0 + ((y1 - y0) * s) / steps
            drawRect(argb, w, h, x - halfThick, y - halfThick, x + halfThick, y + halfThick, color)
        }
    }

    private fun blitScaled(
        src: IntArray, sw: Int, sh: Int,
        dst: IntArray, dw: Int, dh: Int,
        ox: Int, oy: Int, tw: Int, th: Int
    ) {
        for (y in 0 until th) {
            val sy = (y * sh) / th
            val dy = oy + y
            if (dy !in 0 until dh) continue
            val srcRow = sy * sw
            val dstRow = dy * dw
            for (x in 0 until tw) {
                val sx = (x * sw) / tw
                val dx = ox + x
                if (dx in 0 until dw) dst[dstRow + dx] = src[srcRow + sx]
            }
        }
    }

    private fun writePng(file: File, argb: IntArray, w: Int, h: Int) {
        fun chunk(type: String, data: ByteArray, out: DataOutputStream) {
            out.writeInt(data.size)
            val typeBytes = type.toByteArray(Charsets.US_ASCII)
            out.write(typeBytes)
            out.write(data)
            val crc = CRC32()
            crc.update(typeBytes)
            crc.update(data)
            out.writeInt(crc.value.toInt())
        }

        val ihdr = ByteArrayOutputStream().apply {
            DataOutputStream(this).apply {
                writeInt(w)
                writeInt(h)
                writeByte(8) // bit depth
                writeByte(2) // RGB truecolor
                writeByte(0)
                writeByte(0)
                writeByte(0)
            }
        }.toByteArray()

        val idatRaw = ByteArrayOutputStream()
        DeflaterOutputStream(idatRaw).use { def ->
            val rowBuf = ByteArray(1 + w * 3)
            for (y in 0 until h) {
                rowBuf[0] = 0 // filter none
                val rowOff = y * w
                var p = 1
                for (x in 0 until w) {
                    val c = argb[rowOff + x]
                    rowBuf[p++] = ((c shr 16) and 0xFF).toByte()
                    rowBuf[p++] = ((c shr 8) and 0xFF).toByte()
                    rowBuf[p++] = (c and 0xFF).toByte()
                }
                def.write(rowBuf)
            }
        }

        DataOutputStream(FileOutputStream(file).buffered()).use { out ->
            out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
            chunk("IHDR", ihdr, out)
            chunk("IDAT", idatRaw.toByteArray(), out)
            chunk("IEND", ByteArray(0), out)
        }
    }

    // -------------------------------------------------------------------------
    // 11 TÌNH HUỐNG THỰC TẾ THEO MA TRẬN NGHIỆM THU
    // -------------------------------------------------------------------------

    @Test
    fun case01_straightTopDown_darkDesk() {
        val scene = renderSyntheticScene(
            tiltXDeg = 0.0, tiltYDeg = 0.0, rollDeg = 2.0,
            bgRenderer = { x, y, _, _ ->
                val v = 42 + ((x * 3 + y * 5) % 10)
                (0xFF shl 24) or ((v + 12) shl 16) or (v shl 8) or (v - 6)
            }
        )
        runPipelineAndVerify("01_straight_topdown", scene, DocumentFilter.DOCUMENT, maxCornerErr = 0.025f, maxAspectRelErr = 0.06f)
    }

    @Test
    fun case02_mildTilt22deg_restores3dAspect() {
        val scene = renderSyntheticScene(
            tiltXDeg = 22.0, tiltYDeg = -6.0, rollDeg = 4.0,
            bgRenderer = { _, _, _, _ -> (0xFF shl 24) or (55 shl 16) or (46 shl 8) or 38 }
        )
        runPipelineAndVerify("02_mild_tilt_22deg", scene, DocumentFilter.DOCUMENT, maxCornerErr = 0.03f, maxAspectRelErr = 0.08f)
    }

    @Test
    fun case03_steepTilt42deg_homographyNoSquash() {
        val scene = renderSyntheticScene(
            tiltXDeg = 42.0, tiltYDeg = 10.0, rollDeg = -5.0, scaleFactor = 0.68,
            bgRenderer = { _, _, _, _ -> (0xFF shl 24) or (48 shl 16) or (44 shl 8) or 42 }
        )
        runPipelineAndVerify("03_steep_tilt_42deg", scene, DocumentFilter.DOCUMENT, maxCornerErr = 0.035f, maxAspectRelErr = 0.12f)
    }

    @Test
    fun case04_whitePaperOnLightDesk_lowContrast() {
        val scene = renderSyntheticScene(
            tiltXDeg = 12.0, tiltYDeg = -4.0, rollDeg = 2.0,
            bgRenderer = { x, y, _, _ ->
                val r = (212 + ((x / 12 + y / 18) % 5)).coerceIn(0, 255)
                val g = (206 + ((x / 14) % 4)).coerceIn(0, 255)
                val b = 196
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        )
        runPipelineAndVerify("04_white_on_light_desk", scene, DocumentFilter.DOCUMENT, maxCornerErr = 0.035f, maxAspectRelErr = 0.10f)
    }

    @Test
    fun case05_patternedBusyBackground_noFalseDetection() {
        val scene = renderSyntheticScene(
            tiltXDeg = 14.0, tiltYDeg = 6.0, rollDeg = -6.0,
            bgRenderer = { x, y, _, _ ->
                val checker = (((x / 36) + (y / 36)) % 2 == 0)
                val grain = ((sin(x * 0.08) + cos(y * 0.12)) * 14).toInt()
                val base = if (checker) 75 else 118
                val r = (base + 18 + grain).coerceIn(20, 175)
                val g = (base + grain).coerceIn(20, 165)
                val b = (base - 14 + grain).coerceIn(20, 155)
                (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        )
        runPipelineAndVerify("05_patterned_desk", scene, DocumentFilter.DOCUMENT, maxCornerErr = 0.035f, maxAspectRelErr = 0.10f)
    }

    @Test
    fun case06_heavyShadowAcrossDocument_andShadowRemoval() {
        val scene = renderSyntheticScene(
            tiltXDeg = 16.0, tiltYDeg = -5.0, rollDeg = 3.0,
            bgRenderer = { _, _, _, _ -> (0xFF shl 24) or (62 shl 16) or (50 shl 8) or 36 },
            postEffect = { pixels, w, h ->
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val idx = y * w + x
                        val d = (y - (h * 0.48 + (x - w * 0.5) * 0.35)) / 45.0
                        val shadow = if (d <= 0.0) 1.0 else if (d >= 1.0) 0.50 else 1.0 - 0.50 * (d * d * (3.0 - 2.0 * d))
                        val c = pixels[idx]
                        val r = (((c shr 16) and 0xFF) * shadow * 1.00).roundToInt().coerceIn(0, 255)
                        val g = (((c shr 8) and 0xFF) * shadow * 0.94).roundToInt().coerceIn(0, 255)
                        val b = ((c and 0xFF) * shadow * 0.78).roundToInt().coerceIn(0, 255)
                        pixels[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
        )
        val refined = runPipelineAndVerify("06_heavy_shadow_doc", scene, DocumentFilter.DOCUMENT, maxCornerErr = 0.035f, maxAspectRelErr = 0.10f)

        val (warpedBw, bwW, bwH) = PerspectiveRectifier.warpArgb(scene.argb, scene.w, scene.h, refined, 1000)
        DocumentEnhancer.enhanceArgbInPlace(warpedBw, bwW, bwH, DocumentFilter.BW)
        saveBeforeAfterPng("06b_heavy_shadow_bw", scene, refined, warpedBw, bwW, bwH)

        var topSum = 0L; var botSum = 0L; var cnt = 0
        for (x in bwW / 4 until (bwW * 3) / 4 step 4) {
            val topC = warpedBw[(bwH / 6) * bwW + x] and 0xFF
            val botC = warpedBw[((bwH * 5) / 6) * bwW + x] and 0xFF
            topSum += topC; botSum += botC; cnt++
        }
        val topMean = topSum.toFloat() / cnt
        val botMean = botSum.toFloat() / cnt
        println("Shadow removal B&W uniformity: topMean=$topMean, botMean=$botMean")
        assertTrue("Vùng từng dính bóng đậm phải sáng trắng sạch (> 210), thực tế $botMean", botMean > 210f)
    }

    @Test
    fun case07_coloredYellowReceiptOnSameLumaGrayDesk() {
        val yellowReceipt = IntArray(realDocArgb.size) { i ->
            val c = realDocArgb[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val nr = (r * 0.96f).roundToInt().coerceIn(0, 255)
            val ng = (g * 0.90f).roundToInt().coerceIn(0, 255)
            val nb = (b * 0.45f).roundToInt().coerceIn(0, 255)
            (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
        val scene = renderSyntheticScene(
            docArgb = yellowReceipt,
            tiltXDeg = 10.0, tiltYDeg = 5.0,
            bgRenderer = { _, _, _, _ -> (0xFF shl 24) or (196 shl 16) or (198 shl 8) or 206 }
        )
        runPipelineAndVerify("07_yellow_receipt_same_luma", scene, DocumentFilter.GRAYSCALE, maxCornerErr = 0.035f, maxAspectRelErr = 0.10f)
    }

    @Test
    fun case08_documentNearImageEdge_noContentClipped() {
        val scene = renderSyntheticScene(
            tiltXDeg = 8.0, tiltYDeg = 0.0, scaleFactor = 0.88, offsetY = 0.04,
            bgRenderer = { _, _, _, _ -> (0xFF shl 24) or (50 shl 16) or (52 shl 8) or 58 }
        )
        runPipelineAndVerify("08_near_edge", scene, DocumentFilter.DOCUMENT, maxCornerErr = 0.035f, maxAspectRelErr = 0.10f)
    }

    @Test
    fun case09_lowLightNoisyScene() {
        val rng = Random(42)
        val scene = renderSyntheticScene(
            tiltXDeg = 15.0, tiltYDeg = -6.0,
            bgRenderer = { _, _, _, _ -> (0xFF shl 24) or (30 shl 16) or (32 shl 8) or 36 },
            postEffect = { pixels, _, _ ->
                for (i in pixels.indices) {
                    val c = pixels[i]
                    val noise = rng.nextInt(-18, 19)
                    val r = ((((c shr 16) and 0xFF) * 0.55f).roundToInt() + noise).coerceIn(0, 255)
                    val g = ((((c shr 8) and 0xFF) * 0.55f).roundToInt() + noise).coerceIn(0, 255)
                    val b = (((c and 0xFF) * 0.55f).roundToInt() + noise).coerceIn(0, 255)
                    pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        )
        runPipelineAndVerify("09_low_light_noisy", scene, DocumentFilter.DOCUMENT, maxCornerErr = 0.04f, maxAspectRelErr = 0.12f)
    }

    @Test
    fun case10_uniformEmptyDesk_returnsNotDetected() {
        val sw = 135
        val sh = 180
        val y = ByteArray(sw * sh) { i -> (118 + (i % 5)).toByte() }
        val uv = ByteArray(sw * sh) { 128.toByte() }
        val res = DocumentBoundaryDetector.detectFromYuvGrid(y, uv, uv, sw, sh, 480, 640)
        assertFalse("Mặt bàn trống không được nhận diện nhầm", res.isDetected)
    }

    @Test
    fun case11_liveYuv90DegRotation_speedAndContinuousFrames() {
        val rawW = 640
        val rawH = 480
        val yData = ByteArray(rawW * rawH) { 35.toByte() }
        val uvW = rawW / 2
        val uvH = rawH / 2
        val uData = ByteArray(uvW * uvH) { 128.toByte() }
        val vData = ByteArray(uvW * uvH) { 128.toByte() }

        for (py in 96..544) {
            for (px in 96..384) {
                val u = py
                val v = rawH - 1 - px
                yData[v * rawW + u] = 225.toByte()
            }
        }
        val yBuf = ByteBuffer.wrap(yData)
        val uBuf = ByteBuffer.wrap(uData)
        val vBuf = ByteBuffer.wrap(vData)
        val ws = DetectionWorkspace(maxDim = 180)

        repeat(15) {
            DocumentBoundaryDetector.detectFromYuv(yBuf, uBuf, vBuf, rawW, rawH, rawW, 1, uvW, 1, 90, ws)
        }

        val runs = 60
        val start = System.nanoTime()
        var last = DocumentCornersNorm.notDetected()
        repeat(runs) {
            last = DocumentBoundaryDetector.detectFromYuv(yBuf, uBuf, vBuf, rawW, rawH, rawW, 1, uvW, 1, 90, ws)
        }
        val avgMs = (System.nanoTime() - start) / (runs * 1_000_000.0)
        println(String.format("DocumentBoundaryDetector YUV (640x480 rot90): %.3f ms/frame, conf=%.2f", avgMs, last.confidence))

        assertTrue("Phải phát hiện tờ giấy sau xoay 90°", last.isDetected)
        assertEquals(480, last.frameWidth)
        assertEquals(640, last.frameHeight)
        assertEquals(0.20f, last.topLeft.x, 0.03f)
        assertEquals(0.15f, last.topLeft.y, 0.03f)
        assertEquals(0.80f, last.bottomRight.x, 0.03f)
        assertEquals(0.85f, last.bottomRight.y, 0.03f)
        assertTrue("Phải chạy < 15ms/frame trên JVM, thực tế %.2f ms".format(avgMs), avgMs < 15.0)
    }

    // -------------------------------------------------------------------------
    // 4 CA KIỂM THỬ MỚI CHO NÂNG CẤP U1, U2, U8 (P0 + P2)
    // -------------------------------------------------------------------------

    @Test
    fun case12_chromaProtectedDeshadow_noCyanBlowoutOnBlueBanner() {
        val w = 700
        val h = 960
        // Tài liệu nền trắng + băng tiêu đề xanh đậm (R=26, G=72, B=165) + bóng đổ chéo nặng 45%
        val argb = IntArray(w * h) { (0xFF shl 24) or (242 shl 16) or (242 shl 8) or 238 }
        // Băng tiêu đề xanh đậm
        val bannerBlue = (0xFF shl 24) or (26 shl 16) or (72 shl 8) or 165
        drawRect(argb, w, h, 40, 50, w - 40, 170, bannerBlue)
        // Chữ trắng trên băng xanh
        drawRect(argb, w, h, 90, 95, w - 90, 118, (0xFF shl 24) or (248 shl 16) or (248 shl 8) or 248)
        // Văn bản thân trang
        val darkText = (0xFF shl 24) or (34 shl 16) or (36 shl 8) or 42
        for (line in 0 until 18) {
            val y = 220 + line * 36
            drawRect(argb, w, h, 60, y, w - 70, y + 10, darkText)
        }
        // Áp bóng đổ chéo mạnh (nửa dưới tối đi 48%)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val d = (y - (h * 0.45 + (x - w * 0.5) * 0.25)) / 40.0
                val shadow = if (d <= 0.0) 1.0 else if (d >= 1.0) 0.52 else 1.0 - 0.48 * (d * d * (3.0 - 2.0 * d))
                val c = argb[y * w + x]
                val r = (((c shr 16) and 0xFF) * shadow).roundToInt().coerceIn(0, 255)
                val g = (((c shr 8) and 0xFF) * shadow * 0.96).roundToInt().coerceIn(0, 255)
                val b = ((c and 0xFF) * shadow * 0.88).roundToInt().coerceIn(0, 255)
                argb[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }

        DocumentEnhancer.enhanceArgbInPlace(argb, w, h, DocumentFilter.DOCUMENT)

        // 1. Kiểm tra băng xanh KHÔNG bị nổ màu cyan (R không tăng vọt, B > G > R, và G < 135)
        var sumR = 0L; var sumG = 0L; var sumB = 0L; var cntB = 0
        for (y in 60..85) {
            for (x in 80 until w - 80 step 4) {
                val c = argb[y * w + x]
                sumR += (c shr 16) and 0xFF
                sumG += (c shr 8) and 0xFF
                sumB += c and 0xFF
                cntB++
            }
        }
        val mR = sumR.toFloat() / cntB
        val mG = sumG.toFloat() / cntB
        val mB = sumB.toFloat() / cntB
        println(String.format("[12_chroma_banner] Blue banner RGB=(%.1f, %.1f, %.1f)", mR, mG, mB))
        assertTrue("Băng xanh phải giữ kênh xanh dương vượt trội (B > G + 40), thực tế B=$mB G=$mG", mB > mG + 40f)
        assertTrue("Băng xanh không được bệt sáng cyan (R < 95, G < 145), thực tế R=$mR G=$mG", mR < 95f && mG < 145f)

        // 2. Kiểm tra nền giấy dưới bóng đổ đã được khử sạch (> 225)
        var bgSum = 0L; var bgCnt = 0
        for (y in 880..920) {
            for (x in 100 until w - 100 step 4) {
                val c = argb[y * w + x]
                bgSum += ((c shr 16) and 0xFF) + ((c shr 8) and 0xFF) + (c and 0xFF)
                bgCnt += 3
            }
        }
        val bgMean = bgSum.toFloat() / bgCnt
        println(String.format("[12_chroma_banner] Shadowed paper bg mean=%.1f", bgMean))
        assertTrue("Nền giấy từng dính bóng đổ phải sáng trắng đều (> 225), thực tế $bgMean", bgMean > 225f)
    }

    @Test
    fun case13_curvedBookPage_coonsMeshDewarpStraightens() {
        val w = 720
        val h = 960
        // Mặt bàn gỗ tối + trang sách uốn cong parabol lên trên 48px ở chính giữa (bowRatio ~ 0.068)
        val desk = (0xFF shl 24) or (44 shl 16) or (38 shl 8) or 34
        val paper = (0xFF shl 24) or (242 shl 16) or (240 shl 8) or 234
        val ink = (0xFF shl 24) or (28 shl 16) or (30 shl 8) or 34
        val argb = IntArray(w * h) { desk }

        val leftX = 110
        val rightX = 610
        val topCornerY = 170
        val botCornerY = 850
        val bowPx = 48f

        for (x in leftX..rightX) {
            val u = (x - leftX).toFloat() / (rightX - leftX).toFloat()
            val arch = 4f * u * (1f - u) * bowPx // 0 ở 2 mép, đạt bowPx ở giữa
            val yTop = (topCornerY - arch).roundToInt()
            val yBot = (botCornerY - arch * 0.7f).roundToInt()
            for (y in yTop..yBot) {
                if (y in 0 until h) {
                    // Vẽ 12 dòng chữ uốn cong đúng theo bề mặt trang sách
                    val v = (y - yTop).toFloat() / (yBot - yTop).coerceAtLeast(1)
                    val linePhase = (v * 14f) % 1f
                    val isText = x in (leftX + 35)..(rightX - 35) && v in 0.12f..0.88f && linePhase < 0.22f
                    argb[y * w + x] = if (isText) ink else paper
                }
            }
        }

        val corners = DocumentCornersNorm(
            topLeft = NormPoint(leftX.toFloat() / (w - 1), topCornerY.toFloat() / (h - 1)),
            topRight = NormPoint(rightX.toFloat() / (w - 1), topCornerY.toFloat() / (h - 1)),
            bottomRight = NormPoint(rightX.toFloat() / (w - 1), botCornerY.toFloat() / (h - 1)),
            bottomLeft = NormPoint(leftX.toFloat() / (w - 1), botCornerY.toFloat() / (h - 1)),
            frameWidth = w,
            frameHeight = h,
            isDetected = true,
            confidence = 0.99f
        )

        val mesh = CurvedPageDewarper.buildMeshFromArgb(argb, w, h, corners, w, h, maxOutputEdge = 900)
        println(String.format("[13_curved_book] detected maxBowRatio=%.4f out=%dx%d", mesh.maxBowRatio, mesh.outWidth, mesh.outHeight))
        assertTrue("Phải phát hiện độ cong thực (maxBowRatio > 0.03), thực tế ${mesh.maxBowRatio}", mesh.maxBowRatio > 0.03f)

        val (dewarped, outW, outH) = CurvedPageDewarper.dewarpArgb(argb, w, h, corners, maxOutputEdge = 900)
        // Kiểm tra tâm mép trên (y = 8, x = outW/2): phải nằm trọn trên giấy sáng (> 180), KHÔNG phải mặt bàn tối!
        var topCenterLuma = 0L
        var cnt = 0
        for (x in outW / 3 until (outW * 2) / 3) {
            val c = dewarped[12 * outW + x]
            topCenterLuma += ((c shr 16) and 0xFF)
            cnt++
        }
        val meanTop = topCenterLuma.toFloat() / cnt
        println(String.format("[13_curved_book] dewarped top-center luma=%.1f", meanTop))
        assertTrue("Mép trên sau làm phẳng cong phải sạch nền giấy (> 180), thực tế $meanTop", meanTop > 180f)
    }

    @Test
    fun case14_documentOrientationDetector_detectsHorizontalAndRotated90() {
        val w = 300
        val h = 420
        val paper = (0xFF shl 24) or (246 shl 16) or (246 shl 8) or 244
        val ink = (0xFF shl 24) or (25 shl 16) or (25 shl 8) or 28

        // 1. Văn bản nằm ngang chuẩn (0°)
        val horiz = IntArray(w * h) { paper }
        for (line in 0 until 14) {
            val y = 45 + line * 24
            drawRect(horiz, w, h, 35, y, w - 35, y + 7, ink)
        }
        val res0 = DocumentOrientationDetector.detectArgb(horiz, w, h)
        println("[14_orient] Horizontal page -> suggested=${res0.suggestedRotationDeg}° conf=${res0.confidence}")
        assertEquals("Trang chữ ngang chuẩn phải giữ nguyên 0°", 0, res0.suggestedRotationDeg)

        // 2. Xoay trang 90° ngược chiều kim đồng hồ -> cần xoay +90° (hoặc 270°) để thẳng hàng ngang
        val rotW = h
        val rotH = w
        val vert = IntArray(rotW * rotH) { paper }
        for (y in 0 until h) {
            for (x in 0 until w) {
                // Xoay 90° CCW: (x, y) -> (y, w - 1 - x)
                vert[(w - 1 - x) * rotW + y] = horiz[y * w + x]
            }
        }
        val res90 = DocumentOrientationDetector.detectArgb(vert, rotW, rotH)
        println("[14_orient] Rotated 90° page -> suggested=${res90.suggestedRotationDeg}° conf=${res90.confidence}")
        assertTrue(
            "Trang bị xoay 90° phải được phát hiện cần xoay 90° hoặc 270°, thực tế ${res90.suggestedRotationDeg}°",
            res90.suggestedRotationDeg == 90 || res90.suggestedRotationDeg == 270
        )
    }

    @Test
    fun case15_narrowBookshelfStrip_rejectedByAspectGuard() {
        val sw = 135
        val sh = 180
        val y = ByteArray(sw * sh) { 45.toByte() }
        val uv = ByteArray(sw * sh) { 128.toByte() }
        // Vẽ một dải sáng rất hẹp giống khe kệ sách / khung cửa dọc (rộng 22px, cao 140px -> aspect = 0.16 < 0.28)
        for (py in 20..160) {
            for (px in 56..78) {
                y[py * sw + px] = 230.toByte()
            }
        }
        val res = DocumentBoundaryDetector.detectFromYuvGrid(y, uv, uv, sw, sh, 480, 640)
        assertFalse("Dải sáng hẹp (aspect < 0.28) giống kệ sách phải bị loại bỏ", res.isDetected)
    }

    @Test
    fun case16_sixPresetsAndSliders_superAndDocumentHighSharpness() {
        val w = 480
        val h = 640
        // Nền giấy hơi tối (205) + chữ xám mờ (105) + băng xanh đậm (30, 80, 175)
        fun makeBase(): IntArray {
            val a = IntArray(w * h) { (0xFF shl 24) or (205 shl 16) or (203 shl 8) or 198 }
            drawRect(a, w, h, 30, 30, w - 30, 120, (0xFF shl 24) or (30 shl 16) or (80 shl 8) or 175)
            for (line in 0 until 12) {
                val y = 160 + line * 36
                drawRect(a, w, h, 45, y, w - 45, y + 8, (0xFF shl 24) or (105 shl 16) or (105 shl 8) or 108)
            }
            return a
        }

        // 1. LIGHTEN: nền sáng hơn gốc nhưng dịu tự nhiên (không trắng gắt hoàn toàn 255)
        val lighten = makeBase()
        DocumentEnhancer.enhanceArgbInPlace(lighten, w, h, DocumentFilter.LIGHTEN)
        val lightBg = (lighten[600 * w + 240] shr 16) and 0xFF
        assertTrue("LIGHTEN phải làm sáng nền giấy (> 218), thực tế $lightBg", lightBg > 218)

        // 2. SUPER: biến nét chữ mờ 105 thành chữ đen đậm rõ rệt (< 80) & nền trắng (> 245)
        val superArr = makeBase()
        val docArr = makeBase()
        DocumentEnhancer.enhanceArgbInPlace(superArr, w, h, DocumentFilter.SUPER)
        DocumentEnhancer.enhanceArgbInPlace(docArr, w, h, DocumentFilter.DOCUMENT)
        val superBg = (superArr[600 * w + 240] shr 16) and 0xFF
        val superInk = (superArr[164 * w + 200] shr 16) and 0xFF
        val docInk = (docArr[164 * w + 200] shr 16) and 0xFF
        println("[16_six_presets] LIGHTEN bg=$lightBg, DOC ink=$docInk, SUPER bg=$superBg ink=$superInk")
        assertTrue("SUPER phải làm nền trắng sạch (> 245), thực tế $superBg", superBg > 245)
        assertTrue("SUPER phải kéo sâu nét chữ mờ (< 80) và đậm hơn DOCUMENT ($docInk), thực tế $superInk", superInk < 80 && superInk < docInk - 25)

        // 3. Slider Brightness (+35) phải làm ảnh gốc sáng hơn rõ rệt so với (-35)
        val bright = makeBase()
        val dark = makeBase()
        DocumentEnhancer.enhanceArgbInPlace(bright, w, h, DocumentFilter.ORIGINAL, brightness = 35, contrast = 0, detail = 50)
        DocumentEnhancer.enhanceArgbInPlace(dark, w, h, DocumentFilter.ORIGINAL, brightness = -35, contrast = 0, detail = 50)
        val bL = (bright[600 * w + 240] shr 16) and 0xFF
        val dL = (dark[600 * w + 240] shr 16) and 0xFF
        assertTrue("Slider Brightness +35 ($bL) phải sáng hơn -35 ($dL) ít nhất 50 đơn vị", bL - dL >= 50)
    }

    @Test
    fun case17_smartEraseInpainting_removesDarkBlemishCleanly() {
        val w = 320
        val h = 320
        // Nền giấy kem sáng (238, 234, 224) có một vết bẩn/ngón tay tối (40, 35, 32) kích thước 44×44 ở giữa
        val paper = (0xFF shl 24) or (238 shl 16) or (234 shl 8) or 224
        val blemish = (0xFF shl 24) or (40 shl 16) or (35 shl 8) or 32
        val argb = IntArray(w * h) { paper }
        val mask = ByteArray(w * h)
        for (y in 138..182) {
            for (x in 138..182) {
                argb[y * w + x] = blemish
                mask[y * w + x] = 0xFF.toByte()
            }
        }
        DocumentEnhancer.inpaintMaskArgb(argb, w, h, mask, w, h)
        // Kiểm tra tâm vết bẩn sau Smart Erase Push-Pull Inpainting phải được lấp màu giấy sạch (> 215)
        val center = argb[160 * w + 160]
        val cr = (center shr 16) and 0xFF
        val cg = (center shr 8) and 0xFF
        val cb = center and 0xFF
        println("[17_smart_erase] Center after Push-Pull Inpaint RGB=($cr,$cg,$cb)")
        assertTrue("Tâm vùng tẩy phải được lấp màu giấy sạch (> 215), thực tế RGB=($cr,$cg,$cb)", cr > 215 && cg > 210 && cb > 200)
    }

    @Test
    fun case18_bookPageSplitter_findsSpineValleyAccurately() {
        val w = 360
        val h = 240
        val paper = (0xFF shl 24) or (242 shl 16) or (240 shl 8) or 236
        val argb = IntArray(w * h) { paper }
        // Tạo rãnh bóng gáy sách tối dọc tại x = 0.48 * w (~173px)
        val spineCenter = (w * 0.48f).roundToInt()
        for (y in 0 until h) {
            for (x in 0 until w) {
                val dist = kotlin.math.abs(x - spineCenter)
                if (dist < 14) {
                    val darken = 0.38f + (dist / 14f) * 0.62f
                    val v = (240f * darken).roundToInt().coerceIn(0, 255)
                    argb[y * w + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
                }
            }
        }
        val ratio = BookPageSplitter.findSpineSplitRatioArgb(argb, w, h, splitHorizontally = false)
        println("[18_book_spine] Expected=0.480, Detected=${String.format("%.3f", ratio)}")
        assertTrue("Phải tìm đúng đường gáy sách quanh 0.48 (±0.025), thực tế $ratio", kotlin.math.abs(ratio - 0.48f) <= 0.025f)
    }

    @Test
    fun case19_realCameraSoftBlur_radius2UsmAndAdaptiveInkFloor() {
        val w = 360
        val h = 480
        // Mô phỏng ảnh chụp điện thoại trong nhà thực tế: nền giấy hơi xám (185), mực in mờ (95), và bị mềm nét quang học 3×3
        val raw = IntArray(w * h) { (0xFF shl 24) or (185 shl 16) or (184 shl 8) or 180 }
        for (line in 0 until 10) {
            val y = 60 + line * 36
            drawRect(raw, w, h, 40, y, w - 40, y + 6, (0xFF shl 24) or (95 shl 16) or (95 shl 8) or 98)
        }
        // Làm mờ nhẹ kiểu ống kính camera điện thoại (2 lượt 3×3 box blur)
        fun blur3x3(src: IntArray): IntArray {
            val dst = src.copyOf()
            for (y in 1 until h - 1) {
                for (x in 1 until w - 1) {
                    var sr = 0; var sg = 0; var sb = 0
                    for (dy in -1..1) {
                        for (dx in -1..1) {
                            val c = src[(y + dy) * w + (x + dx)]
                            sr += (c shr 16) and 0xFF; sg += (c shr 8) and 0xFF; sb += c and 0xFF
                        }
                    }
                    dst[y * w + x] = (0xFF shl 24) or ((sr / 9) shl 16) or ((sg / 9) shl 8) or (sb / 9)
                }
            }
            return dst
        }
        val softCam = blur3x3(blur3x3(raw))

        fun lapStd(arr: IntArray): Double {
            var sum = 0.0; var sumSq = 0.0; var n = 0
            for (y in 2 until h - 2) {
                for (x in 2 until w - 2) {
                    val l = (arr[y * w + x] shr 16) and 0xFF
                    val lap = ((arr[(y - 1) * w + x] shr 16) and 0xFF) +
                        ((arr[(y + 1) * w + x] shr 16) and 0xFF) +
                        ((arr[y * w + x - 1] shr 16) and 0xFF) +
                        ((arr[y * w + x + 1] shr 16) and 0xFF) - 4 * l
                    sum += lap; sumSq += lap.toDouble() * lap; n++
                }
            }
            val mean = sum / n
            return kotlin.math.sqrt(kotlin.math.max(0.0, sumSq / n - mean * mean))
        }

        val beforeLap = lapStd(softCam)
        val docOut = softCam.clone()
        DocumentEnhancer.enhanceArgbInPlace(docOut, w, h, DocumentFilter.DOCUMENT)
        val afterDocLap = lapStd(docOut)
        val docBg = (docOut[440 * w + 180] shr 16) and 0xFF
        val docInk = (docOut[63 * w + 180] shr 16) and 0xFF

        val lightOut = softCam.clone()
        DocumentEnhancer.enhanceArgbInPlace(lightOut, w, h, DocumentFilter.LIGHTEN)
        val afterLightLap = lapStd(lightOut)

        println(String.format("[19_real_soft_cam] beforeLap=%.1f -> DOC lap=%.1f (bg=%d, ink=%d) | LIGHTEN lap=%.1f",
            beforeLap, afterDocLap, docBg, docInk, afterLightLap))
        assertTrue("DOCUMENT phải làm sắc nét vượt trội (> 3× trước xử lý), thực tế $beforeLap -> $afterDocLap", afterDocLap > beforeLap * 3.0)
        assertTrue("DOCUMENT phải kéo đậm nét chữ mờ từ ảnh camera (< 55), thực tế $docInk", docInk < 55)
        assertTrue("DOCUMENT phải giữ nền trắng sạch (> 248), thực tế $docBg", docBg > 248)
        assertTrue("LIGHTEN cũng phải tăng độ nét rõ rệt (> 1.8×), thực tế $beforeLap -> $afterLightLap", afterLightLap > beforeLap * 1.8)
    }

    @Test
    fun case20_docNameTemplate_formatsDayMonthYearCombinations() {
        val cal = java.util.Calendar.getInstance().apply {
            set(2026, java.util.Calendar.DECEMBER, 8, 9, 5, 0)
        }
        val ts = cal.timeInMillis

        val dmy = com.scanvl.app.data.DocNameTemplate(prefix = "Scan", includeDay = true, includeMonth = true, includeYear = true)
        assertEquals("Scan 08-12-2026", dmy.format(ts))

        val monthYearOnly = com.scanvl.app.data.DocNameTemplate(prefix = "HoaDon", includeDay = false, includeMonth = true, includeYear = true)
        assertEquals("HoaDon 12-2026", monthYearOnly.format(ts))

        val yearOnly = com.scanvl.app.data.DocNameTemplate(prefix = "", includeDay = false, includeMonth = false, includeYear = true)
        assertEquals("2026", yearOnly.format(ts))

        val ymdTime = com.scanvl.app.data.DocNameTemplate(
            prefix = "",
            includeDay = true, includeMonth = true, includeYear = true, includeTime = true,
            dateOrder = com.scanvl.app.data.DocDateOrder.YMD, separator = "_"
        )
        assertEquals("2026_12_08 09h05", ymdTime.format(ts))
    }

    @Test
    fun case21_fitCenterViewportShowsFull4x3WidthAndResolutionTiersOrdered() {
        // Màn hình 20:9 (vùng khung ngắm 1080×1750) với cảm biến dọc 3:4 (3000×4000) -> FIT_CENTER giữ 100% chiều ngang 1080px!
        val vp = CameraLensHelper.computeFitCenterViewport(1080f, 1750f, 3000f, 4000f)
        assertEquals(0f, vp.left, 0.5f)
        assertEquals(1080f, vp.width, 0.5f)
        assertEquals(1440f, vp.height, 0.5f)
        assertEquals(155f, vp.top, 0.5f)

        // Kiểm tra 3 mức phân giải Camera sắp xếp tăng dần rõ rệt
        val compact = com.scanvl.app.data.CameraResolutionMode.COMPACT
        val standard = com.scanvl.app.data.CameraResolutionMode.STANDARD
        val ultra = com.scanvl.app.data.CameraResolutionMode.ULTRA
        assertTrue(compact.outputMaxEdge < standard.outputMaxEdge && standard.outputMaxEdge < ultra.outputMaxEdge)
        assertEquals("0.6×", CameraLensHelper.formatZoomLabel(0.6f))
        assertEquals("1×", CameraLensHelper.formatZoomLabel(1.0f))
        assertEquals("2×", CameraLensHelper.formatZoomLabel(2.0f))
    }
}
