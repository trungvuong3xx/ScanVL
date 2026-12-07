package com.scanvl.app

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scanvl.app.camera.DocumentCornersNorm
import com.scanvl.app.camera.DocumentCropper
import com.scanvl.app.data.CameraScanTab
import com.scanvl.app.data.CameraSession
import com.scanvl.app.data.CapturedPhoto
import com.scanvl.app.data.DocumentFilter
import com.scanvl.app.data.DocumentStore
import com.scanvl.app.data.ExportQuality
import com.scanvl.app.data.QuickSendAction
import com.scanvl.app.data.ScanDoc
import com.scanvl.app.data.ScanPage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Toàn bộ thao tác dữ liệu & xử lý ảnh nền chạy ngoài UI thread -> UI không bao giờ bị chặn.
 * Quản lý cả phiên Camera ([cameraSession], [sessionPhotos]) để sống sót 100% qua xoay màn hình,
 * dùng hàng đợi tuần tự (1 ảnh/lần) chống OOM khi chụp liên thanh và đồng bộ job chống race condition.
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {

    val store = DocumentStore(app)

    var docs by mutableStateOf<List<ScanDoc>>(emptyList())
        private set
    var loaded by mutableStateOf(false)
        private set
    /** Tài liệu đang mở trong màn hình Xem/Sửa (null = màn hình chính). */
    var openDocId by mutableStateOf<String?>(null)
        private set
    /** Thông báo tiến trình ngắn (null = rảnh). */
    var busy by mutableStateOf<String?>(null)
        private set

    var searchQuery by mutableStateOf("")
    var exportQuality by mutableStateOf(store.exportQuality)
        private set
    var autoLaunchCamera by mutableStateOf(store.autoLaunchCamera)
        private set

    // Cài đặt Camera dùng chung 1 nguồn duy nhất từ store (không tạo DocumentStore thứ 2)
    var isShutterSoundEnabled by mutableStateOf(store.isShutterSoundEnabled)
        private set
    var isAutoCropEnabled by mutableStateOf(store.isAutoCropEnabled)
        private set
    var isAutoSnapLevelEnabled by mutableStateOf(store.isAutoSnapLevelEnabled)
        private set
    var showLevelIndicator by mutableStateOf(store.showLevelIndicator)
        private set
    var defaultFilter by mutableStateOf(store.defaultFilter)
        private set

    // Phiên Camera sống qua config change (xoay màn hình, chia đôi màn hình)
    var cameraSession by mutableStateOf(
        if (store.autoLaunchCamera) CameraSession(CameraScanTab.BATCH, null) else null
    )
        private set
    val sessionPhotos = mutableStateListOf<CapturedPhoto>()
    var quickSendPhotoId by mutableStateOf<String?>(null)

    /** Hàng đợi xử lý ảnh tuần tự: chỉ giải mã tối đa 1 ảnh/lần -> chống OOM tuyệt đối khi chụp liên thanh. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val photoProcessDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val activePhotoJobs = ConcurrentHashMap<String, Job>()

    /** Scope riêng để flush lưu đĩa ở onStop/onCleared mà không bị hủy giữa chừng và không chặn Main Thread. */
    private val ioPersistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Lịch sử Undo/Redo cho tài liệu đang mở
    private val undoStack = mutableStateListOf<ScanDoc>()
    private val redoStack = mutableStateListOf<ScanDoc>()
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    private var saveJob: Job? = null
    @Volatile
    private var hasUnsavedChanges = false

    init {
        val startedAt = System.currentTimeMillis()
        viewModelScope.launch {
            docs = store.load()
            loaded = true
            store.sweepOrphans(docs, startedAt)
        }
    }

    fun selectDoc(id: String?) {
        if (openDocId != id) {
            undoStack.clear()
            redoStack.clear()
            openDocId = id
        }
    }

    fun doc(id: String?): ScanDoc? = id?.let { key -> docs.firstOrNull { it.id == key } }

    fun updateQuality(quality: ExportQuality) {
        exportQuality = quality
        store.exportQuality = quality
    }

    fun toggleAutoLaunchCamera() {
        val next = !autoLaunchCamera
        autoLaunchCamera = next
        store.autoLaunchCamera = next
    }

    fun toggleShutterSound(): Boolean {
        val next = !isShutterSoundEnabled
        isShutterSoundEnabled = next
        store.isShutterSoundEnabled = next
        return next
    }

    fun toggleAutoCrop(): Boolean {
        val next = !isAutoCropEnabled
        isAutoCropEnabled = next
        store.isAutoCropEnabled = next
        return next
    }

    fun toggleAutoSnapLevel(): Boolean {
        val next = !isAutoSnapLevelEnabled
        isAutoSnapLevelEnabled = next
        store.isAutoSnapLevelEnabled = next
        return next
    }

    fun toggleShowLevelIndicator(): Boolean {
        val next = !showLevelIndicator
        showLevelIndicator = next
        store.showLevelIndicator = next
        return next
    }

    fun cycleDefaultFilter(): DocumentFilter {
        val next = when (defaultFilter) {
            DocumentFilter.DOCUMENT -> DocumentFilter.GRAYSCALE
            DocumentFilter.GRAYSCALE -> DocumentFilter.BW
            DocumentFilter.BW -> DocumentFilter.ORIGINAL
            DocumentFilter.ORIGINAL -> DocumentFilter.DOCUMENT
        }
        defaultFilter = next
        store.defaultFilter = next
        return next
    }

    // ------------------------------------------------------------------
    // Quản lý phiên Camera (sống qua xoay màn hình, chống OOM & Race Condition)
    // ------------------------------------------------------------------
    fun openCamera(tab: CameraScanTab, targetDocId: String? = null) {
        cancelAllPhotoJobs()
        sessionPhotos.clear()
        quickSendPhotoId = null
        cameraSession = CameraSession(tab, targetDocId)
    }

    fun updateCameraTab(tab: CameraScanTab) {
        cameraSession = cameraSession?.copy(tab = tab)
    }

    fun closeCameraAndDiscard() {
        cancelAllPhotoJobs()
        val toDelete = sessionPhotos.toList()
        sessionPhotos.clear()
        quickSendPhotoId = null
        cameraSession = null
        ioPersistScope.launch {
            toDelete.forEach { photo ->
                photo.file.delete()
                if (photo.rawFile.absolutePath != photo.file.absolutePath) {
                    photo.rawFile.delete()
                }
            }
            store.cleanSessionCache()
        }
    }

    /**
     * Gọi ngay khi CameraX ghi xong file ảnh thô.
     * Thêm vào danh sách tức thì (UI phản hồi < 10ms) rồi đẩy việc làm phẳng 3D + lọc màu vào hàng đợi tuần tự.
     */
    fun enqueueCapturedPhoto(
        rawFile: File,
        openQuickSend: Boolean,
        lockedLiveCorners: DocumentCornersNorm? = null
    ) {
        val autoCrop = isAutoCropEnabled
        val filter = defaultFilter
        val needsProcessing = autoCrop || filter != DocumentFilter.ORIGINAL
        val photo = CapturedPhoto(
            rawFile = rawFile,
            file = rawFile,
            filter = filter,
            corners = lockedLiveCorners?.takeIf { it.isDetected },
            isCropped = false,
            confidence = lockedLiveCorners?.confidence ?: 0f,
            manualAdjusted = false,
            revision = 0,
            isProcessing = needsProcessing
        )
        sessionPhotos.add(photo)
        if (openQuickSend) {
            quickSendPhotoId = photo.id
        }

        if (needsProcessing) {
            schedulePhotoRender(
                photoId = photo.id,
                autoCrop = autoCrop,
                filter = filter,
                manualCorners = null,
                lockedLiveCorners = lockedLiveCorners
            )
        }
    }

    fun rotateSessionPhoto(index: Int) {
        val cur = sessionPhotos.getOrNull(index) ?: return
        sessionPhotos[index] = cur.copy(rotation = (cur.rotation + 90) % 360)
    }

    /**
     * Áp dụng 4 góc người dùng đã chỉnh thủ công (từ ManualCropDialog với kính lúp 2.5x).
     */
    fun updateSessionManualCorners(index: Int, corners: DocumentCornersNorm) {
        val cur = sessionPhotos.getOrNull(index) ?: return
        val isFull = corners.isFullFrame()
        sessionPhotos[index] = cur.copy(
            corners = if (isFull) null else corners,
            manualAdjusted = true,
            isProcessing = true
        )
        schedulePhotoRender(
            photoId = cur.id,
            autoCrop = false,
            filter = cur.filter,
            manualCorners = corners,
            lockedLiveCorners = null
        )
    }

    /**
     * Khôi phục trang về ảnh gốc hoàn toàn (bỏ cắt + bỏ bộ lọc) trong 1 chạm.
     */
    fun restoreSessionOriginal(index: Int) {
        val cur = sessionPhotos.getOrNull(index) ?: return
        activePhotoJobs.remove(cur.id)?.cancel()
        sessionPhotos[index] = cur.copy(
            file = cur.rawFile,
            filter = DocumentFilter.ORIGINAL,
            corners = null,
            isCropped = false,
            manualAdjusted = true,
            revision = cur.revision + 1,
            isProcessing = false
        )
    }

    fun applySessionFilter(index: Int, filter: DocumentFilter) {
        val cur = sessionPhotos.getOrNull(index) ?: return
        if (cur.filter == filter && !cur.isProcessing) return
        sessionPhotos[index] = cur.copy(filter = filter, isProcessing = true)
        // Luôn render không phá hủy từ rawFile và GIỮ NGUYÊN 4 góc đã chốt (không phải detect lại!)
        val keepCorners = if (cur.isCropped && cur.corners != null) cur.corners else DocumentCornersNorm.fullFrame()
        schedulePhotoRender(
            photoId = cur.id,
            autoCrop = false,
            filter = filter,
            manualCorners = keepCorners,
            lockedLiveCorners = null
        )
    }

    fun deleteSessionPhoto(index: Int) {
        val removed = sessionPhotos.getOrNull(index) ?: return
        activePhotoJobs.remove(removed.id)?.cancel()
        sessionPhotos.removeAt(index)
        if (quickSendPhotoId == removed.id) {
            quickSendPhotoId = null
        }
        ioPersistScope.launch {
            removed.file.delete()
            if (removed.rawFile.absolutePath != removed.file.absolutePath) {
                removed.rawFile.delete()
            }
        }
    }

    fun deleteSessionPhotoById(photoId: String) {
        val idx = sessionPhotos.indexOfFirst { it.id == photoId }
        if (idx >= 0) deleteSessionPhoto(idx)
    }

    private fun schedulePhotoRender(
        photoId: String,
        autoCrop: Boolean,
        filter: DocumentFilter,
        manualCorners: DocumentCornersNorm?,
        lockedLiveCorners: DocumentCornersNorm?,
        onDone: ((Boolean) -> Unit)? = null
    ) {
        activePhotoJobs.remove(photoId)?.cancel()
        val job = viewModelScope.launch(photoProcessDispatcher) {
            val snapshot = withContext(Dispatchers.Main) {
                sessionPhotos.firstOrNull { it.id == photoId }
            } ?: return@launch

            val outFile = File(snapshot.rawFile.parentFile, snapshot.rawFile.nameWithoutExtension + "_out.jpg")
            val result = DocumentCropper.renderFromRaw(
                rawFile = snapshot.rawFile,
                outFile = outFile,
                autoCrop = autoCrop,
                filter = filter,
                manualCorners = manualCorners,
                lockedLiveCorners = lockedLiveCorners
            )

            withContext(Dispatchers.Main) {
                val idx = sessionPhotos.indexOfFirst { it.id == photoId }
                if (idx >= 0) {
                    val latest = sessionPhotos[idx]
                    sessionPhotos[idx] = if (result != null) {
                        latest.copy(
                            file = result.outputFile,
                            corners = result.resolvedCorners,
                            isCropped = result.wasCropped,
                            confidence = result.confidence,
                            revision = latest.revision + 1,
                            isProcessing = false
                        )
                    } else {
                        latest.copy(isProcessing = false)
                    }
                }
                onDone?.invoke(result?.wasCropped == true)
            }
        }
        activePhotoJobs[photoId] = job
        job.invokeOnCompletion { activePhotoJobs.remove(photoId, job) }
    }

    /**
     * Hoàn tất phiên Camera an toàn:
     * Đợi toàn bộ job cắt/lọc còn đang chạy kết thúc (triệt tiêu 100% race condition)
     * rồi mới lưu vào tài liệu & kích hoạt Gửi PDF / Gửi Ảnh nếu được yêu cầu.
     */
    fun finishCameraSession(
        action: QuickSendAction = QuickSendAction.NONE,
        onlyPhotoId: String? = null,
        onComplete: ((String, QuickSendAction) -> Unit)? = null
    ) {
        val targetDocId = cameraSession?.targetDocId
        val targetIds = if (onlyPhotoId != null) setOf(onlyPhotoId) else sessionPhotos.map { it.id }.toSet()
        if (targetIds.isEmpty()) {
            closeCameraAndDiscard()
            return
        }

        // Đóng màn hình camera ngay để cảm giác phản hồi tức thì, hiển thị BusyBar nếu job nền còn vài chục ms
        quickSendPhotoId = null
        cameraSession = null

        viewModelScope.launch {
            busy = "Đang hoàn tất ${targetIds.size} trang…"
            // Chờ tất cả job xử lý ảnh liên quan hoàn tất trước khi di chuyển file (0% race condition)
            val pendingJobs = targetIds.mapNotNull { activePhotoJobs[it] }
            pendingJobs.forEach { it.join() }

            val photosToImport = sessionPhotos.filter { it.id in targetIds }
            val photosToDiscard = sessionPhotos.filterNot { it.id in targetIds }
            sessionPhotos.clear()

            if (photosToImport.isNotEmpty()) {
                val existing = doc(targetDocId)
                val docId = existing?.id ?: UUID.randomUUID().toString()
                val pages = store.importCapturedPhotos(docId, photosToImport)
                if (pages.isNotEmpty()) {
                    if (existing != null) {
                        editDoc(docId) { it.copy(pages = it.pages + pages) }
                    } else {
                        val title = "Scan " + SimpleDateFormat("dd-MM HH'h'mm", Locale.getDefault()).format(Date())
                        docs = listOf(ScanDoc(docId, title, System.currentTimeMillis(), pages)) + docs
                        persist(immediate = true)
                    }
                    selectDoc(docId)
                    busy = null
                    onComplete?.invoke(docId, action)
                } else {
                    busy = null
                }
            } else {
                busy = null
            }

            // Dọn các ảnh còn thừa không được chọn
            if (photosToDiscard.isNotEmpty()) {
                ioPersistScope.launch {
                    photosToDiscard.forEach { p ->
                        p.file.delete()
                        if (p.rawFile.absolutePath != p.file.absolutePath) p.rawFile.delete()
                    }
                }
            }
        }
    }

    private fun cancelAllPhotoJobs() {
        activePhotoJobs.values.forEach { it.cancel() }
        activePhotoJobs.clear()
    }

    // ------------------------------------------------------------------
    // Sửa tài liệu (tự động đẩy vào lịch sử Undo/Redo)
    // ------------------------------------------------------------------
    fun rename(docId: String, title: String) {
        val clean = title.trim()
        if (clean.isEmpty()) return
        editDoc(docId) { it.copy(title = clean) }
    }

    fun rotatePage(docId: String, pageId: String) = editDoc(docId) { doc ->
        doc.copy(pages = doc.pages.map { if (it.id == pageId) it.copy(rotation = (it.rotation + 90) % 360) else it })
    }

    fun movePage(docId: String, from: Int, to: Int) = editDoc(docId, debounceMs = 400, recordUndo = false) { doc ->
        if (from !in doc.pages.indices || to !in doc.pages.indices || from == to) doc
        else doc.copy(pages = doc.pages.toMutableList().apply { add(to, removeAt(from)) })
    }

    fun deletePage(docId: String, pageId: String): Pair<Int, ScanPage>? {
        val d = doc(docId) ?: return null
        val index = d.pages.indexOfFirst { it.id == pageId }
        if (index < 0) return null
        val page = d.pages[index]
        editDoc(docId) { it.copy(pages = it.pages.filterNot { p -> p.id == pageId }) }
        return index to page
    }

    fun restorePage(docId: String, index: Int, page: ScanPage) = editDoc(docId, recordUndo = false) { d ->
        if (d.pages.any { it.id == page.id }) d
        else d.copy(pages = d.pages.toMutableList().apply { add(index.coerceIn(0, size), page) })
    }

    fun undo() {
        val id = openDocId ?: return
        val current = doc(id) ?: return
        val prev = undoStack.removeLastOrNull() ?: return
        redoStack.add(current)
        replaceDoc(id, prev)
    }

    fun redo() {
        val id = openDocId ?: return
        val current = doc(id) ?: return
        val next = redoStack.removeLastOrNull() ?: return
        undoStack.add(current)
        replaceDoc(id, next)
    }

    // ------------------------------------------------------------------
    // Thùng rác 30 ngày
    // ------------------------------------------------------------------
    fun moveToTrash(docId: String): ScanDoc? {
        val target = doc(docId) ?: return null
        val now = System.currentTimeMillis()
        docs = docs.map { if (it.id == docId) it.copy(deletedAt = now) else it }
        if (openDocId == docId) selectDoc(null)
        persist(immediate = true)
        return target
    }

    fun restoreFromTrash(docId: String) {
        docs = docs.map { if (it.id == docId) it.copy(deletedAt = null) else it }
        persist(immediate = true)
    }

    fun deletePermanently(docId: String) {
        docs = docs.filterNot { it.id == docId }
        if (openDocId == docId) selectDoc(null)
        persist(immediate = true)
        viewModelScope.launch { store.deleteDocFiles(docId) }
    }

    fun emptyTrash() {
        val trashedIds = docs.filter { it.isInTrash }.map { it.id }
        if (trashedIds.isEmpty()) return
        docs = docs.filterNot { it.isInTrash }
        persist(immediate = true)
        viewModelScope.launch { trashedIds.forEach { store.deleteDocFiles(it) } }
    }

    // ------------------------------------------------------------------
    // Xuất file để gửi (chạy nền, áp dụng mức nén đã chọn)
    // ------------------------------------------------------------------
    fun exportPdf(docId: String, onReady: (File) -> Unit) {
        val d = doc(docId) ?: return
        if (d.pages.isEmpty()) return
        val q = exportQuality
        viewModelScope.launch {
            busy = "Đang tạo PDF (${q.label})…"
            val file = store.exportPdf(d, q)
            busy = null
            if (file != null) onReady(file)
        }
    }

    fun exportImages(docId: String, onReady: (List<File>) -> Unit) {
        val d = doc(docId) ?: return
        if (d.pages.isEmpty()) return
        val q = exportQuality
        viewModelScope.launch {
            busy = "Đang chuẩn bị ảnh (${q.label})…"
            val files = store.exportImages(d, q)
            busy = null
            if (files.isNotEmpty()) onReady(files)
        }
    }

    // ------------------------------------------------------------------
    private fun editDoc(
        docId: String,
        debounceMs: Long = 150,
        recordUndo: Boolean = true,
        transform: (ScanDoc) -> ScanDoc
    ) {
        val before = doc(docId) ?: return
        val after = transform(before)
        if (after == before) return
        if (recordUndo && openDocId == docId) {
            undoStack.add(before)
            if (undoStack.size > 25) undoStack.removeAt(0)
            redoStack.clear()
        }
        docs = docs.map { if (it.id == docId) after else it }
        persist(debounceMs = debounceMs)
    }

    private fun replaceDoc(docId: String, target: ScanDoc) {
        docs = docs.map { if (it.id == docId) target else it }
        persist(debounceMs = 150)
    }

    private fun persist(immediate: Boolean = false, debounceMs: Long = 150) {
        hasUnsavedChanges = true
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            if (!immediate) delay(debounceMs)
            val snapshot = docs
            withContext(Dispatchers.IO) {
                store.save(snapshot)
                hasUnsavedChanges = false
            }
        }
    }

    /** Flush bất đồng bộ trên luồng IO khi onStop, tuyệt đối không chặn Main Thread. */
    fun flushPendingSave() {
        if (!loaded || !hasUnsavedChanges) return
        saveJob?.cancel()
        val snapshot = docs
        hasUnsavedChanges = false
        ioPersistScope.launch { store.save(snapshot) }
    }

    override fun onCleared() {
        flushPendingSave()
        cancelAllPhotoJobs()
        super.onCleared()
    }
}
