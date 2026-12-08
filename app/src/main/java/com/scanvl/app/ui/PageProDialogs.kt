package com.scanvl.app.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.scanvl.app.R
import com.scanvl.app.camera.NormPoint
import com.scanvl.app.data.DocDateOrder
import com.scanvl.app.data.DocFolder
import com.scanvl.app.data.DocNameTemplate
import com.scanvl.app.data.MarkupStroke
import com.scanvl.app.data.MarkupTool
import com.scanvl.app.data.PdfExportOptions
import com.scanvl.app.data.PdfOrientation
import com.scanvl.app.data.PdfPageSize
import com.scanvl.app.data.SavedSignature
import com.scanvl.app.data.SignaturePlacement
import com.scanvl.app.data.WatermarkSpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

// =====================================================================
// HỖ TRỢ TỌA ĐỘ CHUẨN HÓA [0..1] GIỮA VIEW ĐÃ XOAY VÀ BITMAP GỐC
// =====================================================================
private data class DisplayImageRect(
    val left: Float,
    val top: Float,
    val width: Float,
    val height: Float
)

private fun computeFitRect(boxW: Float, boxH: Float, imgW: Int, imgH: Int, rotationDeg: Int): DisplayImageRect {
    val rot = ((rotationDeg % 360) + 360) % 360
    val effW = (if (rot == 90 || rot == 270) imgH else imgW).coerceAtLeast(1).toFloat()
    val effH = (if (rot == 90 || rot == 270) imgW else imgH).coerceAtLeast(1).toFloat()
    val scale = min(boxW / effW, boxH / effH)
    val drawW = effW * scale
    val drawH = effH * scale
    return DisplayImageRect(
        left = (boxW - drawW) * 0.5f,
        top = (boxH - drawH) * 0.5f,
        width = drawW.coerceAtLeast(1f),
        height = drawH.coerceAtLeast(1f)
    )
}

private fun viewNormToImageNorm(vx: Float, vy: Float, rotationDeg: Int): NormPoint {
    val x = vx.coerceIn(0f, 1f)
    val y = vy.coerceIn(0f, 1f)
    return when (((rotationDeg % 360) + 360) % 360) {
        90 -> NormPoint(y, 1f - x)
        180 -> NormPoint(1f - x, 1f - y)
        270 -> NormPoint(1f - y, x)
        else -> NormPoint(x, y)
    }
}

private fun imageNormToViewNorm(ix: Float, iy: Float, rotationDeg: Int): NormPoint {
    return when (((rotationDeg % 360) + 360) % 360) {
        90 -> NormPoint(1f - iy, ix)
        180 -> NormPoint(1f - ix, 1f - iy)
        270 -> NormPoint(iy, 1f - ix)
        else -> NormPoint(ix, iy)
    }
}

private fun readImageDimensions(file: File): Pair<Int, Int> {
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.absolutePath, opts)
    return (opts.outWidth.takeIf { it > 0 } ?: 1000) to (opts.outHeight.takeIf { it > 0 } ?: 1400)
}

// =====================================================================
// 1. HỘP THOẠI TẨY THÔNG MINH & CHÚ THÍCH / CHE THÔNG TIN (SMART ERASE & MARKUP)
// =====================================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PageMarkupDialog(
    pageFile: File,
    cacheKey: String,
    pageRotation: Int,
    initialMarkups: List<MarkupStroke>,
    onDismiss: () -> Unit,
    onApply: (List<MarkupStroke>) -> Unit
) {
    val context = LocalContext.current
    var imgDims by remember(pageFile.absolutePath) { mutableStateOf(1000 to 1400) }
    LaunchedEffect(pageFile.absolutePath, cacheKey) {
        imgDims = withContext(Dispatchers.IO) { readImageDimensions(pageFile) }
    }

    val strokes = remember { mutableStateListOf<MarkupStroke>().apply { addAll(initialMarkups) } }
    var activeTool by remember { mutableStateOf(MarkupTool.ERASE) }
    var brushLevel by remember { mutableIntStateOf(1) } // 0=Nhỏ, 1=Vừa, 2=To

    val highlightColors = remember {
        listOf(0xFFFFEB3B.toInt(), 0xFF69F0AE.toInt(), 0xFFFF80AB.toInt(), 0xFF80D8FF.toInt())
    }
    val penColors = remember {
        listOf(0xFFE53935.toInt(), 0xFF1565C0.toInt(), 0xFF111111.toInt(), 0xFF2E7D32.toInt())
    }
    val redactColors = remember {
        listOf(0xFF111111.toInt(), 0xFFFFFFFF.toInt())
    }
    var selectedColor by remember(activeTool) {
        mutableIntStateOf(
            when (activeTool) {
                MarkupTool.ERASE -> 0xFFFF4081.toInt()
                MarkupTool.HIGHLIGHT -> highlightColors.first()
                MarkupTool.PEN -> penColors.first()
                MarkupTool.REDACT_BOX -> redactColors.first()
            }
        )
    }

    var currentDragPoints by remember { mutableStateOf<List<NormPoint>>(emptyList()) }

    fun currentBrushWidthNorm(): Float = when (activeTool) {
        MarkupTool.ERASE -> when (brushLevel) {
            0 -> 0.032f
            1 -> 0.056f
            else -> 0.090f
        }
        MarkupTool.HIGHLIGHT -> when (brushLevel) {
            0 -> 0.024f
            1 -> 0.042f
            else -> 0.068f
        }
        MarkupTool.PEN -> when (brushLevel) {
            0 -> 0.006f
            1 -> 0.011f
            else -> 0.020f
        }
        MarkupTool.REDACT_BOX -> 0.01f
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(color = Color(0xFF121212), modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                TopAppBar(
                    title = {
                        Text(
                            activeTool.label,
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Đóng", tint = Color.White)
                        }
                    },
                    actions = {
                        IconButton(
                            onClick = { if (strokes.isNotEmpty()) strokes.removeAt(strokes.lastIndex) },
                            enabled = strokes.isNotEmpty()
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_undo),
                                contentDescription = "Hoàn tác nét",
                                tint = if (strokes.isNotEmpty()) Color.White else Color.Gray,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                        if (strokes.isNotEmpty()) {
                            TextButton(onClick = { strokes.clear() }) {
                                Text("Xóa hết", color = Color(0xFFFF8A80), fontSize = 12.sp)
                            }
                        }
                        Button(
                            onClick = { onApply(strokes.toList()) },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00BFA5)),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Áp dụng", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF1E1E1E))
                )

                // Hướng dẫn ngắn gọn cho từng công cụ
                Text(
                    text = when (activeTool) {
                        MarkupTool.ERASE -> "Tô lên ngón tay, vết bẩn hoặc chữ cần tẩy — thuật toán sẽ tự lấp màu giấy sạch"
                        MarkupTool.HIGHLIGHT -> "Kéo bút dạ quang để đánh dấu đoạn quan trọng (giữ nguyên độ rõ của chữ)"
                        MarkupTool.PEN -> "Viết ghi chú, khoanh tròn trực tiếp lên trang tài liệu"
                        MarkupTool.REDACT_BOX -> "Kéo tạo khung che kín số CCCD, tài khoản ngân hàng hoặc thông tin nhạy cảm"
                    },
                    color = Color(0xFFB0BEC5),
                    fontSize = 11.sp,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)
                )

                // Vùng hiển thị trang + vẽ trực tiếp chuẩn xác tọa độ
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black)
                ) {
                    val boxW = constraints.maxWidth.toFloat()
                    val boxH = constraints.maxHeight.toFloat()
                    val rect = remember(boxW, boxH, imgDims, pageRotation) {
                        computeFitRect(boxW, boxH, imgDims.first, imgDims.second, pageRotation)
                    }
                    val fitRotated = min(boxW, boxH) / max(boxW, boxH).coerceAtLeast(1f)
                    val imgReq = remember(pageFile.absolutePath, cacheKey) {
                        ImageRequest.Builder(context)
                            .data(pageFile)
                            .memoryCacheKey("mk_$cacheKey")
                            .diskCacheKey("mk_$cacheKey")
                            .crossfade(false)
                            .build()
                    }

                    AsyncImage(
                        model = imgReq,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                rotationZ = pageRotation.toFloat()
                                val s = if (pageRotation % 180 != 0) fitRotated else 1f
                                scaleX = s
                                scaleY = s
                            }
                    )

                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(activeTool, brushLevel, selectedColor, rect, pageRotation) {
                                detectDragGestures(
                                    onDragStart = { start ->
                                        val vx = ((start.x - rect.left) / rect.width).coerceIn(0f, 1f)
                                        val vy = ((start.y - rect.top) / rect.height).coerceIn(0f, 1f)
                                        val pt = viewNormToImageNorm(vx, vy, pageRotation)
                                        currentDragPoints = listOf(pt)
                                    },
                                    onDrag = { change, _ ->
                                        change.consume()
                                        val pos = change.position
                                        val vx = ((pos.x - rect.left) / rect.width).coerceIn(0f, 1f)
                                        val vy = ((pos.y - rect.top) / rect.height).coerceIn(0f, 1f)
                                        val pt = viewNormToImageNorm(vx, vy, pageRotation)
                                        currentDragPoints = if (activeTool == MarkupTool.REDACT_BOX && currentDragPoints.isNotEmpty()) {
                                            listOf(currentDragPoints.first(), pt)
                                        } else {
                                            currentDragPoints + pt
                                        }
                                    },
                                    onDragEnd = {
                                        if (currentDragPoints.isNotEmpty()) {
                                            strokes.add(
                                                MarkupStroke(
                                                    tool = activeTool,
                                                    colorArgb = selectedColor,
                                                    widthNorm = currentBrushWidthNorm(),
                                                    points = currentDragPoints
                                                )
                                            )
                                        }
                                        currentDragPoints = emptyList()
                                    },
                                    onDragCancel = {
                                        currentDragPoints = emptyList()
                                    }
                                )
                            }
                    ) {
                        val minDim = min(rect.width, rect.height)
                        fun mapToView(pt: NormPoint): Offset {
                            val v = imageNormToViewNorm(pt.x, pt.y, pageRotation)
                            return Offset(rect.left + v.x * rect.width, rect.top + v.y * rect.height)
                        }

                        fun drawStrokePreview(stroke: MarkupStroke) {
                            if (stroke.points.isEmpty()) return
                            when (stroke.tool) {
                                MarkupTool.REDACT_BOX -> {
                                    if (stroke.points.size >= 2) {
                                        val p1 = mapToView(stroke.points.first())
                                        val p2 = mapToView(stroke.points.last())
                                        drawRoundRect(
                                            color = Color(stroke.colorArgb),
                                            topLeft = Offset(min(p1.x, p2.x), min(p1.y, p2.y)),
                                            size = Size(kotlin.math.abs(p2.x - p1.x), kotlin.math.abs(p2.y - p1.y)),
                                            cornerRadius = CornerRadius(6f, 6f)
                                        )
                                    }
                                }
                                MarkupTool.ERASE, MarkupTool.HIGHLIGHT, MarkupTool.PEN -> {
                                    val col = when (stroke.tool) {
                                        MarkupTool.ERASE -> Color(0x99FF4081)
                                        MarkupTool.HIGHLIGHT -> Color(stroke.colorArgb).copy(alpha = 0.45f)
                                        else -> Color(stroke.colorArgb)
                                    }
                                    val sw = (stroke.widthNorm * minDim).coerceAtLeast(4f)
                                    if (stroke.points.size == 1) {
                                        drawCircle(col, radius = sw * 0.5f, center = mapToView(stroke.points[0]))
                                    } else {
                                        val path = Path()
                                        val p0 = mapToView(stroke.points[0])
                                        path.moveTo(p0.x, p0.y)
                                        for (i in 1 until stroke.points.size) {
                                            val pi = mapToView(stroke.points[i])
                                            path.lineTo(pi.x, pi.y)
                                        }
                                        drawPath(
                                            path = path,
                                            color = col,
                                            style = Stroke(
                                                width = sw,
                                                cap = if (stroke.tool == MarkupTool.HIGHLIGHT) StrokeCap.Square else StrokeCap.Round,
                                                join = StrokeJoin.Round
                                            )
                                        )
                                    }
                                }
                            }
                        }

                        strokes.forEach { drawStrokePreview(it) }
                        if (currentDragPoints.isNotEmpty()) {
                            drawStrokePreview(
                                MarkupStroke(
                                    tool = activeTool,
                                    colorArgb = selectedColor,
                                    widthNorm = currentBrushWidthNorm(),
                                    points = currentDragPoints
                                )
                            )
                        }
                    }
                }

                // Tùy chọn màu & kích cỡ nét
                Surface(color = Color(0xFF1C1C1C), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Nút màu sắc
                            val palette = when (activeTool) {
                                MarkupTool.ERASE -> emptyList()
                                MarkupTool.HIGHLIGHT -> highlightColors
                                MarkupTool.PEN -> penColors
                                MarkupTool.REDACT_BOX -> redactColors
                            }
                            if (palette.isNotEmpty()) {
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                                    palette.forEach { argb ->
                                        val picked = selectedColor == argb
                                        Box(
                                            modifier = Modifier
                                                .size(if (picked) 28.dp else 24.dp)
                                                .clip(CircleShape)
                                                .background(Color(argb))
                                                .border(
                                                    width = if (picked) 2.5.dp else 1.dp,
                                                    color = if (picked) Color(0xFF00E676) else Color.White.copy(alpha = 0.5f),
                                                    shape = CircleShape
                                                )
                                                .clickable { selectedColor = argb }
                                        )
                                    }
                                }
                            } else {
                                Text("Cỡ cọ tẩy:", color = Color(0xFFCCCCCC), fontSize = 12.sp)
                            }

                            // Cỡ cọ (trừ Redact Box)
                            if (activeTool != MarkupTool.REDACT_BOX) {
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    listOf("Nhỏ", "Vừa", "To").forEachIndexed { idx, lbl ->
                                        FilterChip(
                                            selected = brushLevel == idx,
                                            onClick = { brushLevel = idx },
                                            label = { Text(lbl, fontSize = 11.sp) },
                                            modifier = Modifier.height(28.dp)
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(8.dp))

                        // Thanh chọn 4 công cụ chính
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            MarkupTool.entries.forEach { tool ->
                                val selected = activeTool == tool
                                FilledTonalButton(
                                    onClick = { activeTool = tool },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 6.dp),
                                    colors = if (selected) {
                                        ButtonDefaults.filledTonalButtonColors(
                                            containerColor = Color(0xFF00BFA5),
                                            contentColor = Color.White
                                        )
                                    } else {
                                        ButtonDefaults.filledTonalButtonColors(
                                            containerColor = Color(0xFF2B2B2B),
                                            contentColor = Color(0xFFDDDDDD)
                                        )
                                    },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Text(
                                        text = when (tool) {
                                            MarkupTool.ERASE -> "Tẩy xóa"
                                            MarkupTool.HIGHLIGHT -> "Dạ quang"
                                            MarkupTool.PEN -> "Bút vẽ"
                                            MarkupTool.REDACT_BOX -> "Che mờ"
                                        },
                                        fontSize = 11.sp,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

// =====================================================================
// 2. XƯỞNG CHỮ KÝ ĐIỆN TỬ (KÝ TAY + CHỤP TÁCH NỀN + KÉO THẢ/XOAY LÊN TRANG)
// =====================================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SignatureStudioDialog(
    pageFile: File,
    cacheKey: String,
    pageRotation: Int,
    signatureDir: File,
    savedSignatures: List<SavedSignature>,
    initialPlacements: List<SignaturePlacement>,
    onCreateHandwrittenSignature: (List<List<NormPoint>>, Int, (SavedSignature?) -> Unit) -> Unit,
    onImportSignatureUri: (Uri, Int?, (SavedSignature?) -> Unit) -> Unit,
    onDeleteSavedSignature: (SavedSignature) -> Unit,
    onDismiss: () -> Unit,
    onApply: (List<SignaturePlacement>) -> Unit
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    var imgDims by remember(pageFile.absolutePath) { mutableStateOf(1000 to 1400) }
    LaunchedEffect(pageFile.absolutePath, cacheKey) {
        imgDims = withContext(Dispatchers.IO) { readImageDimensions(pageFile) }
    }

    val placements = remember { mutableStateListOf<SignaturePlacement>().apply { addAll(initialPlacements) } }
    var selectedPlacementId by remember { mutableStateOf(initialPlacements.lastOrNull()?.id) }
    var showDrawPad by remember { mutableStateOf(savedSignatures.isEmpty() && initialPlacements.isEmpty()) }

    val sigBitmaps = remember { mutableStateOf<Map<String, Bitmap>>(emptyMap()) }
    LaunchedEffect(savedSignatures, placements.size) {
        val names = (savedSignatures.map { it.fileName } + placements.map { it.signatureFileName }).distinct()
        val loaded = withContext(Dispatchers.IO) {
            names.mapNotNull { fn ->
                val f = File(signatureDir, fn)
                if (f.exists()) BitmapFactory.decodeFile(f.absolutePath)?.let { fn to it } else null
            }.toMap()
        }
        sigBitmaps.value = loaded
    }

    val importSigLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        if (uri != null) {
            onImportSignatureUri(uri, null) { saved ->
                if (saved != null) {
                    val p = SignaturePlacement(signatureFileName = saved.fileName)
                    placements.add(p)
                    selectedPlacementId = p.id
                }
            }
        }
    }

    val selectedIdx = placements.indexOfFirst { it.id == selectedPlacementId }
    val selectedPlacement = placements.getOrNull(selectedIdx)

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(color = Color(0xFF121212), modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
            ) {
                TopAppBar(
                    title = {
                        Text(
                            "Ký tên điện tử",
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Đóng", tint = Color.White)
                        }
                    },
                    actions = {
                        Button(
                            onClick = { onApply(placements.toList()) },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00BFA5)),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Áp dụng", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF1E1E1E))
                )

                // Khu vực đặt & kéo thả chữ ký trên trang
                BoxWithConstraints(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 6.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color.Black)
                ) {
                    val boxW = constraints.maxWidth.toFloat()
                    val boxH = constraints.maxHeight.toFloat()
                    val rect = remember(boxW, boxH, imgDims, pageRotation) {
                        computeFitRect(boxW, boxH, imgDims.first, imgDims.second, pageRotation)
                    }
                    val fitRotated = min(boxW, boxH) / max(boxW, boxH).coerceAtLeast(1f)
                    val imgReq = remember(pageFile.absolutePath, cacheKey) {
                        ImageRequest.Builder(context)
                            .data(pageFile)
                            .memoryCacheKey("sig_$cacheKey")
                            .diskCacheKey("sig_$cacheKey")
                            .crossfade(false)
                            .build()
                    }

                    AsyncImage(
                        model = imgReq,
                        contentDescription = null,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                rotationZ = pageRotation.toFloat()
                                val s = if (pageRotation % 180 != 0) fitRotated else 1f
                                scaleX = s
                                scaleY = s
                            }
                    )

                    placements.forEachIndexed { idx, item ->
                        val bmp = sigBitmaps.value[item.signatureFileName]
                        if (bmp != null && !bmp.isRecycled) {
                            val isSel = item.id == selectedPlacementId
                            val viewCenterNorm = imageNormToViewNorm(item.cxNorm, item.cyNorm, pageRotation)
                            val cxPx = rect.left + viewCenterNorm.x * rect.width
                            val cyPx = rect.top + viewCenterNorm.y * rect.height
                            val drawWPx = (item.widthNorm.coerceIn(0.08f, 0.85f) * rect.width)
                            val aspect = bmp.height.toFloat() / bmp.width.coerceAtLeast(1).toFloat()
                            val drawHPx = (drawWPx * aspect).coerceAtLeast(24f)

                            val wDp = with(density) { drawWPx.toDp() }
                            val hDp = with(density) { drawHPx.toDp() }

                            Box(
                                modifier = Modifier
                                    .offset {
                                        IntOffset(
                                            (cxPx - drawWPx * 0.5f).roundToInt(),
                                            (cyPx - drawHPx * 0.5f).roundToInt()
                                        )
                                    }
                                    .size(wDp, hDp)
                                    .graphicsLayer { rotationZ = item.rotationDeg + pageRotation.toFloat() }
                                    .border(
                                        width = if (isSel) 1.6.dp else 0.dp,
                                        color = if (isSel) Color(0xFF00E676) else Color.Transparent,
                                        shape = RoundedCornerShape(6.dp)
                                    )
                                    .clickable { selectedPlacementId = item.id }
                                    .pointerInput(item.id, rect, pageRotation) {
                                        detectDragGestures(
                                            onDragStart = { selectedPlacementId = item.id },
                                            onDrag = { change, dragAmount ->
                                                change.consume()
                                                val curIdx = placements.indexOfFirst { it.id == item.id }
                                                if (curIdx >= 0) {
                                                    val cur = placements[curIdx]
                                                    val curV = imageNormToViewNorm(cur.cxNorm, cur.cyNorm, pageRotation)
                                                    val nextVx = (curV.x + dragAmount.x / rect.width).coerceIn(0.05f, 0.95f)
                                                    val nextVy = (curV.y + dragAmount.y / rect.height).coerceIn(0.05f, 0.95f)
                                                    val nextImg = viewNormToImageNorm(nextVx, nextVy, pageRotation)
                                                    placements[curIdx] = cur.copy(cxNorm = nextImg.x, cyNorm = nextImg.y)
                                                }
                                            }
                                        )
                                    }
                            ) {
                                val imgBmp = remember(bmp) { bmp.asImageBitmap() }
                                Image(
                                    bitmap = imgBmp,
                                    contentDescription = "Chữ ký",
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.fillMaxSize()
                                )
                            }
                        }
                    }

                    if (placements.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = Color.Black.copy(alpha = 0.7f),
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp)
                        ) {
                            Text(
                                text = "Chọn chữ ký bên dưới hoặc bấm \"+ Ký tay\" để đóng lên trang",
                                color = Color(0xFF00E676),
                                fontSize = 11.sp,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                // Thanh chỉnh kích cỡ & xoay của chữ ký đang chọn
                if (selectedPlacement != null && selectedIdx >= 0) {
                    Surface(color = Color(0xFF1F1F1F), modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("Cỡ", color = Color(0xFFCCCCCC), fontSize = 11.sp, modifier = Modifier.width(34.dp))
                                Slider(
                                    value = selectedPlacement.widthNorm,
                                    onValueChange = { v ->
                                        placements[selectedIdx] = selectedPlacement.copy(widthNorm = v)
                                    },
                                    valueRange = 0.12f..0.68f,
                                    colors = SliderDefaults.colors(
                                        thumbColor = Color(0xFF00E676),
                                        activeTrackColor = Color(0xFF00BFA5)
                                    ),
                                    modifier = Modifier.weight(1f)
                                )
                                Text("Xoay", color = Color(0xFFCCCCCC), fontSize = 11.sp, modifier = Modifier.width(36.dp))
                                Slider(
                                    value = selectedPlacement.rotationDeg,
                                    onValueChange = { v ->
                                        placements[selectedIdx] = selectedPlacement.copy(rotationDeg = v)
                                    },
                                    valueRange = -45f..45f,
                                    colors = SliderDefaults.colors(
                                        thumbColor = Color(0xFF00E676),
                                        activeTrackColor = Color(0xFF00BFA5)
                                    ),
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(
                                    onClick = {
                                        placements.removeAt(selectedIdx)
                                        selectedPlacementId = placements.lastOrNull()?.id
                                    },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(Icons.Default.Delete, contentDescription = "Gỡ chữ ký này", tint = Color(0xFFFF5252), modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }

                // Thư viện chữ ký đã lưu + Nút tạo chữ ký mới / Nhập ảnh chữ ký
                Surface(color = Color(0xFF181818), modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(vertical = 8.dp)) {
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 12.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            item {
                                FilledTonalButton(
                                    onClick = { showDrawPad = true },
                                    shape = RoundedCornerShape(10.dp),
                                    colors = ButtonDefaults.filledTonalButtonColors(
                                        containerColor = Color(0xFF00BFA5),
                                        contentColor = Color.White
                                    ),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                                ) {
                                    Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Ký tay", fontSize = 12.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            item {
                                OutlinedButton(
                                    onClick = {
                                        importSigLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp)
                                ) {
                                    Icon(painter = painterResource(R.drawable.ic_image), contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text("Từ ảnh", color = Color.White, fontSize = 12.sp)
                                }
                            }
                            items(savedSignatures, key = { it.id }) { sig ->
                                val bmp = sigBitmaps.value[sig.fileName]
                                Box(
                                    modifier = Modifier
                                        .size(width = 96.dp, height = 52.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color.White)
                                        .clickable {
                                            val placed = SignaturePlacement(signatureFileName = sig.fileName)
                                            placements.add(placed)
                                            selectedPlacementId = placed.id
                                        }
                                ) {
                                    if (bmp != null && !bmp.isRecycled) {
                                        val imgBmp = remember(bmp) { bmp.asImageBitmap() }
                                        Image(
                                            bitmap = imgBmp,
                                            contentDescription = "Chữ ký đã lưu",
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.fillMaxSize().padding(4.dp)
                                        )
                                    }
                                    Box(
                                        modifier = Modifier
                                            .align(Alignment.TopEnd)
                                            .size(18.dp)
                                            .clip(CircleShape)
                                            .background(Color.Black.copy(alpha = 0.65f))
                                            .clickable { onDeleteSavedSignature(sig) },
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(Icons.Default.Close, contentDescription = "Xóa mẫu", tint = Color.White, modifier = Modifier.size(12.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showDrawPad) {
        HandwrittenSignaturePadDialog(
            onDismiss = { showDrawPad = false },
            onSave = { drawnStrokes, inkColor ->
                showDrawPad = false
                onCreateHandwrittenSignature(drawnStrokes, inkColor) { saved ->
                    if (saved != null) {
                        val placed = SignaturePlacement(signatureFileName = saved.fileName)
                        placements.add(placed)
                        selectedPlacementId = placed.id
                    }
                }
            }
        )
    }
}

@Composable
private fun HandwrittenSignaturePadDialog(
    onDismiss: () -> Unit,
    onSave: (List<List<NormPoint>>, Int) -> Unit
) {
    val strokes = remember { mutableStateListOf<List<NormPoint>>() }
    var currentStroke by remember { mutableStateOf<List<NormPoint>>(emptyList()) }
    val inkColors = remember { listOf(0xFF111111.toInt(), 0xFF0D47A1.toInt(), 0xFFC62828.toInt()) }
    var inkColor by remember { mutableIntStateOf(inkColors[1]) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Vẽ chữ ký tay", fontWeight = FontWeight.Bold) },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                BoxWithConstraints(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(190.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White)
                        .border(1.5.dp, Color(0xFFBDBDBD), RoundedCornerShape(12.dp))
                ) {
                    val wPx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
                    val hPx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
                    Canvas(
                        modifier = Modifier
                            .fillMaxSize()
                            .pointerInput(wPx, hPx) {
                                detectDragGestures(
                                    onDragStart = { start ->
                                        currentStroke = listOf(NormPoint((start.x / wPx).coerceIn(0f, 1f), (start.y / hPx).coerceIn(0f, 1f)))
                                    },
                                    onDrag = { change, _ ->
                                        change.consume()
                                        val p = change.position
                                        currentStroke = currentStroke + NormPoint((p.x / wPx).coerceIn(0f, 1f), (p.y / hPx).coerceIn(0f, 1f))
                                    },
                                    onDragEnd = {
                                        if (currentStroke.isNotEmpty()) strokes.add(currentStroke)
                                        currentStroke = emptyList()
                                    },
                                    onDragCancel = { currentStroke = emptyList() }
                                )
                            }
                    ) {
                        // Đường kẻ ký mờ
                        drawLine(
                            color = Color(0xFFE0E0E0),
                            start = Offset(24f, size.height * 0.76f),
                            end = Offset(size.width - 24f, size.height * 0.76f),
                            strokeWidth = 2f
                        )
                        val col = Color(inkColor)
                        fun drawPoly(pts: List<NormPoint>) {
                            if (pts.isEmpty()) return
                            if (pts.size == 1) {
                                drawCircle(col, radius = 4f, center = Offset(pts[0].x * size.width, pts[0].y * size.height))
                                return
                            }
                            val path = Path()
                            path.moveTo(pts[0].x * size.width, pts[0].y * size.height)
                            for (i in 1 until pts.size) {
                                path.lineTo(pts[i].x * size.width, pts[i].y * size.height)
                            }
                            drawPath(path, col, style = Stroke(width = 7f, cap = StrokeCap.Round, join = StrokeJoin.Round))
                        }
                        strokes.forEach { drawPoly(it) }
                        if (currentStroke.isNotEmpty()) drawPoly(currentStroke)
                    }
                }
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Màu mực:", style = MaterialTheme.typography.labelMedium)
                        inkColors.forEach { c ->
                            val sel = inkColor == c
                            Box(
                                modifier = Modifier
                                    .size(if (sel) 26.dp else 22.dp)
                                    .clip(CircleShape)
                                    .background(Color(c))
                                    .border(if (sel) 2.dp else 1.dp, if (sel) Color(0xFF00BFA5) else Color.Gray, CircleShape)
                                    .clickable { inkColor = c }
                            )
                        }
                    }
                    TextButton(onClick = { strokes.clear() }, enabled = strokes.isNotEmpty()) {
                        Text("Xóa nét")
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(strokes.toList(), inkColor) },
                enabled = strokes.isNotEmpty()
            ) {
                Text("Lưu & Đóng ký")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Hủy") }
        }
    )
}

// =====================================================================
// 3. HỘP THOẠI DẤU CHÌM BẢO MẬT (WATERMARK CHỐNG LẠM DỤNG CCCD / HỢP ĐỒNG)
// =====================================================================
@Composable
fun WatermarkDialog(
    initial: WatermarkSpec?,
    pageCount: Int,
    onDismiss: () -> Unit,
    onApplyPage: (WatermarkSpec?) -> Unit,
    onApplyAll: (WatermarkSpec?) -> Unit
) {
    var text by remember { mutableStateOf(initial?.text ?: "CHỈ DÙNG ĐỂ ĐỐI CHIẾU") }
    var tiled by remember { mutableStateOf(initial?.tiled ?: true) }
    var alpha by remember { mutableFloatStateOf(initial?.alpha ?: 0.24f) }
    val wmColors = remember { listOf(0xFF6B7280.toInt(), 0xFFD32F2F.toInt(), 0xFF1565C0.toInt(), 0xFF00897B.toInt()) }
    var colorArgb by remember { mutableIntStateOf(initial?.colorArgb ?: wmColors[0]) }

    val presets = remember {
        listOf(
            "CHỈ DÙNG ĐỂ ĐỐI CHIẾU",
            "BẢN SAO — KHÔNG GIÁ TRỊ CHUYỂN NHƯỢNG",
            "BẢO MẬT",
            "ĐÃ THANH TOÁN"
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Dấu chìm bảo mật (Watermark)", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    label = { Text("Nội dung dấu chìm") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(presets) { p ->
                        FilterChip(
                            selected = text == p,
                            onClick = { text = p },
                            label = { Text(p, fontSize = 11.sp, maxLines = 1) }
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Phủ chéo toàn trang", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = tiled, onCheckedChange = { tiled = it })
                }

                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Màu chữ:", style = MaterialTheme.typography.bodyMedium)
                    wmColors.forEach { c ->
                        val sel = colorArgb == c
                        Box(
                            modifier = Modifier
                                .size(if (sel) 28.dp else 24.dp)
                                .clip(CircleShape)
                                .background(Color(c))
                                .border(if (sel) 2.5.dp else 1.dp, if (sel) MaterialTheme.colorScheme.primary else Color.Gray, CircleShape)
                                .clickable { colorArgb = c }
                        )
                    }
                }

                Column {
                    Text("Độ đậm: ${(alpha * 100).roundToInt()}%", style = MaterialTheme.typography.labelMedium)
                    Slider(value = alpha, onValueChange = { alpha = it }, valueRange = 0.10f..0.55f)
                }

                if (initial != null) {
                    OutlinedButton(
                        onClick = {
                            if (pageCount > 1) onApplyAll(null) else onApplyPage(null)
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Gỡ bỏ dấu chìm", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (pageCount > 1) {
                    TextButton(
                        onClick = {
                            val clean = text.trim()
                            if (clean.isNotEmpty()) onApplyAll(WatermarkSpec(clean, colorArgb, alpha, tiled))
                        },
                        enabled = text.isNotBlank()
                    ) {
                        Text("Cả $pageCount trang")
                    }
                }
                Button(
                    onClick = {
                        val clean = text.trim()
                        if (clean.isNotEmpty()) onApplyPage(WatermarkSpec(clean, colorArgb, alpha, tiled))
                    },
                    enabled = text.isNotBlank()
                ) {
                    Text("Áp trang này")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Hủy") }
        }
    )
}

// =====================================================================
// 4. HỘP THOẠI NHẬN DIỆN CHỮ OCR OFFLINE (ML KIT UNBUNDLED TIẾNG VIỆT)
// =====================================================================
@Composable
fun OcrResultDialog(
    initialText: String?,
    onRunOcr: ((String, String?) -> Unit) -> Unit,
    onShareText: (String) -> Unit,
    onDismiss: () -> Unit
) {
    val clipboard = LocalClipboardManager.current
    var text by remember { mutableStateOf(initialText.orEmpty()) }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
    var copiedBanner by remember { mutableStateOf(false) }

    fun triggerOcr() {
        loading = true
        errorMsg = null
        copiedBanner = false
        onRunOcr { result, err ->
            loading = false
            if (err != null) {
                errorMsg = err
            } else {
                text = result
                if (result.isBlank()) errorMsg = "Không phát hiện thấy chữ rõ ràng trên trang này."
            }
        }
    }

    LaunchedEffect(Unit) {
        if (initialText.isNullOrBlank()) {
            triggerOcr()
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Trích xuất chữ (OCR)", fontWeight = FontWeight.Bold)
                IconButton(onClick = { triggerOcr() }, enabled = !loading) {
                    Icon(Icons.Default.Refresh, contentDescription = "Quét lại OCR")
                }
            }
        },
        text = {
            Column(modifier = Modifier.fillMaxWidth()) {
                if (loading) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.5.dp)
                        Spacer(Modifier.width(12.dp))
                        Text("Đang nhận diện chữ trên thiết bị…")
                    }
                } else {
                    if (errorMsg != null) {
                        Text(
                            text = errorMsg.orEmpty(),
                            color = MaterialTheme.colorScheme.error,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(bottom = 8.dp)
                        )
                    }
                    OutlinedTextField(
                        value = text,
                        onValueChange = { text = it },
                        placeholder = { Text("Văn bản trích xuất sẽ hiện tại đây…") },
                        minLines = 6,
                        maxLines = 12,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (copiedBanner) {
                        Text(
                            "Đã sao chép toàn bộ văn bản vào bộ nhớ tạm!",
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier.padding(top = 6.dp)
                        )
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedButton(
                    onClick = { onShareText(text) },
                    enabled = !loading && text.isNotBlank()
                ) {
                    Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Gửi")
                }
                Button(
                    onClick = {
                        clipboard.setText(AnnotatedString(text))
                        copiedBanner = true
                    },
                    enabled = !loading && text.isNotBlank()
                ) {
                    Text("Sao chép")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Đóng") }
        }
    )
}

// =====================================================================
// 5. HỘP THOẠI XUẤT PDF CHUYÊN NGHIỆP (5 KHỔ GIẤY, ĐÁNH SỐ, MẬT KHẨU RC4-128, OCR)
// =====================================================================
@Composable
fun PdfExportDialog(
    initialPageSize: PdfPageSize,
    initialOrientation: PdfOrientation,
    initialAddMargin: Boolean,
    initialShowPageNumbers: Boolean,
    hasAnyOcr: Boolean,
    onUpdatePageSize: (PdfPageSize) -> Unit,
    onUpdateOrientation: (PdfOrientation) -> Unit,
    onToggleMargin: () -> Unit,
    onTogglePageNumbers: () -> Unit,
    onDismiss: () -> Unit,
    onExport: (PdfExportOptions) -> Unit
) {
    var pageSize by remember { mutableStateOf(initialPageSize) }
    var orientation by remember { mutableStateOf(initialOrientation) }
    var addMargin by remember { mutableStateOf(initialAddMargin) }
    var showPageNumbers by remember { mutableStateOf(initialShowPageNumbers) }
    var embedOcr by remember { mutableStateOf(true) }
    var password by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Tùy chỉnh xuất PDF Pro", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Khổ giấy:", style = MaterialTheme.typography.labelLarge)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(PdfPageSize.entries) { sz ->
                        FilterChip(
                            selected = pageSize == sz,
                            onClick = {
                                pageSize = sz
                                onUpdatePageSize(sz)
                            },
                            label = { Text(sz.label, fontSize = 12.sp) }
                        )
                    }
                }

                if (pageSize != PdfPageSize.FIT_IMAGE) {
                    Text("Hướng giấy:", style = MaterialTheme.typography.labelLarge)
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PdfOrientation.entries.forEach { ori ->
                            FilterChip(
                                selected = orientation == ori,
                                onClick = {
                                    orientation = ori
                                    onUpdateOrientation(ori)
                                },
                                label = { Text(ori.label, fontSize = 12.sp) }
                            )
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Thêm lề trắng chuẩn in", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = addMargin,
                        onCheckedChange = {
                            addMargin = it
                            onToggleMargin()
                        }
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Đánh số trang (1 / N)", style = MaterialTheme.typography.bodyMedium)
                    Switch(
                        checked = showPageNumbers,
                        onCheckedChange = {
                            showPageNumbers = it
                            onTogglePageNumbers()
                        }
                    )
                }

                if (hasAnyOcr) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Nhúng lớp chữ OCR tìm kiếm", style = MaterialTheme.typography.bodyMedium)
                        Switch(checked = embedOcr, onCheckedChange = { embedOcr = it })
                    }
                }

                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    label = { Text("Mật khẩu bảo vệ PDF (tùy chọn)") },
                    placeholder = { Text("Để trống nếu không đặt khóa") },
                    leadingIcon = { Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(18.dp)) },
                    visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onExport(
                        PdfExportOptions(
                            pageSize = pageSize,
                            orientation = orientation,
                            marginPt = if (addMargin) 18f else 0f,
                            showPageNumbers = showPageNumbers,
                            password = password.trim(),
                            embedOcrText = embedOcr
                        )
                    )
                }
            ) {
                Icon(painter = painterResource(R.drawable.ic_pdf), contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Xuất & Gửi PDF")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Hủy") }
        }
    )
}

// =====================================================================
// 6. HỘP THOẠI GHI CHÚ TRANG / QUẢN LÝ THƯ MỤC / GHÉP TÀI LIỆU
// =====================================================================
@Composable
fun PageNoteDialog(
    initialNote: String?,
    onDismiss: () -> Unit,
    onSave: (String) -> Unit
) {
    var text by remember { mutableStateOf(initialNote.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Ghi chú trang", fontWeight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it },
                placeholder = { Text("Ghi chú giúp tìm lại tài liệu nhanh hơn…") },
                minLines = 3,
                maxLines = 6,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(onClick = { onSave(text) }) { Text("Lưu") }
        },
        dismissButton = {
            Row {
                if (!initialNote.isNullOrBlank()) {
                    TextButton(onClick = { onSave("") }) {
                        Text("Xóa", color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) { Text("Hủy") }
            }
        }
    )
}

@Composable
fun FolderInputDialog(
    title: String,
    initialName: String = "",
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit,
    onDelete: (() -> Unit)? = null
) {
    var name by remember { mutableStateOf(initialName) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, fontWeight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                placeholder = { Text("VD: Hóa đơn, Hợp đồng, CCCD…") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(onClick = { onConfirm(name) }, enabled = name.isNotBlank()) { Text("Lưu") }
        },
        dismissButton = {
            Row {
                if (onDelete != null) {
                    TextButton(onClick = onDelete) {
                        Text("Xóa thư mục", color = MaterialTheme.colorScheme.error)
                    }
                }
                TextButton(onClick = onDismiss) { Text("Hủy") }
            }
        }
    )
}

@Composable
fun MoveToFolderDialog(
    folders: List<DocFolder>,
    onDismiss: () -> Unit,
    onSelectFolder: (String?) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Chuyển vào thư mục", fontWeight = FontWeight.Bold) },
        text = {
            LazyColumn(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                item {
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        tonalElevation = 2.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onSelectFolder(null) }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(painter = painterResource(R.drawable.ic_folder), contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(10.dp))
                            Text("Chưa phân loại (Gốc)", fontWeight = FontWeight.Medium)
                        }
                    }
                }
                items(folders, key = { it.id }) { folder ->
                    Surface(
                        shape = RoundedCornerShape(10.dp),
                        tonalElevation = 2.dp,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(10.dp))
                            .clickable { onSelectFolder(folder.id) }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                painter = painterResource(R.drawable.ic_folder),
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(18.dp)
                            )
                            Spacer(Modifier.width(10.dp))
                            Text(folder.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Đóng") }
        }
    )
}

@Composable
fun MergeDocsDialog(
    count: Int,
    defaultTitle: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var title by remember { mutableStateOf(defaultTitle) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Ghép $count tài liệu", fontWeight = FontWeight.Bold) },
        text = {
            OutlinedTextField(
                value = title,
                onValueChange = { title = it },
                label = { Text("Tên tài liệu sau khi ghép") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            Button(onClick = { onConfirm(title) }, enabled = title.isNotBlank()) { Text("Ghép ngay") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Hủy") }
        }
    )
}

// =====================================================================
// 7. HỘP THOẠI CÀI ĐẶT MẪU TÊN MẶC ĐỊNH (NGÀY / THÁNG / NĂM / GIỜ / TIỀN TỐ)
// =====================================================================
@Composable
fun DefaultNamingDialog(
    initial: DocNameTemplate,
    onDismiss: () -> Unit,
    onSave: (DocNameTemplate) -> Unit
) {
    var prefix by remember { mutableStateOf(initial.prefix) }
    var includeDay by remember { mutableStateOf(initial.includeDay) }
    var includeMonth by remember { mutableStateOf(initial.includeMonth) }
    var includeYear by remember { mutableStateOf(initial.includeYear) }
    var includeTime by remember { mutableStateOf(initial.includeTime) }
    var dateOrder by remember { mutableStateOf(initial.dateOrder) }
    var separator by remember { mutableStateOf(initial.separator) }

    val draft = DocNameTemplate(
        prefix = prefix,
        includeDay = includeDay,
        includeMonth = includeMonth,
        includeYear = includeYear,
        includeTime = includeTime,
        dateOrder = dateOrder,
        separator = separator
    )
    val previewName = remember(draft) { draft.format() }
    val prefixPresets = remember { listOf("Scan", "Tài liệu", "Hóa đơn", "Hợp đồng", "") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Mẫu đặt tên mặc định", fontWeight = FontWeight.Bold) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) {
                        Text(
                            "Xem trước tên tài liệu mới:",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.8f)
                        )
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = previewName,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }

                OutlinedTextField(
                    value = prefix,
                    onValueChange = { prefix = it },
                    label = { Text("Tiền tố (để trống nếu chỉ dùng ngày/tháng/năm)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(prefixPresets) { p ->
                        FilterChip(
                            selected = prefix == p,
                            onClick = { prefix = p },
                            label = { Text(if (p.isEmpty()) "Không tiền tố" else p, fontSize = 11.sp) }
                        )
                    }
                }

                Text("Thành phần tự động chèn:", style = MaterialTheme.typography.labelLarge)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FilterChip(
                        selected = includeDay,
                        onClick = { includeDay = !includeDay },
                        label = { Text("Ngày", fontSize = 12.sp) },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = includeMonth,
                        onClick = { includeMonth = !includeMonth },
                        label = { Text("Tháng", fontSize = 12.sp) },
                        modifier = Modifier.weight(1f)
                    )
                    FilterChip(
                        selected = includeYear,
                        onClick = { includeYear = !includeYear },
                        label = { Text("Năm", fontSize = 12.sp) },
                        modifier = Modifier.weight(1f)
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Thêm Giờ:Phút (VD: 11h42)", style = MaterialTheme.typography.bodyMedium)
                    Switch(checked = includeTime, onCheckedChange = { includeTime = it })
                }

                Text("Thứ tự & Dấu phân cách:", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    DocDateOrder.entries.forEach { order ->
                        FilterChip(
                            selected = dateOrder == order,
                            onClick = { dateOrder = order },
                            label = { Text(order.label, fontSize = 11.sp) }
                        )
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Ngăn cách:", style = MaterialTheme.typography.labelMedium)
                    listOf("-" to "Gạch (-)", "_" to "Gạch dưới (_)", "." to "Chấm (.)").forEach { (sep, lbl) ->
                        FilterChip(
                            selected = separator == sep,
                            onClick = { separator = sep },
                            label = { Text(lbl, fontSize = 11.sp) }
                        )
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(draft) }) {
                Text("Lưu làm mặc định")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Hủy") }
        }
    )
}
