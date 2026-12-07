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
 * Một trang đã quét. Ảnh JPEG gốc KHÔNG bao giờ bị sửa:
 * xoay trang chỉ thay đổi [rotation] (0/90/180/270) -> thao tác tức thì, không tốn CPU.
 */
data class ScanPage(
    val id: String,
    val fileName: String,
    val rotation: Int = 0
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
 */
data class CameraSession(
    val tab: CameraScanTab,
    val targetDocId: String? = null
)

/**
 * Ảnh được chụp trong phiên quét camera tùy biến.
 * - [rawFile]: ảnh gốc đã chuẩn hóa EXIF & giới hạn ≤ 2560px (không bao giờ bị bộ lọc ghi đè phá hủy).
 * - [file]: file hiển thị & xuất hiện tại sau khi làm phẳng 3D và tăng cường tài liệu.
 * - [corners]: 4 góc chuẩn hóa trên [rawFile] (null = giữ nguyên toàn khung chưa cắt).
 * - [confidence]: độ tin cậy nhận diện tự động (0f..1f), dùng để gợi ý chỉnh tay nếu thấp.
 * - [revision]: tăng lên mỗi khi xử lý lại để phá bộ nhớ đệm hình ảnh (Coil cache) ngay lập tức.
 */
data class CapturedPhoto(
    val id: String = UUID.randomUUID().toString(),
    val rawFile: File,
    val file: File = rawFile,
    val rotation: Int = 0,
    val filter: DocumentFilter = DocumentFilter.DOCUMENT,
    val corners: DocumentCornersNorm? = null,
    val isCropped: Boolean = false,
    val confidence: Float = 0f,
    val manualAdjusted: Boolean = false,
    val revision: Int = 0,
    val isProcessing: Boolean = false
)

/**
 * 4 chế độ xử lý ảnh đầu ra chuẩn chuyên nghiệp:
 * - ORIGINAL:  giữ màu sắc ảnh gốc sau khi nắn phẳng phối cảnh.
 * - DOCUMENT:  khử bóng đổ, cân bằng trắng, làm rõ chữ, giữ màu tự nhiên con dấu/chữ ký.
 * - GRAYSCALE: thang xám chuẩn Rec.709 rõ mượt, đã khử bóng nền.
 * - BW:        đen trắng văn bản tương phản cao (Soft Adaptive Threshold), không đen mảng khi có bóng.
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
