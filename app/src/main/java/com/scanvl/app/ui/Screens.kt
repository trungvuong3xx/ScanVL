package com.scanvl.app.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.scanvl.app.AppViewModel
import com.scanvl.app.R
import com.scanvl.app.camera.CameraScannerScreen
import com.scanvl.app.camera.DocumentCornersNorm
import com.scanvl.app.camera.ManualCropDialog
import com.scanvl.app.camera.NormPoint
import com.scanvl.app.data.CameraScanTab
import com.scanvl.app.data.CapturedPhoto
import com.scanvl.app.data.DocDateOrder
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
import kotlinx.coroutines.launch
import sh.calvin.reorderable.ReorderableItem
import sh.calvin.reorderable.rememberReorderableLazyListState
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

private enum class HomeTab { DOCS, TRASH }

// =====================================================================
// Gốc ứng dụng: Luồng 3 bước (Scan → Xem lại/chỉnh sửa Pro → Gửi 1 chạm)
// =====================================================================
@Composable
fun ScanVLApp(
    vm: AppViewModel,
    onSendPdf: (String, PdfExportOptions) -> Unit,
    onSendImages: (String) -> Unit,
    onSendLongImage: (String) -> Unit,
    onShareText: (String) -> Unit
) {
    val snackbar = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var renameTarget by remember { mutableStateOf<ScanDoc?>(null) }
    var showNamingSettings by remember { mutableStateOf(false) }

    val activeSession = vm.cameraSession
    if (activeSession != null) {
        BackHandler { vm.closeCameraAndDiscard() }
        CameraScannerScreen(
            vm = vm,
            initialTab = activeSession.tab,
            onClose = { vm.closeCameraAndDiscard() },
            onFinishAndSend = { action, onlyPhotoId ->
                vm.finishCameraSession(action = action, onlyPhotoId = onlyPhotoId) { newDocId, doneAction ->
                    when (doneAction) {
                        QuickSendAction.SEND_PDF -> onSendPdf(newDocId, vm.currentPdfOptions())
                        QuickSendAction.SEND_IMAGES -> onSendImages(newDocId)
                        QuickSendAction.NONE -> Unit
                    }
                }
            }
        )
        return
    }

    fun showToast(message: String) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(message = message, duration = SnackbarDuration.Short)
        }
    }

    fun showUndo(message: String, onUndo: () -> Unit) {
        scope.launch {
            snackbar.currentSnackbarData?.dismiss()
            val result = snackbar.showSnackbar(
                message = message,
                actionLabel = "Hoàn tác",
                duration = SnackbarDuration.Short
            )
            if (result == SnackbarResult.ActionPerformed) onUndo()
        }
    }

    val openDoc = vm.doc(vm.openDocId)?.takeIf { !it.isInTrash }
    BackHandler(enabled = openDoc != null) { vm.selectDoc(null) }

    // Trình chọn ảnh từ Thư viện (Android Photo Picker — 0 quyền bộ nhớ!)
    val homeImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 20)
    ) { uris ->
        if (uris.isNotEmpty()) vm.importGalleryToDoc(uris, targetDocId = null)
    }
    val docImportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 20)
    ) { uris ->
        if (uris.isNotEmpty() && openDoc != null) vm.importGalleryToDoc(uris, targetDocId = openDoc.id)
    }

    if (openDoc == null) {
        HomeScreen(
            vm = vm,
            snackbar = snackbar,
            onScanSingle = { vm.openCamera(CameraScanTab.SINGLE, null) },
            onScanBatch = { vm.openCamera(CameraScanTab.BATCH, null) },
            onScanIdCard = { vm.openCamera(CameraScanTab.ID_CARD, null) },
            onScanBook = { vm.openCamera(CameraScanTab.BOOK, null) },
            onImportImages = {
                homeImportLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            onOpen = { vm.selectDoc(it.id) },
            onRename = { renameTarget = it },
            onTrash = { doc ->
                vm.moveToTrash(doc.id)?.let { trashed ->
                    showUndo("Đã chuyển \"${trashed.title}\" vào Thùng rác (30 ngày)") {
                        vm.restoreFromTrash(trashed.id)
                    }
                }
            },
            onSendPdf = { onSendPdf(it.id, vm.currentPdfOptions()) },
            onSendImages = { onSendImages(it.id) },
            onOpenNamingSettings = { showNamingSettings = true },
            onShowToast = ::showToast
        )
    } else {
        EditorScreen(
            doc = openDoc,
            busy = vm.busy,
            quality = vm.exportQuality,
            pdfPageSize = vm.pdfPageSize,
            pdfOrientation = vm.pdfOrientation,
            pdfAddMargin = vm.pdfAddMargin,
            pdfShowPageNumbers = vm.pdfShowPageNumbers,
            canUndo = vm.canUndo,
            canRedo = vm.canRedo,
            savedSignatures = vm.signatures,
            signatureDir = vm.store.signaturesDir(),
            snackbar = snackbar,
            fileOf = { page -> vm.store.pageFile(openDoc.id, page) },
            rawFileOf = { page -> vm.store.rawPageFile(openDoc.id, page) },
            onBack = { vm.selectDoc(null) },
            onRename = { renameTarget = openDoc },
            onUndo = { vm.undo() },
            onRedo = { vm.redo() },
            onQualityChange = { vm.updateQuality(it) },
            onPdfPageSizeChange = { vm.updatePdfPageSize(it) },
            onPdfOrientationChange = { vm.updatePdfOrientation(it) },
            onTogglePdfMargin = { vm.togglePdfAddMargin() },
            onTogglePdfPageNumbers = { vm.togglePdfPageNumbers() },
            onAddPages = { vm.openCamera(CameraScanTab.BATCH, openDoc.id) },
            onImportMoreImages = {
                docImportLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            },
            onRetakePage = { pageId -> vm.openCameraForRetake(openDoc.id, pageId) },
            onUpdatePageCorners = { pageId, corners -> vm.updateSavedPageCorners(openDoc.id, pageId, corners) },
            onApplyPageFilter = { pageId, filter -> vm.applySavedPageFilter(openDoc.id, pageId, filter) },
            onApplyFilterToAll = { filter -> vm.applyFilterToAllSavedPages(openDoc.id, filter) },
            onUpdatePageAdjustments = { pageId, adj -> vm.updateSavedPageAdjustments(openDoc.id, pageId, adj) },
            onUpdatePageMarkups = { pageId, strokes -> vm.updateSavedPageMarkups(openDoc.id, pageId, strokes) },
            onUpdatePageSignatures = { pageId, sigs -> vm.updateSavedPageSignatures(openDoc.id, pageId, sigs) },
            onCreateHandwrittenSignature = { strokes, color, cb -> vm.createHandwrittenSignature(strokes, color, cb) },
            onImportSignatureUri = { uri, tint, cb -> vm.importSignatureFromUri(uri, tint, cb) },
            onDeleteSavedSignature = { vm.deleteSavedSignature(it) },
            onApplyPageWatermark = { pageId, wm -> vm.applySavedPageWatermark(openDoc.id, pageId, wm) },
            onApplyWatermarkAll = { wm -> vm.applyWatermarkToAllSavedPages(openDoc.id, wm) },
            onRunOcr = { pageId, cb -> vm.runOcrOnPage(openDoc.id, pageId, cb) },
            onShareText = onShareText,
            onUpdatePageNote = { pageId, note -> vm.updatePageNote(openDoc.id, pageId, note) },
            onDuplicatePage = { pageId ->
                vm.duplicatePage(openDoc.id, pageId)
                showToast("Đã nhân bản trang")
            },
            onExtractPage = { pageId ->
                vm.extractPageToNewDoc(openDoc.id, pageId) {
                    showToast("Đã tách trang sang tài liệu mới")
                }
            },
            onToggleCurvedDewarp = { pageId -> vm.toggleSavedPageCurvedDewarp(openDoc.id, pageId) },
            onAutoOrientPage = { pageId ->
                vm.autoOrientSavedPage(openDoc.id, pageId) { delta ->
                    if (delta == 0) showToast("Trang đã đúng chiều đọc")
                }
            },
            onTrashDoc = {
                vm.moveToTrash(openDoc.id)?.let { trashed ->
                    showUndo("Đã chuyển \"${trashed.title}\" vào Thùng rác") {
                        vm.restoreFromTrash(trashed.id)
                    }
                }
            },
            onRotate = { pageId -> vm.rotatePage(openDoc.id, pageId) },
            onDeletePage = { pageId ->
                vm.deletePage(openDoc.id, pageId)?.let { (index, page) ->
                    showUndo("Đã xóa trang ${index + 1}") { vm.restorePage(openDoc.id, index, page) }
                }
            },
            onMove = { from, to -> vm.movePage(openDoc.id, from, to) },
            onSendPdf = { opts -> onSendPdf(openDoc.id, opts) },
            onSendImages = { onSendImages(openDoc.id) },
            onSendLongImage = { onSendLongImage(openDoc.id) },
            onSaveGallery = {
                vm.saveToGallery(openDoc.id) { count ->
                    showToast(if (count > 0) "Đã lưu $count ảnh vào Thư viện (Pictures/ScanVL)" else "Không thể lưu ảnh")
                }
            }
        )
    }

    renameTarget?.let { target ->
        RenameDialog(
            initial = target.title,
            docNameTemplate = vm.docNameTemplate,
            onDismiss = { renameTarget = null },
            onOpenNamingSettings = { showNamingSettings = true },
            onConfirm = { newTitle ->
                vm.rename(target.id, newTitle)
                renameTarget = null
            }
        )
    }

    if (showNamingSettings) {
        DefaultNamingDialog(
            initial = vm.docNameTemplate,
            onDismiss = { showNamingSettings = false },
            onSave = { tpl ->
                vm.updateDocNameTemplate(tpl)
                showNamingSettings = false
                showToast("Đã lưu mẫu tên mặc định: ${tpl.format()}")
            }
        )
    }
}

// =====================================================================
// MÀN HÌNH CHÍNH: THƯ MỤC + TÌM TOÀN VĂN OCR + SẮP XẾP + CHỌN NHIỀU (GHÉP DOC)
// =====================================================================
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
private fun HomeScreen(
    vm: AppViewModel,
    snackbar: SnackbarHostState,
    onScanSingle: () -> Unit,
    onScanBatch: () -> Unit,
    onScanIdCard: () -> Unit,
    onScanBook: () -> Unit,
    onImportImages: () -> Unit,
    onOpen: (ScanDoc) -> Unit,
    onRename: (ScanDoc) -> Unit,
    onTrash: (ScanDoc) -> Unit,
    onSendPdf: (ScanDoc) -> Unit,
    onSendImages: (ScanDoc) -> Unit,
    onOpenNamingSettings: () -> Unit,
    onShowToast: (String) -> Unit
) {
    var tab by remember { mutableStateOf(HomeTab.DOCS) }
    var searchOpen by remember { mutableStateOf(false) }
    var showSortMenu by remember { mutableStateOf(false) }
    var selectedDocIds by remember { mutableStateOf<Set<String>>(emptySet()) }
    var showCreateFolder by remember { mutableStateOf(false) }
    var editingFolder by remember { mutableStateOf<DocFolder?>(null) }
    var showMoveFolderDialog by remember { mutableStateOf(false) }
    var showMergeDialog by remember { mutableStateOf(false) }

    val selectionMode = selectedDocIds.isNotEmpty()
    val dateFormat = remember { SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()) }

    BackHandler(enabled = selectionMode) { selectedDocIds = emptySet() }

    val activeDocs = remember(vm.docs, vm.searchQuery, vm.selectedFolderId, vm.sortMode) {
        val q = vm.searchQuery.trim()
        val folderFilter = vm.selectedFolderId
        val filtered = vm.docs.filter { doc ->
            if (doc.isInTrash) return@filter false
            if (folderFilter != null && doc.folderId != folderFilter) return@filter false
            if (q.isEmpty()) return@filter true
            doc.title.contains(q, ignoreCase = true) ||
                doc.pages.any { p ->
                    (p.ocrText?.contains(q, ignoreCase = true) == true) ||
                        (p.note?.contains(q, ignoreCase = true) == true)
                }
        }
        when (vm.sortMode) {
            DocSortMode.NEWEST -> filtered.sortedByDescending { it.createdAt }
            DocSortMode.OLDEST -> filtered.sortedBy { it.createdAt }
            DocSortMode.NAME_AZ -> filtered.sortedBy { it.title.lowercase(Locale.getDefault()) }
            DocSortMode.MOST_PAGES -> filtered.sortedByDescending { it.pages.size }
        }
    }
    val trashDocs = remember(vm.docs) { vm.docs.filter { it.isInTrash } }

    Scaffold(
        topBar = {
            if (selectionMode) {
                TopAppBar(
                    navigationIcon = {
                        IconButton(onClick = { selectedDocIds = emptySet() }) {
                            Icon(Icons.Default.Close, contentDescription = "Hủy chọn")
                        }
                    },
                    title = { Text("Đã chọn ${selectedDocIds.size}", fontWeight = FontWeight.Bold) },
                    actions = {
                        if (selectedDocIds.size >= 2) {
                            TextButton(onClick = { showMergeDialog = true }) {
                                Text("Ghép tài liệu", fontWeight = FontWeight.Bold)
                            }
                        }
                        IconButton(onClick = { showMoveFolderDialog = true }) {
                            Icon(painter = painterResource(R.drawable.ic_folder), contentDescription = "Chuyển thư mục", modifier = Modifier.size(20.dp))
                        }
                        IconButton(
                            onClick = {
                                val ids = selectedDocIds.toList()
                                selectedDocIds = emptySet()
                                ids.forEach { vm.moveToTrash(it) }
                                onShowToast("Đã chuyển ${ids.size} tài liệu vào Thùng rác")
                            }
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_delete),
                                contentDescription = "Xóa đã chọn",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                )
            } else {
                TopAppBar(
                    title = {
                        Text(
                            if (tab == HomeTab.DOCS) "ScanVL" else "Thùng rác (30 ngày)",
                            fontWeight = FontWeight.Bold
                        )
                    },
                    actions = {
                        if (tab == HomeTab.DOCS) {
                            IconButton(onClick = onImportImages) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_image),
                                    contentDescription = "Nhập ảnh từ Thư viện",
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                            IconButton(onClick = {
                                if (searchOpen) {
                                    vm.searchQuery = ""
                                    searchOpen = false
                                } else {
                                    searchOpen = true
                                }
                            }) {
                                Icon(
                                    if (searchOpen) Icons.Default.Close else Icons.Default.Search,
                                    contentDescription = "Tìm tài liệu & chữ OCR"
                                )
                            }
                            Box {
                                IconButton(onClick = { showSortMenu = true }) {
                                    Icon(Icons.Default.MoreVert, contentDescription = "Tùy chọn & Sắp xếp")
                                }
                                DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                                    DropdownMenuItem(
                                        text = { Text("Quét CCCD / Thẻ 2 mặt (A4)") },
                                        onClick = { showSortMenu = false; onScanIdCard() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Quét Sách mở 2 trang") },
                                        onClick = { showSortMenu = false; onScanBook() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text("Mẫu đặt tên mặc định…") },
                                        onClick = { showSortMenu = false; onOpenNamingSettings() }
                                    )
                                    DropdownMenuItem(
                                        text = { Text(if (vm.autoLaunchCamera) "Mở thẳng Camera: Bật ✓" else "Mở thẳng Camera: Tắt") },
                                        onClick = { showSortMenu = false; vm.toggleAutoLaunchCamera() }
                                    )
                                    DocSortMode.entries.forEach { mode ->
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    text = "Sắp xếp: ${mode.label}" + if (vm.sortMode == mode) " ✓" else "",
                                                    fontWeight = if (vm.sortMode == mode) FontWeight.Bold else FontWeight.Normal
                                                )
                                            },
                                            onClick = {
                                                vm.sortMode = mode
                                                showSortMenu = false
                                            }
                                        )
                                    }
                                }
                            }
                        } else if (trashDocs.isNotEmpty()) {
                            TextButton(onClick = { vm.emptyTrash() }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete_forever),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(18.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("Dọn sạch", color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                )
            }
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            HomeBottomBar(
                tab = tab,
                trashCount = trashDocs.size,
                onSelectTab = {
                    selectedDocIds = emptySet()
                    tab = it
                },
                onScanSingle = onScanSingle,
                onScanBatch = onScanBatch
            )
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            BusyBar(vm.busy)

            if (tab == HomeTab.DOCS) {
                if (searchOpen || vm.searchQuery.isNotEmpty()) {
                    OutlinedTextField(
                        value = vm.searchQuery,
                        onValueChange = { vm.searchQuery = it },
                        placeholder = { Text("Tìm tên tài liệu, chữ OCR, ghi chú…") },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                        trailingIcon = {
                            if (vm.searchQuery.isNotEmpty()) {
                                IconButton(onClick = { vm.searchQuery = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = "Xóa tìm kiếm")
                                }
                            }
                        },
                        singleLine = true,
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 4.dp)
                    )
                }

                // Thanh Thư mục (Folders) + Phím tắt quét CCCD / Sách gọn gàng
                LazyRow(
                    modifier = Modifier.fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    item {
                        FilterChip(
                            selected = vm.selectedFolderId == null,
                            onClick = { vm.selectedFolderId = null },
                            label = { Text("Tất cả", style = MaterialTheme.typography.labelMedium) }
                        )
                    }
                    items(vm.folders, key = { it.id }) { folder ->
                        val selected = vm.selectedFolderId == folder.id
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .combinedClickable(
                                    onClick = { vm.selectedFolderId = if (selected) null else folder.id },
                                    onLongClick = { editingFolder = folder }
                                )
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_folder),
                                    contentDescription = null,
                                    tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(15.dp)
                                )
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    text = folder.name,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium
                                )
                            }
                        }
                    }
                    item {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { showCreateFolder = true }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(3.dp))
                                Text("Thư mục", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }

                when {
                    !vm.loaded -> Unit
                    activeDocs.isEmpty() -> EmptyStateView(
                        hasSearch = vm.searchQuery.isNotBlank() || vm.selectedFolderId != null,
                        onScanBatch = onScanBatch,
                        onScanIdCard = onScanIdCard,
                        onImportImages = onImportImages
                    )
                    else -> LazyVerticalGrid(
                        columns = GridCells.Fixed(2),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(activeDocs, key = { it.id }) { doc ->
                            val firstPage = doc.pages.firstOrNull()
                            val thumbFile = remember(doc.id, firstPage?.fileName) {
                                firstPage?.let { vm.store.pageFile(doc.id, it) }
                            }
                            val isSelected = doc.id in selectedDocIds
                            val hasOcr = remember(doc.pages) { doc.pages.any { !it.ocrText.isNullOrBlank() } }
                            DocGridCard(
                                doc = doc,
                                formattedDate = remember(doc.createdAt) { dateFormat.format(Date(doc.createdAt)) },
                                thumbFile = thumbFile,
                                thumbRotation = firstPage?.rotation ?: 0,
                                thumbCacheKey = firstPage?.let { "${it.id}_${it.revision}" },
                                isSelected = isSelected,
                                hasOcr = hasOcr,
                                onOpen = {
                                    if (selectionMode) {
                                        selectedDocIds = if (isSelected) selectedDocIds - doc.id else selectedDocIds + doc.id
                                    } else {
                                        onOpen(doc)
                                    }
                                },
                                onLongSelect = {
                                    selectedDocIds = if (isSelected) selectedDocIds - doc.id else selectedDocIds + doc.id
                                },
                                onRename = { onRename(doc) },
                                onTrash = { onTrash(doc) },
                                onSendPdf = { onSendPdf(doc) },
                                onSendImages = { onSendImages(doc) }
                            )
                        }
                    }
                }
            } else {
                TrashListView(
                    trashDocs = trashDocs,
                    thumbFile = { doc -> doc.pages.firstOrNull()?.let { vm.store.pageFile(doc.id, it) } },
                    onRestore = { vm.restoreFromTrash(it.id) },
                    onDeleteForever = { vm.deletePermanently(it.id) }
                )
            }
        }
    }

    if (showCreateFolder) {
        FolderInputDialog(
            title = "Tạo thư mục mới",
            onDismiss = { showCreateFolder = false },
            onConfirm = { name ->
                vm.createFolder(name)
                showCreateFolder = false
            }
        )
    }

    editingFolder?.let { folder ->
        FolderInputDialog(
            title = "Chỉnh sửa thư mục",
            initialName = folder.name,
            onDismiss = { editingFolder = null },
            onConfirm = { newName ->
                vm.renameFolder(folder.id, newName)
                editingFolder = null
            },
            onDelete = {
                vm.deleteFolder(folder.id)
                editingFolder = null
                onShowToast("Đã xóa thư mục \"${folder.name}\"")
            }
        )
    }

    if (showMoveFolderDialog) {
        MoveToFolderDialog(
            folders = vm.folders,
            onDismiss = { showMoveFolderDialog = false },
            onSelectFolder = { folderId ->
                val count = selectedDocIds.size
                vm.moveDocsToFolder(selectedDocIds, folderId)
                selectedDocIds = emptySet()
                showMoveFolderDialog = false
                onShowToast("Đã chuyển $count tài liệu")
            }
        )
    }

    if (showMergeDialog) {
        val orderedIds = activeDocs.filter { it.id in selectedDocIds }.map { it.id }
        val firstTitle = activeDocs.firstOrNull { it.id in selectedDocIds }?.title ?: "Tài liệu"
        MergeDocsDialog(
            count = orderedIds.size,
            defaultTitle = "Gộp $firstTitle",
            onDismiss = { showMergeDialog = false },
            onConfirm = { mergedTitle ->
                showMergeDialog = false
                selectedDocIds = emptySet()
                vm.mergeDocs(orderedIds, mergedTitle) { newId ->
                    onShowToast("Đã ghép xong \"$mergedTitle\"")
                    vm.selectDoc(newId)
                }
            }
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DocGridCard(
    doc: ScanDoc,
    formattedDate: String,
    thumbFile: File?,
    thumbRotation: Int,
    thumbCacheKey: String? = null,
    isSelected: Boolean = false,
    hasOcr: Boolean = false,
    onOpen: () -> Unit,
    onLongSelect: () -> Unit,
    onRename: () -> Unit,
    onTrash: () -> Unit,
    onSendPdf: () -> Unit,
    onSendImages: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(20.dp),
        elevation = CardDefaults.cardElevation(defaultElevation = if (isSelected) 6.dp else 2.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .border(
                width = if (isSelected) 2.5.dp else 0.dp,
                color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent,
                shape = RoundedCornerShape(20.dp)
            )
            .combinedClickable(onClick = onOpen, onLongClick = onLongSelect)
    ) {
        Column {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.82f)
                    .padding(8.dp)
            ) {
                PageThumb(
                    file = thumbFile,
                    rotation = thumbRotation,
                    cacheKey = thumbCacheKey,
                    modifier = Modifier.fillMaxSize()
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = Color.Black.copy(alpha = 0.65f),
                    modifier = Modifier.align(Alignment.TopStart).padding(6.dp)
                ) {
                    Text(
                        "${doc.pages.size} trang",
                        color = Color.White,
                        style = MaterialTheme.typography.labelSmall,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                    )
                }
                if (isSelected) {
                    Surface(
                        shape = CircleShape,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp).size(24.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                        }
                    }
                } else if (hasOcr) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = Color(0xCC00897B),
                        modifier = Modifier.align(Alignment.TopEnd).padding(6.dp)
                    ) {
                        Text(
                            "OCR",
                            color = Color.White,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onRename)
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(
                        doc.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        formattedDate,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Icon(
                    Icons.Default.Edit,
                    contentDescription = "Đổi tên",
                    modifier = Modifier.size(15.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 6.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(
                    onClick = onSendPdf,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Icon(painter = painterResource(R.drawable.ic_pdf), contentDescription = "Gửi PDF", modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("PDF")
                }
                TextButton(
                    onClick = onSendImages,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                ) {
                    Icon(painter = painterResource(R.drawable.ic_image), contentDescription = "Gửi Ảnh", modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Ảnh")
                }
                IconButton(onClick = onTrash, modifier = Modifier.size(34.dp)) {
                    Icon(
                        painter = painterResource(R.drawable.ic_delete),
                        contentDescription = "Xóa",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun HomeBottomBar(
    tab: HomeTab,
    trashCount: Int,
    onSelectTab: (HomeTab) -> Unit,
    onScanSingle: () -> Unit,
    onScanBatch: () -> Unit
) {
    Surface(tonalElevation = 4.dp, shadowElevation = 6.dp) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            TextButton(
                onClick = { onSelectTab(HomeTab.DOCS) },
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(
                        painter = painterResource(R.drawable.ic_folder),
                        contentDescription = "Tài liệu",
                        tint = if (tab == HomeTab.DOCS) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(22.dp)
                    )
                    Text(
                        "Tài liệu",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (tab == HomeTab.DOCS) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            FilledTonalButton(
                onClick = onScanSingle,
                modifier = Modifier.height(52.dp),
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(horizontal = 12.dp)
            ) {
                Icon(painter = painterResource(R.drawable.ic_description), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(4.dp))
                Text("1 trang", fontWeight = FontWeight.SemiBold)
            }

            Button(
                onClick = onScanBatch,
                modifier = Modifier.weight(1f).height(52.dp),
                shape = RoundedCornerShape(16.dp),
                contentPadding = PaddingValues(horizontal = 14.dp)
            ) {
                Icon(painter = painterResource(R.drawable.ic_scanner), contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(6.dp))
                Text("Scan", fontWeight = FontWeight.Bold)
            }

            TextButton(
                onClick = { onSelectTab(HomeTab.TRASH) },
                shape = RoundedCornerShape(14.dp)
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    BadgedBox(
                        badge = {
                            if (trashCount > 0) {
                                Badge { Text("$trashCount") }
                            }
                        }
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_delete),
                            contentDescription = "Thùng rác",
                            tint = if (tab == HomeTab.TRASH) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                    Text(
                        "Thùng rác",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (tab == HomeTab.TRASH) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun TrashListView(
    trashDocs: List<ScanDoc>,
    thumbFile: (ScanDoc) -> File?,
    onRestore: (ScanDoc) -> Unit,
    onDeleteForever: (ScanDoc) -> Unit
) {
    if (trashDocs.isEmpty()) {
        Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
            Text(
                "Thùng rác trống.\nTài liệu đã xóa sẽ được giữ tại đây 30 ngày trước khi tự động xóa vĩnh viễn.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
        }
    } else {
        val now = remember(trashDocs.size) { System.currentTimeMillis() }
        LazyColumn(
            contentPadding = PaddingValues(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.fillMaxSize()
        ) {
            items(trashDocs, key = { it.id }) { doc ->
                val elapsedMs = now - (doc.deletedAt ?: now)
                val remainingDays = ceil((DocumentStore.TRASH_RETENTION_MS - elapsedMs) / (24.0 * 3600 * 1000))
                    .toInt().coerceAtLeast(1)
                Card(shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        PageThumb(
                            file = thumbFile(doc),
                            rotation = doc.pages.firstOrNull()?.rotation ?: 0,
                            modifier = Modifier.width(50.dp).aspectRatio(0.75f)
                        )
                        Spacer(Modifier.width(12.dp))
                        Column(Modifier.weight(1f)) {
                            Text(doc.title, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "${doc.pages.size} trang · Tự xóa sau $remainingDays ngày",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        FilledTonalIconButton(onClick = { onRestore(doc) }) {
                            Icon(painter = painterResource(R.drawable.ic_restore_trash), contentDescription = "Khôi phục", modifier = Modifier.size(20.dp))
                        }
                        IconButton(onClick = { onDeleteForever(doc) }) {
                            Icon(
                                painter = painterResource(R.drawable.ic_delete_forever),
                                contentDescription = "Xóa vĩnh viễn",
                                tint = MaterialTheme.colorScheme.error,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyStateView(
    hasSearch: Boolean,
    onScanBatch: () -> Unit,
    onScanIdCard: () -> Unit,
    onImportImages: () -> Unit
) {
    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(
                if (hasSearch) "Không tìm thấy tài liệu phù hợp."
                else "Chưa có tài liệu nào.\nQuét tài liệu, ghép CCCD 2 mặt, sách 2 trang hoặc nhập ảnh có sẵn.",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center
            )
            if (!hasSearch) {
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(onClick = onScanBatch, shape = RoundedCornerShape(14.dp)) {
                        Icon(painter = painterResource(R.drawable.ic_scanner), contentDescription = null, modifier = Modifier.size(19.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Quét ngay")
                    }
                    OutlinedButton(onClick = onImportImages, shape = RoundedCornerShape(14.dp)) {
                        Icon(painter = painterResource(R.drawable.ic_image), contentDescription = null, modifier = Modifier.size(19.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Nhập ảnh")
                    }
                }
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onScanIdCard) {
                    Text("Quét CCCD / Thẻ 2 mặt chuẩn A4 →")
                }
            }
        }
    }
}

// =====================================================================
// MÀN HÌNH CHỈNH SỬA PRO KHÔNG PHÁ HỦY → XUẤT PDF PRO / ẢNH / ẢNH DÀI / THƯ VIỆN
// =====================================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditorScreen(
    doc: ScanDoc,
    busy: String?,
    quality: ExportQuality,
    pdfPageSize: PdfPageSize,
    pdfOrientation: PdfOrientation,
    pdfAddMargin: Boolean,
    pdfShowPageNumbers: Boolean,
    canUndo: Boolean,
    canRedo: Boolean,
    savedSignatures: List<SavedSignature>,
    signatureDir: File,
    snackbar: SnackbarHostState,
    fileOf: (ScanPage) -> File,
    rawFileOf: (ScanPage) -> File?,
    onBack: () -> Unit,
    onRename: () -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onQualityChange: (ExportQuality) -> Unit,
    onPdfPageSizeChange: (PdfPageSize) -> Unit,
    onPdfOrientationChange: (PdfOrientation) -> Unit,
    onTogglePdfMargin: () -> Unit,
    onTogglePdfPageNumbers: () -> Unit,
    onAddPages: () -> Unit,
    onImportMoreImages: () -> Unit,
    onRetakePage: (String) -> Unit,
    onUpdatePageCorners: (String, DocumentCornersNorm) -> Unit,
    onApplyPageFilter: (String, DocumentFilter) -> Unit,
    onApplyFilterToAll: (DocumentFilter) -> Unit,
    onUpdatePageAdjustments: (String, ImageAdjustments) -> Unit,
    onUpdatePageMarkups: (String, List<MarkupStroke>) -> Unit,
    onUpdatePageSignatures: (String, List<SignaturePlacement>) -> Unit,
    onCreateHandwrittenSignature: (List<List<NormPoint>>, Int, (SavedSignature?) -> Unit) -> Unit,
    onImportSignatureUri: (Uri, Int?, (SavedSignature?) -> Unit) -> Unit,
    onDeleteSavedSignature: (SavedSignature) -> Unit,
    onApplyPageWatermark: (String, WatermarkSpec?) -> Unit,
    onApplyWatermarkAll: (WatermarkSpec?) -> Unit,
    onRunOcr: (String, (String, String?) -> Unit) -> Unit,
    onShareText: (String) -> Unit,
    onUpdatePageNote: (String, String) -> Unit,
    onDuplicatePage: (String) -> Unit,
    onExtractPage: (String) -> Unit,
    onToggleCurvedDewarp: (String) -> Unit,
    onAutoOrientPage: (String) -> Unit,
    onTrashDoc: () -> Unit,
    onRotate: (String) -> Unit,
    onDeletePage: (String) -> Unit,
    onMove: (Int, Int) -> Unit,
    onSendPdf: (PdfExportOptions) -> Unit,
    onSendImages: () -> Unit,
    onSendLongImage: () -> Unit,
    onSaveGallery: () -> Unit
) {
    val context = LocalContext.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val hasPages = doc.pages.isNotEmpty()
    val pagerState = rememberPagerState(initialPage = 0) { doc.pages.size.coerceAtLeast(1) }
    val stripState = rememberLazyListState()
    val reorderStripState = rememberReorderableLazyListState(stripState) { from, to ->
        onMove(from.index, to.index)
    }

    val currentIndex = pagerState.currentPage.coerceIn(0, (doc.pages.size - 1).coerceAtLeast(0))
    val currentPage = doc.pages.getOrNull(currentIndex)
    val currentRawFile = remember(currentPage?.id, currentPage?.rawFileName) {
        currentPage?.let { rawFileOf(it) }
    }

    var editingCropPage by remember { mutableStateOf<ScanPage?>(null) }
    var markupTargetPage by remember { mutableStateOf<ScanPage?>(null) }
    var signatureTargetPage by remember { mutableStateOf<ScanPage?>(null) }
    var watermarkTargetPage by remember { mutableStateOf<ScanPage?>(null) }
    var ocrTargetPage by remember { mutableStateOf<ScanPage?>(null) }
    var noteTargetPage by remember { mutableStateOf<ScanPage?>(null) }
    var showPdfExportDialog by remember { mutableStateOf(false) }

    var showAdjustPanel by remember(currentIndex) { mutableStateOf(false) }
    var sliderBrightness by remember(currentPage?.id, currentPage?.adjustments) {
        mutableFloatStateOf((currentPage?.adjustments?.brightness ?: 0).toFloat())
    }
    var sliderContrast by remember(currentPage?.id, currentPage?.adjustments) {
        mutableFloatStateOf((currentPage?.adjustments?.contrast ?: 0).toFloat())
    }
    var sliderDetail by remember(currentPage?.id, currentPage?.adjustments) {
        mutableFloatStateOf((currentPage?.adjustments?.detail ?: 50).toFloat())
    }

    var isComparingRaw by remember { mutableStateOf(false) }
    var zoom by remember(currentIndex) { mutableFloatStateOf(1f) }
    var pan by remember(currentIndex) { mutableStateOf(Offset.Zero) }

    LaunchedEffect(currentIndex) {
        isComparingRaw = false
        if (currentIndex in doc.pages.indices) {
            stripState.animateScrollToItem(currentIndex)
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Quay lại")
                    }
                },
                title = {
                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(onClick = onRename)
                            .padding(vertical = 4.dp, horizontal = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            doc.title,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        Spacer(Modifier.width(6.dp))
                        Icon(Icons.Default.Edit, contentDescription = "Đổi tên", modifier = Modifier.size(17.dp))
                    }
                },
                actions = {
                    FilledTonalButton(
                        onClick = onAddPages,
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                        modifier = Modifier.height(34.dp).padding(end = 2.dp)
                    ) {
                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(3.dp))
                        Text("Quét tiếp", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                    }
                    IconButton(onClick = onUndo, enabled = canUndo) {
                        Icon(painter = painterResource(R.drawable.ic_undo), contentDescription = "Hoàn tác", modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = onRedo, enabled = canRedo) {
                        Icon(painter = painterResource(R.drawable.ic_redo), contentDescription = "Làm lại", modifier = Modifier.size(20.dp))
                    }
                    IconButton(onClick = onTrashDoc) {
                        Icon(painter = painterResource(R.drawable.ic_delete), contentDescription = "Chuyển vào thùng rác", modifier = Modifier.size(20.dp))
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            Surface(tonalElevation = 4.dp, shadowElevation = 6.dp) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    // Dòng chất lượng + nút 1 chạm mở Tùy chỉnh PDF Pro (5 khổ giấy, số trang, mật khẩu RC4-128)
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(ExportQuality.entries) { option ->
                            FilterChip(
                                selected = quality == option,
                                onClick = { onQualityChange(option) },
                                label = { Text("${option.label} (${option.hint})", style = MaterialTheme.typography.labelSmall) },
                                modifier = Modifier.height(28.dp)
                            )
                        }
                        item {
                            val pdfTag = buildString {
                                append("PDF: ${pdfPageSize.label}")
                                if (pdfShowPageNumbers) append(" · #")
                                append(" · Khóa/Tùy chỉnh")
                            }
                            FilterChip(
                                selected = false,
                                onClick = { showPdfExportDialog = true },
                                leadingIcon = { Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(14.dp)) },
                                label = { Text(pdfTag, style = MaterialTheme.typography.labelSmall) },
                                modifier = Modifier.height(28.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    // Hàng nút xuất file: Gửi PDF | Gửi Ảnh | Ảnh dài (Zalo) | Lưu Thư viện
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Button(
                            onClick = {
                                onSendPdf(
                                    PdfExportOptions(
                                        pageSize = pdfPageSize,
                                        orientation = pdfOrientation,
                                        marginPt = if (pdfAddMargin) 18f else 0f,
                                        showPageNumbers = pdfShowPageNumbers,
                                        password = "",
                                        embedOcrText = true
                                    )
                                )
                            },
                            enabled = hasPages,
                            modifier = Modifier.weight(1.15f).height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 10.dp)
                        ) {
                            Icon(painter = painterResource(R.drawable.ic_pdf), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(5.dp))
                            Text("Gửi PDF", fontWeight = FontWeight.Bold, fontSize = 13.sp, maxLines = 1)
                        }
                        FilledTonalButton(
                            onClick = onSendImages,
                            enabled = hasPages,
                            modifier = Modifier.weight(0.95f).height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) {
                            Icon(painter = painterResource(R.drawable.ic_image), contentDescription = null, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Ảnh", fontWeight = FontWeight.SemiBold, fontSize = 13.sp, maxLines = 1)
                        }
                        FilledTonalButton(
                            onClick = onSendLongImage,
                            enabled = hasPages,
                            modifier = Modifier.weight(0.95f).height(48.dp),
                            shape = RoundedCornerShape(14.dp),
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) {
                            Text("Ảnh dài", fontWeight = FontWeight.SemiBold, fontSize = 12.sp, maxLines = 1)
                        }
                        FilledTonalIconButton(
                            onClick = onSaveGallery,
                            enabled = hasPages,
                            modifier = Modifier.size(48.dp)
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_folder),
                                contentDescription = "Lưu vào Thư viện ảnh",
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            BusyBar(busy)

            if (!hasPages) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        FilledTonalButton(onClick = onAddPages) {
                            Icon(painter = painterResource(R.drawable.ic_add_photo), contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Quét thêm")
                        }
                        OutlinedButton(onClick = onImportMoreImages) {
                            Icon(painter = painterResource(R.drawable.ic_image), contentDescription = null, modifier = Modifier.size(20.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Nhập ảnh")
                        }
                    }
                }
            } else {
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant)
                ) {
                    val fitRotated = minOf(maxWidth, maxHeight) / maxOf(maxWidth, maxHeight)
                    HorizontalPager(
                        state = pagerState,
                        userScrollEnabled = zoom <= 1.02f,
                        key = { idx -> doc.pages.getOrNull(idx)?.id ?: idx },
                        modifier = Modifier.fillMaxSize()
                    ) { pageIdx ->
                        val page = doc.pages.getOrNull(pageIdx) ?: return@HorizontalPager
                        val pageRaw = rawFileOf(page)
                        val showRaw = isComparingRaw && pageIdx == currentIndex && pageRaw != null
                        val displayFile = if (showRaw) pageRaw!! else fileOf(page)
                        val cacheKey = "${page.id}_${page.revision}_${if (showRaw) "raw" else "out"}"
                        val imageRequest = remember(displayFile.absolutePath, cacheKey) {
                            ImageRequest.Builder(context)
                                .data(displayFile)
                                .memoryCacheKey(cacheKey)
                                .diskCacheKey(cacheKey)
                                .build()
                        }

                        AsyncImage(
                            model = imageRequest,
                            contentDescription = "Trang ${pageIdx + 1}",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(8.dp)
                                .pointerInput(page.id) {
                                    detectTapGestures(
                                        onDoubleTap = {
                                            if (zoom > 1.05f) {
                                                zoom = 1f
                                                pan = Offset.Zero
                                            } else {
                                                zoom = 2.4f
                                            }
                                        }
                                    )
                                }
                                .pointerInput(page.id) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false)
                                        do {
                                            val event = awaitPointerEvent()
                                            val pressedCount = event.changes.count { it.pressed }
                                            if (pressedCount >= 2 || zoom > 1.02f) {
                                                val zoomChange = event.calculateZoom()
                                                val panChange = event.calculatePan()
                                                val newZoom = (zoom * zoomChange).coerceIn(1f, 4f)
                                                if (newZoom <= 1.02f) {
                                                    zoom = 1f
                                                    pan = Offset.Zero
                                                } else {
                                                    zoom = newZoom
                                                    val maxX = size.width * (zoom - 1f) / 2f
                                                    val maxY = size.height * (zoom - 1f) / 2f
                                                    pan = Offset(
                                                        x = (pan.x + panChange.x).coerceIn(-maxX, maxX),
                                                        y = (pan.y + panChange.y).coerceIn(-maxY, maxY)
                                                    )
                                                }
                                                event.changes.forEach { it.consume() }
                                            }
                                        } while (event.changes.any { it.pressed })
                                    }
                                }
                                .graphicsLayer {
                                    rotationZ = page.rotation.toFloat()
                                    val baseScale = if (page.rotation % 180 != 0) fitRotated else 1f
                                    scaleX = baseScale * zoom
                                    scaleY = baseScale * zoom
                                    translationX = pan.x
                                    translationY = pan.y
                                }
                        )
                    }

                    // Huy hiệu số trang & mức zoom
                    Surface(
                        shape = CircleShape,
                        color = Color.Black.copy(alpha = 0.6f),
                        modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp)
                    ) {
                        val badgeLabel = when {
                            isComparingRaw -> "Ảnh gốc chưa xử lý"
                            zoom > 1.05f -> "Trang ${currentIndex + 1}/${doc.pages.size} · ${String.format(Locale.US, "%.1fx", zoom)}"
                            else -> "Trang ${currentIndex + 1} / ${doc.pages.size}"
                        }
                        Text(
                            badgeLabel,
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }

                    // Huy hiệu ghi chú trang (nếu có)
                    if (!currentPage?.note.isNullOrBlank()) {
                        Surface(
                            shape = RoundedCornerShape(12.dp),
                            color = Color(0xCC37474F),
                            modifier = Modifier
                                .align(Alignment.BottomStart)
                                .padding(10.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .clickable { noteTargetPage = currentPage }
                        ) {
                            Text(
                                text = "Ghi chú: ${currentPage?.note.orEmpty()}",
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }

                    // Nút nhấn giữ So sánh ảnh gốc ↔ ảnh sau xử lý
                    if (currentRawFile != null) {
                        Surface(
                            shape = CircleShape,
                            color = if (isComparingRaw) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.62f),
                            modifier = Modifier
                                .align(Alignment.BottomEnd)
                                .padding(10.dp)
                                .pointerInput(currentPage?.id) {
                                    awaitEachGesture {
                                        awaitFirstDown(requireUnconsumed = false)
                                        isComparingRaw = true
                                        waitForUpOrCancellation()
                                        isComparingRaw = false
                                    }
                                }
                        ) {
                            Text(
                                text = if (isComparingRaw) "Đang xem gốc" else "Giữ so sánh",
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Medium,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                            )
                        }
                    }
                }

                // Bảng 3 thanh trượt tinh chỉnh không phá hủy (Độ sáng / Tương phản / Độ nét)
                if (currentPage != null && showAdjustPanel) {
                    Surface(
                        tonalElevation = 3.dp,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 2.dp)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Tinh chỉnh ánh sáng · Tương phản · Độ nét", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
                                TextButton(
                                    onClick = {
                                        sliderBrightness = 0f
                                        sliderContrast = 0f
                                        sliderDetail = 50f
                                        onUpdatePageAdjustments(currentPage.id, ImageAdjustments())
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.height(24.dp)
                                ) {
                                    Text("Đặt lại", fontSize = 11.sp)
                                }
                            }
                            EditorSliderRow(
                                label = "Độ sáng",
                                value = sliderBrightness,
                                range = -50f..50f,
                                valueText = sliderBrightness.roundToInt().let { if (it > 0) "+$it" else "$it" },
                                onValueChange = { sliderBrightness = it },
                                onFinished = {
                                    onUpdatePageAdjustments(
                                        currentPage.id,
                                        ImageAdjustments(
                                            brightness = sliderBrightness.roundToInt(),
                                            contrast = sliderContrast.roundToInt(),
                                            detail = sliderDetail.roundToInt()
                                        )
                                    )
                                }
                            )
                            EditorSliderRow(
                                label = "Tương phản",
                                value = sliderContrast,
                                range = -50f..50f,
                                valueText = sliderContrast.roundToInt().let { if (it > 0) "+$it" else "$it" },
                                onValueChange = { sliderContrast = it },
                                onFinished = {
                                    onUpdatePageAdjustments(
                                        currentPage.id,
                                        ImageAdjustments(
                                            brightness = sliderBrightness.roundToInt(),
                                            contrast = sliderContrast.roundToInt(),
                                            detail = sliderDetail.roundToInt()
                                        )
                                    )
                                }
                            )
                            EditorSliderRow(
                                label = "Độ nét",
                                value = sliderDetail,
                                range = 0f..100f,
                                valueText = "${sliderDetail.roundToInt()}",
                                onValueChange = { sliderDetail = it },
                                onFinished = {
                                    onUpdatePageAdjustments(
                                        currentPage.id,
                                        ImageAdjustments(
                                            brightness = sliderBrightness.roundToInt(),
                                            contrast = sliderContrast.roundToInt(),
                                            detail = sliderDetail.roundToInt()
                                        )
                                    )
                                }
                            )
                        }
                    }
                }

                // Dải chọn 6 bộ lọc Magic Pro + "Áp tất cả"
                if (currentPage != null && currentRawFile != null) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        items(DocumentFilter.entries) { filter ->
                            FilterChip(
                                selected = currentPage.filter == filter,
                                onClick = { onApplyPageFilter(currentPage.id, filter) },
                                label = { Text(filter.label, style = MaterialTheme.typography.labelSmall) },
                                modifier = Modifier.height(30.dp)
                            )
                        }
                        if (doc.pages.size > 1) {
                            item {
                                TextButton(
                                    onClick = { onApplyFilterToAll(currentPage.filter) },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.height(30.dp)
                                ) {
                                    Text("Áp tất cả", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }

                // Thanh công cụ Pro cuộn ngang 1 tay (Đủ 100% tính năng tinh túy của CamScanner)
                if (currentPage != null) {
                    LazyRow(
                        modifier = Modifier.fillMaxWidth(),
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (currentRawFile != null) {
                            item {
                                TextButton(
                                    onClick = { editingCropPage = currentPage },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Icon(painter = painterResource(R.drawable.ic_crop), contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("4 góc", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                            item {
                                val dewarpOn = currentPage.dewarpCurved
                                TextButton(
                                    onClick = { onToggleCurvedDewarp(currentPage.id) },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Icon(
                                        painter = painterResource(R.drawable.ic_filter_magic),
                                        contentDescription = null,
                                        tint = if (dewarpOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(16.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        if (dewarpOn) "Phẳng cong ✓" else "Phẳng cong",
                                        color = if (dewarpOn) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        fontWeight = if (dewarpOn) FontWeight.Bold else FontWeight.Normal,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                            item {
                                val active = showAdjustPanel || !currentPage.adjustments.isDefault
                                TextButton(
                                    onClick = { showAdjustPanel = !showAdjustPanel },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Icon(
                                        Icons.Default.Edit,
                                        contentDescription = null,
                                        tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        if (!currentPage.adjustments.isDefault) "Tinh chỉnh ✓" else "Tinh chỉnh",
                                        color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                            item {
                                val hasMarkup = currentPage.markups.isNotEmpty()
                                TextButton(
                                    onClick = { markupTargetPage = currentPage },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        if (hasMarkup) "Tẩy & Vẽ ✓" else "Tẩy & Vẽ",
                                        color = if (hasMarkup) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        fontWeight = if (hasMarkup) FontWeight.Bold else FontWeight.Normal,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                            item {
                                val hasSig = currentPage.signatures.isNotEmpty()
                                TextButton(
                                    onClick = { signatureTargetPage = currentPage },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        if (hasSig) "Ký tên ✓" else "Ký tên",
                                        color = if (hasSig) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        fontWeight = if (hasSig) FontWeight.Bold else FontWeight.Normal,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                            item {
                                val hasWm = currentPage.watermark != null
                                TextButton(
                                    onClick = { watermarkTargetPage = currentPage },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Text(
                                        if (hasWm) "Dấu chìm ✓" else "Dấu chìm",
                                        color = if (hasWm) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                        fontWeight = if (hasWm) FontWeight.Bold else FontWeight.Normal,
                                        style = MaterialTheme.typography.labelMedium
                                    )
                                }
                            }
                        }
                        item {
                            val hasOcr = !currentPage.ocrText.isNullOrBlank()
                            TextButton(
                                onClick = { ocrTargetPage = currentPage },
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    if (hasOcr) "OCR chữ ✓" else "OCR chữ",
                                    color = if (hasOcr) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                    fontWeight = if (hasOcr) FontWeight.Bold else FontWeight.Normal,
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                        item {
                            TextButton(
                                onClick = { onRotate(currentPage.id) },
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                            ) {
                                Icon(painter = painterResource(R.drawable.ic_rotate_right), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Xoay 90°", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        item {
                            TextButton(
                                onClick = { onAutoOrientPage(currentPage.id) },
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                            ) {
                                Icon(painter = painterResource(R.drawable.ic_scanner), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Tự xoay", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        item {
                            TextButton(
                                onClick = { onRetakePage(currentPage.id) },
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                            ) {
                                Icon(painter = painterResource(R.drawable.ic_camera), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Chụp lại", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        item {
                            TextButton(
                                onClick = onAddPages,
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                            ) {
                                Icon(painter = painterResource(R.drawable.ic_add_photo), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Quét thêm", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        item {
                            TextButton(
                                onClick = onImportMoreImages,
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                            ) {
                                Icon(painter = painterResource(R.drawable.ic_image), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Nhập ảnh", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        item {
                            TextButton(
                                onClick = { onDuplicatePage(currentPage.id) },
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                            ) {
                                Text("Nhân bản", style = MaterialTheme.typography.labelMedium)
                            }
                        }
                        if (doc.pages.size > 1) {
                            item {
                                TextButton(
                                    onClick = { onExtractPage(currentPage.id) },
                                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                                ) {
                                    Text("Tách trang", style = MaterialTheme.typography.labelMedium)
                                }
                            }
                        }
                        item {
                            TextButton(
                                onClick = { noteTargetPage = currentPage },
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                            ) {
                                Text(
                                    if (!currentPage.note.isNullOrBlank()) "Ghi chú ✓" else "Ghi chú",
                                    style = MaterialTheme.typography.labelMedium
                                )
                            }
                        }
                        item {
                            TextButton(
                                onClick = { onDeletePage(currentPage.id) },
                                contentPadding = PaddingValues(horizontal = 9.dp, vertical = 4.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete),
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("Xóa", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelMedium)
                            }
                        }
                    }
                }

                // Dải thumbnail ngang O(1) (chạm chuyển trang, giữ-kéo đổi thứ tự)
                LazyRow(
                    state = stripState,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth().height(78.dp)
                ) {
                    itemsIndexed(doc.pages, key = { _, page -> page.id }) { idx, page ->
                        ReorderableItem(reorderStripState, key = page.id) { isDragging ->
                            val isSelected = idx == currentIndex
                            val borderColor = if (isSelected) MaterialTheme.colorScheme.primary else Color.Transparent
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .aspectRatio(0.75f)
                                    .graphicsLayer {
                                        val scale = if (isDragging) 1.08f else 1f
                                        scaleX = scale
                                        scaleY = scale
                                    }
                                    .clip(RoundedCornerShape(10.dp))
                                    .border(width = if (isSelected) 2.5.dp else 0.dp, color = borderColor, shape = RoundedCornerShape(10.dp))
                                    .longPressDraggableHandle(
                                        onDragStarted = { haptic.performHapticFeedback(HapticFeedbackType.LongPress) }
                                    )
                                    .clickable {
                                        scope.launch { pagerState.scrollToPage(idx) }
                                    }
                            ) {
                                PageThumb(
                                    file = fileOf(page),
                                    rotation = page.rotation,
                                    cacheKey = "${page.id}_${page.revision}",
                                    modifier = Modifier.fillMaxSize()
                                )
                                Surface(
                                    shape = RoundedCornerShape(bottomEnd = 6.dp),
                                    color = if (isSelected) MaterialTheme.colorScheme.primary else Color.Black.copy(alpha = 0.6f),
                                    modifier = Modifier.align(Alignment.TopStart)
                                ) {
                                    Text(
                                        "${idx + 1}",
                                        color = Color.White,
                                        style = MaterialTheme.typography.labelSmall,
                                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                    )
                                }
                            }
                        }
                    }
                    // Thẻ "+ Quét tiếp" ở cuối dải trang (giống CamScanner -> 1 chạm mở Camera nối thêm trang!)
                    item(key = "__add_more_pages__") {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                            modifier = Modifier
                                .fillMaxHeight()
                                .aspectRatio(0.78f)
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f))
                                .border(
                                    width = 1.5.dp,
                                    color = MaterialTheme.colorScheme.primary,
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .clickable(onClick = onAddPages)
                        ) {
                            Icon(
                                Icons.Default.Add,
                                contentDescription = "Quét tiếp",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(22.dp)
                            )
                            Text(
                                "Quét tiếp",
                                color = MaterialTheme.colorScheme.primary,
                                fontSize = 9.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }
            }
        }
    }

    // --- Các Dialog Pro trong EditorScreen ---
    editingCropPage?.let { targetPage ->
        val rawFile = rawFileOf(targetPage)
        if (rawFile != null) {
            val cropPhoto = remember(targetPage.id, targetPage.revision) {
                CapturedPhoto(
                    id = targetPage.id,
                    rawFile = rawFile,
                    file = fileOf(targetPage),
                    rotation = targetPage.rotation,
                    filter = targetPage.filter,
                    adjustments = targetPage.adjustments,
                    corners = targetPage.corners,
                    dewarpCurved = targetPage.dewarpCurved,
                    revision = targetPage.revision
                )
            }
            ManualCropDialog(
                photo = cropPhoto,
                onDismiss = { editingCropPage = null },
                onApply = { newCorners ->
                    editingCropPage = null
                    onUpdatePageCorners(targetPage.id, newCorners)
                }
            )
        } else {
            editingCropPage = null
        }
    }

    markupTargetPage?.let { targetPage ->
        PageMarkupDialog(
            pageFile = fileOf(targetPage),
            cacheKey = "${targetPage.id}_${targetPage.revision}",
            pageRotation = targetPage.rotation,
            initialMarkups = targetPage.markups,
            onDismiss = { markupTargetPage = null },
            onApply = { strokes ->
                markupTargetPage = null
                onUpdatePageMarkups(targetPage.id, strokes)
            }
        )
    }

    signatureTargetPage?.let { targetPage ->
        SignatureStudioDialog(
            pageFile = fileOf(targetPage),
            cacheKey = "${targetPage.id}_${targetPage.revision}",
            pageRotation = targetPage.rotation,
            signatureDir = signatureDir,
            savedSignatures = savedSignatures,
            initialPlacements = targetPage.signatures,
            onCreateHandwrittenSignature = onCreateHandwrittenSignature,
            onImportSignatureUri = onImportSignatureUri,
            onDeleteSavedSignature = onDeleteSavedSignature,
            onDismiss = { signatureTargetPage = null },
            onApply = { placements ->
                signatureTargetPage = null
                onUpdatePageSignatures(targetPage.id, placements)
            }
        )
    }

    watermarkTargetPage?.let { targetPage ->
        WatermarkDialog(
            initial = targetPage.watermark,
            pageCount = doc.pages.size,
            onDismiss = { watermarkTargetPage = null },
            onApplyPage = { wm ->
                watermarkTargetPage = null
                onApplyPageWatermark(targetPage.id, wm)
            },
            onApplyAll = { wm ->
                watermarkTargetPage = null
                onApplyWatermarkAll(wm)
            }
        )
    }

    ocrTargetPage?.let { targetPage ->
        OcrResultDialog(
            initialText = targetPage.ocrText,
            onRunOcr = { cb -> onRunOcr(targetPage.id, cb) },
            onShareText = onShareText,
            onDismiss = { ocrTargetPage = null }
        )
    }

    noteTargetPage?.let { targetPage ->
        PageNoteDialog(
            initialNote = targetPage.note,
            onDismiss = { noteTargetPage = null },
            onSave = { note ->
                noteTargetPage = null
                onUpdatePageNote(targetPage.id, note)
            }
        )
    }

    if (showPdfExportDialog) {
        PdfExportDialog(
            initialPageSize = pdfPageSize,
            initialOrientation = pdfOrientation,
            initialAddMargin = pdfAddMargin,
            initialShowPageNumbers = pdfShowPageNumbers,
            hasAnyOcr = doc.pages.any { it.ocrLines.isNotEmpty() || !it.ocrText.isNullOrBlank() },
            onUpdatePageSize = onPdfPageSizeChange,
            onUpdateOrientation = onPdfOrientationChange,
            onToggleMargin = onTogglePdfMargin,
            onTogglePageNumbers = onTogglePdfPageNumbers,
            onDismiss = { showPdfExportDialog = false },
            onExport = { options ->
                showPdfExportDialog = false
                onSendPdf(options)
            }
        )
    }
}

@Composable
private fun EditorSliderRow(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    valueText: String,
    onValueChange: (Float) -> Unit,
    onFinished: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .height(30.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(66.dp))
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onFinished,
            valueRange = range,
            modifier = Modifier.weight(1f)
        )
        Text(
            valueText,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.End,
            modifier = Modifier.width(30.dp)
        )
    }
}

// =====================================================================
// ĐỔI TÊN THÔNG MINH – Tùy chọn chèn Ngày/Tháng/Năm 1 chạm + Cài mẫu tên mặc định
// =====================================================================
@Composable
private fun RenameDialog(
    initial: String,
    docNameTemplate: DocNameTemplate,
    onDismiss: () -> Unit,
    onOpenNamingSettings: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var value by remember { mutableStateOf(TextFieldValue(initial, selection = TextRange(0, initial.length))) }
    val focusRequester = remember { FocusRequester() }
    val keyboard = LocalSoftwareKeyboardController.current

    val nowMs = remember { System.currentTimeMillis() }
    val cal = remember(nowMs) { java.util.Calendar.getInstance().apply { timeInMillis = nowMs } }
    val dd = remember(cal) { String.format(Locale.US, "%02d", cal.get(java.util.Calendar.DAY_OF_MONTH)) }
    val mm = remember(cal) { String.format(Locale.US, "%02d", cal.get(java.util.Calendar.MONTH) + 1) }
    val yyyy = remember(cal) { String.format(Locale.US, "%04d", cal.get(java.util.Calendar.YEAR)) }
    val hhmm = remember(cal) {
        String.format(Locale.US, "%02dh%02d", cal.get(java.util.Calendar.HOUR_OF_DAY), cal.get(java.util.Calendar.MINUTE))
    }

    val defaultSample = remember(docNameTemplate, nowMs) { docNameTemplate.format(nowMs) }
    val quickTemplates = remember(docNameTemplate, nowMs) {
        listOf(
            "Mẫu mặc định" to defaultSample,
            "Ngày-Tháng-Năm" to "$dd-$mm-$yyyy",
            "Tháng-Năm" to "$mm-$yyyy",
            "Năm" to yyyy,
            "Năm-Tháng-Ngày" to "$yyyy-$mm-$dd",
            "Ngày Giờ" to "$dd-$mm $hhmm"
        )
    }

    fun setFullText(newText: String) {
        value = TextFieldValue(newText, selection = TextRange(newText.length))
    }

    fun appendToken(token: String) {
        val cur = value.text.trimEnd()
        val next = if (cur.isEmpty()) token else "$cur $token"
        value = TextFieldValue(next, selection = TextRange(next.length))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Đổi tên tài liệu", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.Sentences,
                        imeAction = ImeAction.Done
                    ),
                    keyboardActions = KeyboardActions(onDone = { if (value.text.isNotBlank()) onConfirm(value.text) }),
                    trailingIcon = {
                        if (value.text.isNotEmpty()) {
                            IconButton(onClick = { value = TextFieldValue("") }) {
                                Icon(Icons.Default.Close, contentDescription = "Xóa chữ")
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth().focusRequester(focusRequester)
                )

                Text("Chọn nhanh theo Ngày / Tháng / Năm:", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(quickTemplates) { (label, formatted) ->
                        FilterChip(
                            selected = value.text == formatted,
                            onClick = { setFullText(formatted) },
                            label = { Text("$label ($formatted)", fontSize = 11.sp, maxLines = 1) },
                            modifier = Modifier.height(30.dp)
                        )
                    }
                }

                Text("Hoặc chèn thêm vào cuối tên:", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    item {
                        FilterChip(
                            selected = false,
                            onClick = { appendToken(dd) },
                            label = { Text("+ Ngày ($dd)", fontSize = 11.sp) },
                            modifier = Modifier.height(28.dp)
                        )
                    }
                    item {
                        FilterChip(
                            selected = false,
                            onClick = { appendToken(mm) },
                            label = { Text("+ Tháng ($mm)", fontSize = 11.sp) },
                            modifier = Modifier.height(28.dp)
                        )
                    }
                    item {
                        FilterChip(
                            selected = false,
                            onClick = { appendToken(yyyy) },
                            label = { Text("+ Năm ($yyyy)", fontSize = 11.sp) },
                            modifier = Modifier.height(28.dp)
                        )
                    }
                    item {
                        FilterChip(
                            selected = false,
                            onClick = { appendToken("$dd-$mm-$yyyy") },
                            label = { Text("+ $dd-$mm-$yyyy", fontSize = 11.sp) },
                            modifier = Modifier.height(28.dp)
                        )
                    }
                }

                OutlinedButton(
                    onClick = onOpenNamingSettings,
                    shape = RoundedCornerShape(10.dp),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(15.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Cài mẫu tên mặc định (Ngày/Tháng/Năm)…", fontSize = 12.sp)
                }
            }
        },
        confirmButton = {
            Button(onClick = { onConfirm(value.text) }, enabled = value.text.isNotBlank()) { Text("Lưu") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Hủy") } }
    )

    LaunchedEffect(Unit) {
        withFrameNanos { }
        focusRequester.requestFocus()
        keyboard?.show()
    }
}

// =====================================================================
// Thành phần dùng chung
// =====================================================================
@Composable
private fun BusyBar(busy: String?) {
    if (busy != null) {
        Column(Modifier.fillMaxWidth()) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
            Text(
                busy,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
            )
        }
    }
}

@Composable
private fun PageThumb(
    file: File?,
    rotation: Int,
    modifier: Modifier = Modifier,
    cacheKey: String? = null
) {
    val context = LocalContext.current
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant),
        contentAlignment = Alignment.Center
    ) {
        if (file != null) {
            val model: Any = if (cacheKey != null) {
                remember(file.absolutePath, cacheKey) {
                    ImageRequest.Builder(context)
                        .data(file)
                        .memoryCacheKey("thumb_$cacheKey")
                        .diskCacheKey("thumb_$cacheKey")
                        .build()
                }
            } else {
                file
            }
            AsyncImage(
                model = model,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        rotationZ = rotation.toFloat()
                        val s = if (rotation % 180 != 0) 0.75f else 1f
                        scaleX = s
                        scaleY = s
                    }
            )
        }
    }
}
