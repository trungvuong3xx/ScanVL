package com.scanvl.app.pdf

import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.FilterOutputStream
import java.io.OutputStream
import java.util.Locale

/**
 * U5 — Bộ ghi PDF tốc độ cao chuyên nghiệp (thuần Kotlin, 0 `.so` thừa):
 * - Nhúng NGUYÊN byte JPEG (`/DCTDecode`) với buffer 64 KB -> RAM gần như cố định dù 100 trang.
 * - Nén **1-bit CCITT Group 4 (`/CCITTFaxDecode`, `/K -1`)** chuẩn ITU-T T.6 cho trang Đen trắng ->
 *   dung lượng nhỏ hơn 5–8× so với JPEG màu và chữ sắc cạnh tuyệt đối không nhiễu răng cưa.
 * - Hỗ trợ 2 chế độ khổ giấy:
 *   1. [PageLayoutMode.A4_STANDARD]: chuẩn A4 (595.28 × 841.89 pt), tự xoay ngang/dọc theo ảnh, căn giữa + tùy chọn lề trắng.
 *   2. [PageLayoutMode.FIT_IMAGE]: chiều rộng A4, chiều cao khớp đúng tỉ lệ ảnh (tương thích ngược mặc định).
 * - Ghi đầy đủ PDF `/Info` metadata (`/Title`, `/Creator`, `/Producer`).
 */
object FastPdfWriter {

    private const val A4_WIDTH_PT = 595.28f
    private const val A4_HEIGHT_PT = 841.89f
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
        val ccittHeight: Int = 0
    )

    private sealed class ResolvedPage(val rotation: Int, val imgW: Int, val imgH: Int) {
        class Jpeg(val file: File, val info: JpegInfo, rotation: Int) : ResolvedPage(rotation, info.width, info.height)
        class Ccitt4(val bytes: ByteArray, w: Int, h: Int, rotation: Int) : ResolvedPage(rotation, w, h)
    }

    /**
     * Ghi danh sách trang ra file PDF chuẩn 1.4.
     * Mặc định [layoutMode] = [PageLayoutMode.FIT_IMAGE] để giữ tương thích ngược hoàn toàn với unit test cũ.
     * @return số trang đã ghi thành công.
     */
    fun write(
        output: File,
        pages: List<PageInput>,
        layoutMode: PageLayoutMode = PageLayoutMode.FIT_IMAGE,
        marginPt: Float = 0f,
        title: String? = null
    ): Int {
        val valid = pages.mapNotNull { page ->
            val g4 = page.ccittG4Bytes
            if (g4 != null && g4.isNotEmpty() && page.ccittWidth > 0 && page.ccittHeight > 0) {
                ResolvedPage.Ccitt4(g4, page.ccittWidth, page.ccittHeight, page.rotation)
            } else {
                JpegInfo.read(page.jpeg)?.let { info -> ResolvedPage.Jpeg(page.jpeg, info, page.rotation) }
            }
        }
        if (valid.isEmpty()) return 0

        val hasInfo = !title.isNullOrBlank()
        val infoObjId = if (hasInfo) 3 + valid.size * 3 else -1
        val objectCount = 2 + valid.size * 3 + (if (hasInfo) 1 else 0)
        val offsets = LongArray(objectCount + 1)

        CountingOutputStream(BufferedOutputStream(FileOutputStream(output), BUFFER_SIZE)).use { out ->
            out.writeAscii("%PDF-1.4\n")
            out.write(byteArrayOf(0x25, 0xE2.toByte(), 0xE3.toByte(), 0xCF.toByte(), 0xD3.toByte(), 0x0A))

            offsets[1] = out.count
            out.writeAscii("1 0 obj\n<< /Type /Catalog /Pages 2 0 R >>\nendobj\n")

            offsets[2] = out.count
            val kids = valid.indices.joinToString(" ") { i -> "${3 + i * 3} 0 R" }
            out.writeAscii("2 0 obj\n<< /Type /Pages /Kids [$kids] /Count ${valid.size} >>\nendobj\n")

            val copyBuffer = ByteArray(BUFFER_SIZE)
            valid.forEachIndexed { index, page ->
                val pageObj = 3 + index * 3
                val contentObj = pageObj + 1
                val imageObj = pageObj + 2
                val rotate = ((page.rotation % 360) + 360) % 360

                val pageW: Float
                val pageH: Float
                val drawX: Float
                val drawY: Float
                val drawW: Float
                val drawH: Float

                if (layoutMode == PageLayoutMode.A4_STANDARD) {
                    // MediaBox theo hệ tọa độ trước khi PDF áp dụng /Rotate -> tự chọn A4 đứng hay ngang khớp hướng ảnh
                    val isImgLandscape = page.imgW > page.imgH
                    pageW = if (isImgLandscape) A4_HEIGHT_PT else A4_WIDTH_PT
                    pageH = if (isImgLandscape) A4_WIDTH_PT else A4_HEIGHT_PT
                    val m = marginPt.coerceIn(0f, 72f)
                    val availW = (pageW - 2f * m).coerceAtLeast(72f)
                    val availH = (pageH - 2f * m).coerceAtLeast(72f)
                    val imgAspect = page.imgW.toFloat() / page.imgH.coerceAtLeast(1).toFloat()
                    if (availW / availH > imgAspect) {
                        drawH = availH
                        drawW = availH * imgAspect
                    } else {
                        drawW = availW
                        drawH = availW / imgAspect
                    }
                    drawX = (pageW - drawW) * 0.5f
                    drawY = (pageH - drawH) * 0.5f
                } else {
                    pageW = A4_WIDTH_PT
                    pageH = A4_WIDTH_PT * page.imgH / page.imgW.coerceAtLeast(1)
                    val m = marginPt.coerceIn(0f, 54f)
                    drawW = (pageW - 2f * m).coerceAtLeast(72f)
                    drawH = drawW * page.imgH / page.imgW.coerceAtLeast(1)
                    drawX = (pageW - drawW) * 0.5f
                    drawY = (pageH - drawH) * 0.5f
                }

                val ws = fmt(pageW)
                val hs = fmt(pageH)

                offsets[pageObj] = out.count
                out.writeAscii(
                    "$pageObj 0 obj\n<< /Type /Page /Parent 2 0 R /MediaBox [0 0 $ws $hs] /Rotate $rotate " +
                        "/Resources << /XObject << /Im0 $imageObj 0 R >> >> /Contents $contentObj 0 R >>\nendobj\n"
                )

                val content = "q ${fmt(drawW)} 0 0 ${fmt(drawH)} ${fmt(drawX)} ${fmt(drawY)} cm /Im0 Do Q"
                offsets[contentObj] = out.count
                out.writeAscii(
                    "$contentObj 0 obj\n<< /Length ${content.length} >>\nstream\n$content\nendstream\nendobj\n"
                )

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
                        FileInputStream(page.file).use { input ->
                            while (true) {
                                val read = input.read(copyBuffer)
                                if (read < 0) break
                                out.write(copyBuffer, 0, read)
                            }
                        }
                        out.writeAscii("\nendstream\nendobj\n")
                    }
                    is ResolvedPage.Ccitt4 -> {
                        // /BlackIs1 false -> bit 0 = đen, bit 1 = trắng đúng chuẩn /DeviceGray mặc định!
                        out.writeAscii(
                            "$imageObj 0 obj\n<< /Type /XObject /Subtype /Image /Width ${page.imgW} /Height ${page.imgH} " +
                                "/ColorSpace /DeviceGray /BitsPerComponent 1 /Filter /CCITTFaxDecode " +
                                "/DecodeParms << /K -1 /Columns ${page.imgW} /Rows ${page.imgH} /BlackIs1 false /EndOfBlock true >> " +
                                "/Length ${page.bytes.size} >>\nstream\n"
                        )
                        out.write(page.bytes)
                        out.writeAscii("\nendstream\nendobj\n")
                    }
                }
            }

            if (hasInfo) {
                val safeTitle = escapePdfAscii(title!!)
                offsets[infoObjId] = out.count
                out.writeAscii(
                    "$infoObjId 0 obj\n<< /Title ($safeTitle) /Creator (ScanVL) /Producer (ScanVL FastPdfWriter) >>\nendobj\n"
                )
            }

            val xrefOffset = out.count
            val xref = StringBuilder(objectCount * 20 + 96)
            xref.append("xref\n0 ").append(objectCount + 1).append('\n')
            xref.append("0000000000 65535 f \n")
            for (i in 1..objectCount) {
                xref.append(String.format(Locale.US, "%010d 00000 n \n", offsets[i]))
            }
            xref.append("trailer\n<< /Size ").append(objectCount + 1).append(" /Root 1 0 R")
            if (hasInfo) xref.append(" /Info ").append(infoObjId).append(" 0 R")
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
