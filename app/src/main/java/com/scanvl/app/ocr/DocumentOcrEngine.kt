package com.scanvl.app.ocr

import android.graphics.Bitmap
import android.graphics.Matrix
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import com.scanvl.app.camera.DocumentCropper
import com.scanvl.app.data.OcrLineBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Bộ nhận diện chữ viết Offline (OCR Tiếng Việt / Latin) dùng ML Kit unbundled (0 file `.so` 4KB, giữ chuẩn 16KB):
 * - Trích xuất toàn bộ văn bản kèm hộp tọa độ từng dòng [OcrLineBox] để:
 *   1. Sao chép / chia sẻ / chỉnh sửa văn bản 1 chạm.
 *   2. Tìm kiếm tài liệu theo nội dung bên trong ngay trên HomeScreen.
 *   3. Nhúng lớp chữ ẩn Searchable PDF (`/Tr 3`) trong FastPdfWriter.
 */
object DocumentOcrEngine {

    data class OcrOutput(
        val fullText: String,
        val lines: List<OcrLineBox>,
        val errorMessage: String? = null
    )

    suspend fun recognizeFile(file: File, rotationDeg: Int = 0): OcrOutput = withContext(Dispatchers.IO) {
        if (!file.exists()) return@withContext OcrOutput("", emptyList(), "Không tìm thấy ảnh trang")
        val (decoded, _) = DocumentCropper.decodeBoundedBitmap(file, maxEdge = 1800)
        if (decoded == null) return@withContext OcrOutput("", emptyList(), "Không thể giải mã ảnh")

        val rot = ((rotationDeg % 360) + 360) % 360
        val oriented: Bitmap = if (rot != 0) {
            val r = Bitmap.createBitmap(
                decoded, 0, 0, decoded.width, decoded.height,
                Matrix().apply { postRotate(rot.toFloat()) }, true
            )
            if (r !== decoded) decoded.recycle()
            r
        } else {
            decoded
        }

        val recognizer = TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
        try {
            val w = oriented.width.toFloat().coerceAtLeast(1f)
            val h = oriented.height.toFloat().coerceAtLeast(1f)
            val input = InputImage.fromBitmap(oriented, 0)
            val result = recognizer.process(input).await()

            val lines = ArrayList<OcrLineBox>(64)
            val sb = StringBuilder()
            for (block in result.textBlocks) {
                if (sb.isNotEmpty()) sb.append("\n")
                for (line in block.lines) {
                    val txt = line.text.trim()
                    if (txt.isEmpty()) continue
                    if (sb.isNotEmpty() && sb.last() != '\n') sb.append('\n')
                    sb.append(txt)
                    val box = line.boundingBox
                    if (box != null) {
                        lines.add(
                            OcrLineBox(
                                text = txt,
                                left = (box.left / w).coerceIn(0f, 1f),
                                top = (box.top / h).coerceIn(0f, 1f),
                                right = (box.right / w).coerceIn(0f, 1f),
                                bottom = (box.bottom / h).coerceIn(0f, 1f)
                            )
                        )
                    }
                }
            }
            OcrOutput(fullText = sb.toString().trim(), lines = lines)
        } catch (e: Throwable) {
            e.printStackTrace()
            OcrOutput(
                fullText = "",
                lines = emptyList(),
                errorMessage = "Không thể chạy OCR trên thiết bị này (${e.localizedMessage ?: "chưa có mô hình OCR"})"
            )
        } finally {
            try { recognizer.close() } catch (_: Throwable) {}
            oriented.recycle()
        }
    }
}
