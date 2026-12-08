package com.scanvl.app.data

import com.scanvl.app.camera.DocumentCornersNorm
import com.scanvl.app.camera.NormPoint
import java.io.File
import java.util.UUID

/**
 * 3 mức dung lượng xuất file (nhớ lựa chọn của người dùng):
 * - SMALL:    cạnh dài ≤ 1500px, JPEG 72% -> 5 trang ~ 0.9–1.3 MB
 * - BALANCED: cạnh dài ≤ 2000px, JPEG 80% -> 5 trang ~ 1.4–1.8 MB (mặc định)
 * - HIGH:     giữ nguyên ảnh gốc ≤ 2560px, JPEG 88% -> in ấn sắc nét, xuất PDF ~14ms
 */
enum class ExportQuality(val label: String, val hint: String, val maxEdgePx: Int, val jpegQuality: Int) {
    SMALL("Nhỏ", "~1MB", 1600, 78),
    BALANCED("Cân bằng", "Rõ nét", 2200, 88),
    HIGH("Cao", "Siêu nét", 2800, 94)
}

/**
 * 3 mức độ phân giải chụp trực tiếp từ Camera (chuyển nhanh 1 chạm ngay trên thanh Camera):
 * - COMPACT (HD):  chụp nhẹ ~2MP (1600px) — quét hàng loạt nhanh, tiết kiệm bộ nhớ.
 * - STANDARD (FHD): chụp chuẩn ~8MP (2200px) — cân bằng tốc độ và độ nét hàng ngày.
 * - ULTRA (MAX):   chụp tối đa cảm biến (12MP+, giải mã 3840px -> xuất 2800px) — ngồi chụp góc rộng
 *                  tài liệu lớn A4/A3 vẫn giữ rõ nét từng dòng chữ nhỏ!
 */
enum class CameraResolutionMode(
    val label: String,
    val badge: String,
    val targetCaptureLongEdge: Int,
    val rawDecodeMaxEdge: Int,
    val outputMaxEdge: Int,
    val jpegQuality: Int
) {
    COMPACT("Nhỏ (Nhanh)", "HD", 1600, 2000, 1600, 86),
    STANDARD("Vừa (Chuẩn)", "FHD", 2800, 3200, 2200, 92),
    ULTRA("To (Siêu nét)", "MAX", 4800, 3840, 2800, 95)
}

enum class DocDateOrder(val label: String) {
    DMY("Ngày-Tháng-Năm"),
    YMD("Năm-Tháng-Ngày")
}

/**
 * Mẫu đặt tên mặc định cho tài liệu mới (tùy chọn Tiền tố + Ngày / Tháng / Năm / Giờ:Phút).
 */
data class DocNameTemplate(
    val prefix: String = "Scan",
    val includeDay: Boolean = true,
    val includeMonth: Boolean = true,
    val includeYear: Boolean = true,
    val includeTime: Boolean = false,
    val dateOrder: DocDateOrder = DocDateOrder.DMY,
    val separator: String = "-"
) {
    fun format(timestampMs: Long = System.currentTimeMillis()): String {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = timestampMs }
        val dd = String.format(java.util.Locale.US, "%02d", cal.get(java.util.Calendar.DAY_OF_MONTH))
        val mm = String.format(java.util.Locale.US, "%02d", cal.get(java.util.Calendar.MONTH) + 1)
        val yyyy = String.format(java.util.Locale.US, "%04d", cal.get(java.util.Calendar.YEAR))
        val hh = String.format(java.util.Locale.US, "%02d", cal.get(java.util.Calendar.HOUR_OF_DAY))
        val min = String.format(java.util.Locale.US, "%02d", cal.get(java.util.Calendar.MINUTE))

        val dateParts = mutableListOf<String>()
        if (dateOrder == DocDateOrder.YMD) {
            if (includeYear) dateParts.add(yyyy)
            if (includeMonth) dateParts.add(mm)
            if (includeDay) dateParts.add(dd)
        } else {
            if (includeDay) dateParts.add(dd)
            if (includeMonth) dateParts.add(mm)
            if (includeYear) dateParts.add(yyyy)
        }
        val sep = separator.ifEmpty { "-" }
        val dateStr = dateParts.joinToString(sep)
        val timeStr = if (includeTime) "${hh}h${min}" else ""
        val cleanPrefix = prefix.trim()

        val tokens = listOf(cleanPrefix, dateStr, timeStr).filter { it.isNotEmpty() }
        return if (tokens.isEmpty()) "Scan $dd-$mm-$yyyy" else tokens.joinToString(" ")
    }
}

/**
 * Khổ giấy xuất PDF chuẩn (5 chế độ chuẩn in ấn quốc tế):
 */
enum class PdfPageSize(val label: String, val widthPt: Float, val heightPt: Float) {
    A4("A4", 595.28f, 841.89f),
    LETTER("Letter", 612.0f, 792.0f),
    A5("A5", 419.53f, 595.28f),
    LEGAL("Legal", 612.0f, 1008.0f),
    FIT_IMAGE("Vừa ảnh", 595.28f, 841.89f)
}

enum class PdfOrientation(val label: String) {
    AUTO("Tự động"),
    PORTRAIT("Dọc"),
    LANDSCAPE("Ngang")
}

data class PdfExportOptions(
    val pageSize: PdfPageSize = PdfPageSize.A4,
    val orientation: PdfOrientation = PdfOrientation.AUTO,
    val marginPt: Float = 0f,
    val showPageNumbers: Boolean = false,
    val password: String = "",
    val embedOcrText: Boolean = true
)

/**
 * 3 thanh trượt chỉnh tay không phá hủy (giống thanh Brightness / Contrast / Detail của CamScanner):
 */
data class ImageAdjustments(
    val brightness: Int = 0,  // -50..+50
    val contrast: Int = 0,    // -50..+50
    val detail: Int = 50      // 0..100 (50 = mặc định)
) {
    val isDefault: Boolean get() = brightness == 0 && contrast == 0 && detail == 50
}

/**
 * Công cụ vẽ chú thích / che thông tin / tẩy thông minh trên trang tài liệu:
 */
enum class MarkupTool(val label: String) {
    ERASE("Tẩy xóa"),
    HIGHLIGHT("Bút dạ quang"),
    PEN("Bút ghi chú"),
    REDACT_BOX("Che thông tin")
}

data class MarkupStroke(
    val id: String = UUID.randomUUID().toString(),
    val tool: MarkupTool,
    val colorArgb: Int,
    val widthNorm: Float,
    val points: List<NormPoint>
)

/**
 * Chữ ký điện tử đã lưu (PNG nền trong suốt) và vị trí đặt lên trang:
 */
data class SavedSignature(
    val id: String,
    val fileName: String,
    val createdAt: Long
)

data class SignaturePlacement(
    val id: String = UUID.randomUUID().toString(),
    val signatureFileName: String,
    val cxNorm: Float = 0.72f,
    val cyNorm: Float = 0.82f,
    val widthNorm: Float = 0.28f,
    val rotationDeg: Float = 0f
)

/**
 * Dấu chìm bảo mật (Watermark) chống lạm dụng CCCD/Hợp đồng:
 */
data class WatermarkSpec(
    val text: String,
    val colorArgb: Int = 0xFF6B7280.toInt(),
    val alpha: Float = 0.24f,
    val tiled: Boolean = true
)

/**
 * Một dòng văn bản OCR kèm hộp tọa độ chuẩn hóa [0..1] (phục vụ tìm kiếm + nhúng Searchable PDF).
 */
data class OcrLineBox(
    val text: String,
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

/**
 * Thư mục phân loại tài liệu trên màn hình chính.
 */
data class DocFolder(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val createdAt: Long = System.currentTimeMillis()
)

enum class DocSortMode(val label: String) {
    NEWEST("Mới nhất"),
    OLDEST("Cũ nhất"),
    NAME_AZ("Tên A-Z"),
    MOST_PAGES("Nhiều trang")
}

/**
 * Một trang đã quét (Lưu trữ hoàn toàn không phá hủy):
 */
data class ScanPage(
    val id: String,
    val fileName: String,
    val rotation: Int = 0,
    val rawFileName: String? = null,
    val filter: DocumentFilter = DocumentFilter.DOCUMENT,
    val corners: DocumentCornersNorm? = null,
    val dewarpCurved: Boolean = false,
    val adjustments: ImageAdjustments = ImageAdjustments(),
    val watermark: WatermarkSpec? = null,
    val signatures: List<SignaturePlacement> = emptyList(),
    val markups: List<MarkupStroke> = emptyList(),
    val ocrText: String? = null,
    val ocrLines: List<OcrLineBox> = emptyList(),
    val note: String? = null,
    val revision: Int = 0
) {
    val hasAnyOverlay: Boolean
        get() = watermark != null || signatures.isNotEmpty() || markups.isNotEmpty()
}

/**
 * Một tài liệu = danh sách trang theo thứ tự + thư mục tùy chọn.
 * [deletedAt] = null: đang hoạt động; khác null: nằm trong Thùng rác (tự xóa vĩnh viễn sau 30 ngày).
 */
data class ScanDoc(
    val id: String,
    val title: String,
    val createdAt: Long,
    val pages: List<ScanPage>,
    val deletedAt: Long? = null,
    val folderId: String? = null
) {
    val isInTrash: Boolean get() = deletedAt != null
}

/**
 * 4 chế độ quét cốt lõi trên màn hình Camera:
 * - SINGLE:  Quét đơn 1 trang -> Gửi nhanh 2 chạm.
 * - BATCH:   Quét liên tục nhiều trang.
 * - ID_CARD: Quét CCCD / CMND / Thẻ 2 mặt -> tự ghép đúng tỉ lệ thật 85,6×54 mm lên 1 trang A4.
 * - BOOK:    Quét sách mở 2 trang -> chụp 1 phát tự tách 2 trang Trái/Phải + làm phẳng cong Coons.
 */
enum class CameraScanTab(val label: String) {
    SINGLE("Đơn"),
    BATCH("Liên tục"),
    ID_CARD("CCCD/Thẻ"),
    BOOK("Sách 2 trang")
}

/**
 * Phiên mở Camera (giữ trong ViewModel để sống sót qua xoay màn hình / thay đổi cấu hình).
 */
data class CameraSession(
    val tab: CameraScanTab,
    val targetDocId: String? = null,
    val retakePageId: String? = null
)

/**
 * Ảnh được chụp hoặc nhập trong phiên quét.
 */
data class CapturedPhoto(
    val id: String = UUID.randomUUID().toString(),
    val rawFile: File,
    val file: File = rawFile,
    val trimmedFile: File? = null,
    val rotation: Int = 0,
    val filter: DocumentFilter = DocumentFilter.DOCUMENT,
    val adjustments: ImageAdjustments = ImageAdjustments(),
    val corners: DocumentCornersNorm? = null,
    val isCropped: Boolean = false,
    val dewarpCurved: Boolean = false,
    val detectedCurvedHint: Boolean = false,
    val confidence: Float = 0f,
    val manualAdjusted: Boolean = false,
    val revision: Int = 0,
    val isProcessing: Boolean = false
)

/**
 * 6 chế độ xử lý ảnh đầu ra chuẩn chuyên nghiệp (Magic Pro):
 * - ORIGINAL:  giữ nguyên màu ảnh sau khi nắn phẳng.
 * - DOCUMENT:  tự động khử bóng bảo vệ màu đặc, nền trắng sạch, chữ đen sâu sắc nét, giữ màu dấu đỏ/banner xanh.
 * - LIGHTEN:   làm sáng dịu giữ màu ảnh/nền tự nhiên (rất hợp CCCD, hộ chiếu, bằng cấp, ảnh màu).
 * - SUPER:     siêu nét tương phản cao cho hóa đơn nhiệt mờ, nét bút chì, bản photo nhạt.
 * - GRAYSCALE: thang xám chuẩn Rec.709 rõ mượt, sạch bóng đổ.
 * - BW:        đen trắng văn bản cực sắc cạnh (xuất PDF nén 1-bit CCITT Group 4 nhỏ hơn ~10×).
 */
enum class DocumentFilter(val label: String) {
    ORIGINAL("Gốc"),
    DOCUMENT("Tài liệu"),
    LIGHTEN("Làm sáng"),
    SUPER("Siêu nét"),
    GRAYSCALE("Thang xám"),
    BW("Đen trắng");

    companion object {
        fun fromStoredName(name: String?): DocumentFilter = when (name) {
            "MAGIC_DOC", "DOCUMENT" -> DOCUMENT
            "ORIGINAL" -> ORIGINAL
            "LIGHTEN" -> LIGHTEN
            "SUPER" -> SUPER
            "GRAYSCALE" -> GRAYSCALE
            "BW" -> BW
            else -> DOCUMENT
        }
    }
}

/**
 * Hành động gửi nhanh 1 chạm sau khi chụp.
 */
enum class QuickSendAction {
    NONE,
    SEND_PDF,
    SEND_IMAGES
}
