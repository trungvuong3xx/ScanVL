package com.scanvl.app.data

import com.scanvl.app.camera.DocumentCornersNorm
import java.io.File
import java.util.UUID

/**
 * 3 mức dung lượng xuất file (nhớ lựa chọn của người dùng):
 * - SMALL:    cạnh dài ≤ 1500px, JPEG 72% -> 5 trang ~ 0.9–1.3 MB
 * - BALANCED: cạnh dài ≤ 2000px, JPEG 80% -> 5 trang ~ 1.4–1.8 MB (mặc định)
 * - HIGH:     giữ nguyên ảnh gốc ≤ 2560px, JPEG 88% -> in ấn sắc nét, xuất PDF ~14ms
 */
enum class ExportQuality(val label: String, val hint: String, val maxEdgePx: Int, val jpegQuality: Int) {
    SMALL("Nhỏ", "~1MB", 1500, 72),
    BALANCED("Cân bằng", "<2MB", 2000, 80),
    HIGH("Cao", "Rõ nhất", 2560, 88)
}

/**
 * U5 — Khổ giấy xuất PDF chuẩn:
 * - A4:        chuẩn A4 (595.28 × 841.89 pt), tự động xoay ngang/dọc theo ảnh, căn giữa đều khi in.
 * - FIT_IMAGE: chiều rộng chuẩn A4, chiều cao co giãn theo đúng tỉ lệ ảnh (hợp hóa đơn dài).
 */
enum class PdfPageSize(val label: String) {
    A4("Khổ A4"),
    FIT_IMAGE("Vừa ảnh")
}

/**
 * Một trang đã quét (U3 — Lưu trữ không phá hủy):
 * - [fileName]: ảnh thành phẩm hiển thị & xuất PDF.
 * - [rawFileName]: bản gốc đã chuẩn hóa EXIF (≤ 2560px) để chỉnh lại 4 góc / đổi bộ lọc / làm phẳng cong
 *   ngay cả sau khi đã lưu tài liệu.
 */
data class ScanPage(
    val id: String,
    val fileName: String,
    val rotation: Int = 0,
    val rawFileName: String? = null,
    val filter: DocumentFilter = DocumentFilter.DOCUMENT,
    val corners: DocumentCornersNorm? = null,
    val dewarpCurved: Boolean = false,
    val revision: Int = 0
)

/**
 * Một tài liệu = danh sách trang theo thứ tự.
 * [deletedAt] = null: đang hoạt động; khác null: nằm trong Thùng rác (tự xóa vĩnh viễn sau 30 ngày).
 */
data class ScanDoc(
    val id: String,
    val title: String,
    val createdAt: Long,
    val pages: List<ScanPage>,
    val deletedAt: Long? = null
) {
    val isInTrash: Boolean get() = deletedAt != null
}

/**
 * Chế độ quét trên màn hình Camera: 1 trang hoặc nhiều trang liên tục.
 */
enum class CameraScanTab {
    SINGLE, BATCH
}

/**
 * Phiên mở Camera (giữ trong ViewModel để sống sót qua xoay màn hình / thay đổi cấu hình).
 * - [targetDocId]: null = tạo tài liệu mới; != null = thêm trang vào tài liệu sẵn có.
 * - [retakePageId]: != null = chụp đè thay thế đúng 1 trang trong [targetDocId].
 */
data class CameraSession(
    val tab: CameraScanTab,
    val targetDocId: String? = null,
    val retakePageId: String? = null
)

/**
 * Ảnh được chụp hoặc nhập trong phiên quét.
 * - [rawFile]: ảnh gốc đã chuẩn hóa EXIF & giới hạn ≤ 2560px (không bao giờ bị bộ lọc ghi đè phá hủy).
 * - [trimmedFile]: ảnh trung gian đã cắt phẳng nhưng chưa áp bộ lọc (đổi lọc < 80ms không cần warp lại).
 * - [file]: file hiển thị & xuất hiện tại sau khi làm phẳng 3D và tăng cường tài liệu.
 * - [corners]: 4 góc chuẩn hóa trên [rawFile] (null = giữ nguyên toàn khung chưa cắt).
 * - [dewarpCurved]: bật chế độ làm phẳng trang sách cong bằng lưới Coons 16×16.
 */
data class CapturedPhoto(
    val id: String = UUID.randomUUID().toString(),
    val rawFile: File,
    val file: File = rawFile,
    val trimmedFile: File? = null,
    val rotation: Int = 0,
    val filter: DocumentFilter = DocumentFilter.DOCUMENT,
    val corners: DocumentCornersNorm? = null,
    val isCropped: Boolean = false,
    val dewarpCurved: Boolean = false,
    val confidence: Float = 0f,
    val manualAdjusted: Boolean = false,
    val revision: Int = 0,
    val isProcessing: Boolean = false
)

/**
 * 4 chế độ xử lý ảnh đầu ra chuẩn chuyên nghiệp:
 * - ORIGINAL:  giữ màu sắc ảnh gốc sau khi nắn phẳng phối cảnh.
 * - DOCUMENT:  khử bóng đổ bảo vệ màu đặc, cân bằng trắng, làm rõ chữ, giữ màu tự nhiên con dấu/banner.
 * - GRAYSCALE: thang xám chuẩn Rec.709 rõ mượt, đã khử bóng nền.
 * - BW:        đen trắng văn bản tương phản cao (hỗ trợ xuất PDF nén 1-bit CCITT Group 4 siêu nhẹ).
 */
enum class DocumentFilter(val label: String) {
    ORIGINAL("Gốc"),
    DOCUMENT("Tài liệu"),
    GRAYSCALE("Thang xám"),
    BW("Đen trắng");

    companion object {
        fun fromStoredName(name: String?): DocumentFilter = when (name) {
            "MAGIC_DOC", "DOCUMENT" -> DOCUMENT
            "ORIGINAL" -> ORIGINAL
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
