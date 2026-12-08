package com.scanvl.app

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.scanvl.app.camera.BookPageSplitter
import com.scanvl.app.camera.DocumentCornersNorm
import com.scanvl.app.camera.DocumentCropper
import com.scanvl.app.camera.DocumentOrientationDetector
import com.scanvl.app.camera.IdCardComposer
import com.scanvl.app.camera.NormPoint
import com.scanvl.app.camera.PageAnnotationRenderer
import com.scanvl.app.data.CameraResolutionMode
import com.scanvl.app.data.CameraScanTab
import com.scanvl.app.data.CameraSession
import com.scanvl.app.data.CapturedPhoto
import com.scanvl.app.data.DocFolder
import com.scanvl.app.data.DocNameTemplate
import com.scanvl.app.data.DocSortMode
import com.scanvl.app.data.DocumentFilter
import com.scanvl.app.data.DocumentStore
import com.scanvl.app.data.ExportQuality
import com.scanvl.app.data.ImageAdjustments
import com.scanvl.app.data.MarkupStroke
import com.scanvl.app.data.PdfExportOptions
import com.scanvl.app.data.PdfOrientation
import com.scanvl.app.data.PdfPageSize
import com.scanvl.app.data.QuickSendAction
import com.scanvl.app.data.SavedSignature
import com.scanvl.app.data.ScanDoc
import com.scanvl.app.data.ScanPage
import com.scanvl.app.data.SignaturePlacement
import com.scanvl.app.data.WatermarkSpec
import com.scanvl.app.nativecore.ScanVlNative
import com.scanvl.app.ocr.DocumentOcrEngine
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
 * Toàn bộ thao tác dữ liệu, nạp mô hình Neural nền & xử lý ảnh chạy ngoài UI thread -> UI không bao giờ bị chặn.
 * Hỗ trợ:
 * - Lazy-load mô hình Neural DocAligner ở luồng IO (0ms chặn khởi động / mở Camera).
 * - Nhập ảnh từ Android Photo Picker (không cần xin quyền bộ nhớ) từ cả Home và Camera.
 * - Sửa KHÔNG PHÁ HỦY sau khi lưu trong EditorScreen (Chỉnh 4 góc, đổi 4 bộ lọc, Làm phẳng trang cong,
 *   Áp bộ lọc cho tất cả trang, Chụp lại 1 trang thay thế tại chỗ, Tự xoay hướng chữ).
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {

    val store = DocumentStore(app)

    var docs by mutableStateOf<List<ScanDoc>>(emptyList())
        private set
    var folders by mutableStateOf<List<DocFolder>>(emptyList())
        private set
    var signatures by mutableStateOf<List<SavedSignature>>(emptyList())
        private set
    var selectedFolderId by mutableStateOf<String?>(null)
    var sortMode by mutableStateOf(DocSortMode.NEWEST)
    var loaded by mutableStateOf(false)
        private set
    var openDocId by mutableStateOf<String?>(null)
        private set
    var busy by mutableStateOf<String?>(null)
        private set

    var searchQuery by mutableStateOf("")
    var exportQuality by mutableStateOf(store.exportQuality)
        private set
    var pdfPageSize by mutableStateOf(store.pdfPageSize)
        private set
    var pdfOrientation by mutableStateOf(store.pdfOrientation)
        private set
    var pdfAddMargin by mutableStateOf(store.pdfAddMargin)
        private set
    var pdfShowPageNumbers by mutableStateOf(store.pdfShowPageNumbers)
        private set
    var docNameTemplate by mutableStateOf(store.docNameTemplate)
        private set
    var autoLaunchCamera by mutableStateOf(store.autoLaunchCamera)
        private set

    var isShutterSoundEnabled by mutableStateOf(store.isShutterSoundEnabled)
        private set
    var isAutoCropEnabled by mutableStateOf(store.isAutoCropEnabled)
        private set
    var isAutoSnapLevelEnabled by mutableStateOf(store.isAutoSnapLevelEnabled)
        private set
    var showLevelIndicator by mutableStateOf(store.showLevelIndicator)
        private set
    var showCameraGrid by mutableStateOf(store.showCameraGrid)
        private set
    var isAutoRotateEnabled by mutableStateOf(store.isAutoRotateEnabled)
        private set
    var defaultFilter by mutableStateOf(store.defaultFilter)
        private set
    var cameraResolutionMode by mutableStateOf(store.cameraResolutionMode)
        private set

    var cameraSession by mutableStateOf(
        if (store.autoLaunchCamera) CameraSession(CameraScanTab.BATCH, null) else null
    )
        private set
    val sessionPhotos = mutableStateListOf<CapturedPhoto>()
    var quickSendPhotoId by mutableStateOf<String?>(null)
    var idCardFrontRaw by mutableStateOf<File?>(null)
        private set

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val photoProcessDispatcher = Dispatchers.Default.limitedParallelism(1)
    private val activePhotoJobs = ConcurrentHashMap<String, Job>()
    private val ioPersistScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val undoStack = mutableStateListOf<ScanDoc>()
    private val redoStack = mutableStateListOf<ScanDoc>()
    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()

    private var saveJob: Job? = null
    @Volatile
    private var hasUnsavedChanges = false

    init {
        val startedAt = System.currentTimeMillis()
        // U1: Nạp sẵn mô hình Neural DocAligner trên luồng IO (không chặn khởi động hay Camera)
        viewModelScope.launch(Dispatchers.IO) {
            ScanVlNative.ensureModelLoaded(app)
        }
        viewModelScope.launch {
            docs = store.load()
            folders = store.loadFolders()
            signatures = store.loadSignatures()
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

    fun updatePdfPageSize(size: PdfPageSize) {
        pdfPageSize = size
        store.pdfPageSize = size
    }

    fun updatePdfOrientation(orient: PdfOrientation) {
        pdfOrientation = orient
        store.pdfOrientation = orient
    }

    fun togglePdfAddMargin() {
        val next = !pdfAddMargin
        pdfAddMargin = next
        store.pdfAddMargin = next
    }

    fun togglePdfPageNumbers() {
        val next = !pdfShowPageNumbers
        pdfShowPageNumbers = next
        store.pdfShowPageNumbers = next
    }

    fun updateDocNameTemplate(template: DocNameTemplate) {
        docNameTemplate = template
        store.docNameTemplate = template
    }

    fun generateDefaultDocTitle(timestampMs: Long = System.currentTimeMillis()): String =
        docNameTemplate.format(timestampMs)

    /** Đóng bảng gửi nhanh và chuyển sang chế độ chụp liên tục để quét thêm trang ngay lập tức. */
    fun continueScanningInSession() {
        quickSendPhotoId = null
        val cur = cameraSession
        if (cur != null && cur.tab == CameraScanTab.SINGLE && cur.retakePageId == null) {
            cameraSession = cur.copy(tab = CameraScanTab.BATCH)
        }
    }

    fun currentPdfOptions(password: String = "", embedOcr: Boolean = true): PdfExportOptions = PdfExportOptions(
        pageSize = pdfPageSize,
        orientation = pdfOrientation,
        marginPt = if (pdfAddMargin) 18f else 0f,
        showPageNumbers = pdfShowPageNumbers,
        password = password,
        embedOcrText = embedOcr
    )

    fun toggleShowCameraGrid(): Boolean {
        val next = !showCameraGrid
        showCameraGrid = next
        store.showCameraGrid = next
        return next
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

    fun toggleAutoRotate(): Boolean {
        val next = !isAutoRotateEnabled
        isAutoRotateEnabled = next
        store.isAutoRotateEnabled = next
        return next
    }

    fun cycleDefaultFilter(): DocumentFilter {
        val all = DocumentFilter.entries
        val next = all[(all.indexOf(defaultFilter) + 1) % all.size]
        defaultFilter = next
        store.defaultFilter = next
        return next
    }

    fun updateCameraResolutionMode(mode: CameraResolutionMode) {
        cameraResolutionMode = mode
        store.cameraResolutionMode = mode
    }

    fun cycleCameraResolutionMode(): CameraResolutionMode {
        val all = CameraResolutionMode.entries
        val next = all[(all.indexOf(cameraResolutionMode) + 1) % all.size]
        cameraResolutionMode = next
        store.cameraResolutionMode = next
        return next
    }

    fun openCamera(tab: CameraScanTab, targetDocId: String? = null) {
        cancelAllPhotoJobs()
        sessionPhotos.clear()
        quickSendPhotoId = null
        idCardFrontRaw?.delete()
        idCardFrontRaw = null
        cameraSession = CameraSession(tab, targetDocId, retakePageId = null)
    }

    /** U6: Mở Camera ở chế độ Chụp đơn để chụp đè thay thế đúng 1 trang trong tài liệu. */
    fun openCameraForRetake(docId: String, pageId: String) {
        cancelAllPhotoJobs()
        sessionPhotos.clear()
        quickSendPhotoId = null
        idCardFrontRaw?.delete()
        idCardFrontRaw = null
        cameraSession = CameraSession(CameraScanTab.SINGLE, targetDocId = docId, retakePageId = pageId)
    }

    fun updateCameraTab(tab: CameraScanTab) {
        if (tab != CameraScanTab.ID_CARD) {
            idCardFrontRaw?.delete()
            idCardFrontRaw = null
        }
        cameraSession = cameraSession?.copy(tab = tab)
    }

    fun clearIdCardFront() {
        idCardFrontRaw?.delete()
        idCardFrontRaw = null
    }

    fun closeCameraAndDiscard() {
        cancelAllPhotoJobs()
        val toDelete = sessionPhotos.toList()
        sessionPhotos.clear()
        quickSendPhotoId = null
        idCardFrontRaw?.delete()
        idCardFrontRaw = null
        cameraSession = null
        ioPersistScope.launch {
            toDelete.forEach { cleanupTempPhoto(it) }
            store.cleanSessionCache()
        }
    }

    /**
     * Chế độ CCCD/Thẻ 2 mặt:
     * - Lần chụp 1: lưu tạm Mặt trước -> tự chuyển nhắc chụp Mặt sau.
     * - Lần chụp 2: tự cắt phẳng 2 mặt + ghép căn giữa chuẩn tỉ lệ thực lên 1 trang A4 -> mở Xem nhanh gửi ngay!
     */
    fun enqueueIdCardShot(rawFile: File) {
        val front = idCardFrontRaw
        if (front == null || !front.exists()) {
            idCardFrontRaw = rawFile
            return
        }
        idCardFrontRaw = null
        val outFile = File(rawFile.parentFile, "IDCARD_${System.currentTimeMillis()}_a4.jpg")
        val placeholder = CapturedPhoto(
            rawFile = outFile,
            file = outFile,
            filter = DocumentFilter.LIGHTEN,
            isCropped = true,
            isProcessing = true
        )
        sessionPhotos.add(placeholder)
        quickSendPhotoId = placeholder.id

        viewModelScope.launch(photoProcessDispatcher) {
            val ok = IdCardComposer.composeTwoSidesOnA4(
                frontRaw = front,
                backRaw = rawFile,
                outFile = outFile,
                filter = DocumentFilter.LIGHTEN
            )
            front.delete()
            rawFile.delete()
            withContext(Dispatchers.Main) {
                val idx = sessionPhotos.indexOfFirst { it.id == placeholder.id }
                if (idx >= 0) {
                    if (ok) {
                        val cur = sessionPhotos[idx]
                        sessionPhotos[idx] = cur.copy(
                            rawFile = outFile,
                            file = outFile,
                            revision = cur.revision + 1,
                            isProcessing = false
                        )
                    } else {
                        sessionPhotos.removeAt(idx)
                        if (quickSendPhotoId == placeholder.id) quickSendPhotoId = null
                    }
                }
            }
        }
    }

    /**
     * Chế độ Sách 2 trang (Book Mode): chụp 1 phát tách thành 2 trang Trái/Phải + tự làm phẳng cong Coons + khử bóng gáy!
     */
    fun enqueueBookSpreadShot(spreadRaw: File) {
        val filter = defaultFilter
        viewModelScope.launch {
            busy = "Đang tách & làm phẳng 2 trang sách…"
            val split = withContext(photoProcessDispatcher) {
                BookPageSplitter.splitAndProcessBookSpread(
                    spreadFile = spreadRaw,
                    cacheDir = store.sessionCacheDir(),
                    filter = filter
                )
            }
            spreadRaw.delete()
            if (split != null) {
                sessionPhotos.add(
                    CapturedPhoto(
                        rawFile = split.leftRaw,
                        file = split.leftOut,
                        filter = filter,
                        isCropped = true,
                        dewarpCurved = true,
                        confidence = 0.95f,
                        revision = 1,
                        isProcessing = false
                    )
                )
                sessionPhotos.add(
                    CapturedPhoto(
                        rawFile = split.rightRaw,
                        file = split.rightOut,
                        filter = filter,
                        isCropped = true,
                        dewarpCurved = true,
                        confidence = 0.95f,
                        revision = 1,
                        isProcessing = false
                    )
                )
            }
            busy = null
        }
    }

    private fun cleanupTempPhoto(photo: CapturedPhoto) {
        photo.file.delete()
        if (photo.rawFile.absolutePath != photo.file.absolutePath) photo.rawFile.delete()
        photo.trimmedFile?.delete()
    }

    fun enqueueCapturedPhoto(
        rawFile: File,
        openQuickSend: Boolean,
        lockedLiveCorners: DocumentCornersNorm? = null
    ) {
        val autoCrop = isAutoCropEnabled
        val filter = defaultFilter
        val needsProcessing = autoCrop || filter != DocumentFilter.ORIGINAL
        val trimFile = File(rawFile.parentFile, rawFile.nameWithoutExtension + "_trim.jpg")
        val photo = CapturedPhoto(
            rawFile = rawFile,
            file = rawFile,
            trimmedFile = trimFile,
            filter = filter,
            corners = lockedLiveCorners?.takeIf { it.isDetected },
            isCropped = false,
            dewarpCurved = false,
            confidence = lockedLiveCorners?.confidence ?: 0f,
            manualAdjusted = false,
            revision = 0,
            isProcessing = needsProcessing
        )
        sessionPhotos.add(photo)
        if (openQuickSend && cameraSession?.retakePageId == null) {
            quickSendPhotoId = photo.id
        }

        if (needsProcessing) {
            schedulePhotoRender(
                photoId = photo.id,
                autoCrop = autoCrop,
                filter = filter,
                manualCorners = null,
                lockedLiveCorners = lockedLiveCorners,
                dewarpCurved = false,
                reuseTrimmed = false,
                detectOrientation = isAutoRotateEnabled
            )
        }
    }

    /**
     * U3: Nhập ảnh từ Android Photo Picker vào phiên Camera đang mở (hoặc trực tiếp tạo/thêm vào tài liệu từ Home/Editor).
     */
    fun importGalleryToSession(uris: List<Uri>, onImportedCount: ((Int) -> Unit)? = null) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            busy = "Đang nhập ${uris.size} ảnh…"
            val files = store.copyUrisToSession(uris)
            busy = null
            files.forEach { file ->
                enqueueCapturedPhoto(rawFile = file, openQuickSend = false, lockedLiveCorners = null)
            }
            onImportedCount?.invoke(files.size)
        }
    }

    /**
     * U3: Nhập ảnh trực tiếp từ màn hình Home hoặc Editor -> tự động nhận diện Neural + làm phẳng + khử bóng -> mở tài liệu!
     */
    fun importGalleryToDoc(uris: List<Uri>, targetDocId: String? = null) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            busy = "Đang xử lý ${uris.size} ảnh từ thư viện…"
            val rawFiles = store.copyUrisToSession(uris)
            if (rawFiles.isEmpty()) {
                busy = null
                return@launch
            }

            // Đảm bảo mô hình Neural đã sẵn sàng trước khi xử lý ảnh nhập
            withContext(Dispatchers.IO) {
                ScanVlNative.ensureModelLoaded(getApplication())
            }

            val autoCrop = isAutoCropEnabled
            val filter = defaultFilter
            val autoRot = isAutoRotateEnabled

            val processedPhotos = withContext(photoProcessDispatcher) {
                rawFiles.map { rawFile ->
                    val outFile = File(rawFile.parentFile, rawFile.nameWithoutExtension + "_out.jpg")
                    val trimFile = File(rawFile.parentFile, rawFile.nameWithoutExtension + "_trim.jpg")
                    val res = DocumentCropper.renderFromRaw(
                        rawFile = rawFile,
                        outFile = outFile,
                        autoCrop = autoCrop,
                        filter = filter,
                        trimmedFile = trimFile,
                        detectOrientation = autoRot
                    )
                    CapturedPhoto(
                        rawFile = rawFile,
                        file = res?.outputFile ?: rawFile,
                        trimmedFile = trimFile,
                        rotation = res?.suggestedRotationDeg ?: 0,
                        filter = filter,
                        corners = res?.resolvedCorners,
                        isCropped = res?.wasCropped == true,
                        confidence = res?.confidence ?: 0f,
                        isProcessing = false
                    )
                }
            }

            val existing = doc(targetDocId)
            val docId = existing?.id ?: UUID.randomUUID().toString()
            val pages = store.importCapturedPhotos(docId, processedPhotos)
            if (pages.isNotEmpty()) {
                if (existing != null) {
                    editDoc(docId) { it.copy(pages = it.pages + pages) }
                } else {
                    val title = generateDefaultDocTitle()
                    docs = listOf(ScanDoc(docId, title, System.currentTimeMillis(), pages, folderId = selectedFolderId)) + docs
                    persist(immediate = true)
                }
                selectDoc(docId)
            }
            busy = null
        }
    }

    fun rotateSessionPhoto(index: Int) {
        val cur = sessionPhotos.getOrNull(index) ?: return
        sessionPhotos[index] = cur.copy(rotation = (cur.rotation + 90) % 360)
    }

    fun autoOrientSessionPhoto(index: Int, onResult: ((Int) -> Unit)? = null) {
        val cur = sessionPhotos.getOrNull(index) ?: return
        viewModelScope.launch(photoProcessDispatcher) {
            val (bmp, _) = DocumentCropper.decodeBoundedBitmap(cur.file, maxEdge = 480)
            val delta = if (bmp != null) {
                try {
                    val r = DocumentOrientationDetector.detectBitmap(bmp)
                    if (r.confidence >= 0.45f) r.suggestedRotationDeg else 0
                } finally {
                    bmp.recycle()
                }
            } else 0
            withContext(Dispatchers.Main) {
                if (delta != 0) {
                    val latestIdx = sessionPhotos.indexOfFirst { it.id == cur.id }
                    if (latestIdx >= 0) {
                        val latest = sessionPhotos[latestIdx]
                        sessionPhotos[latestIdx] = latest.copy(rotation = (latest.rotation + delta) % 360)
                    }
                }
                onResult?.invoke(delta)
            }
        }
    }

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
            lockedLiveCorners = null,
            dewarpCurved = cur.dewarpCurved && !isFull,
            reuseTrimmed = false
        )
    }

    /** U8: Bật/tắt chế độ Làm phẳng trang sách cong (Coons Mesh 16×16) cho trang trong phiên chụp. */
    fun toggleSessionCurvedDewarp(index: Int) {
        val cur = sessionPhotos.getOrNull(index) ?: return
        val nextCurved = !cur.dewarpCurved
        val keepCorners = if (cur.isCropped && cur.corners != null) cur.corners else null
        sessionPhotos[index] = cur.copy(dewarpCurved = nextCurved, isProcessing = true)
        schedulePhotoRender(
            photoId = cur.id,
            autoCrop = (keepCorners == null),
            filter = cur.filter,
            manualCorners = keepCorners,
            lockedLiveCorners = null,
            dewarpCurved = nextCurved,
            reuseTrimmed = false
        )
    }

    fun restoreSessionOriginal(index: Int) {
        val cur = sessionPhotos.getOrNull(index) ?: return
        activePhotoJobs.remove(cur.id)?.cancel()
        sessionPhotos[index] = cur.copy(
            file = cur.rawFile,
            filter = DocumentFilter.ORIGINAL,
            corners = null,
            isCropped = false,
            dewarpCurved = false,
            manualAdjusted = true,
            revision = cur.revision + 1,
            isProcessing = false
        )
    }

    fun applySessionFilter(index: Int, filter: DocumentFilter) {
        val cur = sessionPhotos.getOrNull(index) ?: return
        if (cur.filter == filter && !cur.isProcessing) return
        sessionPhotos[index] = cur.copy(filter = filter, isProcessing = true)
        val keepCorners = if (cur.isCropped && cur.corners != null) cur.corners else DocumentCornersNorm.fullFrame()
        schedulePhotoRender(
            photoId = cur.id,
            autoCrop = false,
            filter = filter,
            manualCorners = keepCorners,
            lockedLiveCorners = null,
            dewarpCurved = cur.dewarpCurved,
            reuseTrimmed = (cur.isCropped && cur.trimmedFile?.exists() == true),
            adjustments = cur.adjustments
        )
    }

    fun updateSessionAdjustments(index: Int, adjustments: ImageAdjustments) {
        val cur = sessionPhotos.getOrNull(index) ?: return
        if (cur.adjustments == adjustments && !cur.isProcessing) return
        sessionPhotos[index] = cur.copy(adjustments = adjustments, isProcessing = true)
        val keepCorners = if (cur.isCropped && cur.corners != null) cur.corners else DocumentCornersNorm.fullFrame()
        schedulePhotoRender(
            photoId = cur.id,
            autoCrop = false,
            filter = cur.filter,
            manualCorners = keepCorners,
            lockedLiveCorners = null,
            dewarpCurved = cur.dewarpCurved,
            reuseTrimmed = (cur.isCropped && cur.trimmedFile?.exists() == true),
            adjustments = adjustments
        )
    }

    /** U6: Áp dụng 1 bộ lọc cho TẤT CẢ các trang đang có trong phiên chụp. */
    fun applyFilterToAllSessionPhotos(filter: DocumentFilter) {
        for (i in sessionPhotos.indices) {
            applySessionFilter(i, filter)
        }
    }

    fun deleteSessionPhoto(index: Int) {
        val removed = sessionPhotos.getOrNull(index) ?: return
        activePhotoJobs.remove(removed.id)?.cancel()
        sessionPhotos.removeAt(index)
        if (quickSendPhotoId == removed.id) {
            quickSendPhotoId = null
        }
        ioPersistScope.launch { cleanupTempPhoto(removed) }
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
        dewarpCurved: Boolean = false,
        reuseTrimmed: Boolean = false,
        detectOrientation: Boolean = false,
        adjustments: ImageAdjustments = ImageAdjustments(),
        onDone: ((Boolean) -> Unit)? = null
    ) {
        activePhotoJobs.remove(photoId)?.cancel()
        val job = viewModelScope.launch(photoProcessDispatcher) {
            val snapshot = withContext(Dispatchers.Main) {
                sessionPhotos.firstOrNull { it.id == photoId }
            } ?: return@launch

            val outFile = File(snapshot.rawFile.parentFile, snapshot.rawFile.nameWithoutExtension + "_out.jpg")
            val trimFile = snapshot.trimmedFile ?: File(snapshot.rawFile.parentFile, snapshot.rawFile.nameWithoutExtension + "_trim.jpg")
            val resMode = cameraResolutionMode
            val result = DocumentCropper.renderFromRaw(
                rawFile = snapshot.rawFile,
                outFile = outFile,
                autoCrop = autoCrop,
                filter = filter,
                manualCorners = manualCorners,
                lockedLiveCorners = lockedLiveCorners,
                dewarpCurved = dewarpCurved,
                trimmedFile = trimFile,
                reuseTrimmedIfValid = reuseTrimmed,
                detectOrientation = detectOrientation,
                adjustments = adjustments,
                rawDecodeMaxEdge = resMode.rawDecodeMaxEdge,
                outputMaxEdge = resMode.outputMaxEdge,
                jpegQuality = resMode.jpegQuality
            )

            withContext(Dispatchers.Main) {
                val idx = sessionPhotos.indexOfFirst { it.id == photoId }
                if (idx >= 0) {
                    val latest = sessionPhotos[idx]
                    sessionPhotos[idx] = if (result != null) {
                        val nextRot = if (detectOrientation && latest.rotation == 0 && result.suggestedRotationDeg != 0) {
                            result.suggestedRotationDeg
                        } else latest.rotation
                        latest.copy(
                            file = result.outputFile,
                            trimmedFile = trimFile,
                            rotation = nextRot,
                            corners = result.resolvedCorners,
                            isCropped = result.wasCropped,
                            dewarpCurved = dewarpCurved && result.wasCropped,
                            detectedCurvedHint = result.detectedCurvedHint,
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

    fun finishCameraSession(
        action: QuickSendAction = QuickSendAction.NONE,
        onlyPhotoId: String? = null,
        onComplete: ((String, QuickSendAction) -> Unit)? = null
    ) {
        val targetDocId = cameraSession?.targetDocId
        val retakePageId = cameraSession?.retakePageId
        val targetIds = if (onlyPhotoId != null) setOf(onlyPhotoId) else sessionPhotos.map { it.id }.toSet()
        if (targetIds.isEmpty()) {
            closeCameraAndDiscard()
            return
        }

        quickSendPhotoId = null
        cameraSession = null

        viewModelScope.launch {
            busy = "Đang hoàn tất ${targetIds.size} trang…"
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
                    if (existing != null && retakePageId != null) {
                        // U6: Thay thế đúng trang cần chụp lại ngay tại vị trí cũ!
                        val replacement = pages.first()
                        editDoc(docId) { d ->
                            d.copy(pages = d.pages.map { if (it.id == retakePageId) replacement else it })
                        }
                    } else if (existing != null) {
                        editDoc(docId) { it.copy(pages = it.pages + pages) }
                    } else {
                        val title = generateDefaultDocTitle()
                        docs = listOf(ScanDoc(docId, title, System.currentTimeMillis(), pages, folderId = selectedFolderId)) + docs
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

            if (photosToDiscard.isNotEmpty()) {
                ioPersistScope.launch {
                    photosToDiscard.forEach { cleanupTempPhoto(it) }
                }
            }
        }
    }

    private fun cancelAllPhotoJobs() {
        activePhotoJobs.values.forEach { it.cancel() }
        activePhotoJobs.clear()
    }

    // ------------------------------------------------------------------
    // Sửa KHÔNG PHÁ HỦY sau khi lưu trong EditorScreen (4 góc, 6 bộ lọc, 3 thanh trượt,
    // Phẳng cong, Tẩy thông minh, Chú thích/Che mờ, Chữ ký điện tử, Dấu chìm, OCR)
    // ------------------------------------------------------------------
    private fun rerenderSavedPage(
        docId: String,
        pageId: String,
        busyMsg: String,
        reuseTrimmed: Boolean,
        autoCropWhenNull: Boolean = false,
        transform: (ScanPage) -> ScanPage
    ) {
        val d = doc(docId) ?: return
        val before = d.pages.firstOrNull { it.id == pageId } ?: return
        val target = transform(before)
        val rawFile = store.rawPageFile(docId, target)
        val outFile = store.pageFile(docId, target)
        val trimFile = store.trimmedCacheFile(docId, pageId)
        val cornersParam = if (autoCropWhenNull && target.corners == null) null
        else target.corners?.takeIf { !it.isFullFrame() } ?: DocumentCornersNorm.fullFrame()

        viewModelScope.launch {
            busy = busyMsg
            val res = withContext(photoProcessDispatcher) {
                DocumentCropper.renderFromRaw(
                    rawFile = rawFile,
                    outFile = outFile,
                    autoCrop = (autoCropWhenNull && target.corners == null),
                    filter = target.filter,
                    manualCorners = cornersParam,
                    dewarpCurved = target.dewarpCurved,
                    trimmedFile = trimFile,
                    reuseTrimmedIfValid = reuseTrimmed && trimFile.exists(),
                    adjustments = target.adjustments,
                    markups = target.markups,
                    signatures = target.signatures,
                    watermark = target.watermark,
                    signatureDir = store.signaturesDir()
                )
            }
            if (res != null) {
                if (res.outputFile.absolutePath == rawFile.absolutePath && rawFile.absolutePath != outFile.absolutePath) {
                    withContext(Dispatchers.IO) { rawFile.copyTo(outFile, overwrite = true) }
                }
                editDoc(docId) { curDoc ->
                    curDoc.copy(
                        pages = curDoc.pages.map { p ->
                            if (p.id == pageId) {
                                target.copy(
                                    corners = if (autoCropWhenNull && res.resolvedCorners != null) res.resolvedCorners else target.corners,
                                    dewarpCurved = if (autoCropWhenNull) (target.dewarpCurved && res.wasCropped) else target.dewarpCurved,
                                    revision = p.revision + 1
                                )
                            } else p
                        }
                    )
                }
            }
            busy = null
        }
    }

    fun updateSavedPageCorners(docId: String, pageId: String, newCorners: DocumentCornersNorm) {
        val isFull = newCorners.isFullFrame()
        rerenderSavedPage(docId, pageId, "Đang căn chỉnh lại 4 góc…", reuseTrimmed = false) { p ->
            p.copy(corners = if (isFull) null else newCorners, dewarpCurved = p.dewarpCurved && !isFull)
        }
    }

    fun applySavedPageFilter(docId: String, pageId: String, filter: DocumentFilter) {
        val d = doc(docId) ?: return
        val page = d.pages.firstOrNull { it.id == pageId } ?: return
        if (page.filter == filter) return
        rerenderSavedPage(docId, pageId, "Đang áp dụng bộ lọc ${filter.label}…", reuseTrimmed = true) { p ->
            p.copy(filter = filter)
        }
    }

    fun updateSavedPageAdjustments(docId: String, pageId: String, adjustments: ImageAdjustments) {
        rerenderSavedPage(docId, pageId, "Đang tinh chỉnh ánh sáng & độ nét…", reuseTrimmed = true) { p ->
            p.copy(adjustments = adjustments)
        }
    }

    fun updateSavedPageMarkups(docId: String, pageId: String, markups: List<MarkupStroke>) {
        rerenderSavedPage(docId, pageId, "Đang áp dụng tẩy xóa & chú thích…", reuseTrimmed = true) { p ->
            p.copy(markups = markups)
        }
    }

    fun updateSavedPageSignatures(docId: String, pageId: String, signatures: List<SignaturePlacement>) {
        rerenderSavedPage(docId, pageId, "Đang đóng chữ ký lên trang…", reuseTrimmed = true) { p ->
            p.copy(signatures = signatures)
        }
    }

    fun applySavedPageWatermark(docId: String, pageId: String, watermark: WatermarkSpec?) {
        rerenderSavedPage(docId, pageId, if (watermark == null) "Đang gỡ dấu chìm…" else "Đang đóng dấu chìm…", reuseTrimmed = true) { p ->
            p.copy(watermark = watermark)
        }
    }

    fun applyWatermarkToAllSavedPages(docId: String, watermark: WatermarkSpec?) {
        val d = doc(docId) ?: return
        if (d.pages.isEmpty()) return
        viewModelScope.launch {
            busy = if (watermark == null) "Đang gỡ dấu chìm ${d.pages.size} trang…" else "Đang đóng dấu chìm ${d.pages.size} trang…"
            withContext(photoProcessDispatcher) {
                d.pages.forEach { page ->
                    val updated = page.copy(watermark = watermark)
                    val rawFile = store.rawPageFile(docId, updated)
                    val outFile = store.pageFile(docId, updated)
                    val trimFile = store.trimmedCacheFile(docId, updated.id)
                    val corners = updated.corners?.takeIf { !it.isFullFrame() } ?: DocumentCornersNorm.fullFrame()
                    val res = DocumentCropper.renderFromRaw(
                        rawFile = rawFile, outFile = outFile, autoCrop = false,
                        filter = updated.filter, manualCorners = corners, dewarpCurved = updated.dewarpCurved,
                        trimmedFile = trimFile, reuseTrimmedIfValid = trimFile.exists(),
                        adjustments = updated.adjustments, markups = updated.markups,
                        signatures = updated.signatures, watermark = updated.watermark, signatureDir = store.signaturesDir()
                    )
                    if (res != null && res.outputFile.absolutePath == rawFile.absolutePath && rawFile.absolutePath != outFile.absolutePath) {
                        rawFile.copyTo(outFile, overwrite = true)
                    }
                }
            }
            editDoc(docId) { cur ->
                cur.copy(pages = cur.pages.map { it.copy(watermark = watermark, revision = it.revision + 1) })
            }
            busy = null
        }
    }

    fun applyFilterToAllSavedPages(docId: String, filter: DocumentFilter) {
        val d = doc(docId) ?: return
        if (d.pages.isEmpty()) return
        viewModelScope.launch {
            busy = "Đang áp dụng \"${filter.label}\" cho ${d.pages.size} trang…"
            withContext(photoProcessDispatcher) {
                d.pages.forEach { page ->
                    val updated = page.copy(filter = filter)
                    val rawFile = store.rawPageFile(docId, updated)
                    val outFile = store.pageFile(docId, updated)
                    val trimFile = store.trimmedCacheFile(docId, updated.id)
                    val corners = updated.corners?.takeIf { !it.isFullFrame() } ?: DocumentCornersNorm.fullFrame()
                    val res = DocumentCropper.renderFromRaw(
                        rawFile = rawFile, outFile = outFile, autoCrop = false,
                        filter = updated.filter, manualCorners = corners, dewarpCurved = updated.dewarpCurved,
                        trimmedFile = trimFile, reuseTrimmedIfValid = trimFile.exists(),
                        adjustments = updated.adjustments, markups = updated.markups,
                        signatures = updated.signatures, watermark = updated.watermark, signatureDir = store.signaturesDir()
                    )
                    if (res != null && res.outputFile.absolutePath == rawFile.absolutePath && rawFile.absolutePath != outFile.absolutePath) {
                        rawFile.copyTo(outFile, overwrite = true)
                    }
                }
            }
            editDoc(docId) { curDoc ->
                curDoc.copy(
                    pages = curDoc.pages.map { p -> p.copy(filter = filter, revision = p.revision + 1) }
                )
            }
            busy = null
        }
    }

    fun toggleSavedPageCurvedDewarp(docId: String, pageId: String) {
        val d = doc(docId) ?: return
        val page = d.pages.firstOrNull { it.id == pageId } ?: return
        val nextCurved = !page.dewarpCurved
        rerenderSavedPage(
            docId = docId,
            pageId = pageId,
            busyMsg = if (nextCurved) "Đang làm phẳng trang cong…" else "Đang chuyển về phẳng chuẩn…",
            reuseTrimmed = false,
            autoCropWhenNull = true
        ) { p -> p.copy(dewarpCurved = nextCurved) }
    }

    // ------------------------------------------------------------------
    // Thư viện Chữ ký điện tử (vẽ tay hoặc chụp từ giấy tách nền trong suốt)
    // ------------------------------------------------------------------
    fun createHandwrittenSignature(
        strokes: List<List<NormPoint>>,
        colorArgb: Int,
        onCreated: (SavedSignature?) -> Unit
    ) {
        viewModelScope.launch {
            val saved = withContext(Dispatchers.Default) {
                val bmp = PageAnnotationRenderer.renderHandwrittenSignaturePng(strokes, colorArgb) ?: return@withContext null
                try { store.saveSignatureBitmap(bmp) } finally { bmp.recycle() }
            }
            if (saved != null) signatures = listOf(saved) + signatures
            onCreated(saved)
        }
    }

    fun importSignatureFromUri(uri: Uri, inkTintArgb: Int? = null, onCreated: (SavedSignature?) -> Unit) {
        viewModelScope.launch {
            busy = "Đang tách nền chữ ký…"
            val files = store.copyUrisToSession(listOf(uri))
            val saved = if (files.isNotEmpty()) {
                withContext(Dispatchers.Default) {
                    val (bmp, _) = DocumentCropper.decodeBoundedBitmap(files.first(), maxEdge = 1200)
                    files.first().delete()
                    if (bmp == null) return@withContext null
                    val extracted = try {
                        PageAnnotationRenderer.extractTransparentSignature(bmp, inkTintArgb)
                    } finally {
                        bmp.recycle()
                    }
                    if (extracted != null) {
                        try { store.saveSignatureBitmap(extracted) } finally { extracted.recycle() }
                    } else null
                }
            } else null
            if (saved != null) signatures = listOf(saved) + signatures
            busy = null
            onCreated(saved)
        }
    }

    fun deleteSavedSignature(sig: SavedSignature) {
        signatures = signatures.filterNot { it.id == sig.id }
        viewModelScope.launch { store.deleteSignature(sig.fileName) }
    }

    // ------------------------------------------------------------------
    // OCR Offline Tiếng Việt + Ghi chú trang
    // ------------------------------------------------------------------
    fun runOcrOnPage(docId: String, pageId: String, onDone: (String, String?) -> Unit) {
        val d = doc(docId) ?: return
        val page = d.pages.firstOrNull { it.id == pageId } ?: return
        val file = store.pageFile(docId, page)
        viewModelScope.launch {
            busy = "Đang nhận diện chữ (OCR Offline)…"
            val res = DocumentOcrEngine.recognizeFile(file, page.rotation)
            if (res.errorMessage == null) {
                editDoc(docId, recordUndo = false) { cur ->
                    cur.copy(
                        pages = cur.pages.map { p ->
                            if (p.id == pageId) p.copy(ocrText = res.fullText, ocrLines = res.lines) else p
                        }
                    )
                }
            }
            busy = null
            onDone(res.fullText, res.errorMessage)
        }
    }

    fun updatePageNote(docId: String, pageId: String, note: String) {
        val clean = note.trim().takeIf { it.isNotEmpty() }
        editDoc(docId) { cur ->
            cur.copy(pages = cur.pages.map { if (it.id == pageId) it.copy(note = clean) else it })
        }
    }

    // ------------------------------------------------------------------
    // Thư mục (Folders) & Ghép / Tách / Nhân bản tài liệu
    // ------------------------------------------------------------------
    fun createFolder(name: String) {
        val clean = name.trim()
        if (clean.isEmpty()) return
        val next = folders + DocFolder(name = clean)
        folders = next
        ioPersistScope.launch { store.saveFolders(next) }
    }

    fun renameFolder(folderId: String, newName: String) {
        val clean = newName.trim()
        if (clean.isEmpty()) return
        val next = folders.map { if (it.id == folderId) it.copy(name = clean) else it }
        folders = next
        ioPersistScope.launch { store.saveFolders(next) }
    }

    fun deleteFolder(folderId: String) {
        val nextFolders = folders.filterNot { it.id == folderId }
        folders = nextFolders
        if (selectedFolderId == folderId) selectedFolderId = null
        docs = docs.map { if (it.folderId == folderId) it.copy(folderId = null) else it }
        ioPersistScope.launch { store.saveFolders(nextFolders) }
        persist(immediate = true)
    }

    fun moveDocsToFolder(docIds: Set<String>, folderId: String?) {
        if (docIds.isEmpty()) return
        docs = docs.map { if (it.id in docIds) it.copy(folderId = folderId) else it }
        persist(immediate = true)
    }

    fun mergeDocs(docIds: List<String>, newTitle: String, onDone: ((String) -> Unit)? = null) {
        val selected = docIds.mapNotNull { doc(it) }.filter { !it.isInTrash && it.pages.isNotEmpty() }
        if (selected.size < 2) return
        viewModelScope.launch {
            busy = "Đang ghép ${selected.size} tài liệu…"
            val newId = UUID.randomUUID().toString()
            val pairs = selected.flatMap { d -> d.pages.map { p -> d.id to p } }
            val copiedPages = store.copyPagesToDoc(newId, pairs)
            if (copiedPages.isNotEmpty()) {
                val title = newTitle.trim().ifEmpty { "Gộp ${selected.first().title}" }
                val newDoc = ScanDoc(
                    id = newId,
                    title = title,
                    createdAt = System.currentTimeMillis(),
                    pages = copiedPages,
                    folderId = selectedFolderId
                )
                docs = listOf(newDoc) + docs
                persist(immediate = true)
                onDone?.invoke(newId)
            }
            busy = null
        }
    }

    fun duplicatePage(docId: String, pageId: String) {
        val d = doc(docId) ?: return
        val idx = d.pages.indexOfFirst { it.id == pageId }
        if (idx < 0) return
        val srcPage = d.pages[idx]
        viewModelScope.launch {
            val copied = store.copyPagesToDoc(docId, listOf(docId to srcPage)).firstOrNull() ?: return@launch
            editDoc(docId) { cur ->
                val list = cur.pages.toMutableList()
                list.add((idx + 1).coerceAtMost(list.size), copied)
                cur.copy(pages = list)
            }
        }
    }

    fun extractPageToNewDoc(docId: String, pageId: String, onCreated: (String) -> Unit) {
        val d = doc(docId) ?: return
        val srcPage = d.pages.firstOrNull { it.id == pageId } ?: return
        viewModelScope.launch {
            busy = "Đang tách trang sang tài liệu mới…"
            val newId = UUID.randomUUID().toString()
            val copied = store.copyPagesToDoc(newId, listOf(docId to srcPage))
            if (copied.isNotEmpty()) {
                val newDoc = ScanDoc(
                    id = newId,
                    title = "${d.title} (Trang tách)",
                    createdAt = System.currentTimeMillis(),
                    pages = copied,
                    folderId = d.folderId
                )
                docs = listOf(newDoc) + docs
                persist(immediate = true)
                onCreated(newId)
            }
            busy = null
        }
    }

    fun autoOrientSavedPage(docId: String, pageId: String, onDone: ((Int) -> Unit)? = null) {
        val d = doc(docId) ?: return
        val page = d.pages.firstOrNull { it.id == pageId } ?: return
        val file = store.pageFile(docId, page)
        viewModelScope.launch {
            val delta = withContext(photoProcessDispatcher) {
                val (bmp, _) = DocumentCropper.decodeBoundedBitmap(file, maxEdge = 480)
                if (bmp != null) {
                    try {
                        val r = DocumentOrientationDetector.detectBitmap(bmp)
                        if (r.confidence >= 0.45f) r.suggestedRotationDeg else 0
                    } finally {
                        bmp.recycle()
                    }
                } else 0
            }
            if (delta != 0) {
                editDoc(docId) { curDoc ->
                    curDoc.copy(
                        pages = curDoc.pages.map { p ->
                            if (p.id == pageId) p.copy(rotation = (p.rotation + delta) % 360) else p
                        }
                    )
                }
            }
            onDone?.invoke(delta)
        }
    }

    // ------------------------------------------------------------------
    // Sửa tài liệu cơ bản (Undo/Redo)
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
    // Xuất file để gửi (PDF Pro, Ảnh rời, Ảnh dài Long Image, Lưu Thư viện)
    // ------------------------------------------------------------------
    fun exportPdf(docId: String, options: PdfExportOptions = currentPdfOptions(), onReady: (File) -> Unit) {
        val d = doc(docId) ?: return
        if (d.pages.isEmpty()) return
        val q = exportQuality
        viewModelScope.launch {
            val pwdTag = if (options.password.isNotEmpty()) " · Khóa MK" else ""
            busy = "Đang tạo PDF (${options.pageSize.label} · ${q.label}$pwdTag)…"
            val file = store.exportPdf(d, q, options)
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

    fun exportLongImage(docId: String, onReady: (File) -> Unit) {
        val d = doc(docId) ?: return
        if (d.pages.isEmpty()) return
        val q = exportQuality
        viewModelScope.launch {
            busy = "Đang nối ${d.pages.size} trang thành 1 ảnh dài…"
            val file = store.exportLongImage(d, q)
            busy = null
            if (file != null) onReady(file)
        }
    }

    fun saveToGallery(docId: String, onDone: (Int) -> Unit) {
        val d = doc(docId) ?: return
        if (d.pages.isEmpty()) return
        val q = exportQuality
        viewModelScope.launch {
            busy = "Đang lưu ${d.pages.size} ảnh vào Thư viện…"
            val count = store.saveImagesToGallery(d, q)
            busy = null
            onDone(count)
        }
    }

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
