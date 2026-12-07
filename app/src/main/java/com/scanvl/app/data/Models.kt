package com.scanvl.app.data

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
 * - [file]: file hiển thị & xuất hiện tại (có thể trùng [rawFile] nếu chưa cắt/lọc, hoặc file riêng sau xử lý).
 * - [revision]: tăng lên mỗi khi xử lý lại để phá bộ nhớ đệm hình ảnh (Coil cache) ngay lập tức.
 */
data class CapturedPhoto(
    val id: String = UUID.randomUUID().toString(),
    val rawFile: File,
    val file: File = rawFile,
    val rotation: Int = 0,
    val filter: DocumentFilter = DocumentFilter.ORIGINAL,
    val isCropped: Boolean = false,
    val revision: Int = 0,
    val isProcessing: Boolean = false
)

/**
 * Bộ lọc tăng cường chất lượng tài liệu.
 */
enum class DocumentFilter(val label: String) {
    ORIGINAL("Gốc"),
    MAGIC_DOC("Tài liệu"),
    BW("Đen trắng")
}

/**
 * Hành động gửi nhanh 1 chạm sau khi chụp.
 */
enum class QuickSendAction {
    NONE,
    SEND_PDF,
    SEND_IMAGES
}
