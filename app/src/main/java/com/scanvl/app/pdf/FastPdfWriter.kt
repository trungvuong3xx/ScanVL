package com.scanvl.app.pdf

import com.scanvl.app.data.OcrLineBox
import com.scanvl.app.data.PdfExportOptions
import com.scanvl.app.data.PdfOrientation
import com.scanvl.app.data.PdfPageSize
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

/**
 * Bộ ghi PDF tốc độ cao chuẩn Pro (thuần Kotlin, 0 `.so` thừa):
 * - Nhúng NGUYÊN byte JPEG (`/DCTDecode`) với buffer 64 KB -> RAM gần như cố định dù 100 trang.
 * - Nén **1-bit CCITT Group 4 (`/CCITTFaxDecode`, `/K -1`)** chuẩn ITU-T T.6 cho trang Đen trắng ->
 *   dung lượng nhỏ hơn ~10× so với JPEG màu và chữ sắc cạnh tuyệt đối.
 * - Hỗ trợ đủ 5 khổ giấy (`A4 / Letter / A5 / Legal / Vừa ảnh`), hướng trang (`Tự động / Dọc / Ngang`), lề trắng.
 * - Đánh số trang vector (`1 / N`) bằng font chuẩn Helvetica (0 KB).
 * - Nhúng lớp văn bản OCR ẩn (`3 Tr` — **Searchable PDF**) cho phép bôi đen & tìm kiếm chữ ngay trong PDF.
 * - Mã hóa **Mật khẩu PDF chuẩn RC4-128 (`/V 2 /R 3 /Length 128`)** thuần Kotlin, tương thích mọi trình đọc PDF.
 */
object FastPdfWriter {

    private const val A4_WIDTH_PT = 595.28f
    private const val BUFFER_SIZE = 64 * 1024

    enum class PageLayoutMode {
        FIT_IMAGE,
        A4_STANDARD
    }

    data class PageInput(
        val jpeg: File,
        val rotation: Int,
        val ccittG4Bytes: ByteArray? = null,
        val ccittWidth: Int = 0,
        val ccittHeight: Int = 0,
        val ocrLines: List<OcrLineBox> = emptyList()
    )

    private sealed class ResolvedPage(
        val rotation: Int,
        val imgW: Int,
        val imgH: Int,
        val ocrLines: List<OcrLineBox>
    ) {
        class Jpeg(val file: File, val info: JpegInfo, rotation: Int, ocr: List<OcrLineBox>) :
            ResolvedPage(rotation, info.width, info.height, ocr)

        class Ccitt4(val bytes: ByteArray, w: Int, h: Int, rotation: Int, ocr: List<OcrLineBox>) :
            ResolvedPage(rotation, w, h, ocr)
    }

    /**
     * API tương thích ngược: mặc định [layoutMode] = [PageLayoutMode.FIT_IMAGE].
     */
    fun write(
        output: File,
        pages: List<PageInput>,
        layoutMode: PageLayoutMode = PageLayoutMode.FIT_IMAGE,
        marginPt: Float = 0f,
        title: String? = null
    ): Int {
        val opts = PdfExportOptions(
            pageSize = if (layoutMode == PageLayoutMode.A4_STANDARD) PdfPageSize.A4 else PdfPageSize.FIT_IMAGE,
            orientation = PdfOrientation.AUTO,
            marginPt = marginPt,
            showPageNumbers = false,
            password = "",
            embedOcrText = false
        )
        return writePro(output, pages, opts, title)
    }

    /**
     * API PDF Pro đầy đủ: 5 khổ giấy, hướng trang, lề trắng, đánh số trang, Searchable OCR & khóa mật khẩu RC4-128.
     */
    fun writePro(
        output: File,
        pages: List<PageInput>,
        options: PdfExportOptions = PdfExportOptions(),
        title: String? = null
    ): Int {
        val valid = pages.mapNotNull { page ->
            val g4 = page.ccittG4Bytes
            if (g4 != null && g4.isNotEmpty() && page.ccittWidth > 0 && page.ccittHeight > 0) {
                ResolvedPage.Ccitt4(g4, page.ccittWidth, page.ccittHeight, page.rotation, page.ocrLines)
            } else {
                JpegInfo.read(page.jpeg)?.let { info -> ResolvedPage.Jpeg(page.jpeg, info, page.rotation, page.ocrLines) }
            }
        }
        if (valid.isEmpty()) return 0

        val hasOcr = options.embedOcrText && valid.any { it.ocrLines.isNotEmpty() }
        val needsFont = options.showPageNumbers || hasOcr
        val hasInfo = !title.isNullOrBlank()
        val hasEncrypt = options.password.isNotEmpty()

        // Phân bổ ID đối tượng rõ ràng, liên tục 1..objectCount
        // 1 = Catalog, 2 = Pages, [3 = Font nếu cần], sau đó mỗi trang gồm 3 object (Page, Content, Image),
        // cuối cùng là Info (nếu có) và Encrypt (nếu có).
        var nextId = 3
        val fontObjId = if (needsFont) nextId++ else -1
        val firstPageObjId = nextId
        nextId += valid.size * 3
        val infoObjId = if (hasInfo) nextId++ else -1
        val encryptObjId = if (hasEncrypt) nextId++ else -1
        val objectCount = nextId - 1
        val offsets = LongArray(objectCount + 1)

        val fileIdBytes = computeFileId(output.name, valid.size, title)
        val crypto = if (hasEncrypt) PdfRc4Security.create(options.password, fileIdBytes) else null

        CountingOutputStream(BufferedOutputStream(FileOutputStream(output), BUFFER_SIZE)).use { out ->
            out.writeAscii("%PDF-1.4\n")
            out.write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))

            offsets[1] = out.count
            out.writeAscii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

            offsets[2] = out.count
            val kids = valid.indices.joinToString(" ") { i -> "${firstPageObjId + i * 3} 0 R" }
            out.writeAscii("2 0 obj\n<< /Type /Pages /Kids [$kids] /Count ${valid.size} >>\nendobj\n")

            if (needsFont) {
                offsets[fontObjId] = out.count
                out.writeAscii(
                    "$fontObjId 0 obj\n<< /Type /Font /Subtype /Type1 /BaseFont /Helvetica /Encoding /WinAnsiEncoding >>\nendobj\n"
                )
            }

            val copyBuffer = ByteArray(BUFFER_SIZE)
            valid.forEachIndexed { index, page ->
                val pageObj = firstPageObjId + index * 3
                val contentObj = pageObj + 1
                val imageObj = pageObj + 2
                val rotate = ((page.rotation % 360) + 360) % 360

                val pageW: Float
                val pageH: Float
                val drawX: Float
                val drawY: Float
                val drawW: Float
                val drawH: Float
                val footerReserve = if (options.showPageNumbers) 22f else 0f

                if (options.pageSize != PdfPageSize.FIT_IMAGE) {
                    val baseW = options.pageSize.widthPt
                    val baseH = options.pageSize.heightPt
                    val isImgLandscape = page.imgW > page.imgH
                    // Xác định MediaBox trước khi PDF xoay /Rotate
                    val wantLandscapeMedia = when (options.orientation) {
                        PdfOrientation.AUTO -> isImgLandscape
                        PdfOrientation.PORTRAIT -> (rotate == 90 || rotate == 270)
                        PdfOrientation.LANDSCAPE -> (rotate == 0 || rotate == 180)
                    }
                    pageW = if (wantLandscapeMedia) max(baseW, baseH) else min(baseW, baseH)
                    pageH = if (wantLandscapeMedia) min(baseW, baseH) else max(baseW, baseH)

                    val m = options.marginPt.coerceIn(0f, 72f)
                    val bottomM = max(m, footerReserve)
                    val availW = (pageW - 2f * m).coerceAtLeast(72f)
                    val availH = (pageH - m - bottomM).coerceAtLeast(72f)
                    val imgAspect = page.imgW.toFloat() / page.imgH.coerceAtLeast(1).toFloat()
                    if (availW / availH > imgAspect) {
                        drawH = availH
                        drawW = availH * imgAspect
                    } else {
                        drawW = availW
                        drawH = availW / imgAspect
                    }
                    drawX = (pageW - drawW) * 0.5f
                    drawY = bottomM + (availH - drawH) * 0.5f
                } else {
                    pageW = A4_WIDTH_PT
                    val rawH = A4_WIDTH_PT * page.imgH / page.imgW.coerceAtLeast(1)
                    pageH = rawH + footerReserve
                    val m = options.marginPt.coerceIn(0f, 54f)
                    drawW = (pageW - 2f * m).coerceAtLeast(72f)
                    drawH = drawW * page.imgH / page.imgW.coerceAtLeast(1)
                    drawX = (pageW - drawW) * 0.5f
                    drawY = footerReserve + (rawH - drawH) * 0.5f
                }

                val ws = fmt(pageW)
                val hs = fmt(pageH)
                val fontRes = if (needsFont) " /Font << /F1 $fontObjId 0 R >>" else ""

                offsets[pageObj] = out.count
                out.writeAscii(
                    "$pageObj 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $ws $hs] /Rotate $rotate " +
                        "/Resources << /XObject << /Im0 $imageObj 0 R >>$fontRes >> /Contents $contentObj 0 R >>\nendobj\n"
                )

                val contentBuilder = StringBuilder(256)
                contentBuilder.append("q ${fmt(drawW)} 0 0 ${fmt(drawH)} ${fmt(drawX)} ${fmt(drawY)} cm /Im0 Do Q")

                // Lớp văn bản OCR ẩn (Searchable PDF: rendering mode 3 = invisible, vẫn bôi đen & tìm kiếm chuẩn!)
                if (options.embedOcrText && page.ocrLines.isNotEmpty()) {
                    contentBuilder.append("\nBT 3 Tr\n")
                    for (line in page.ocrLines) {
                        val safe = toSearchableAscii(line.text)
                        if (safe.isEmpty()) continue
                        val boxH = ((line.bottom - line.top).coerceIn(0.01f, 0.25f) * drawH).coerceIn(6f, 48f)
                        val tx = drawX + line.left.coerceIn(0f, 0.98f) * drawW
                        val ty = drawY + (1f - line.bottom.coerceIn(0.01f, 1f)) * drawH
                        contentBuilder.append("/F1 ${fmt(boxH * 0.85f)} Tf 1 0 0 1 ${fmt(tx)} ${fmt(ty)} Tm ($safe) Tj\n")
                    }
                    contentBuilder.append("0 Tr ET")
                }

                // Số trang vector cuối trang
                if (options.showPageNumbers) {
                    val label = "${index + 1} / ${valid.size}"
                    val estW = label.length * 4.8f
                    val tx = (pageW - estW) * 0.5f
                    contentBuilder.append("\nq 0.42 g BT /F1 9 Tf ${fmt(tx)} 9 Td ($label) Tj ET Q")
                }

                val contentBytes = contentBuilder.toString().toByteArray(Charsets.ISO_8859_1)
                val writtenContent = crypto?.encryptStream(contentBytes, contentObj, 0) ?: contentBytes

                offsets[contentObj] = out.count
                out.writeAscii("$contentObj 0 obj\n<< /Length ${writtenContent.size} >>\nstream\n")
                out.write(writtenContent)
                out.writeAscii("\nendstream\nendobj\n")

                offsets[imageObj] = out.count
                when (page) {
                    is ResolvedPage.Jpeg -> {
                        val colorSpace = when (page.info.components) {
                            1 -> "/DeviceGray"
                            4 -> "/DeviceCMYK /Decode [1 0 1 0 1 0 1 0]"
                            else -> "/DeviceRGB"
                        }
                        out.writeAscii(
                            "$imageObj 0 obj\n<< /Type /XObject /Subtype /Image /Width ${page.imgW} /Height ${page.imgH} " +
                                "/ColorSpace $colorSpace /BitsPerComponent 8 /Filter /DCTDecode " +
                                "/Length ${page.file.length()} >>\nstream\n"
                        )
                        val rc4 = crypto?.newStreamCipher(imageObj, 0)
                        FileInputStream(page.file).use { input ->
                            while (true) {
                                val read = input.read(copyBuffer)
                                if (read < 0) break
                                if (rc4 != null) rc4.processInPlace(copyBuffer, 0, read)
                                out.write(copyBuffer, 0, read)
                            }
                        }
                        out.writeAscii("\nendstream\nendobj\n")
                    }
                    is ResolvedPage.Ccitt4 -> {
                        val ccittBytes = crypto?.encryptStream(page.bytes, imageObj, 0) ?: page.bytes
                        out.writeAscii(
                            "$imageObj 0 obj\n<< /Type /XObject /Subtype /Image /Width ${page.imgW} /Height ${page.imgH} " +
                                "/ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /CCITTFaxDecode " +
                                "/DecodeParms << /K -1 /Columns ${page.imgW} /Rows ${page.imgH} /BlackIs1 false /EndOfBlock true >> " +
                                "/Length ${ccittBytes.size} >>\nstream\n"
                        )
                        out.write(ccittBytes)
                        out.writeAscii("\nendstream\nendobj\n")
                    }
                }
            }

            if (hasInfo) {
                offsets[infoObjId] = out.count
                if (crypto != null) {
                    val tHex = toHex(crypto.encryptStream(toPdfAsciiBytes(title!!), infoObjId, 0))
                    val cHex = toHex(crypto.encryptStream("ScanVL".toByteArray(Charsets.ISO_8859_1), infoObjId, 0))
                    val pHex = toHex(crypto.encryptStream("ScanVL FastPdfWriter".toByteArray(Charsets.ISO_8859_1), infoObjId, 0))
                    out.writeAscii("$infoObjId 0 obj\n<< /Title <$tHex> /Creator <$cHex> /Producer <$pHex> >>\nendobj\n")
                } else {
                    val safeTitle = escapePdfAscii(title!!)
                    out.writeAscii(
                        "$infoObjId 0 obj\n<< /Title ($safeTitle) /Creator (ScanVL) /Producer (ScanVL FastPdfWriter) >>\nendobj\n"
                    )
                }
            }

            if (crypto != null) {
                offsets[encryptObjId] = out.count
                out.writeAscii(
                    "$encryptObjId 0 obj\n<< /Filter /Standard /V 2 /R 3 /Length 128 " +
                        "/P ${crypto.permissions} /O <${toHex(crypto.oEntry)}> /U <${toHex(crypto.uEntry)}> >>\nendobj\n"
                )
            }

            val xrefOffset = out.count
            val xref = StringBuilder(objectCount * 20 + 160)
            xref.append("xref\n0 ").append(objectCount + 1).append('\n')
            xref.append("0000000000 65535 f \n")
            for (i in 1..objectCount) {
                xref.append(String.format(Locale.US, "%010d 00000 n \n", offsets[i]))
            }
            val idHex = toHex(fileIdBytes)
            xref.append("trailer\n<< /Size ").append(objectCount + 1).append(" /Root 1 0 R")
            if (hasInfo) xref.append(" /Info ").append(infoObjId).append(" 0 R")
            if (crypto != null) xref.append(" /Encrypt ").append(encryptObjId).append(" 0 R")
            xref.append(" /ID [<").append(idHex).append("> <").append(idHex).append(">]")
            xref.append(" >>\n")
            xref.append("startxref\n").append(xrefOffset).append("\n%%EOF\n")
            out.writeAscii(xref.toString())
        }
        return valid.size
    }

    // =========================================================================
    // U5: BỘ MÃ HÓA CHUẨN ITU-T T.6 (CCITT GROUP 4 / MMR 2D) THUẦN KOTLIN
    // =========================================================================

    /**
     * Mã hóa ảnh nhị phân 1-bit ([isBlack]`[y * width + x] == true` là điểm mực đen) theo chuẩn ITU-T T.6 (CCITT Group 4).
     */
    fun encodeCcittGroup4(isBlack: BooleanArray, width: Int, height: Int): ByteArray {
        val bw = BitWriter(maxOf(4096, (width * height) / 32))
        var prevLine = BooleanArray(width) // Dòng tham chiếu đầu tiên là toàn trắng (false)
        val curLine = BooleanArray(width)

        for (y in 0 until height) {
            System.arraycopy(isBlack, y * width, curLine, 0, width)
            var a0 = -1
            var curColor = false // false = trắng, true = đen

            while (a0 < width) {
                // a1: điểm đổi màu kế tiếp bên phải a0 trên dòng hiện tại
                val a1 = findNextChanging(curLine, a0, curColor, width)
                // b1: điểm đổi màu kế tiếp bên phải a0 trên dòng tham chiếu có màu NGƯỢC curColor
                val b1 = findB1(prevLine, a0, curColor, width)
                // b2: điểm đổi màu kế tiếp bên phải b1 trên dòng tham chiếu
                val b2 = if (b1 < width) findNextChanging(prevLine, b1, !curColor, width) else width

                if (b2 < a1) {
                    // Pass mode: 0001
                    bw.writeBits(0b0001, 4)
                    a0 = b2
                } else {
                    val diff = a1 - b1
                    if (diff in -3..3) {
                        // Vertical mode
                        when (diff) {
                            0 -> bw.writeBits(0b1, 1)
                            1 -> bw.writeBits(0b011, 3)
                            -1 -> bw.writeBits(0b010, 3)
                            2 -> bw.writeBits(0b000011, 6)
                            -2 -> bw.writeBits(0b000010, 6)
                            3 -> bw.writeBits(0b0000011, 7)
                            -3 -> bw.writeBits(0b0000010, 7)
                        }
                        a0 = a1
                        curColor = !curColor
                    } else {
                        // Horizontal mode: 001 + M(a0a1) + M(a1a2)
                        val a2 = if (a1 < width) findNextChanging(curLine, a1, !curColor, width) else width
                        val startPos = if (a0 < 0) 0 else a0
                        bw.writeBits(0b001, 3)
                        writeRunLength(bw, a1 - startPos, curColor)
                        writeRunLength(bw, a2 - a1, !curColor)
                        a0 = a2
                    }
                }
            }
            System.arraycopy(curLine, 0, prevLine, 0, width)
        }

        // EOFB (End of Facsimile Block): hai mã EOL (000000000001) liên tiếp = 24 bit
        bw.writeBits(0x001, 12)
        bw.writeBits(0x001, 12)
        return bw.toByteArray()
    }

    private fun findNextChanging(line: BooleanArray, from: Int, refColor: Boolean, width: Int): Int {
        var x = from + 1
        while (x < width) {
            if (line[x] != refColor) return x
            x++
        }
        return width
    }

    private fun findB1(prev: BooleanArray, a0: Int, curColor: Boolean, width: Int): Int {
        val target = !curColor
        if (a0 < 0) {
            // Dòng bắt đầu bằng phần tử đen tại x = 0 -> b1 = 0
            if (width > 0 && prev[0] == target) return 0
            var x = 1
            while (x < width) {
                if (prev[x] == target && prev[x - 1] != target) return x
                x++
            }
            return width
        }
        var x = a0 + 1
        // Nếu tại a0+1 đang mang màu target nhưng bằng màu ở a0 -> phải bỏ qua đoạn màu target đang nối dở trước!
        if (x < width && prev[x] == target && prev[a0] == target) {
            while (x < width && prev[x] == target) x++
        }
        while (x < width) {
            if (prev[x] == target) return x
            x++
        }
        return width
    }

    private fun writeRunLength(bw: BitWriter, runLen: Int, isBlack: Boolean) {
        var rem = runLen.coerceAtLeast(0)
        // Extended make-up codes (>= 2560 dùng chung cho cả trắng và đen theo chuẩn T.4)
        while (rem >= 2560) {
            bw.writeCode(EXT_MAKEUP_2560)
            rem -= 2560
        }
        if (rem >= 64) {
            val idx = (rem / 64) - 1
            val table = if (isBlack) BLACK_MAKEUP else WHITE_MAKEUP
            bw.writeCode(table[idx.coerceIn(0, table.lastIndex)])
            rem %= 64
        }
        val termTable = if (isBlack) BLACK_TERM else WHITE_TERM
        bw.writeCode(termTable[rem.coerceIn(0, 63)])
    }

    private class BitWriter(initialCap: Int) {
        private val out = ByteArrayOutputStream(initialCap)
        private var curByte = 0
        private var bitCount = 0

        fun writeBits(value: Int, numBits: Int) {
            for (i in numBits - 1 downTo 0) {
                curByte = (curByte shl 1) or ((value shr i) and 1)
                bitCount++
                if (bitCount == 8) {
                    out.write(curByte)
                    curByte = 0
                    bitCount = 0
                }
            }
        }

        fun writeCode(packed: Int) {
            writeBits(packed and 0xFFFF, packed ushr 16)
        }

        fun toByteArray(): ByteArray {
            if (bitCount > 0) {
                out.write(curByte shl (8 - bitCount))
                curByte = 0
                bitCount = 0
            }
            return out.toByteArray()
        }
    }

    private fun pack(bits: Int, len: Int): Int = (len shl 16) or bits

    // Bảng mã Huffman chuẩn ITU-T T.4 (Terminating 0..63 & Make-up 64..2560)
    private val EXT_MAKEUP_2560 = pack(0b000000011111, 12)

    private val WHITE_TERM = intArrayOf(
        pack(0b00110101, 8), pack(0b000111, 6), pack(0b0111, 4), pack(0b1000, 4),
        pack(0b1011, 4), pack(0b1100, 4), pack(0b1110, 4), pack(0b1111, 4),
        pack(0b10011, 5), pack(0b10100, 5), pack(0b00111, 5), pack(0b01000, 5),
        pack(0b001000, 6), pack(0b000011, 6), pack(0b110100, 6), pack(0b110101, 6),
        pack(0b101010, 6), pack(0b101011, 6), pack(0b0100111, 7), pack(0b0001100, 7),
        pack(0b0001000, 7), pack(0b0010111, 7), pack(0b0000011, 7), pack(0b0000100, 7),
        pack(0b0101000, 7), pack(0b0101011, 7), pack(0b0010011, 7), pack(0b0100100, 7),
        pack(0b0011000, 7), pack(0b00000010, 8), pack(0b00000011, 8), pack(0b00011010, 8),
        pack(0b00011011, 8), pack(0b00010010, 8), pack(0b00010011, 8), pack(0b00010100, 8),
        pack(0b00010101, 8), pack(0b00010110, 8), pack(0b00010111, 8), pack(0b00101000, 8),
        pack(0b00101001, 8), pack(0b00101010, 8), pack(0b00101011, 8), pack(0b00101100, 8),
        pack(0b00101101, 8), pack(0b00000100, 8), pack(0b00000101, 8), pack(0b00001010, 8),
        pack(0b00001011, 8), pack(0b01010010, 8), pack(0b01010011, 8), pack(0b01010100, 8),
        pack(0b01010101, 8), pack(0b00100100, 8), pack(0b00100101, 8), pack(0b01011000, 8),
        pack(0b01011001, 8), pack(0b01011010, 8), pack(0b01011011, 8), pack(0b01001010, 8),
        pack(0b01001011, 8), pack(0b00110010, 8), pack(0b00110011, 8), pack(0b00110100, 8)
    )

    private val BLACK_TERM = intArrayOf(
        pack(0b0000110111, 10), pack(0b010, 3), pack(0b11, 2), pack(0b10, 2),
        pack(0b011, 3), pack(0b0011, 4), pack(0b0010, 4), pack(0b00011, 5),
        pack(0b000101, 6), pack(0b000100, 6), pack(0b0000100, 7), pack(0b0000101, 7),
        pack(0b0000111, 7), pack(0b00000100, 8), pack(0b00000111, 8), pack(0b000011000, 9),
        pack(0b0000010111, 10), pack(0b0000011000, 10), pack(0b0000001000, 10), pack(0b00001100111, 11),
        pack(0b00001101000, 11), pack(0b00001101100, 11), pack(0b00000110111, 11), pack(0b00000101000, 11),
        pack(0b00000010111, 11), pack(0b00000011000, 11), pack(0b000011001010, 12), pack(0b000011001011, 12),
        pack(0b000011001100, 12), pack(0b000011001101, 12), pack(0b000001101000, 12), pack(0b000001101001, 12),
        pack(0b000001101010, 12), pack(0b000001101011, 12), pack(0b000011010010, 12), pack(0b000011010011, 12),
        pack(0b000011010100, 12), pack(0b000011010101, 12), pack(0b000011010110, 12), pack(0b000011010111, 12),
        pack(0b000001101100, 12), pack(0b000001101101, 12), pack(0b000011011010, 12), pack(0b000011011011, 12),
        pack(0b000001010100, 12), pack(0b000001010101, 12), pack(0b000001010110, 12), pack(0b000001010111, 12),
        pack(0b000001100100, 12), pack(0b000001100101, 12), pack(0b000001010010, 12), pack(0b000001010011, 12),
        pack(0b000000100100, 12), pack(0b000000110111, 12), pack(0b000000111000, 12), pack(0b000000100111, 12),
        pack(0b000000101000, 12), pack(0b000001011000, 12), pack(0b000001011001, 12), pack(0b000000101011, 12),
        pack(0b000000101100, 12), pack(0b000001011010, 12), pack(0b000001100110, 12), pack(0b000001100111, 12)
    )

    // Make-up codes 64..2496 (chỉ số i ứng với (i + 1) * 64)
    private val WHITE_MAKEUP = intArrayOf(
        pack(0b11011, 5), pack(0b10010, 5), pack(0b010111, 6), pack(0b0110111, 7),
        pack(0b00110110, 8), pack(0b00110111, 8), pack(0b01100100, 8), pack(0b01100101, 8),
        pack(0b01101000, 8), pack(0b01100111, 8), pack(0b011001100, 9), pack(0b011001101, 9),
        pack(0b011010010, 9), pack(0b011010011, 9), pack(0b011010100, 9), pack(0b011010101, 9),
        pack(0b011010110, 9), pack(0b011010111, 9), pack(0b011011000, 9), pack(0b011011001, 9),
        pack(0b011011010, 9), pack(0b011011011, 9), pack(0b010011000, 9), pack(0b010011001, 9),
        pack(0b010011010, 9), pack(0b011000, 6), pack(0b010011011, 9),
        // Extended make-up 1792..2496 (chung trắng/đen)
        pack(0b00000001000, 11), pack(0b00000001100, 11), pack(0b00000001101, 11),
        pack(0b000000010010, 12), pack(0b000000010011, 12), pack(0b000000010100, 12),
        pack(0b000000010101, 12), pack(0b000000010110, 12), pack(0b000000010111, 12),
        pack(0b000000011100, 12), pack(0b000000011101, 12), pack(0b000000011110, 12)
    )

    private val BLACK_MAKEUP = intArrayOf(
        pack(0b0000001111, 10), pack(0b000011001000, 12), pack(0b000011001001, 12), pack(0b000001011011, 12),
        pack(0b000000110011, 12), pack(0b000000110100, 12), pack(0b000000110101, 12), pack(0b0000001101100, 13),
        pack(0b0000001101101, 13), pack(0b0000001001010, 13), pack(0b0000001001011, 13), pack(0b0000001001100, 13),
        pack(0b0000001001101, 13), pack(0b0000001110010, 13), pack(0b0000001110011, 13), pack(0b0000001110100, 13),
        pack(0b0000001110101, 13), pack(0b0000001110110, 13), pack(0b0000001110111, 13), pack(0b0000001010010, 13),
        pack(0b0000001010011, 13), pack(0b0000001010100, 13), pack(0b0000001010101, 13), pack(0b0000001011010, 13),
        pack(0b0000001011011, 13), pack(0b0000001100100, 13), pack(0b0000001100101, 13),
        // Extended make-up 1792..2496 (chung trắng/đen)
        pack(0b00000001000, 11), pack(0b00000001100, 11), pack(0b00000001101, 11),
        pack(0b000000010010, 12), pack(0b000000010011, 12), pack(0b000000010100, 12),
        pack(0b000000010101, 12), pack(0b000000010110, 12), pack(0b000000010111, 12),
        pack(0b000000011100, 12), pack(0b000000011101, 12), pack(0b000000011110, 12)
    )

    private fun fmt(value: Float): String = String.format(Locale.US, "%.2f", value)

    private fun escapePdfAscii(s: String): String {
        val sb = StringBuilder(s.length)
        for (ch in s) {
            val c = if (ch.code in 32..126) ch else '_'
            if (c == '(' || c == ')' || c == '\\') sb.append('\\')
            sb.append(c)
        }
        return sb.toString()
    }

    private fun toPdfAsciiBytes(s: String): ByteArray {
        val norm = Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace('đ', 'd').replace('Đ', 'D')
        val out = ByteArray(norm.length) { i ->
            val code = norm[i].code
            (if (code in 32..126) code else 32).toByte()
        }
        return out
    }

    private fun toSearchableAscii(s: String): String {
        val norm = Normalizer.normalize(s, Normalizer.Form.NFD)
            .replace(Regex("\\p{InCombiningDiacriticalMarks}+"), "")
            .replace('đ', 'd').replace('Đ', 'D')
        val sb = StringBuilder(norm.length)
        for (ch in norm) {
            if (ch.code !in 32..126) continue
            if (ch == '(' || ch == ')' || ch == '\\') sb.append('\\')
            sb.append(ch)
        }
        return sb.toString().trim()
    }

    private fun computeFileId(name: String, count: Int, title: String?): ByteArray {
        val md = MessageDigest.getInstance("MD5")
        md.update(name.toByteArray(Charsets.UTF_8))
        md.update(count.toString().toByteArray(Charsets.US_ASCII))
        md.update((title ?: "ScanVL").toByteArray(Charsets.UTF_8))
        md.update(System.nanoTime().toString().toByteArray(Charsets.US_ASCII))
        return md.digest()
    }

    private fun toHex(bytes: ByteArray): String {
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789ABCDEF"
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            hex[i * 2] = digits[v ushr 4]
            hex[i * 2 + 1] = digits[v and 0x0F]
        }
        return String(hex)
    }

    /**
     * PDF 1.4 Standard Security Handler (/V 2 /R 3 /Length 128 — RC4-128) thuần Kotlin theo PDF Reference 1.7:
     * - Thuật toán 3.2 (Encryption key 16 byte)
     * - Thuật toán 3.3 (Owner /O 32 byte)
     * - Thuật toán 3.5 (User /U 32 byte)
     * - Thuật toán 3.1 (Per-object RC4 key `MD5(fileKey || objNum_3LE || genNum_2LE)`)
     */
    private class PdfRc4Security private constructor(
        private val fileKey: ByteArray,
        val oEntry: ByteArray,
        val uEntry: ByteArray,
        val permissions: Int
    ) {
        fun newStreamCipher(objNum: Int, genNum: Int): Rc4Cipher {
            val md = MessageDigest.getInstance("MD5")
            md.update(fileKey)
            md.update(
                byteArrayOf(
                    (objNum and 0xFF).toByte(),
                    ((objNum ushr 8) and 0xFF).toByte(),
                    ((objNum ushr 16) and 0xFF).toByte(),
                    (genNum and 0xFF).toByte(),
                    ((genNum ushr 8) and 0xFF).toByte()
                )
            )
            val objKey = md.digest() // min(fileKey.size + 5, 16) = 16 bytes
            return Rc4Cipher(objKey)
        }

        fun encryptStream(data: ByteArray, objNum: Int, genNum: Int): ByteArray {
            val out = data.copyOf()
            newStreamCipher(objNum, genNum).processInPlace(out, 0, out.size)
            return out
        }

        class Rc4Cipher(key: ByteArray) {
            private val s = IntArray(256) { it }
            private var i = 0
            private var j = 0

            init {
                var k = 0
                for (idx in 0..255) {
                    k = (k + s[idx] + (key[idx % key.size].toInt() and 0xFF)) and 0xFF
                    val tmp = s[idx]; s[idx] = s[k]; s[k] = tmp
                }
            }

            fun processInPlace(buf: ByteArray, off: Int, len: Int) {
                for (p in off until off + len) {
                    i = (i + 1) and 0xFF
                    j = (j + s[i]) and 0xFF
                    val tmp = s[i]; s[i] = s[j]; s[j] = tmp
                    val ks = s[(s[i] + s[j]) and 0xFF]
                    buf[p] = ((buf[p].toInt() and 0xFF) xor ks).toByte()
                }
            }
        }

        companion object {
            private val PADDING = byteArrayOf(
                0x28, 0xBF.toByte(), 0x4E, 0x5E, 0x4E, 0x75, 0x8A.toByte(), 0x41,
                0x64, 0x00, 0x4E, 0x56, 0xFF.toByte(), 0xFA.toByte(), 0x01, 0x08,
                0x2E, 0x2E, 0x00, 0xB6.toByte(), 0xD0.toByte(), 0x68, 0x3E, 0x80.toByte(),
                0x2F, 0x0C, 0xA9.toByte(), 0xFE.toByte(), 0x64, 0x53, 0x69, 0x7A
            )

            private fun padPassword(pwd: String): ByteArray {
                val raw = pwd.toByteArray(Charsets.ISO_8859_1)
                val out = ByteArray(32)
                val n = min(32, raw.size)
                System.arraycopy(raw, 0, out, 0, n)
                if (n < 32) System.arraycopy(PADDING, 0, out, n, 32 - n)
                return out
            }

            fun create(password: String, fileId: ByteArray): PdfRc4Security {
                // Cho phép in + sao chép văn bản + độ phân giải cao (PDF P = -3904 hoặc -4)
                val pVal = -4
                val paddedUser = padPassword(password)
                val md = MessageDigest.getInstance("MD5")

                // Algorithm 3.3: Compute /O (dùng chính password làm owner password)
                var ownerHash = md.digest(paddedUser)
                repeat(50) { ownerHash = md.digest(ownerHash) }
                val ownerKey = ownerHash.copyOf(16)
                var oVal = paddedUser.copyOf()
                for (iter in 0 until 20) {
                    val iterKey = ByteArray(16) { idx -> (ownerKey[idx].toInt() xor iter).toByte() }
                    Rc4Cipher(iterKey).processInPlace(oVal, 0, oVal.size)
                }

                // Algorithm 3.2: Compute 16-byte encryption key
                md.reset()
                md.update(paddedUser)
                md.update(oVal)
                md.update(
                    byteArrayOf(
                        (pVal and 0xFF).toByte(),
                        ((pVal ushr 8) and 0xFF).toByte(),
                        ((pVal ushr 16) and 0xFF).toByte(),
                        ((pVal ushr 24) and 0xFF).toByte()
                    )
                )
                md.update(fileId)
                var encKey = md.digest()
                repeat(50) {
                    md.reset()
                    md.update(encKey, 0, 16)
                    encKey = md.digest()
                }
                val finalKey = encKey.copyOf(16)

                // Algorithm 3.5: Compute /U
                md.reset()
                md.update(PADDING)
                md.update(fileId)
                var uHash = md.digest()
                for (iter in 0 until 20) {
                    val iterKey = ByteArray(16) { idx -> (finalKey[idx].toInt() xor iter).toByte() }
                    Rc4Cipher(iterKey).processInPlace(uHash, 0, uHash.size)
                }
                val uVal = ByteArray(32)
                System.arraycopy(uHash, 0, uVal, 0, 16)

                return PdfRc4Security(finalKey, oVal, uVal, pVal)
            }
        }
    }

    private class CountingOutputStream(out: OutputStream) : FilterOutputStream(out) {
        var count: Long = 0
            private set

        override fun write(b: Int) {
            out.write(b)
            count++
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            out.write(b, off, len)
            count += len
        }

        fun writeAscii(text: String) {
            write(text.toByteArray(Charsets.ISO_8859_1))
        }
    }
}
