package com.scanvl.app.pdf

import com.scanvl.app.data.OcrLineBox
import com.scanvl.app.data.PdfExportOptions
import com.scanvl.app.data.PdfOrientation
import com.scanvl.app.data.PdfPageSize
import org.apache.pdfbox.pdmodel.PDDocument
import org.apache.pdfbox.pdmodel.encryption.InvalidPasswordException
import org.apache.pdfbox.text.PDFTextStripper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Fixture: page_a4.jpg = ảnh tài liệu 2480x3508 (A4 @300dpi), ~1.4 MB – nặng hơn ảnh ML Kit thực tế.
 */
class FastPdfWriterTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun fixture(name: String): File {
        val out = tmp.newFile(name)
        javaClass.classLoader!!.getResourceAsStream("page_a4.jpg")!!.use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    @Test
    fun jpegInfo_readsHeaderOnly() {
        val info = JpegInfo.read(fixture("a.jpg"))
        assertNotNull(info)
        assertEquals(2480, info!!.width)
        assertEquals(3508, info.height)
        assertEquals(3, info.components)
    }

    @Test
    fun tenPages_validPdf_under1s() {
        val pages = (1..10).map { i ->
            FastPdfWriter.PageInput(fixture("p$i.jpg"), rotation = if (i == 3) 90 else 0)
        }
        val out = File(tmp.root, "out.pdf")

        FastPdfWriter.write(out, pages) // warm-up JIT
        val start = System.nanoTime()
        val written = FastPdfWriter.write(out, pages)
        val ms = (System.nanoTime() - start) / 1_000_000
        println("FastPdfWriter: 10 trang, ${out.length() / 1024} KB trong $ms ms")

        assertEquals(10, written)
        assertTrue("Phải < 1000 ms, thực tế $ms ms", ms < 1000)

        // Mở lại bằng PDFBox để chắc chắn PDF đúng chuẩn
        PDDocument.load(out).use { doc ->
            assertEquals(10, doc.numberOfPages)
            assertEquals(0, doc.getPage(0).rotation)
            assertEquals(90, doc.getPage(2).rotation)
            val box = doc.getPage(0).mediaBox
            assertEquals(595.28f, box.width, 0.01f)
            assertEquals(595.28f * 3508 / 2480, box.height, 0.01f)
        }
    }

    @Test
    fun corruptPage_isSkipped() {
        val good = fixture("ok.jpg")
        val bad = tmp.newFile("bad.jpg").apply { writeText("not a jpeg") }
        val out = File(tmp.root, "mixed.pdf")
        val written = FastPdfWriter.write(
            out,
            listOf(FastPdfWriter.PageInput(good, 0), FastPdfWriter.PageInput(bad, 0))
        )
        assertEquals(1, written)
        PDDocument.load(out).use { assertEquals(1, it.numberOfPages) }
    }

    @Test
    fun a4StandardLayout_withMargin_andMetadata() {
        val page = fixture("a4.jpg")
        val out = File(tmp.root, "a4_standard.pdf")
        val written = FastPdfWriter.write(
            output = out,
            pages = listOf(FastPdfWriter.PageInput(page, rotation = 0)),
            layoutMode = FastPdfWriter.PageLayoutMode.A4_STANDARD,
            marginPt = 20f,
            title = "Hop dong thu nghiem (A4)"
        )
        assertEquals(1, written)
        PDDocument.load(out).use { doc ->
            assertEquals(1, doc.numberOfPages)
            val box = doc.getPage(0).mediaBox
            assertEquals(595.28f, box.width, 0.05f)
            assertEquals(841.89f, box.height, 0.05f)
            assertEquals("Hop dong thu nghiem (A4)", doc.documentInformation.title)
            assertEquals("ScanVL", doc.documentInformation.creator)
        }
    }

    @Test
    fun ccittGroup4_blackWhitePdf_validPolarityAndCompact() {
        System.setProperty("java.awt.headless", "true")
        val w = 1200
        val h = 1600
        // Tạo trang văn bản 1-bit mô phỏng hóa đơn/hợp đồng (nền trắng false, chữ đen true)
        val isBlack = BooleanArray(w * h)
        // Khung viền & 24 dòng chữ đen sắc nét
        for (x in 100 until w - 100) {
            for (y in 90..108) isBlack[y * w + x] = true
        }
        for (line in 0 until 24) {
            val y0 = 180 + line * 54
            var x = 110
            while (x < w - 130) {
                val wordW = 36 + ((x * 7 + line * 11) % 60)
                val xEnd = minOf(x + wordW, w - 120)
                for (y in y0 until y0 + 18) {
                    for (px in x until xEnd) isBlack[y * w + px] = true
                }
                x += wordW + 22
            }
        }

        val g4 = FastPdfWriter.encodeCcittGroup4(isBlack, w, h)
        val rawBitsSize = (w * h) / 8
        println("CCITT Group 4: raw1bit=${rawBitsSize / 1024} KB -> compressed=${g4.size} bytes (${String.format("%.1f", rawBitsSize.toFloat() / g4.size)}x)")
        assertTrue("CCITT Group 4 phải nén nhỏ hơn nhiều so với 1-bit thô (< 20 KB), thực tế ${g4.size} B", g4.size < 20_000)

        val dummyJpeg = File(tmp.root, "unused.jpg")
        val outPdf = File(tmp.root, "bw_ccitt_g4.pdf")
        val written = FastPdfWriter.write(
            output = outPdf,
            pages = listOf(FastPdfWriter.PageInput(dummyJpeg, rotation = 0, ccittG4Bytes = g4, ccittWidth = w, ccittHeight = h)),
            layoutMode = FastPdfWriter.PageLayoutMode.A4_STANDARD,
            marginPt = 0f,
            title = "CCITT G4 Test"
        )
        assertEquals(1, written)

        // Mở bằng PDFBox VÀ render thành ảnh (qua reflection để tránh java.awt trên android.jar compile classpath)
        // nhằm kiểm chứng 100% đúng cực sáng/tối (nền trắng, chữ đen, không lỗi giải mã T.6)
        PDDocument.load(outPdf).use { doc ->
            assertEquals(1, doc.numberOfPages)
            val rendererCls = Class.forName("org.apache.pdfbox.rendering.PDFRenderer")
            val renderer = rendererCls.getConstructor(PDDocument::class.java).newInstance(doc)
            val renderMethod = rendererCls.getMethod(
                "renderImageWithDPI",
                Int::class.javaPrimitiveType,
                Float::class.javaPrimitiveType
            )
            val rendered = renderMethod.invoke(renderer, 0, 72f)!!
            val imgCls = rendered.javaClass
            val rw = imgCls.getMethod("getWidth").invoke(rendered) as Int
            val rh = imgCls.getMethod("getHeight").invoke(rendered) as Int
            val getRgb = imgCls.getMethod("getRGB", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)

            // Đếm tổng số pixel tối trên toàn trang và kiểm chứng đúng vị trí thanh tiêu đề (có tính căn giữa A4!)
            val drawH = rw.toFloat() * h.toFloat() / w.toFloat()
            val topOffset = (rh - drawH) * 0.5f

            // Lề trắng trên-trái của ảnh phải sáng trắng (> 240)
            val marginRgb = getRgb.invoke(rendered, rw / 20, (topOffset + drawH * 0.02f).toInt()) as Int
            val marginLuma = (marginRgb shr 16) and 0xFF
            assertTrue("Nền trang CCITT G4 phải là màu trắng (> 240), thực tế $marginLuma", marginLuma > 240)

            // Thanh tiêu đề đen (y = 90..108 trên ảnh 1600px -> y = topOffset + drawH * 99 / 1600 trên A4)
            val titleY = (topOffset + drawH * (99f / h)).toInt().coerceIn(0, rh - 1)
            var minTitleLuma = 255
            for (px in rw / 4 until (rw * 3) / 4) {
                val rgb = getRgb.invoke(rendered, px, titleY) as Int
                val l = (rgb shr 16) and 0xFF
                if (l < minTitleLuma) minTitleLuma = l
            }

            // Vùng thân văn bản (24 dòng chữ đen) phải có số lượng điểm mực đen thực đáng kể
            var darkCount = 0
            for (py in 0 until rh step 2) {
                for (px in 0 until rw step 2) {
                    val rgb = getRgb.invoke(rendered, px, py) as Int
                    if (((rgb shr 16) and 0xFF) < 100) darkCount++
                }
            }
            println("PDFBox rendered CCITT G4: ${rw}x${rh}, titleY=$titleY, marginLuma=$marginLuma, minTitleLuma=$minTitleLuma, darkSamples=$darkCount, pdfSize=${outPdf.length()} B")
            assertTrue("Nét chữ CCITT G4 phải hiển thị đen sắc nét (< 80), thực tế $minTitleLuma", minTitleLuma < 80)
            assertTrue("Trang CCITT G4 phải chứa đầy đủ nội dung văn bản (darkSamples > 5000), thực tế $darkCount", darkCount > 5000)
        }
    }

    @Test
    fun pdfPro_passwordEncryptedRC4_requiresPasswordAndExtractsOcrAndPageNumber() {
        System.setProperty("java.awt.headless", "true")
        val page = fixture("secure.jpg")
        val outPdf = File(tmp.root, "pro_encrypted_searchable.pdf")
        val options = PdfExportOptions(
            pageSize = PdfPageSize.LETTER,
            orientation = PdfOrientation.PORTRAIT,
            marginPt = 18f,
            showPageNumbers = true,
            password = "ScanVL2026",
            embedOcrText = true
        )
        val ocrLines = listOf(
            OcrLineBox(text = "HOA DON SCANVL 2026", left = 0.1f, top = 0.15f, right = 0.7f, bottom = 0.22f)
        )
        val written = FastPdfWriter.writePro(
            output = outPdf,
            pages = listOf(FastPdfWriter.PageInput(page, rotation = 0, ocrLines = ocrLines)),
            options = options,
            title = "Tai lieu bao mat"
        )
        assertEquals(1, written)

        // 1. Mở KHÔNG có mật khẩu -> PHẢI bị từ chối bởi InvalidPasswordException!
        try {
            PDDocument.load(outPdf).use {
                fail("PDF đã mã hóa RC4-128 không được mở thành công khi thiếu mật khẩu")
            }
        } catch (_: InvalidPasswordException) {
            // Đúng kỳ vọng!
        }

        // 2. Mở ĐÚNG mật khẩu -> giải mã hoàn hảo, đúng khổ Letter, trích được số trang + chữ OCR ẩn!
        PDDocument.load(outPdf, "ScanVL2026").use { doc ->
            assertEquals(1, doc.numberOfPages)
            val box = doc.getPage(0).mediaBox
            assertEquals(612.0f, box.width, 0.2f)
            assertEquals(792.0f, box.height, 0.2f)

            val extracted = PDFTextStripper().getText(doc)
            println("Decrypted PDF text: ${extracted.trim()}")
            assertTrue("Phải có số trang '1 / 1', thực tế: $extracted", extracted.contains("1 / 1"))
            assertTrue("Phải tìm thấy lớp chữ OCR ẩn 'HOA DON SCANVL 2026', thực tế: $extracted", extracted.contains("HOA DON SCANVL 2026"))
        }
    }
}
