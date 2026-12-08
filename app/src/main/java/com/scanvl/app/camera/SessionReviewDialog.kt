package com.scanvl.app.camera

import android.graphics.Bitmap
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.scanvl.app.R
import com.scanvl.app.data.CapturedPhoto
import com.scanvl.app.data.DocumentFilter
import com.scanvl.app.data.ImageAdjustments
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/**
 * Màn hình xem lại chuyên nghiệp sau khi chụp (U6 + U8):
 * - Pinch-to-Zoom (1x–4x) + Double-Tap Zoom.
 * - Nút giữ **So sánh (Compare)** ở góc trên phải: giữ ngón tay để soi tức thì ảnh gốc raw vs ảnh đã xử lý.
 * - Dải **Thumbnail xem trước trực tiếp 4 bộ lọc** (~160px tạo < 15ms) + nút **Áp tất cả** khi chụp nhiều trang.
 * - Hiệu ứng dải quét xanh mượt (**Scan-Wipe**) trong lúc xử lý ảnh thay vì vòng xoay tĩnh.
 * - Đủ thao tác: Chỉnh 4 góc (Kính lúp 2.5x) | Phẳng cong (Coons 16×16) | Xoay | Gốc | Xóa.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SessionReviewDialog(
    photos: List<CapturedPhoto>,
    initialIndex: Int = 0,
    onDismiss: () -> Unit,
    onRotate: (Int) -> Unit,
    onUpdateManualCorners: (Int, DocumentCornersNorm) -> Unit,
    onToggleCurvedDewarp: (Int) -> Unit,
    onRestoreOriginal: (Int) -> Unit,
    onApplyFilter: (Int, DocumentFilter) -> Unit,
    onApplyFilterToAll: (DocumentFilter) -> Unit,
    onUpdateAdjustments: (Int, ImageAdjustments) -> Unit = { _, _ -> },
    onDelete: (Int) -> Unit,
    onFinish: () -> Unit,
    onSendPdf: (() -> Unit)? = null
) {
    if (photos.isEmpty()) {
        onDismiss()
        return
    }

    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val pagerState = rememberPagerState(
        initialPage = initialIndex.coerceIn(0, photos.size - 1)
    ) { photos.size }
    val stripListState = rememberLazyListState()

    val currentIndex = pagerState.currentPage.coerceIn(0, photos.size - 1)
    val currentPhoto = photos.getOrNull(currentIndex)

    var manualCropIndex by remember { mutableStateOf<Int?>(null) }
    var zoomScale by remember(currentIndex) { mutableFloatStateOf(1f) }
    var panOffset by remember(currentIndex) { mutableStateOf(Offset.Zero) }
    var isComparingRaw by remember(currentIndex) { mutableStateOf(false) }
    var showAdjustPanel by remember(currentIndex) { mutableStateOf(false) }
    var sliderBrightness by remember(currentPhoto?.id, currentPhoto?.adjustments) {
        mutableFloatStateOf((currentPhoto?.adjustments?.brightness ?: 0).toFloat())
    }
    var sliderContrast by remember(currentPhoto?.id, currentPhoto?.adjustments) {
        mutableFloatStateOf((currentPhoto?.adjustments?.contrast ?: 0).toFloat())
    }
    var sliderDetail by remember(currentPhoto?.id, currentPhoto?.adjustments) {
        mutableFloatStateOf((currentPhoto?.adjustments?.detail ?: 50).toFloat())
    }

    // U6: Tạo dải thumbnail xem trước trực tiếp 4 bộ lọc cho trang đang xem (< 15ms trên luồng nền)
    var filterThumbs by remember { mutableStateOf<Map<DocumentFilter, Bitmap>>(emptyMap()) }
    LaunchedEffect(currentPhoto?.id, currentPhoto?.isCropped, currentPhoto?.dewarpCurved, currentPhoto?.revision) {
        val photo = currentPhoto ?: return@LaunchedEffect
        if (photo.isProcessing) return@LaunchedEffect
        val generated = withContext(Dispatchers.Default) {
            DocumentCropper.generateFilterThumbnails(photo.trimmedFile, photo.rawFile)
        }
        val old = filterThumbs
        filterThumbs = generated
        old.values.forEach { if (!it.isRecycled) it.recycle() }
    }
    DisposableEffect(Unit) {
        onDispose {
            filterThumbs.values.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    LaunchedEffect(currentIndex) {
        if (currentIndex in photos.indices) {
            stripListState.animateScrollToItem(currentIndex)
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = Color(0xFF121212),
            modifier = Modifier.fillMaxSize()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                TopAppBar(
                    title = {
                        Text(
                            text = "Trang ${currentIndex + 1} / ${photos.size}",
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(
                                Icons.AutoMirrored.Filled.ArrowBack,
                                contentDescription = "Quay lại camera",
                                tint = Color.White
                            )
                        }
                    },
                    actions = {
                        TextButton(
                            onClick = onDismiss,
                            contentPadding = PaddingValues(horizontal = 8.dp)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = null, tint = Color(0xFF00E676), modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(2.dp))
                            Text("Quét tiếp", color = Color(0xFF00E676), fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                        if (onSendPdf != null) {
                            FilledTonalButton(
                                onClick = onSendPdf,
                                shape = RoundedCornerShape(12.dp),
                                colors = ButtonDefaults.filledTonalButtonColors(
                                    containerColor = Color(0x3300BFA5),
                                    contentColor = Color(0xFF00BFA5)
                                ),
                                contentPadding = PaddingValues(horizontal = 9.dp),
                                modifier = Modifier.padding(end = 4.dp)
                            ) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_pdf),
                                    contentDescription = null,
                                    modifier = Modifier.size(17.dp)
                                )
                                Spacer(Modifier.width(4.dp))
                                Text("PDF", fontSize = 12.sp)
                            }
                        }
                        Button(
                            onClick = onFinish,
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00BFA5)),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Xong", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF1E1E1E))
                )

                // Vùng xem ảnh lớn có Pinch-to-Zoom + Nút giữ Compare + Hiệu ứng Scan-Wipe
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Color.Black)
                ) {
                    val fitRotated = minOf(maxWidth, maxHeight) / maxOf(maxWidth, maxHeight)
                    val boxW = constraints.maxWidth.toFloat()
                    val boxH = constraints.maxHeight.toFloat()

                    HorizontalPager(
                        state = pagerState,
                        key = { idx -> photos.getOrNull(idx)?.id ?: idx },
                        userScrollEnabled = zoomScale <= 1.02f,
                        modifier = Modifier.fillMaxSize()
                    ) { pageIdx ->
                        val item = photos.getOrNull(pageIdx) ?: return@HorizontalPager
                        val isCurrent = pageIdx == currentIndex
                        val displayFile = if (isCurrent && isComparingRaw) item.rawFile else item.file
                        val cacheKey = if (isCurrent && isComparingRaw) "raw_${item.id}" else "${item.id}_${item.revision}"
                        val imageReq = remember(displayFile.absolutePath, cacheKey) {
                            ImageRequest.Builder(context)
                                .data(displayFile)
                                .memoryCacheKey(cacheKey)
                                .diskCacheKey(cacheKey)
                                .crossfade(false)
                                .build()
                        }

                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(pageIdx) {
                                    detectTapGestures(
                                        onDoubleTap = {
                                            if (!isCurrent) return@detectTapGestures
                                            if (zoomScale > 1.2f) {
                                                zoomScale = 1f
                                                panOffset = Offset.Zero
                                            } else {
                                                zoomScale = 2.5f
                                                panOffset = Offset.Zero
                                            }
                                        }
                                    )
                                }
                                .pointerInput(pageIdx) {
                                    detectTransformGestures { _, pan, zoom, _ ->
                                        if (!isCurrent) return@detectTransformGestures
                                        val nextScale = (zoomScale * zoom).coerceIn(1f, 4f)
                                        zoomScale = nextScale
                                        if (nextScale <= 1.02f) {
                                            panOffset = Offset.Zero
                                        } else {
                                            val maxX = boxW * (nextScale - 1f) * 0.5f
                                            val maxY = boxH * (nextScale - 1f) * 0.5f
                                            panOffset = Offset(
                                                (panOffset.x + pan.x).coerceIn(-maxX, maxX),
                                                (panOffset.y + pan.y).coerceIn(-maxY, maxY)
                                            )
                                        }
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            AsyncImage(
                                model = imageReq,
                                contentDescription = "Ảnh ${pageIdx + 1}",
                                contentScale = ContentScale.Fit,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .graphicsLayer {
                                        rotationZ = item.rotation.toFloat()
                                        val baseScale = if (item.rotation % 180 != 0) fitRotated else 1f
                                        val activeZoom = if (isCurrent) zoomScale else 1f
                                        scaleX = baseScale * activeZoom
                                        scaleY = baseScale * activeZoom
                                        if (isCurrent) {
                                            translationX = panOffset.x
                                            translationY = panOffset.y
                                        }
                                    }
                            )

                            // U6: Hiệu ứng dải quét ngang Scan-Wipe mượt mà thay vòng xoay tĩnh
                            if (item.isProcessing) {
                                ScanWipeProgressOverlay(modifier = Modifier.fillMaxSize())
                            }
                        }
                    }

                    // U6: Nút giữ "So sánh" (Compare) ở góc trên-phải -> giữ ngón tay để xem ảnh gốc ngay tức thì!
                    if (currentPhoto != null && !currentPhoto.isProcessing && (currentPhoto.isCropped || currentPhoto.filter != DocumentFilter.ORIGINAL)) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = if (isComparingRaw) Color(0xDD00BFA5) else Color.Black.copy(alpha = 0.65f),
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .padding(10.dp)
                                .pointerInput(currentIndex) {
                                    detectTapGestures(
                                        onPress = {
                                            isComparingRaw = true
                                            tryAwaitRelease()
                                            isComparingRaw = false
                                        }
                                    )
                                }
                        ) {
                            Text(
                                text = if (isComparingRaw) "Đang xem ảnh gốc" else "Giữ để so sánh",
                                color = Color.White,
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }

                    // Gợi ý chỉnh 4 góc thủ công khi thuật toán nhận diện chưa chắc chắn
                    if (currentPhoto != null && !currentPhoto.isProcessing && !currentPhoto.isCropped && !currentPhoto.manualAdjusted && currentPhoto.confidence < 0.54f) {
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = Color(0xCC222222),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 10.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .clickable { manualCropIndex = currentIndex }
                        ) {
                            Text(
                                text = "Chưa chắc mép giấy · Chạm để chỉnh 4 góc tay",
                                color = Color(0xFFFFD54F),
                                style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    } else if (currentPhoto != null && !currentPhoto.isProcessing && currentPhoto.detectedCurvedHint && !currentPhoto.dewarpCurved) {
                        // Tự phát hiện trang sách/giấy cong -> gợi ý 1 chạm làm phẳng Coons 16×16
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = Color(0xDD00695C),
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 10.dp)
                                .clip(RoundedCornerShape(16.dp))
                                .clickable { onToggleCurvedDewarp(currentIndex) }
                        ) {
                            Text(
                                text = "Phát hiện trang cong · Chạm để làm phẳng ngay",
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                // Bảng 3 thanh trượt chỉnh tay (Độ sáng / Tương phản / Độ nét) khi bấm nút "Tinh chỉnh"
                if (currentPhoto != null && showAdjustPanel) {
                    Surface(
                        color = Color(0xFF1F1F1F),
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Tinh chỉnh không phá hủy",
                                    color = Color(0xFF00E676),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                TextButton(
                                    onClick = {
                                        sliderBrightness = 0f
                                        sliderContrast = 0f
                                        sliderDetail = 50f
                                        onUpdateAdjustments(currentIndex, ImageAdjustments())
                                    },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                    modifier = Modifier.height(26.dp)
                                ) {
                                    Text("Đặt lại", color = Color(0xFFFFD54F), fontSize = 11.sp)
                                }
                            }
                            CompactReviewSlider(
                                label = "Độ sáng",
                                value = sliderBrightness,
                                range = -50f..50f,
                                valueText = sliderBrightness.roundToInt().let { if (it > 0) "+$it" else "$it" },
                                onValueChange = { sliderBrightness = it },
                                onFinished = {
                                    onUpdateAdjustments(
                                        currentIndex,
                                        ImageAdjustments(
                                            brightness = sliderBrightness.roundToInt(),
                                            contrast = sliderContrast.roundToInt(),
                                            detail = sliderDetail.roundToInt()
                                        )
                                    )
                                }
                            )
                            CompactReviewSlider(
                                label = "Tương phản",
                                value = sliderContrast,
                                range = -50f..50f,
                                valueText = sliderContrast.roundToInt().let { if (it > 0) "+$it" else "$it" },
                                onValueChange = { sliderContrast = it },
                                onFinished = {
                                    onUpdateAdjustments(
                                        currentIndex,
                                        ImageAdjustments(
                                            brightness = sliderBrightness.roundToInt(),
                                            contrast = sliderContrast.roundToInt(),
                                            detail = sliderDetail.roundToInt()
                                        )
                                    )
                                }
                            )
                            CompactReviewSlider(
                                label = "Độ nét",
                                value = sliderDetail,
                                range = 0f..100f,
                                valueText = "${sliderDetail.roundToInt()}",
                                onValueChange = { sliderDetail = it },
                                onFinished = {
                                    onUpdateAdjustments(
                                        currentIndex,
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

                // U6: Dải Thumbnail xem trước trực tiếp 4 bộ lọc + nút "Áp tất cả" khi > 1 trang
                if (currentPhoto != null) {
                    LazyRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        contentPadding = PaddingValues(horizontal = 14.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        items(DocumentFilter.entries) { filter ->
                            val isSelected = currentPhoto.filter == filter
                            val thumbBmp = filterThumbs[filter]
                            FilterThumbnailCard(
                                label = filter.label,
                                thumbnail = thumbBmp,
                                selected = isSelected,
                                onClick = { onApplyFilter(currentIndex, filter) }
                            )
                        }
                        if (photos.size > 1) {
                            item {
                                Surface(
                                    shape = RoundedCornerShape(10.dp),
                                    color = Color(0x3300BFA5),
                                    modifier = Modifier
                                        .height(64.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .clickable { onApplyFilterToAll(currentPhoto.filter) }
                                ) {
                                    Box(
                                        modifier = Modifier.padding(horizontal = 12.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            text = "Áp tất cả\n(${photos.size} trang)",
                                            color = Color(0xFF00E676),
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.SemiBold,
                                            lineHeight = 14.sp
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // Thanh hành động nhanh cuộn ngang: 4 góc | Phẳng cong | Tinh chỉnh | Xoay | Gốc | Xóa
                if (currentPhoto != null) {
                    LazyRow(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp),
                        contentPadding = PaddingValues(horizontal = 10.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        item {
                            FilledTonalButton(
                                onClick = { manualCropIndex = currentIndex },
                                enabled = !currentPhoto.isProcessing,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(painter = painterResource(R.drawable.ic_crop), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("4 góc", fontSize = 12.sp)
                            }
                        }

                        item {
                            FilledTonalButton(
                                onClick = { onToggleCurvedDewarp(currentIndex) },
                                enabled = !currentPhoto.isProcessing,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                colors = if (currentPhoto.dewarpCurved) {
                                    ButtonDefaults.filledTonalButtonColors(
                                        containerColor = Color(0xFF00BFA5),
                                        contentColor = Color.White
                                    )
                                } else {
                                    ButtonDefaults.filledTonalButtonColors()
                                }
                            ) {
                                Icon(painter = painterResource(R.drawable.ic_filter_magic), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Phẳng cong", fontSize = 12.sp)
                            }
                        }

                        item {
                            val hasCustomAdj = !currentPhoto.adjustments.isDefault
                            FilledTonalButton(
                                onClick = { showAdjustPanel = !showAdjustPanel },
                                enabled = !currentPhoto.isProcessing,
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                                colors = if (showAdjustPanel || hasCustomAdj) {
                                    ButtonDefaults.filledTonalButtonColors(
                                        containerColor = Color(0xFF00BFA5),
                                        contentColor = Color.White
                                    )
                                } else {
                                    ButtonDefaults.filledTonalButtonColors()
                                }
                            ) {
                                Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Tinh chỉnh", fontSize = 12.sp)
                            }
                        }

                        item {
                            FilledTonalButton(
                                onClick = { onRotate(currentIndex) },
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(painter = painterResource(R.drawable.ic_rotate_right), contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Xoay", fontSize = 12.sp)
                            }
                        }

                        item {
                            FilledTonalButton(
                                onClick = { onRestoreOriginal(currentIndex) },
                                enabled = !currentPhoto.isProcessing && (currentPhoto.isCropped || currentPhoto.filter != DocumentFilter.ORIGINAL || !currentPhoto.adjustments.isDefault),
                                shape = RoundedCornerShape(10.dp),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(4.dp))
                                Text("Gốc", fontSize = 12.sp)
                            }
                        }

                        item {
                            IconButton(onClick = { onDelete(currentIndex) }) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_delete),
                                    contentDescription = "Xóa",
                                    tint = Color(0xFFFF5252),
                                    modifier = Modifier.size(20.dp)
                                )
                            }
                        }
                    }
                }

                // Dải Thumbnail ngang các trang + thẻ "+ Quét tiếp" ở cuối (luôn hiện để nối trang 1 chạm!)
                LazyRow(
                    state = stripListState,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(74.dp)
                ) {
                    itemsIndexed(photos, key = { _, item -> item.id }) { idx, item ->
                        val isSelected = idx == currentIndex
                        val cacheKey = "t_${item.id}_${item.revision}"
                        val thumbReq = remember(item.file.absolutePath, cacheKey) {
                            ImageRequest.Builder(context)
                                .data(item.file)
                                .memoryCacheKey(cacheKey)
                                .diskCacheKey(cacheKey)
                                .crossfade(false)
                                .build()
                        }

                        Card(
                            shape = RoundedCornerShape(8.dp),
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2A2A)),
                            elevation = CardDefaults.cardElevation(defaultElevation = if (isSelected) 6.dp else 1.dp),
                            modifier = Modifier
                                .fillMaxHeight()
                                .aspectRatio(0.75f)
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { scope.launch { pagerState.scrollToPage(idx) } }
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxSize()
                                    .border(
                                        width = if (isSelected) 2.dp else 0.dp,
                                        color = if (isSelected) Color(0xFF00E676) else Color.Transparent,
                                        shape = RoundedCornerShape(8.dp)
                                    )
                            ) {
                                AsyncImage(
                                    model = thumbReq,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer { rotationZ = item.rotation.toFloat() }
                                )
                                Surface(
                                    shape = CircleShape,
                                    color = if (isSelected) Color(0xFF00BFA5) else Color.Black.copy(alpha = 0.65f),
                                    modifier = Modifier
                                        .padding(4.dp)
                                        .align(Alignment.TopStart)
                                        .size(18.dp)
                                ) {
                                    Box(contentAlignment = Alignment.Center) {
                                        Text("${idx + 1}", color = Color.White, style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        }
                    }
                    item {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                            modifier = Modifier
                                .fillMaxHeight()
                                .aspectRatio(0.78f)
                                .clip(RoundedCornerShape(8.dp))
                                .background(Color(0x2800E676))
                                .border(1.5.dp, Color(0xFF00E676), RoundedCornerShape(8.dp))
                                .clickable(onClick = onDismiss)
                        ) {
                            Icon(Icons.Default.Add, contentDescription = "Quét tiếp", tint = Color(0xFF00E676), modifier = Modifier.size(22.dp))
                            Text("Quét tiếp", color = Color(0xFF00E676), fontSize = 9.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }
        }
    }

    val cropIdx = manualCropIndex
    val cropTarget = cropIdx?.let { photos.getOrNull(it) }
    if (cropIdx != null && cropTarget != null) {
        ManualCropDialog(
            photo = cropTarget,
            onDismiss = { manualCropIndex = null },
            onApply = { newCorners ->
                manualCropIndex = null
                onUpdateManualCorners(cropIdx, newCorners)
            }
        )
    }
}

@Composable
internal fun FilterThumbnailCard(
    label: String,
    thumbnail: Bitmap?,
    selected: Boolean,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .width(66.dp)
            .clip(RoundedCornerShape(10.dp))
            .border(
                width = if (selected) 2.dp else 1.dp,
                color = if (selected) Color(0xFF00E676) else Color.White.copy(alpha = 0.2f),
                shape = RoundedCornerShape(10.dp)
            )
            .background(if (selected) Color(0x3300BFA5) else Color(0xFF242424))
            .clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .background(Color(0xFF1A1A1A)),
            contentAlignment = Alignment.Center
        ) {
            if (thumbnail != null && !thumbnail.isRecycled) {
                val imgBmp = remember(thumbnail) { thumbnail.asImageBitmap() }
                Image(
                    bitmap = imgBmp,
                    contentDescription = label,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
        Text(
            text = label,
            color = if (selected) Color(0xFF00E676) else Color(0xFFDDDDDD),
            fontSize = 10.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
            maxLines = 1,
            modifier = Modifier.padding(vertical = 3.dp, horizontal = 2.dp)
        )
    }
}

/**
 * U6: Hiệu ứng dải quét xanh mượt mà (Scan-Wipe) che giấu cảm giác chờ đợi khi đang làm phẳng & khử bóng.
 */
@Composable
internal fun ScanWipeProgressOverlay(modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "scanWipe")
    val progress by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 950, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "scanY"
    )
    Box(modifier = modifier, contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val y = progress * size.height
            val bandH = (size.height * 0.14f).coerceAtLeast(32f)
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(Color.Transparent, Color(0x5500E676), Color(0xAA00E676)),
                    startY = (y - bandH).coerceAtLeast(0f),
                    endY = y
                ),
                topLeft = Offset(0f, (y - bandH).coerceAtLeast(0f)),
                size = Size(size.width, bandH.coerceAtMost(y))
            )
            drawLine(
                color = Color(0xFF00E676),
                start = Offset(0f, y),
                end = Offset(size.width, y),
                strokeWidth = 2.5.dp.toPx()
            )
        }
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = Color.Black.copy(alpha = 0.72f)
        ) {
            Text(
                text = "Đang làm phẳng & khử bóng…",
                color = Color.White,
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp)
            )
        }
    }
}

@Composable
private fun CompactReviewSlider(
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
            .height(32.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = label,
            color = Color(0xFFDDDDDD),
            fontSize = 11.sp,
            modifier = Modifier.width(68.dp)
        )
        Slider(
            value = value,
            onValueChange = onValueChange,
            onValueChangeFinished = onFinished,
            valueRange = range,
            colors = SliderDefaults.colors(
                thumbColor = Color(0xFF00E676),
                activeTrackColor = Color(0xFF00BFA5)
            ),
            modifier = Modifier.weight(1f)
        )
        Text(
            text = valueText,
            color = Color.White,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.width(32.dp)
        )
    }
}
