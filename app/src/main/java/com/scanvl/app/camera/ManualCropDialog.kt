package com.scanvl.app.camera

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.scanvl.app.R
import com.scanvl.app.data.CapturedPhoto
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Màn hình Chỉnh 4 Góc Tài Liệu Thủ Công chuyên nghiệp:
 * - Hiển thị ảnh gốc [photo.rawFile] không bị cắt trước để người dùng căn chính xác mép giấy.
 * - Kéo thả 4 đỉnh góc HOẶC 4 điểm giữa cạnh (touch target rộng 1 tay), tự chặn đa giác lõm / tự cắt.
 * - Kính lúp phóng đại 2.5x (Magnifier Loupe) kèm tâm ngắm tự hiện ở góc đối diện ngón tay khi đang kéo.
 * - Nút [Tự động] (chạy lại detector Cấp 1) và [Toàn khung] (khôi phục ảnh gốc không cắt).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ManualCropDialog(
    photo: CapturedPhoto,
    onDismiss: () -> Unit,
    onApply: (DocumentCornersNorm) -> Unit
) {
    val scope = rememberCoroutineScope()
    var previewBitmap by remember(photo.rawFile.absolutePath) { mutableStateOf<Bitmap?>(null) }
    var isDetecting by remember { mutableStateOf(false) }

    // 4 đỉnh tọa độ chuẩn hóa (0f..1f) trên ảnh rawFile: [0]=TL, [1]=TR, [2]=BR, [3]=BL
    var corners by remember(photo.id) {
        val init = photo.corners?.takeIf { !it.isFullFrame() }
            ?: DocumentCornersNorm.fullFrame()
        mutableStateOf(
            arrayOf(init.topLeft, init.topRight, init.bottomRight, init.bottomLeft)
        )
    }

    // Handle đang kéo: 0..3 = 4 góc, 4..7 = 4 điểm giữa cạnh (Top, Right, Bottom, Left), -1 = không kéo
    var activeHandle by remember { mutableIntStateOf(-1) }
    var containerSize by remember { mutableStateOf(IntSize.Zero) }

    // Giải mã bản xem trước rawFile ở mức ≤ 1440px (sắc nét cho kính lúp 2.5x mà vẫn nhẹ RAM)
    LaunchedEffect(photo.rawFile.absolutePath) {
        val bmp = withContext(Dispatchers.IO) {
            DocumentCropper.decodeBoundedBitmap(photo.rawFile, maxEdge = 1440).first
        }
        previewBitmap = bmp
    }
    DisposableEffect(previewBitmap) {
        val bmp = previewBitmap
        onDispose { bmp?.recycle() }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(
            color = Color(0xFF101010),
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
                            text = "Chỉnh 4 góc tài liệu",
                            color = Color.White,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold
                        )
                    },
                    navigationIcon = {
                        IconButton(onClick = onDismiss) {
                            Icon(Icons.Default.Close, contentDescription = "Hủy", tint = Color.White)
                        }
                    },
                    actions = {
                        Button(
                            onClick = {
                                val bmp = previewBitmap
                                val res = DocumentCornersNorm(
                                    topLeft = corners[0],
                                    topRight = corners[1],
                                    bottomRight = corners[2],
                                    bottomLeft = corners[3],
                                    frameWidth = bmp?.width ?: 480,
                                    frameHeight = bmp?.height ?: 640,
                                    isDetected = true,
                                    confidence = 1f
                                )
                                onApply(res)
                            },
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00BFA5)),
                            shape = RoundedCornerShape(12.dp),
                            contentPadding = PaddingValues(horizontal = 14.dp),
                            modifier = Modifier.padding(end = 8.dp)
                        ) {
                            Icon(Icons.Default.Check, contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Áp dụng", color = Color.White, fontWeight = FontWeight.Bold)
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(containerColor = Color(0xFF1C1C1C))
                )

                // Vùng hiển thị ảnh gốc + khung kéo 4 góc + Kính lúp 2.5x
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 14.dp)
                        .onSizeChanged { containerSize = it },
                    contentAlignment = Alignment.Center
                ) {
                    val bmp = previewBitmap
                    if (bmp == null) {
                        CircularProgressIndicator(color = Color(0xFF00BFA5))
                    } else {
                        val imageBitmap = remember(bmp) { bmp.asImageBitmap() }
                        val imageRect = remember(containerSize, bmp.width, bmp.height) {
                            computeFitRect(containerSize.width.toFloat(), containerSize.height.toFloat(), bmp.width.toFloat(), bmp.height.toFloat())
                        }

                        Image(
                            bitmap = imageBitmap,
                            contentDescription = "Ảnh gốc căn chỉnh",
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )

                        // Lớp tương tác kéo 4 góc và 4 cạnh
                        Canvas(
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(imageRect) {
                                    detectDragGestures(
                                        onDragStart = { startOffset ->
                                            if (imageRect.width <= 1f || imageRect.height <= 1f) return@detectDragGestures
                                            val touchRadius = 46.dp.toPx()
                                            var bestIdx = -1
                                            var bestDist = touchRadius

                                            // Ưu tiên 4 góc trước (0..3)
                                            for (i in 0..3) {
                                                val pt = normToScreen(corners[i], imageRect)
                                                val d = hypot(startOffset.x - pt.x, startOffset.y - pt.y)
                                                if (d < bestDist) {
                                                    bestDist = d
                                                    bestIdx = i
                                                }
                                            }
                                            // Nếu không trúng góc, kiểm tra 4 điểm giữa cạnh (4..7)
                                            if (bestIdx == -1) {
                                                for (e in 0..3) {
                                                    val a = normToScreen(corners[e], imageRect)
                                                    val b = normToScreen(corners[(e + 1) % 4], imageRect)
                                                    val mid = Offset((a.x + b.x) * 0.5f, (a.y + b.y) * 0.5f)
                                                    val d = hypot(startOffset.x - mid.x, startOffset.y - mid.y)
                                                    if (d < bestDist) {
                                                        bestDist = d
                                                        bestIdx = 4 + e
                                                    }
                                                }
                                            }
                                            activeHandle = bestIdx
                                        },
                                        onDragEnd = { activeHandle = -1 },
                                        onDragCancel = { activeHandle = -1 },
                                        onDrag = { change, dragAmount ->
                                            val hIdx = activeHandle
                                            if (hIdx < 0 || imageRect.width <= 1f || imageRect.height <= 1f) return@detectDragGestures
                                            change.consume()
                                            val dnx = dragAmount.x / imageRect.width
                                            val dny = dragAmount.y / imageRect.height

                                            val next = corners.copyOf()
                                            if (hIdx in 0..3) {
                                                next[hIdx] = NormPoint(
                                                    (next[hIdx].x + dnx).coerceIn(0f, 1f),
                                                    (next[hIdx].y + dny).coerceIn(0f, 1f)
                                                )
                                            } else {
                                                val e = hIdx - 4
                                                val i1 = e
                                                val i2 = (e + 1) % 4
                                                next[i1] = NormPoint(
                                                    (next[i1].x + dnx).coerceIn(0f, 1f),
                                                    (next[i1].y + dny).coerceIn(0f, 1f)
                                                )
                                                next[i2] = NormPoint(
                                                    (next[i2].x + dnx).coerceIn(0f, 1f),
                                                    (next[i2].y + dny).coerceIn(0f, 1f)
                                                )
                                            }

                                            // Chỉ chấp nhận nếu đa giác vẫn lồi & đủ lớn (chống tự cắt)
                                            if (isValidConvexQuad(next)) {
                                                corners = next
                                            }
                                        }
                                    )
                                }
                        ) {
                            if (imageRect.width <= 1f || imageRect.height <= 1f) return@Canvas
                            val pts = Array(4) { i -> normToScreen(corners[i], imageRect) }

                            // Phủ tối vùng bên ngoài tứ giác (EvenOdd mask như CamScanner -> phân tách vùng giữ lại cực rõ!)
                            val dimMask = Path().apply {
                                fillType = PathFillType.EvenOdd
                                addRect(imageRect)
                                moveTo(pts[0].x, pts[0].y)
                                lineTo(pts[1].x, pts[1].y)
                                lineTo(pts[2].x, pts[2].y)
                                lineTo(pts[3].x, pts[3].y)
                                close()
                            }
                            drawPath(dimMask, color = Color.Black.copy(alpha = 0.52f))

                            val quadPath = Path().apply {
                                moveTo(pts[0].x, pts[0].y)
                                lineTo(pts[1].x, pts[1].y)
                                lineTo(pts[2].x, pts[2].y)
                                lineTo(pts[3].x, pts[3].y)
                                close()
                            }
                            drawPath(quadPath, color = Color(0xFF00E676), style = Stroke(width = 2.6.dp.toPx()))

                            // Vẽ 4 thanh kéo trung điểm hình viên thuốc xoay theo góc cạnh (dễ kéo cả cạnh song song!)
                            for (e in 0..3) {
                                val pA = pts[e]
                                val pB = pts[(e + 1) % 4]
                                val mid = Offset((pA.x + pB.x) * 0.5f, (pA.y + pB.y) * 0.5f)
                                val deg = Math.toDegrees(kotlin.math.atan2((pB.y - pA.y).toDouble(), (pB.x - pA.x).toDouble())).toFloat()
                                val isActive = activeHandle == 4 + e
                                val pillW = if (isActive) 26.dp.toPx() else 22.dp.toPx()
                                val pillH = if (isActive) 9.dp.toPx() else 7.5.dp.toPx()
                                rotate(degrees = deg, pivot = mid) {
                                    drawRoundRect(
                                        color = if (isActive) Color(0xFF00E676) else Color.White,
                                        topLeft = Offset(mid.x - pillW * 0.5f, mid.y - pillH * 0.5f),
                                        size = androidx.compose.ui.geometry.Size(pillW, pillH),
                                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(pillH * 0.5f)
                                    )
                                    drawRoundRect(
                                        color = Color(0xFF00BFA5),
                                        topLeft = Offset(mid.x - pillW * 0.5f, mid.y - pillH * 0.5f),
                                        size = androidx.compose.ui.geometry.Size(pillW, pillH),
                                        cornerRadius = androidx.compose.ui.geometry.CornerRadius(pillH * 0.5f),
                                        style = Stroke(width = 2.dp.toPx())
                                    )
                                }
                            }

                            // Vẽ 4 điểm kéo góc lớn rõ ràng
                            for (i in 0..3) {
                                val isActive = activeHandle == i
                                val r = if (isActive) 14.dp.toPx() else 11.dp.toPx()
                                drawCircle(
                                    color = if (isActive) Color(0x5500E676) else Color(0x4400BFA5),
                                    radius = r + 6.dp.toPx(),
                                    center = pts[i]
                                )
                                drawCircle(
                                    color = Color.White,
                                    radius = r,
                                    center = pts[i]
                                )
                                drawCircle(
                                    color = if (isActive) Color(0xFF00E676) else Color(0xFF00BFA5),
                                    radius = r,
                                    center = pts[i],
                                    style = Stroke(width = 3.dp.toPx())
                                )
                            }
                        }

                        // KÍNH LÚP PHÓNG ĐẠI 2.5x (MAGNIFIER LOUPE) khi đang kéo góc
                        if (activeHandle in 0..3) {
                            val pt = corners[activeHandle]
                            val alignRight = pt.x < 0.5f
                            MagnifierLoupe(
                                imageBitmap = imageBitmap,
                                focusNorm = pt,
                                modifier = Modifier
                                    .align(if (alignRight) Alignment.TopEnd else Alignment.TopStart)
                                    .padding(10.dp)
                            )
                        }
                    }
                }

                // Thanh nút hỗ trợ bên dưới: Tự động căn / Toàn khung (Khôi phục gốc)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilledTonalButton(
                        onClick = {
                            val bmp = previewBitmap ?: return@FilledTonalButton
                            isDetecting = true
                            scope.launch(Dispatchers.Default) {
                                val detected = DocumentCropper.detectCornersOnBitmap(bmp)
                                withContext(Dispatchers.Main) {
                                    isDetecting = false
                                    if (detected.isDetected) {
                                        corners = arrayOf(
                                            detected.topLeft,
                                            detected.topRight,
                                            detected.bottomRight,
                                            detected.bottomLeft
                                        )
                                    }
                                }
                            }
                        },
                        enabled = !isDetecting && previewBitmap != null,
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(painter = painterResource(R.drawable.ic_filter_magic), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (isDetecting) "Đang tìm…" else "Tự động căn")
                    }

                    FilledTonalButton(
                        onClick = {
                            corners = arrayOf(
                                NormPoint(0f, 0f),
                                NormPoint(1f, 0f),
                                NormPoint(1f, 1f),
                                NormPoint(0f, 1f)
                            )
                        },
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Icon(painter = painterResource(R.drawable.ic_crop), contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Toàn khung")
                    }
                }
            }
        }
    }
}

/**
 * Kính lúp phóng đại 2.5x quanh điểm góc đang kéo, có tâm ngắm chữ thập giúp căn chính xác tới từng pixel.
 */
@Composable
private fun MagnifierLoupe(
    imageBitmap: androidx.compose.ui.graphics.ImageBitmap,
    focusNorm: NormPoint,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .size(116.dp)
            .clip(CircleShape)
            .background(Color.Black)
            .border(2.5.dp, Color(0xFF00E676), CircleShape)
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val bw = imageBitmap.width
            val bh = imageBitmap.height
            // Vùng cắt quanh điểm góc ~14% cạnh ngắn -> phóng lên 116dp (~2.5x–3x)
            val cropSize = (min(bw, bh) * 0.16f).roundToInt().coerceIn(40, min(bw, bh))
            val half = cropSize / 2
            val cx = (focusNorm.x * (bw - 1)).roundToInt()
            val cy = (focusNorm.y * (bh - 1)).roundToInt()

            val srcX = (cx - half).coerceIn(0, (bw - cropSize).coerceAtLeast(0))
            val srcY = (cy - half).coerceIn(0, (bh - cropSize).coerceAtLeast(0))

            drawImage(
                image = imageBitmap,
                srcOffset = IntOffset(srcX, srcY),
                srcSize = IntSize(cropSize, cropSize),
                dstOffset = IntOffset.Zero,
                dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt())
            )

            // Tọa độ tâm ngắm thực tương ứng với điểm (cx, cy) trong khung crop
            val crossX = ((cx - srcX).toFloat() / cropSize.coerceAtLeast(1)) * size.width
            val crossY = ((cy - srcY).toFloat() / cropSize.coerceAtLeast(1)) * size.height
            val arm = 14.dp.toPx()
            drawLine(Color(0xFF00E676), Offset(crossX - arm, crossY), Offset(crossX + arm, crossY), strokeWidth = 2.dp.toPx())
            drawLine(Color(0xFF00E676), Offset(crossX, crossY - arm), Offset(crossX, crossY + arm), strokeWidth = 2.dp.toPx())
            drawCircle(Color.White, radius = 3.dp.toPx(), center = Offset(crossX, crossY))
        }
    }
}

private fun computeFitRect(containerW: Float, containerH: Float, imgW: Float, imgH: Float): Rect {
    if (containerW <= 0f || containerH <= 0f || imgW <= 0f || imgH <= 0f) return Rect.Zero
    val scale = min(containerW / imgW, containerH / imgH)
    val dw = imgW * scale
    val dh = imgH * scale
    val left = (containerW - dw) * 0.5f
    val top = (containerH - dh) * 0.5f
    return Rect(left, top, left + dw, top + dh)
}

private fun normToScreen(p: NormPoint, rect: Rect): Offset =
    Offset(rect.left + p.x * rect.width, rect.top + p.y * rect.height)

private fun isValidConvexQuad(pts: Array<NormPoint>): Boolean {
    var sign = 0
    for (i in 0..3) {
        val a = pts[i]
        val b = pts[(i + 1) % 4]
        val c = pts[(i + 2) % 4]
        val cp = (b.x - a.x) * (c.y - b.y) - (b.y - a.y) * (c.x - b.x)
        if (abs(cp) < 0.002f) return false
        val s = if (cp > 0f) 1 else -1
        if (sign == 0) sign = s else if (sign != s) return false
    }
    val area = 0.5f * abs(
        (pts[0].x * pts[1].y - pts[1].x * pts[0].y) +
            (pts[1].x * pts[2].y - pts[2].x * pts[1].y) +
            (pts[2].x * pts[3].y - pts[3].x * pts[2].y) +
            (pts[3].x * pts[0].y - pts[0].x * pts[3].y)
    )
    return area >= 0.03f
}
