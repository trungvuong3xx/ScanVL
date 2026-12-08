package com.scanvl.app.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaActionSound
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import android.util.Size
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.ViewGroup
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceOrientedMeteringPointFactory
import androidx.camera.core.TorchState
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size as ComposeSize
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import coil.compose.AsyncImage
import coil.request.ImageRequest
import com.scanvl.app.AppViewModel
import com.scanvl.app.R
import com.scanvl.app.data.CameraResolutionMode
import com.scanvl.app.data.CameraScanTab
import com.scanvl.app.data.CapturedPhoto
import com.scanvl.app.data.DocumentFilter
import com.scanvl.app.data.QuickSendAction
import com.scanvl.app.util.PerfMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.roundToInt

enum class CameraFlashMode {
    OFF, ON, AUTO, TORCH
}

private data class CameraBindKey(
    val provider: ProcessCameraProvider,
    val previewView: PreviewView,
    val autoCrop: Boolean,
    val resMode: CameraResolutionMode,
    val physicalCameraId: String?
)

/**
 * Màn hình Camera Quét Tài Liệu siêu tốc, tối giản & ổn định:
 * - Pre-warm CameraProvider song song từ Activity.onCreate().
 * - Nhận diện khung tài liệu trực tiếp trên Y-plane (0 Bitmap allocation, < 3ms/frame).
 * - Cô lập hoàn toàn cảm biến cân bằng (không gây recompose toàn màn hình; tắt ngay ở background).
 * - Nút Chụp CỐ ĐỊNH 100% vị trí ở giữa đáy -> chụp liên thanh 1 tay không bao giờ bấm nhầm.
 * - Tap-to-Focus + Flash 3 chế độ chuẩn + Hàng đợi xử lý nền chống OOM & Race Condition.
 */
@Composable
fun CameraScannerScreen(
    vm: AppViewModel,
    initialTab: CameraScanTab = CameraScanTab.BATCH,
    onClose: () -> Unit,
    onFinishAndSend: (QuickSendAction, String?) -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()

    // 1. Kiểm tra & xử lý quyền Camera (hỗ trợ nút Mở Cài Đặt khi bị từ chối vĩnh viễn)
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }
    var permissionRequestedOnce by remember { mutableStateOf(false) }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
        permissionRequestedOnce = true
    }

    // Tự cập nhật quyền khi người dùng quay lại từ màn hình Cài đặt hệ thống
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasCameraPermission = ContextCompat.checkSelfPermission(
                    context, Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    if (!hasCameraPermission) {
        CameraPermissionFallback(
            deniedBefore = permissionRequestedOnce,
            onRequestAgain = { permissionLauncher.launch(Manifest.permission.CAMERA) },
            onOpenSettings = {
                val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                    data = Uri.fromParts("package", context.packageName, null)
                }
                context.startActivity(intent)
            },
            onClose = onClose
        )
        return
    }

    // 2. State điều khiển phiên Camera (dữ liệu ảnh lưu trong vm -> không mất khi xoay màn hình)
    val capturedPhotos = vm.sessionPhotos
    val quickSendPhoto = vm.quickSendPhotoId?.let { id -> capturedPhotos.firstOrNull { it.id == id } }
    val scanTab = vm.cameraSession?.tab ?: initialTab
    val isRetakeMode = vm.cameraSession?.retakePageId != null

    var flashMode by remember { mutableStateOf(CameraFlashMode.OFF) }
    var showMoreMenu by remember { mutableStateOf(false) }
    var isReviewing by remember { mutableStateOf(false) }
    var reviewStartIndex by remember { mutableIntStateOf(0) }
    var statusPillText by remember { mutableStateOf<String?>(null) }
    var statusPillSeq by remember { mutableIntStateOf(0) }

    // U3: Trình chọn ảnh Android Photo Picker (không cần xin quyền bộ nhớ)
    val photoPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 20)
    ) { uris ->
        if (uris.isNotEmpty()) {
            vm.importGalleryToSession(uris) { count ->
                if (count > 0) {
                    reviewStartIndex = (vm.sessionPhotos.size - count).coerceAtLeast(0)
                    isReviewing = true
                }
            }
        }
    }

    // U4: Pinch-to-Zoom & Bù sáng phơi sáng (EV) gọn nhẹ
    var zoomRatio by remember { mutableFloatStateOf(1f) }
    var showEvSlider by remember { mutableStateOf(false) }
    var evIndex by remember { mutableIntStateOf(0) }

    // Vòng lấy nét khi chạm kính ngắm (Tap-to-Focus)
    var focusTapOffset by remember { mutableStateOf<Offset?>(null) }
    var focusTapSeq by remember { mutableIntStateOf(0) }

    // Shutter animation state
    var isShooting by remember { mutableStateOf(false) }
    val shutterFlashAlpha = remember { Animatable(0f) }
    val shutterButtonScale = remember { Animatable(1f) }

    fun showStatusPill(message: String) {
        statusPillText = message
        statusPillSeq++
    }

    LaunchedEffect(statusPillSeq) {
        if (statusPillText != null) {
            delay(1150)
            statusPillText = null
        }
    }

    LaunchedEffect(focusTapSeq) {
        if (focusTapOffset != null) {
            delay(650)
            focusTapOffset = null
        }
    }

    // 3. Lazy-load MediaActionSound ở background CHỈ KHI bật âm thanh (0ms trên Main Thread mặc định)
    var shutterSound by remember { mutableStateOf<MediaActionSound?>(null) }
    LaunchedEffect(vm.isShutterSoundEnabled) {
        if (vm.isShutterSoundEnabled && shutterSound == null) {
            shutterSound = withContext(Dispatchers.IO) {
                try {
                    MediaActionSound().apply { load(MediaActionSound.SHUTTER_CLICK) }
                } catch (_: Exception) {
                    null
                }
            }
        }
    }
    DisposableEffect(Unit) {
        onDispose {
            shutterSound?.release()
            shutterSound = null
        }
    }

    // 4. CameraX UseCases + Tái sử dụng DetectionWorkspace (0 Bitmap allocation mỗi frame)
    // Độ phân giải chụp tùy biến (Nhỏ HD / Vừa FHD / To MAX cảm biến 12MP+) + tỉ lệ chuẩn 4:3 góc rộng tối đa!
    val resMode = vm.cameraResolutionMode
    val imageCapture = remember(resMode) {
        val strategy = if (resMode == CameraResolutionMode.ULTRA) {
            ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY
        } else {
            ResolutionStrategy(
                Size(resMode.targetCaptureLongEdge, (resMode.targetCaptureLongEdge * 3) / 4),
                ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
            )
        }
        val captureSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(strategy)
            .build()
        ImageCapture.Builder()
            .setCaptureMode(
                if (resMode == CameraResolutionMode.COMPACT) ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY
                else ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY
            )
            .setJpegQuality(resMode.jpegQuality)
            .setResolutionSelector(captureSelector)
            .setFlashMode(ImageCapture.FLASH_MODE_OFF)
            .build()
    }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    val detectionWorkspace = remember { DetectionWorkspace(maxDim = 180) }
    val recentDetections = remember { ArrayDeque<DocumentCornersNorm>(4) }
    var liveCornersNorm by remember { mutableStateOf<DocumentCornersNorm?>(null) }
    var missedDetectionFrames by remember { mutableIntStateOf(0) }
    var lastAnalysisTime by remember { mutableLongStateOf(0L) }
    var quadStableSinceMs by remember { mutableLongStateOf(0L) }
    var lastSmartSnapMs by remember { mutableLongStateOf(0L) }
    var smartSnapArmed by remember { mutableStateOf(true) }

    // Trạng thái đọc an toàn từ thread nền (không đọc Compose state trực tiếp từ analysisExecutor)
    val analysisActiveRef = remember { AtomicBoolean(true) }
    val showLiveQuad = vm.isAutoCropEnabled && (scanTab == CameraScanTab.SINGLE || scanTab == CameraScanTab.BATCH || isRetakeMode)
    SideEffect {
        analysisActiveRef.set(showLiveQuad && !isShooting && !isReviewing && quickSendPhoto == null)
    }
    // U4: Motion-Gated Detection — tạm dừng dò biên khi đang lia máy / rung tay (tiết kiệm 40–60% CPU & pin)
    val motionStableRef = rememberMotionStabilityRef(
        enabled = showLiveQuad && !isReviewing && quickSendPhoto == null
    )

    val imageAnalysis = remember {
        val resolutionSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .setResolutionStrategy(
                ResolutionStrategy(
                    Size(640, 480),
                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                )
            )
            .build()
        ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
            .setResolutionSelector(resolutionSelector)
            .build()
    }

    var cameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var previewViewRef by remember { mutableStateOf<PreviewView?>(null) }
    var cameraControl by remember { mutableStateOf<Camera?>(null) }
    var lensOptions by remember { mutableStateOf(listOf(CameraLensOption("main_1x", "1×", 1f))) }
    var activePhysicalCameraId by remember { mutableStateOf<String?>(null) }
    var pendingTargetZoom by remember { mutableFloatStateOf(1f) }
    // U4: Chặn double-bind CameraX khi khởi động (OPENING -> CLOSING -> REOPENING)
    var lastBoundKey by remember { mutableStateOf<CameraBindKey?>(null) }
    // Ép Preview dùng đúng cảm biến 4:3 để khớp 1:1 với ImageCapture & giữ trọn 100% trường nhìn ngang!
    val previewUseCase = remember {
        val previewSelector = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()
        Preview.Builder()
            .setResolutionSelector(previewSelector)
            .build()
    }

    // Nạp từ future đã pre-warm ngay trong MainActivity.onCreate()
    LaunchedEffect(context) {
        val future = CameraWarmup.preload(context)
        future.addListener({
            try {
                cameraProvider = future.get()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }, ContextCompat.getMainExecutor(context))
    }

    // Bind / Rebind CameraX tối ưu theo trạng thái (provider, previewView, autoCrop, resMode, ống kính vật lý)
    LaunchedEffect(cameraProvider, previewViewRef, vm.isAutoCropEnabled, resMode, activePhysicalCameraId) {
        val provider = cameraProvider ?: return@LaunchedEffect
        val pv = previewViewRef ?: return@LaunchedEffect
        val bindKey = CameraBindKey(provider, pv, vm.isAutoCropEnabled, resMode, activePhysicalCameraId)
        if (lastBoundKey == bindKey) return@LaunchedEffect
        lastBoundKey = bindKey

        previewUseCase.setSurfaceProvider(pv.surfaceProvider)
        val selector = CameraLensHelper.buildCameraSelector(activePhysicalCameraId)

        try {
            provider.unbindAll()
            val boundCamera = if (vm.isAutoCropEnabled) {
                imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                    try {
                        val now = SystemClock.elapsedRealtime()
                        // U4: Bỏ qua phân tích khi tay đang rung / lia máy (Motion-Gated Detection)
                        if (analysisActiveRef.get() && motionStableRef.get() && now - lastAnalysisTime >= 95L) {
                            lastAnalysisTime = now
                            val t0 = System.nanoTime()
                            val planes = imageProxy.planes
                            val yPlane = planes[0]
                            val uPlane = if (planes.size >= 3) planes[1] else null
                            val vPlane = if (planes.size >= 3) planes[2] else null
                            val detected = DocumentBoundaryDetector.detectFromYuv(
                                yBuffer = yPlane.buffer,
                                uBuffer = uPlane?.buffer,
                                vBuffer = vPlane?.buffer,
                                width = imageProxy.width,
                                height = imageProxy.height,
                                yRowStride = yPlane.rowStride,
                                yPixelStride = yPlane.pixelStride,
                                uvRowStride = uPlane?.rowStride ?: 0,
                                uvPixelStride = uPlane?.pixelStride ?: 0,
                                rotationDegrees = imageProxy.imageInfo.rotationDegrees,
                                workspace = detectionWorkspace
                            )
                            PerfMetrics.recordFrameDetectNs(System.nanoTime() - t0)

                            scope.launch(Dispatchers.Main) {
                                if (detected.isDetected) {
                                    missedDetectionFrames = 0
                                    // Bước 1: Median-of-3 triệt tiêu 100% khung nhiễu nhảy đột ngột
                                    if (recentDetections.size >= 3) recentDetections.removeFirst()
                                    recentDetections.addLast(detected)
                                    val med = medianCorners(recentDetections, detected)

                                    val prev = liveCornersNorm
                                    val smoothed = if (prev == null || !prev.isDetected) {
                                        quadStableSinceMs = SystemClock.elapsedRealtime()
                                        med
                                    } else {
                                        val maxDelta = maxCornerDelta(prev, med)
                                        // Bước 2: Adaptive EMA — bám cứng khi đứng yên (a=0.22), bám nhanh khi lia máy (a=0.58)
                                        val a = if (maxDelta < 0.025f) 0.22f else 0.58f
                                        if (maxDelta < 0.015f && med.guidance == ScanGuidance.READY && med.confidence >= 0.62f) {
                                            if (quadStableSinceMs == 0L) quadStableSinceMs = SystemClock.elapsedRealtime()
                                        } else {
                                            quadStableSinceMs = 0L
                                            if (maxDelta > 0.045f) smartSnapArmed = true
                                        }
                                        DocumentCornersNorm(
                                            topLeft = NormPoint(prev.topLeft.x * (1f - a) + med.topLeft.x * a, prev.topLeft.y * (1f - a) + med.topLeft.y * a),
                                            topRight = NormPoint(prev.topRight.x * (1f - a) + med.topRight.x * a, prev.topRight.y * (1f - a) + med.topRight.y * a),
                                            bottomRight = NormPoint(prev.bottomRight.x * (1f - a) + med.bottomRight.x * a, prev.bottomRight.y * (1f - a) + med.bottomRight.y * a),
                                            bottomLeft = NormPoint(prev.bottomLeft.x * (1f - a) + med.bottomLeft.x * a, prev.bottomLeft.y * (1f - a) + med.bottomLeft.y * a),
                                            frameWidth = med.frameWidth,
                                            frameHeight = med.frameHeight,
                                            isDetected = true,
                                            confidence = med.confidence,
                                            blurScore = med.blurScore,
                                            guidance = med.guidance
                                        )
                                    }
                                    liveCornersNorm = smoothed
                                } else {
                                    missedDetectionFrames++
                                    quadStableSinceMs = 0L
                                    if (missedDetectionFrames > 4) {
                                        recentDetections.clear()
                                        smartSnapArmed = true
                                        liveCornersNorm = detected
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                    } finally {
                        imageProxy.close()
                    }
                }
                provider.bindToLifecycle(
                    lifecycleOwner,
                    selector,
                    previewUseCase,
                    imageCapture,
                    imageAnalysis
                )
            } else {
                imageAnalysis.clearAnalyzer()
                recentDetections.clear()
                liveCornersNorm = null
                provider.bindToLifecycle(
                    lifecycleOwner,
                    selector,
                    previewUseCase,
                    imageCapture
                )
            }

            cameraControl = boundCamera
            if (activePhysicalCameraId == null) {
                lensOptions = CameraLensHelper.discoverLensOptions(provider, boundCamera)
            }
            val zs = boundCamera.cameraInfo.zoomState.value
            if (zs != null) {
                val clamped = pendingTargetZoom.coerceIn(zs.minZoomRatio, zs.maxZoomRatio.coerceAtMost(4f))
                boundCamera.cameraControl.setZoomRatio(clamped)
                zoomRatio = clamped
            }
            // Áp lại chế độ đèn Flash sau khi bind & kích hoạt khóa nét trung tâm nhẹ ban đầu
            applyFlashMode(flashMode, boundCamera, imageCapture)
            try {
                val centerPt = SurfaceOrientedMeteringPointFactory(1f, 1f).createPoint(0.5f, 0.5f)
                val afAction = FocusMeteringAction.Builder(
                    centerPt,
                    FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                boundCamera.cameraControl.startFocusAndMetering(afAction)
            } catch (_: Exception) {}
        } catch (e: Exception) {
            e.printStackTrace()
            if (activePhysicalCameraId != null) {
                activePhysicalCameraId = null
            }
        }
    }

    // Đồng bộ lại trạng thái đèn pin khi quay lại từ khóa màn hình / app khác
    DisposableEffect(lifecycleOwner, cameraControl) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                val cam = cameraControl ?: return@LifecycleEventObserver
                if (flashMode == CameraFlashMode.TORCH) {
                    cam.cameraControl.enableTorch(true)
                } else if (cam.cameraInfo.torchState.value == TorchState.ON) {
                    cam.cameraControl.enableTorch(false)
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            imageAnalysis.clearAnalyzer()
            cameraProvider?.unbindAll()
            analysisExecutor.shutdown()
        }
    }

    // 5. Hàm chụp ảnh chính: Không khóa nút chụp lâu, đẩy hậu kỳ vào hàng đợi chống OOM của ViewModel
    fun performShutter() {
        if (isShooting) return
        isShooting = true
        val shutterStartMs = SystemClock.elapsedRealtime()

        scope.launch {
            if (vm.isShutterSoundEnabled) {
                shutterSound?.play(MediaActionSound.SHUTTER_CLICK)
            }
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            shutterButtonScale.animateTo(0.86f, tween(60))
            shutterButtonScale.animateTo(1f, tween(80))
        }
        scope.launch {
            shutterFlashAlpha.snapTo(0.55f)
            shutterFlashAlpha.animateTo(0f, tween(130))
        }

        // Chụp lại 4 góc vừa khóa (nếu tin cậy cao) để đồng bộ liền mạch giữa Live Preview và hậu kỳ
        val lockedSnapshot = liveCornersNorm?.takeIf { it.isDetected && it.confidence >= 0.56f }
        val wasBlurry = (liveCornersNorm?.blurScore ?: 100f) < 14f

        takePhoto(
            context = context,
            sessionDir = vm.store.sessionCacheDir(),
            imageCapture = imageCapture,
            onSuccess = { file ->
                PerfMetrics.logCaptureSaved(SystemClock.elapsedRealtime() - shutterStartMs)
                isShooting = false
                if (wasBlurry && (scanTab == CameraScanTab.SINGLE || scanTab == CameraScanTab.BATCH)) {
                    showStatusPill("Ảnh có thể hơi mờ — kiểm tra trước khi gửi")
                }
                when {
                    !isRetakeMode && scanTab == CameraScanTab.ID_CARD -> {
                        val hadFront = vm.idCardFrontRaw != null
                        vm.enqueueIdCardShot(file)
                        showStatusPill(
                            if (!hadFront) "Đã chụp Mặt trước — lật thẻ chụp Mặt sau"
                            else "Đang ghép 2 mặt CCCD chuẩn A4…"
                        )
                    }
                    !isRetakeMode && scanTab == CameraScanTab.BOOK -> {
                        vm.enqueueBookSpreadShot(file)
                        showStatusPill("Đang tách 2 trang sách phẳng…")
                    }
                    else -> {
                        vm.enqueueCapturedPhoto(
                            rawFile = file,
                            openQuickSend = (scanTab == CameraScanTab.SINGLE && !isRetakeMode),
                            lockedLiveCorners = lockedSnapshot
                        )
                        if (isRetakeMode) {
                            reviewStartIndex = (vm.sessionPhotos.size - 1).coerceAtLeast(0)
                            isReviewing = true
                        }
                    }
                }
            },
            onError = {
                isShooting = false
                showStatusPill("Lỗi chụp ảnh, vui lòng thử lại")
            }
        )
    }

    // Smart Auto-Capture: tự chụp khi bật tính năng + khóa đủ 4 góc tin cậy cao + ổn định ≥ 450ms + sắc nét
    LaunchedEffect(liveCornersNorm, scanTab, vm.isAutoSnapLevelEnabled, vm.isAutoCropEnabled, isShooting, isReviewing, quickSendPhoto) {
        if (!vm.isAutoSnapLevelEnabled || !vm.isAutoCropEnabled) return@LaunchedEffect
        if (scanTab == CameraScanTab.BOOK || scanTab == CameraScanTab.ID_CARD) return@LaunchedEffect
        if (isShooting || isReviewing || quickSendPhoto != null || !smartSnapArmed) return@LaunchedEffect
        val cur = liveCornersNorm ?: return@LaunchedEffect
        val stableSince = quadStableSinceMs
        if (cur.isDetected && cur.confidence >= 0.62f && cur.guidance == ScanGuidance.READY && stableSince > 0L) {
            val now = SystemClock.elapsedRealtime()
            if (now - stableSince >= 450L && now - lastSmartSnapMs >= 2200L) {
                lastSmartSnapMs = now
                smartSnapArmed = false
                quadStableSinceMs = 0L
                performShutter()
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        // Bố cục 3 vùng tách biệt (TopBar | Khung ngắm trọn góc 4:3 FIT_CENTER | BottomBar)
        // -> KHÔNG cắt mất 40% chiều ngang cảm biến như FILL_CENTER, KHÔNG bị thanh nút che mất mép giấy!
        // Ngồi thoải mái vẫn chụp trọn tờ A5 / A4 mà không cần giơ tay cao!
        Column(modifier = Modifier.fillMaxSize()) {
            // 1. TOP BAR gọn gàng: [X] — [Flash] [Độ phân giải HD/FHD/MAX] [Bộ lọc] [•••]
            TopCameraBar(
                flashMode = flashMode,
                showMoreMenu = showMoreMenu,
                showLevelIndicator = vm.showLevelIndicator,
                showCameraGrid = vm.showCameraGrid,
                isShutterSoundEnabled = vm.isShutterSoundEnabled,
                isAutoCropEnabled = vm.isAutoCropEnabled,
                isAutoSnapLevelEnabled = vm.isAutoSnapLevelEnabled,
                isAutoRotateEnabled = vm.isAutoRotateEnabled,
                showEvSlider = showEvSlider,
                selectedFilter = vm.defaultFilter,
                resolutionMode = vm.cameraResolutionMode,
                onClose = onClose,
                onToggleFlash = {
                    val next = when (flashMode) {
                        CameraFlashMode.OFF -> CameraFlashMode.ON
                        CameraFlashMode.ON -> CameraFlashMode.AUTO
                        CameraFlashMode.AUTO -> CameraFlashMode.TORCH
                        CameraFlashMode.TORCH -> CameraFlashMode.OFF
                    }
                    flashMode = next
                    applyFlashMode(next, cameraControl, imageCapture)
                    showStatusPill(
                        when (next) {
                            CameraFlashMode.OFF -> "Flash: Tắt"
                            CameraFlashMode.ON -> "Flash: Bật khi chụp"
                            CameraFlashMode.AUTO -> "Flash: Tự động"
                            CameraFlashMode.TORCH -> "Đèn pin: Sáng liên tục"
                        }
                    )
                },
                onCycleResolution = {
                    val next = vm.cycleCameraResolutionMode()
                    showStatusPill("Phân giải: ${next.label} (${next.badge})")
                },
                onSelectResolution = { mode ->
                    vm.updateCameraResolutionMode(mode)
                    showStatusPill("Phân giải: ${mode.label} (${mode.badge})")
                },
                onToggleMoreMenu = { showMoreMenu = !showMoreMenu },
                onToggleLevel = {
                    val next = vm.toggleShowLevelIndicator()
                    showStatusPill(if (next) "Cân bằng điện thoại: Bật" else "Cân bằng điện thoại: Tắt")
                },
                onToggleCameraGrid = {
                    val next = vm.toggleShowCameraGrid()
                    showStatusPill(if (next) "Lưới căn 3×3: Bật" else "Lưới căn 3×3: Tắt")
                },
                onToggleSound = {
                    val next = vm.toggleShutterSound()
                    showStatusPill(if (next) "Âm thanh chụp: Bật" else "Âm thanh chụp: Im lặng")
                },
                onToggleAutoCrop = {
                    val next = vm.toggleAutoCrop()
                    showStatusPill(if (next) "Tự động cắt viền: Bật" else "Tự động cắt viền: Tắt")
                },
                onToggleAutoSnapLevel = {
                    val next = vm.toggleAutoSnapLevel()
                    showStatusPill(if (next) "Tự chụp khi ổn định: Bật" else "Tự chụp khi ổn định: Tắt")
                },
                onToggleAutoRotate = {
                    val next = vm.toggleAutoRotate()
                    showStatusPill(if (next) "Tự xoay chiều chữ: Bật" else "Tự xoay chiều chữ: Tắt")
                },
                onToggleEvSlider = {
                    showEvSlider = !showEvSlider
                },
                onImportImages = {
                    photoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onCycleFilter = {
                    val next = vm.cycleDefaultFilter()
                    showStatusPill("Bộ lọc: ${next.label}")
                }
            )

            // 2. KHUNG NGẮM TRỌN GÓC 4:3 (FIT_CENTER — mở rộng +67% chiều ngang so với toàn màn hình!)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(Color.Black)
            ) {
                AndroidView(
                    factory = { ctx ->
                        @SuppressLint("ClickableViewAccessibility")
                        val previewView = PreviewView(ctx).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT
                            )
                            scaleType = PreviewView.ScaleType.FIT_CENTER
                            implementationMode = PreviewView.ImplementationMode.PERFORMANCE

                            previewStreamState.observe(lifecycleOwner) { state ->
                                if (state == PreviewView.StreamState.STREAMING) {
                                    PerfMetrics.markCameraStreaming()
                                }
                            }

                            val scaleDetector = ScaleGestureDetector(
                                ctx,
                                object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
                                    override fun onScale(detector: ScaleGestureDetector): Boolean {
                                        val cam = cameraControl ?: return false
                                        val zs = cam.cameraInfo.zoomState.value ?: return false
                                        val nextZoom = (zs.zoomRatio * detector.scaleFactor).coerceIn(zs.minZoomRatio, zs.maxZoomRatio.coerceAtMost(4f))
                                        cam.cameraControl.setZoomRatio(nextZoom)
                                        zoomRatio = nextZoom
                                        return true
                                    }
                                }
                            )

                            setOnTouchListener { view, event ->
                                scaleDetector.onTouchEvent(event)
                                if (!scaleDetector.isInProgress && event.action == MotionEvent.ACTION_UP && event.pointerCount == 1) {
                                    val point = meteringPointFactory.createPoint(event.x, event.y)
                                    val action = FocusMeteringAction.Builder(
                                        point,
                                        FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE
                                    ).setAutoCancelDuration(3, TimeUnit.SECONDS).build()
                                    cameraControl?.cameraControl?.startFocusAndMetering(action)
                                    focusTapOffset = Offset(event.x, event.y)
                                    focusTapSeq++
                                    view.performClick()
                                    true
                                } else {
                                    true
                                }
                            }
                        }
                        previewViewRef = previewView
                        previewView
                    },
                    modifier = Modifier.fillMaxSize()
                )

                // 2.1. Lưới căn 3×3 (tùy chọn bật trong menu cài đặt)
                if (vm.showCameraGrid && !isReviewing && quickSendPhoto == null) {
                    CameraGridOverlay(modifier = Modifier.fillMaxSize())
                }

                // 2.2. Khung nhận diện mép tài liệu thời gian thực (khớp 1:1 FIT_CENTER 4:3)
                if (showLiveQuad && !isShooting && !isReviewing && quickSendPhoto == null) {
                    LiveDocumentFrameOverlay(
                        cornersNorm = liveCornersNorm,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                // 2.3. Khung ngắm CCCD / Thẻ 2 mặt (tỉ lệ ISO ID-1 1.585:1)
                if (!isRetakeMode && scanTab == CameraScanTab.ID_CARD && !isReviewing && quickSendPhoto == null) {
                    IdCardGuideOverlay(
                        hasFrontShot = vm.idCardFrontRaw != null,
                        onClearFront = {
                            vm.clearIdCardFront()
                            showStatusPill("Đã hủy mặt trước — chụp lại bước 1/2")
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                // 2.4. Vạch căn gáy sách 2 trang (Book Mode)
                if (!isRetakeMode && scanTab == CameraScanTab.BOOK && !isReviewing && quickSendPhoto == null) {
                    BookSpineOverlay(modifier = Modifier.fillMaxSize())
                }

                // 2.5. Vòng báo lấy nét khi chạm (Tap-to-Focus)
                focusTapOffset?.let { tap ->
                    FocusRingOverlay(center = tap, modifier = Modifier.fillMaxSize())
                }

                // 2.6. Chớp trắng nhẹ khi chụp
                if (shutterFlashAlpha.value > 0f) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = shutterFlashAlpha.value }
                            .background(Color.White)
                    )
                }

                // 2.7. Cân bằng điện thoại & Auto-Snap fallback — CÔ LẬP hoàn toàn
                LevelAndAutoSnapLayer(
                    showIndicator = vm.showLevelIndicator,
                    autoSnapEnabled = vm.isAutoSnapLevelEnabled && !vm.isAutoCropEnabled,
                    cameraActive = !isShooting && !isReviewing && quickSendPhoto == null,
                    onAutoSnap = { performShutter() },
                    modifier = Modifier
                        .padding(top = 10.dp, start = 12.dp)
                        .align(Alignment.TopStart)
                )

                // 2.8. Status Pill / Retake Banner / Camera Guidance Pill gọn nhẹ
                val guidanceMsg = if (showLiveQuad && !isShooting && !isReviewing && quickSendPhoto == null) {
                    val g = liveCornersNorm?.guidance
                    if (g != null && g != ScanGuidance.NONE && g != ScanGuidance.SEARCHING) g.message else null
                } else null
                val retakeHint = if (isRetakeMode) "Chụp thay thế trang" else null
                val bannerText = statusPillText ?: guidanceMsg ?: retakeHint
                val isReadyBanner = statusPillText == null && showLiveQuad && liveCornersNorm?.guidance == ScanGuidance.READY

                androidx.compose.animation.AnimatedVisibility(
                    visible = bannerText != null,
                    enter = fadeIn(tween(120)),
                    exit = fadeOut(tween(160)),
                    modifier = Modifier
                        .padding(top = 10.dp, start = 16.dp, end = 16.dp)
                        .align(Alignment.TopCenter)
                ) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = if (isReadyBanner) Color(0xCC00897B) else Color.Black.copy(alpha = 0.72f)
                    ) {
                        Text(
                            text = bannerText.orEmpty(),
                            color = Color.White,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                        )
                    }
                }

                // 2.9. Thanh chọn ống kính & góc rộng 1 chạm (0.6× Rộng | 1× | 2×) ngay đáy khung ngắm
                if (!isReviewing && quickSendPhoto == null && lensOptions.size > 1) {
                    CameraLensPillBar(
                        options = lensOptions,
                        activePhysicalCameraId = activePhysicalCameraId,
                        currentZoomRatio = zoomRatio,
                        onSelectLens = { opt ->
                            if (opt.physicalCameraId == activePhysicalCameraId) {
                                val cam = cameraControl
                                val zs = cam?.cameraInfo?.zoomState?.value
                                if (cam != null && zs != null) {
                                    val target = opt.zoomRatio.coerceIn(zs.minZoomRatio, zs.maxZoomRatio.coerceAtMost(4f))
                                    cam.cameraControl.setZoomRatio(target)
                                    zoomRatio = target
                                }
                                showStatusPill(
                                    if (opt.isUltraWide) "Góc siêu rộng ${opt.label} — ngồi chụp trọn tờ lớn"
                                    else "Ống kính ${opt.label}"
                                )
                            } else {
                                pendingTargetZoom = opt.zoomRatio
                                activePhysicalCameraId = opt.physicalCameraId
                                showStatusPill(
                                    if (opt.isUltraWide) "Chuyển góc siêu rộng ${opt.label}…"
                                    else "Chuyển về ống kính chính 1×"
                                )
                            }
                        },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 12.dp)
                    )
                }

                // 2.10. Thanh bù sáng EV gọn nhẹ (khi bật trong menu)
                val expState = cameraControl?.cameraInfo?.exposureState
                if (showEvSlider && expState != null && expState.isExposureCompensationSupported && !isReviewing) {
                    val range = expState.exposureCompensationRange
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color.Black.copy(alpha = 0.75f),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(horizontal = 24.dp, vertical = 56.dp)
                            .fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text("EV", color = Color(0xFF00E676), fontSize = 12.sp, fontWeight = FontWeight.Bold)
                            Spacer(Modifier.width(8.dp))
                            Slider(
                                value = evIndex.toFloat(),
                                onValueChange = { v ->
                                    val idx = v.roundToInt().coerceIn(range.lower, range.upper)
                                    evIndex = idx
                                    cameraControl?.cameraControl?.setExposureCompensationIndex(idx)
                                },
                                valueRange = range.lower.toFloat()..range.upper.toFloat(),
                                colors = SliderDefaults.colors(
                                    thumbColor = Color(0xFF00E676),
                                    activeTrackColor = Color(0xFF00BFA5)
                                ),
                                modifier = Modifier.weight(1f)
                            )
                            Text(
                                text = if (evIndex > 0) "+$evIndex" else "$evIndex",
                                color = Color.White,
                                fontSize = 12.sp,
                                modifier = Modifier.width(28.dp),
                                textAlign = TextAlign.End
                            )
                        }
                    }
                }
            }

            // 3. BOTTOM CONTROLS: Nút Chụp CỐ ĐỊNH 100% ở giữa — tách biệt hẳn khỏi khung ngắm 4:3
            BottomControlsBar(
                scanTab = scanTab,
                capturedCount = capturedPhotos.size,
                latestPhoto = capturedPhotos.lastOrNull(),
                isShooting = isShooting,
                shutterScale = shutterButtonScale.value,
                showImportWhenEmpty = !isRetakeMode,
                isRetakeMode = isRetakeMode,
                onSelectTab = { vm.updateCameraTab(it) },
                onShutterClick = { performShutter() },
                onImportImages = {
                    photoPickerLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                onOpenReview = {
                    if (capturedPhotos.isNotEmpty()) {
                        reviewStartIndex = capturedPhotos.size - 1
                        isReviewing = true
                    }
                },
                onFinish = {
                    if (capturedPhotos.isNotEmpty()) {
                        onFinishAndSend(QuickSendAction.NONE, null)
                    }
                }
            )
        }

        // 4. Chỉ báo đang xử lý nền (tách sách 2 trang / nhập ảnh)
        val busyLabel = vm.busy
        if (busyLabel != null && !isReviewing) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = Color(0xDD1A1A1A),
                modifier = Modifier.align(Alignment.Center)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 18.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CircularProgressIndicator(
                        color = Color(0xFF00E676),
                        strokeWidth = 2.5.dp,
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = busyLabel,
                        color = Color.White,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
        }

        // 6. Thanh 1 chạm gửi nhanh cho Chụp đơn (2 chạm: Chụp -> Gửi PDF / Gửi Ảnh)
        if (quickSendPhoto != null) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.BottomCenter
            ) {
                QuickSendSheet(
                    photo = quickSendPhoto,
                    onSendPdf = { onFinishAndSend(QuickSendAction.SEND_PDF, quickSendPhoto.id) },
                    onSendImages = { onFinishAndSend(QuickSendAction.SEND_IMAGES, quickSendPhoto.id) },
                    onContinueScan = {
                        vm.continueScanningInSession()
                        showStatusPill("Sẵn sàng quét trang tiếp theo (${capturedPhotos.size} trang đã giữ)")
                    },
                    onEdit = {
                        val idx = capturedPhotos.indexOfFirst { it.id == quickSendPhoto.id }.coerceAtLeast(0)
                        vm.quickSendPhotoId = null
                        reviewStartIndex = idx
                        isReviewing = true
                    },
                    onRetake = {
                        vm.deleteSessionPhotoById(quickSendPhoto.id)
                    }
                )
            }
        }
    }

    // 7. Dialog Xem ảnh vừa chụp, Chỉnh 4 góc (Kính lúp 2.5x), Thumbnail bộ lọc, Nút giữ Compare, Làm phẳng cong
    if (isReviewing && capturedPhotos.isNotEmpty()) {
        SessionReviewDialog(
            photos = capturedPhotos,
            initialIndex = reviewStartIndex,
            onDismiss = { isReviewing = false },
            onRotate = { idx -> vm.rotateSessionPhoto(idx) },
            onUpdateManualCorners = { idx, newCorners ->
                vm.updateSessionManualCorners(idx, newCorners)
                showStatusPill("Đã căn chỉnh và làm phẳng trang ${idx + 1}")
            },
            onToggleCurvedDewarp = { idx ->
                vm.toggleSessionCurvedDewarp(idx)
                showStatusPill("Đang cập nhật chế độ làm phẳng trang ${idx + 1}…")
            },
            onRestoreOriginal = { idx ->
                vm.restoreSessionOriginal(idx)
                showStatusPill("Đã khôi phục ảnh gốc trang ${idx + 1}")
            },
            onApplyFilter = { idx, filter -> vm.applySessionFilter(idx, filter) },
            onApplyFilterToAll = { filter ->
                vm.applyFilterToAllSessionPhotos(filter)
                showStatusPill("Đã áp dụng \"${filter.label}\" cho tất cả ${capturedPhotos.size} trang")
            },
            onUpdateAdjustments = { idx, adj -> vm.updateSessionAdjustments(idx, adj) },
            onDelete = { idx ->
                vm.deleteSessionPhoto(idx)
                if (capturedPhotos.isEmpty()) isReviewing = false
            },
            onFinish = {
                isReviewing = false
                onFinishAndSend(QuickSendAction.NONE, null)
            },
            onSendPdf = if (isRetakeMode) null else {
                {
                    isReviewing = false
                    onFinishAndSend(QuickSendAction.SEND_PDF, null)
                }
            }
        )
    }
}

private fun medianOf3(a: Float, b: Float, c: Float): Float =
    max(minOf(a, b), minOf(max(a, b), c))

private fun medianCorners(history: ArrayDeque<DocumentCornersNorm>, latest: DocumentCornersNorm): DocumentCornersNorm {
    if (history.size < 3) return latest
    val c0 = history[0]
    val c1 = history[1]
    val c2 = history[2]
    return latest.copy(
        topLeft = NormPoint(medianOf3(c0.topLeft.x, c1.topLeft.x, c2.topLeft.x), medianOf3(c0.topLeft.y, c1.topLeft.y, c2.topLeft.y)),
        topRight = NormPoint(medianOf3(c0.topRight.x, c1.topRight.x, c2.topRight.x), medianOf3(c0.topRight.y, c1.topRight.y, c2.topRight.y)),
        bottomRight = NormPoint(medianOf3(c0.bottomRight.x, c1.bottomRight.x, c2.bottomRight.x), medianOf3(c0.bottomRight.y, c1.bottomRight.y, c2.bottomRight.y)),
        bottomLeft = NormPoint(medianOf3(c0.bottomLeft.x, c1.bottomLeft.x, c2.bottomLeft.x), medianOf3(c0.bottomLeft.y, c1.bottomLeft.y, c2.bottomLeft.y))
    )
}

private fun maxCornerDelta(a: DocumentCornersNorm, b: DocumentCornersNorm): Float {
    val d1 = hypot(a.topLeft.x - b.topLeft.x, a.topLeft.y - b.topLeft.y)
    val d2 = hypot(a.topRight.x - b.topRight.x, a.topRight.y - b.topRight.y)
    val d3 = hypot(a.bottomRight.x - b.bottomRight.x, a.bottomRight.y - b.bottomRight.y)
    val d4 = hypot(a.bottomLeft.x - b.bottomLeft.x, a.bottomLeft.y - b.bottomLeft.y)
    return max(max(d1, d2), max(d3, d4))
}

private fun applyFlashMode(mode: CameraFlashMode, camera: Camera?, imageCapture: ImageCapture) {
    when (mode) {
        CameraFlashMode.OFF -> {
            camera?.cameraControl?.enableTorch(false)
            imageCapture.flashMode = ImageCapture.FLASH_MODE_OFF
        }
        CameraFlashMode.ON -> {
            camera?.cameraControl?.enableTorch(false)
            imageCapture.flashMode = ImageCapture.FLASH_MODE_ON
        }
        CameraFlashMode.AUTO -> {
            camera?.cameraControl?.enableTorch(false)
            imageCapture.flashMode = ImageCapture.FLASH_MODE_AUTO
        }
        CameraFlashMode.TORCH -> {
            camera?.cameraControl?.enableTorch(true)
            imageCapture.flashMode = ImageCapture.FLASH_MODE_OFF
        }
    }
}

// =========================================================================
// MÀN HÌNH XIN QUYỀN CAMERA (KÈM NÚT MỞ CÀI ĐẶT KHI TỪ CHỐI VĨNH VIỄN)
// =========================================================================
@Composable
private fun CameraPermissionFallback(
    deniedBefore: Boolean,
    onRequestAgain: () -> Unit,
    onOpenSettings: () -> Unit,
    onClose: () -> Unit
) {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .padding(28.dp),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(
                painter = painterResource(R.drawable.ic_camera),
                contentDescription = null,
                tint = Color(0xFF00BFA5),
                modifier = Modifier.size(48.dp)
            )
            Spacer(Modifier.height(14.dp))
            Text(
                text = if (deniedBefore) "ScanVL cần quyền Camera để quét tài liệu" else "Đang yêu cầu quyền Camera…",
                color = Color.White,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center
            )
            if (deniedBefore) {
                Spacer(Modifier.height(8.dp))
                Text(
                    text = "Ứng dụng hoạt động 100% offline trên máy, chỉ sử dụng Camera khi bạn mở màn hình quét.",
                    color = Color.White.copy(alpha = 0.7f),
                    style = MaterialTheme.typography.bodySmall,
                    textAlign = TextAlign.Center
                )
                Spacer(Modifier.height(20.dp))
                Button(
                    onClick = onRequestAgain,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00BFA5)),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Cấp quyền Camera", color = Color.White, fontWeight = FontWeight.Bold)
                }
                Spacer(Modifier.height(8.dp))
                OutlinedButton(
                    onClick = onOpenSettings,
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Text("Mở Cài đặt ứng dụng", color = Color.White)
                }
                Spacer(Modifier.height(6.dp))
                TextButton(onClick = onClose) {
                    Text("Về danh sách tài liệu", color = Color.White.copy(alpha = 0.75f))
                }
            }
        }
    }
}

// =========================================================================
// LỚP CÂN BẰNG ĐIỆN THOẠI & AUTO-SNAP CÔ LẬP (KHÔNG RECOMPOSE MÀN HÌNH CHÍNH)
// =========================================================================
@Composable
private fun LevelAndAutoSnapLayer(
    showIndicator: Boolean,
    autoSnapEnabled: Boolean,
    cameraActive: Boolean,
    onAutoSnap: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sensorNeeded = cameraActive && (showIndicator || autoSnapEnabled)
    if (!sensorNeeded) return

    val haptic = LocalHapticFeedback.current
    val levelState by rememberDeviceLevel(enabled = sensorNeeded)

    // Rung phản hồi nhẹ 1 lần khi vừa đạt cân bằng
    var wasBalanced by remember { mutableStateOf(false) }
    LaunchedEffect(levelState.isBalanced) {
        if (levelState.isBalanced && !wasBalanced) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        }
        wasBalanced = levelState.isBalanced
    }

    // Auto-Snap chống chụp lặp vô hạn: yêu cầu máy phải cân bằng + đứng yên ≥ 500ms
    // và sau khi chụp cần có dịch chuyển nhẹ (> 3°) hoặc đợi chuyển trang trước lần chụp tiếp theo
    var armedForNextSnap by remember { mutableStateOf(true) }
    var lastSnapTime by remember { mutableLongStateOf(0L) }

    LaunchedEffect(levelState.tiltAngle, autoSnapEnabled) {
        if (!autoSnapEnabled) {
            armedForNextSnap = true
        } else if (!armedForNextSnap && levelState.tiltAngle > 4.5f) {
            armedForNextSnap = true
        }
    }

    LaunchedEffect(levelState.isBalanced, levelState.isSteady, autoSnapEnabled, armedForNextSnap, cameraActive) {
        if (!autoSnapEnabled || !cameraActive || !armedForNextSnap) return@LaunchedEffect
        if (levelState.isBalanced && levelState.isSteady) {
            delay(500)
            val now = SystemClock.elapsedRealtime()
            if (levelState.isBalanced && levelState.isSteady && now - lastSnapTime >= 2000L) {
                lastSnapTime = now
                armedForNextSnap = false
                onAutoSnap()
            }
        }
    }

    if (showIndicator) {
        CompactLevelIndicator(levelState = levelState, modifier = modifier)
    }
}

/**
 * Chỉ báo cân bằng gộp gọn (1 vị trí duy nhất, sửa chính xác đơn vị dp -> px theo màn hình).
 */
@Composable
private fun CompactLevelIndicator(
    levelState: DeviceLevelState,
    modifier: Modifier = Modifier
) {
    val ringColor = if (levelState.isBalanced) Color(0xFF00E676) else Color.White.copy(alpha = 0.78f)
    val crossColor = if (levelState.isBalanced) Color(0xFF00E676) else Color(0xFF00BFA5)
    val maxOffsetPx = with(LocalDensity.current) { 21.dp.toPx() }

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Box(
            modifier = Modifier.size(64.dp),
            contentAlignment = Alignment.Center
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val radius = size.minDimension / 2f - 2.dp.toPx()
                drawCircle(
                    color = ringColor,
                    radius = radius,
                    style = Stroke(width = 1.8.dp.toPx())
                )
                val crossSize = 8.dp.toPx()
                drawLine(crossColor, Offset(center.x - crossSize, center.y), Offset(center.x + crossSize, center.y), strokeWidth = 1.8.dp.toPx())
                drawLine(crossColor, Offset(center.x, center.y - crossSize), Offset(center.x, center.y + crossSize), strokeWidth = 1.8.dp.toPx())
            }

            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            (levelState.bubbleX * maxOffsetPx).roundToInt(),
                            (levelState.bubbleY * maxOffsetPx).roundToInt()
                        )
                    }
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(if (levelState.isBalanced) Color(0xFF00E676) else Color.White.copy(alpha = 0.9f))
                    .border(
                        width = 1.dp,
                        color = if (levelState.isBalanced) Color.White else Color.Black.copy(alpha = 0.4f),
                        shape = CircleShape
                    )
            )
        }

        Spacer(Modifier.height(4.dp))
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = if (levelState.isBalanced) Color(0xCC00BFA5) else Color.Black.copy(alpha = 0.55f)
        ) {
            Text(
                text = "${levelState.tiltAngle.roundToInt()}°",
                color = Color.White,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
            )
        }
    }
}

// =========================================================================
// VÒNG LẤY NÉT KHI CHẠM (TAP-TO-FOCUS)
// =========================================================================
@Composable
private fun FocusRingOverlay(center: Offset, modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        drawCircle(
            color = Color(0xFF00E676),
            radius = 28.dp.toPx(),
            center = center,
            style = Stroke(width = 2.dp.toPx())
        )
    }
}

// =========================================================================
// TOP CAMERA BAR (TỐI GIẢN: X — Flash | Bộ lọc | Menu)
// =========================================================================
@Composable
private fun TopCameraBar(
    flashMode: CameraFlashMode,
    showMoreMenu: Boolean,
    showLevelIndicator: Boolean,
    showCameraGrid: Boolean,
    isShutterSoundEnabled: Boolean,
    isAutoCropEnabled: Boolean,
    isAutoSnapLevelEnabled: Boolean,
    isAutoRotateEnabled: Boolean,
    showEvSlider: Boolean,
    selectedFilter: DocumentFilter,
    resolutionMode: CameraResolutionMode,
    onClose: () -> Unit,
    onToggleFlash: () -> Unit,
    onCycleResolution: () -> Unit,
    onSelectResolution: (CameraResolutionMode) -> Unit,
    onToggleMoreMenu: () -> Unit,
    onToggleLevel: () -> Unit,
    onToggleCameraGrid: () -> Unit,
    onToggleSound: () -> Unit,
    onToggleAutoCrop: () -> Unit,
    onToggleAutoSnapLevel: () -> Unit,
    onToggleAutoRotate: () -> Unit,
    onToggleEvSlider: () -> Unit,
    onImportImages: () -> Unit,
    onCycleFilter: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color.Black)
            .statusBarsPadding()
            .padding(horizontal = 6.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        IconButton(onClick = onClose) {
            Icon(Icons.Default.Close, contentDescription = "Đóng", tint = Color.White)
        }

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            // Flash (4 chế độ: OFF / ON / AUTO / TORCH)
            IconButton(onClick = onToggleFlash, modifier = Modifier.size(38.dp)) {
                val iconRes = when (flashMode) {
                    CameraFlashMode.OFF -> R.drawable.ic_flash_off
                    CameraFlashMode.ON, CameraFlashMode.TORCH -> R.drawable.ic_flash_on
                    CameraFlashMode.AUTO -> R.drawable.ic_flash_auto
                }
                val tint = when (flashMode) {
                    CameraFlashMode.OFF -> Color.White
                    CameraFlashMode.TORCH -> Color(0xFF00E676)
                    CameraFlashMode.ON, CameraFlashMode.AUTO -> Color(0xFFFFEB3B)
                }
                Icon(
                    painter = painterResource(iconRes),
                    contentDescription = "Flash",
                    tint = tint,
                    modifier = Modifier.size(22.dp)
                )
            }

            // Nút 1 chạm chọn Độ phân giải chụp (HD Nhỏ / FHD Vừa / MAX To Siêu nét)
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (resolutionMode == CameraResolutionMode.ULTRA) Color(0x5500BFA5) else Color(0xFF262626),
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(onClick = onCycleResolution)
            ) {
                Text(
                    text = resolutionMode.badge,
                    color = if (resolutionMode == CameraResolutionMode.ULTRA) Color(0xFF00E676) else Color.White,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                )
            }

            // Nút đổi nhanh Bộ lọc (hiện nhãn nhỏ rõ ràng đang dùng lọc nào)
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (selectedFilter != DocumentFilter.ORIGINAL) Color(0x5500BFA5) else Color(0xFF262626),
                modifier = Modifier
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(onClick = onCycleFilter)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        painter = painterResource(R.drawable.ic_filter_magic),
                        contentDescription = "Bộ lọc",
                        tint = if (selectedFilter != DocumentFilter.ORIGINAL) Color(0xFF00E676) else Color.White,
                        modifier = Modifier.size(15.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(
                        text = selectedFilter.label,
                        color = Color.White,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            // Menu cài đặt gọn
            Box {
                IconButton(onClick = onToggleMoreMenu, modifier = Modifier.size(38.dp)) {
                    Icon(Icons.Default.MoreVert, contentDescription = "Cài đặt máy ảnh", tint = Color.White)
                }
                DropdownMenu(
                    expanded = showMoreMenu,
                    onDismissRequest = onToggleMoreMenu
                ) {
                    CameraResolutionMode.entries.forEach { mode ->
                        DropdownMenuItem(
                            text = {
                                Text(
                                    text = "Phân giải: ${mode.label} (${mode.badge})" + if (resolutionMode == mode) " ✓" else "",
                                    fontWeight = if (resolutionMode == mode) FontWeight.Bold else FontWeight.Normal
                                )
                            },
                            onClick = { onSelectResolution(mode); onToggleMoreMenu() }
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("Nhập ảnh từ Thư viện") },
                        onClick = { onToggleMoreMenu(); onImportImages() }
                    )
                    DropdownMenuItem(
                        text = { Text(if (showEvSlider) "Ẩn thanh bù sáng (EV)" else "Bù sáng (EV)") },
                        onClick = { onToggleEvSlider(); onToggleMoreMenu() }
                    )
                    DropdownMenuItem(
                        text = { Text(if (isShutterSoundEnabled) "Âm thanh chụp: Bật" else "Âm thanh chụp: Im lặng") },
                        onClick = { onToggleSound(); onToggleMoreMenu() }
                    )
                    DropdownMenuItem(
                        text = { Text(if (isAutoCropEnabled) "Tự động cắt viền: Bật" else "Tự động cắt viền: Tắt") },
                        onClick = { onToggleAutoCrop(); onToggleMoreMenu() }
                    )
                    DropdownMenuItem(
                        text = { Text(if (isAutoRotateEnabled) "Tự xoay chiều chữ: Bật" else "Tự xoay chiều chữ: Tắt") },
                        onClick = { onToggleAutoRotate(); onToggleMoreMenu() }
                    )
                    DropdownMenuItem(
                        text = { Text(if (showLevelIndicator) "Cân bằng điện thoại: Bật" else "Cân bằng điện thoại: Tắt") },
                        onClick = { onToggleLevel(); onToggleMoreMenu() }
                    )
                    DropdownMenuItem(
                        text = { Text(if (showCameraGrid) "Lưới căn 3×3: Bật" else "Lưới căn 3×3: Tắt") },
                        onClick = { onToggleCameraGrid(); onToggleMoreMenu() }
                    )
                    DropdownMenuItem(
                        text = { Text(if (isAutoSnapLevelEnabled) "Tự chụp khi ổn định: Bật" else "Tự chụp khi ổn định: Tắt") },
                        onClick = { onToggleAutoSnapLevel(); onToggleMoreMenu() }
                    )
                }
            }
        }
    }
}

// =========================================================================
// THANH GỬI NHANH 1 CHẠM CHO CHẾ ĐỘ CHỤP ĐƠN (2 CHẠM: CHỤP -> GỬI)
// =========================================================================
@Composable
private fun QuickSendSheet(
    photo: CapturedPhoto,
    onSendPdf: () -> Unit,
    onSendImages: () -> Unit,
    onContinueScan: () -> Unit,
    onEdit: () -> Unit,
    onRetake: () -> Unit
) {
    val context = LocalContext.current
    val cacheKey = "q_${photo.id}_${photo.revision}"
    val thumbReq = remember(photo.file.absolutePath, cacheKey) {
        ImageRequest.Builder(context)
            .data(photo.file)
            .memoryCacheKey(cacheKey)
            .diskCacheKey(cacheKey)
            .crossfade(false)
            .build()
    }

    Surface(
        color = Color(0xFF1E1E1E),
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp),
        shadowElevation = 16.dp,
        modifier = Modifier
            .fillMaxWidth()
            .navigationBarsPadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Box(
                modifier = Modifier
                    .size(width = 38.dp, height = 4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color.White.copy(alpha = 0.3f))
            )

            Spacer(Modifier.height(12.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Box(
                    modifier = Modifier
                        .size(width = 50.dp, height = 66.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color.Black)
                        .clickable(onClick = onEdit)
                ) {
                    AsyncImage(
                        model = thumbReq,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer { rotationZ = photo.rotation.toFloat() }
                    )
                }

                Spacer(Modifier.width(14.dp))

                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (photo.isProcessing) "Đang căn viền & lọc ảnh…" else "Đã quét 1 trang",
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "Bộ lọc: ${photo.filter.label} · 1 chạm gửi ngay",
                        color = Color(0xFF00BFA5),
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }

            Spacer(Modifier.height(14.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onSendPdf,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00BFA5)),
                    shape = RoundedCornerShape(14.dp),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                ) {
                    Icon(painter = painterResource(R.drawable.ic_pdf), contentDescription = null, tint = Color.White, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Gửi PDF", fontWeight = FontWeight.Bold, color = Color.White)
                }

                FilledTonalButton(
                    onClick = onSendImages,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = Color(0xFF333333),
                        contentColor = Color.White
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(48.dp)
                ) {
                    Icon(painter = painterResource(R.drawable.ic_image), contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Gửi Ảnh", fontWeight = FontWeight.Bold)
                }
            }

            Spacer(Modifier.height(10.dp))

            // Nút Quét tiếp nổi bật (cho phép nối thêm trang 2, 3, 4... vào cùng tài liệu ngay lập tức!)
            OutlinedButton(
                onClick = onContinueScan,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(44.dp)
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_add_photo),
                    contentDescription = null,
                    tint = Color(0xFF00E676),
                    modifier = Modifier.size(18.dp)
                )
                Spacer(Modifier.width(6.dp))
                Text("Quét tiếp trang sau", color = Color(0xFF00E676), fontWeight = FontWeight.Bold)
            }

            Spacer(Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                TextButton(onClick = onRetake) {
                    Icon(Icons.Default.Refresh, contentDescription = null, tint = Color(0xFFFF5252), modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Chụp lại", color = Color(0xFFFF5252))
                }

                TextButton(onClick = onEdit) {
                    Icon(painter = painterResource(R.drawable.ic_crop), contentDescription = null, tint = Color(0xFF00BFA5), modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Chỉnh sửa / Cắt", color = Color(0xFF00BFA5))
                }
            }
        }
    }
}

// =========================================================================
// BOTTOM CONTROLS BAR: VỊ TRÍ NÚT CHỤP CỐ ĐỊNH 100% — KHÔNG NHẢY LAYOUT
// Trái: Thumbnail + Badge đỏ + "Sửa đổi" | Giữa: Nút Chụp | Phải: Nút "Hoàn thành"
// =========================================================================
@Composable
private fun BottomControlsBar(
    scanTab: CameraScanTab,
    capturedCount: Int,
    latestPhoto: CapturedPhoto?,
    isShooting: Boolean,
    shutterScale: Float,
    showImportWhenEmpty: Boolean,
    isRetakeMode: Boolean,
    onSelectTab: (CameraScanTab) -> Unit,
    onShutterClick: () -> Unit,
    onImportImages: () -> Unit,
    onOpenReview: () -> Unit,
    onFinish: () -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color.Black)
            .navigationBarsPadding()
            .padding(top = 8.dp, bottom = 14.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // 4 chế độ quét cốt lõi: [Đơn] | [Liên tục] | [CCCD/Thẻ] | [Sách 2 trang]
        if (!isRetakeMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp)
                    .padding(bottom = 12.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                CameraScanTab.entries.forEach { tab ->
                    CameraTabItem(
                        title = tab.label,
                        isSelected = scanTab == tab,
                        onClick = { onSelectTab(tab) }
                    )
                }
            }
        }

        // Hàng nút chính chiều cao CỐ ĐỊNH -> Nút Chụp không bao giờ dịch chuyển khi chụp trang 1, 2, 3...
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(84.dp)
                .padding(horizontal = 20.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            // CỤM BÊN TRÁI: Thumbnail ảnh vừa chụp + "Sửa đổi" HOẶC nút "Nhập ảnh" khi chưa chụp trang nào
            Box(
                modifier = Modifier.width(96.dp),
                contentAlignment = Alignment.CenterStart
            ) {
                if (capturedCount > 0 && latestPhoto != null) {
                    val cacheKey = "b_${latestPhoto.id}_${latestPhoto.revision}"
                    val thumbReq = remember(latestPhoto.file.absolutePath, cacheKey) {
                        ImageRequest.Builder(context)
                            .data(latestPhoto.file)
                            .memoryCacheKey(cacheKey)
                            .diskCacheKey(cacheKey)
                            .crossfade(false)
                            .build()
                    }
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier.clickable(onClick = onOpenReview)
                    ) {
                        Box(modifier = Modifier.size(48.dp)) {
                            Box(
                                modifier = Modifier
                                    .size(44.dp)
                                    .align(Alignment.BottomStart)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color.DarkGray)
                            ) {
                                AsyncImage(
                                    model = thumbReq,
                                    contentDescription = "Xem ảnh vừa chụp",
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .graphicsLayer { rotationZ = latestPhoto.rotation.toFloat() }
                                )
                            }
                            Surface(
                                shape = CircleShape,
                                color = Color(0xFFFF5252),
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .size(20.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Text(
                                        text = "$capturedCount",
                                        color = Color.White,
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold
                                    )
                                }
                            }
                        }

                        Spacer(Modifier.height(3.dp))
                        Surface(
                            shape = RoundedCornerShape(4.dp),
                            color = Color(0xFF00BFA5)
                        ) {
                            Text(
                                text = "Sửa đổi",
                                color = Color.White,
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp)
                            )
                        }
                    }
                } else if (showImportWhenEmpty) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(onClick = onImportImages)
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = Color.White.copy(alpha = 0.16f),
                            modifier = Modifier.size(44.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    painter = painterResource(R.drawable.ic_image),
                                    contentDescription = "Nhập ảnh",
                                    tint = Color.White,
                                    modifier = Modifier.size(22.dp)
                                )
                            }
                        }
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = "Nhập ảnh",
                            color = Color.White.copy(alpha = 0.9f),
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
            }

            // NÚT CHỤP CHÍNH Ở GIỮA (CỐ ĐỊNH TUYỆT ĐỐI)
            Box(
                modifier = Modifier
                    .size(78.dp)
                    .scale(shutterScale)
                    .clip(CircleShape)
                    .border(width = 4.dp, color = Color(0xFF00BFA5), shape = CircleShape)
                    .clickable(enabled = !isShooting, onClick = onShutterClick),
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(60.dp)
                        .clip(CircleShape)
                        .background(Color.White)
                )
            }

            // CỤM BÊN PHẢI: Nút "Hoàn thành" màu ngọc lam (dễ chạm 1 tay bằng ngón cái phải)
            Box(
                modifier = Modifier.width(96.dp),
                contentAlignment = Alignment.CenterEnd
            ) {
                if (capturedCount > 0) {
                    Button(
                        onClick = onFinish,
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00BFA5)),
                        shape = RoundedCornerShape(10.dp),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 10.dp)
                    ) {
                        Text(
                            text = "Xong ($capturedCount)",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            maxLines = 1
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CameraTabItem(
    title: String,
    isSelected: Boolean,
    onClick: () -> Unit
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier.clickable(onClick = onClick)
    ) {
        Text(
            text = title,
            color = if (isSelected) Color(0xFF00E676) else Color.White.copy(alpha = 0.72f),
            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
            fontSize = 13.sp,
            maxLines = 1
        )
        if (isSelected) {
            Box(
                modifier = Modifier
                    .padding(top = 4.dp)
                    .width(22.dp)
                    .height(2.5.dp)
                    .background(Color(0xFF00E676), RoundedCornerShape(2.dp))
            )
        }
    }
}

// =========================================================================
// HELPER: Chụp ảnh bằng CameraX ImageCapture và lưu vào thư mục cache thống nhất
// =========================================================================
private fun takePhoto(
    context: Context,
    sessionDir: File,
    imageCapture: ImageCapture,
    onSuccess: (File) -> Unit,
    onError: (Exception) -> Unit
) {
    val timeStamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
    val photoFile = File(sessionDir, "SCAN_${timeStamp}.jpg")
    val outputOptions = ImageCapture.OutputFileOptions.Builder(photoFile).build()

    imageCapture.takePicture(
        outputOptions,
        ContextCompat.getMainExecutor(context),
        object : ImageCapture.OnImageSavedCallback {
            override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                onSuccess(photoFile)
            }

            override fun onError(exception: ImageCaptureException) {
                onError(exception)
            }
        }
    )
}

// =========================================================================
// KHUNG VIỀN NHẬN DIỆN TÀI LIỆU THỜI GIAN THỰC (TỈ LỆ ĐỘNG 1:1)
// =========================================================================
@Composable
private fun LiveDocumentFrameOverlay(
    cornersNorm: DocumentCornersNorm?,
    modifier: Modifier = Modifier
) {
    val target = cornersNorm ?: remember { DocumentCornersNorm.notDetected() }
    val isDetected = target.isDetected

    val tlX by animateFloatAsState(target.topLeft.x, tween(80), label = "tlX")
    val tlY by animateFloatAsState(target.topLeft.y, tween(80), label = "tlY")
    val trX by animateFloatAsState(target.topRight.x, tween(80), label = "trX")
    val trY by animateFloatAsState(target.topRight.y, tween(80), label = "trY")
    val brX by animateFloatAsState(target.bottomRight.x, tween(80), label = "brX")
    val brY by animateFloatAsState(target.bottomRight.y, tween(80), label = "brY")
    val blX by animateFloatAsState(target.bottomLeft.x, tween(80), label = "blX")
    val blY by animateFloatAsState(target.bottomLeft.y, tween(80), label = "blY")

    val frameColor = Color(0xFF00BFA5)
    val cornerColor = if (isDetected) Color(0xFF00E676) else Color.White.copy(alpha = 0.55f)
    val fillColor = Color(0x2600BFA5)

    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas

        // Tính tọa độ chuẩn FIT_CENTER (hiển thị trọn 100% khung cảm biến 4:3 — khớp tuyệt đối với PreviewView.ScaleType.FIT_CENTER)
        val camW = target.frameWidth.toFloat().coerceAtLeast(1f)
        val camH = target.frameHeight.toFloat().coerceAtLeast(1f)
        val vp = CameraLensHelper.computeFitCenterViewport(w, h, camW, camH)

        fun mapPoint(nx: Float, ny: Float): Offset = Offset(nx * vp.width + vp.left, ny * vp.height + vp.top)

        val p1 = mapPoint(tlX, tlY)
        val p2 = mapPoint(trX, trY)
        val p3 = mapPoint(brX, brY)
        val p4 = mapPoint(blX, blY)

        // Chỉ vẽ khung kín + tô mờ khi THỰC SỰ nhận diện được tài liệu (không vẽ khung giả gây rối)
        if (isDetected) {
            val path = Path().apply {
                moveTo(p1.x, p1.y)
                lineTo(p2.x, p2.y)
                lineTo(p3.x, p3.y)
                lineTo(p4.x, p4.y)
                close()
            }
            drawPath(path, color = fillColor)
            drawPath(path = path, color = frameColor, style = Stroke(width = 2.6.dp.toPx()))
        }

        // 4 góc ngắm định vị
        val bracketLen = if (isDetected) 24.dp.toPx() else 18.dp.toPx()
        val bracketWidth = if (isDetected) 4.dp.toPx() else 2.5.dp.toPx()
        val cap = StrokeCap.Round

        drawLine(cornerColor, p1, Offset(p1.x + bracketLen, p1.y), strokeWidth = bracketWidth, cap = cap)
        drawLine(cornerColor, p1, Offset(p1.x, p1.y + bracketLen), strokeWidth = bracketWidth, cap = cap)

        drawLine(cornerColor, p2, Offset(p2.x - bracketLen, p2.y), strokeWidth = bracketWidth, cap = cap)
        drawLine(cornerColor, p2, Offset(p2.x, p2.y + bracketLen), strokeWidth = bracketWidth, cap = cap)

        drawLine(cornerColor, p3, Offset(p3.x - bracketLen, p3.y), strokeWidth = bracketWidth, cap = cap)
        drawLine(cornerColor, p3, Offset(p3.x, p3.y - bracketLen), strokeWidth = bracketWidth, cap = cap)

        drawLine(cornerColor, p4, Offset(p4.x + bracketLen, p4.y), strokeWidth = bracketWidth, cap = cap)
        drawLine(cornerColor, p4, Offset(p4.x, p4.y - bracketLen), strokeWidth = bracketWidth, cap = cap)
    }
}

// =========================================================================
// LƯỚI CĂN 3×3 (CAMERA GRID)
// =========================================================================
@Composable
private fun CameraGridOverlay(modifier: Modifier = Modifier) {
    Canvas(modifier = modifier) {
        val vp = CameraLensHelper.computeFitCenterViewport(size.width, size.height, 3f, 4f)
        val color = Color.White.copy(alpha = 0.34f)
        val stroke = 1.dp.toPx()
        for (i in 1..2) {
            val x = vp.left + vp.width * i / 3f
            drawLine(color, Offset(x, vp.top), Offset(x, vp.top + vp.height), strokeWidth = stroke)
            val y = vp.top + vp.height * i / 3f
            drawLine(color, Offset(vp.left, y), Offset(vp.left + vp.width, y), strokeWidth = stroke)
        }
    }
}

// =========================================================================
// KHUNG NGẮM CCCD / THẺ 2 MẶT (TỈ LỆ CHUẨN ISO ID-1 85.6 × 54 mm = 1.585:1)
// =========================================================================
@Composable
private fun IdCardGuideOverlay(
    hasFrontShot: Boolean,
    onClearFront: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(modifier = modifier) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val cardW = size.width * 0.84f
            val cardH = (cardW / 1.585f).coerceAtMost(size.height * 0.42f)
            val left = (size.width - cardW) / 2f
            val top = (size.height - cardH) / 2f - 28.dp.toPx()
            val radius = CornerRadius(14.dp.toPx(), 14.dp.toPx())

            drawRoundRect(
                color = Color(0x2200E676),
                topLeft = Offset(left, top),
                size = ComposeSize(cardW, cardH),
                cornerRadius = radius
            )
            drawRoundRect(
                color = if (hasFrontShot) Color(0xFFFFD54F) else Color(0xFF00E676),
                topLeft = Offset(left, top),
                size = ComposeSize(cardW, cardH),
                cornerRadius = radius,
                style = Stroke(width = 2.6.dp.toPx())
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .align(Alignment.Center)
                .padding(top = 240.dp, start = 20.dp, end = 20.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(18.dp),
                color = if (hasFrontShot) Color(0xDDFFB300) else Color(0xCC00897B)
            ) {
                Text(
                    text = if (hasFrontShot) {
                        "Bước 2/2: Lật MẶT SAU CCCD/Thẻ vào khung"
                    } else {
                        "Bước 1/2: Đặt MẶT TRƯỚC CCCD/Thẻ vào khung"
                    },
                    color = if (hasFrontShot) Color.Black else Color.White,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp)
                )
            }
            if (hasFrontShot) {
                Spacer(Modifier.height(8.dp))
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = Color.Black.copy(alpha = 0.65f),
                    modifier = Modifier
                        .clip(RoundedCornerShape(14.dp))
                        .clickable(onClick = onClearFront)
                ) {
                    Text(
                        text = "Chụp lại Mặt trước",
                        color = Color(0xFFFF8A80),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}

// =========================================================================
// VẠCH CĂN GÁY SÁCH 2 TRANG (BOOK MODE — 1 CHỤP TÁCH 2 TRANG PHẲNG)
// Tự khớp trục tách với BookPageSplitter: dọc -> chia Trên/Dưới (tận dụng 100% độ phân giải); ngang -> chia Trái/Phải.
// =========================================================================
@Composable
private fun BookSpineOverlay(modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier = modifier) {
        val splitHoriz = maxHeight >= maxWidth
        Canvas(modifier = Modifier.fillMaxSize()) {
            val dash = PathEffect.dashPathEffect(floatArrayOf(18f, 12f), 0f)
            if (splitHoriz) {
                val padX = size.width * 0.06f
                val topY = size.height * 0.14f
                val botY = size.height * 0.72f
                val midY = (topY + botY) * 0.5f
                drawLine(
                    color = Color(0xFF00E676),
                    start = Offset(padX, midY),
                    end = Offset(size.width - padX, midY),
                    strokeWidth = 2.4.dp.toPx(),
                    pathEffect = dash
                )
                drawRect(
                    color = Color.White.copy(alpha = 0.42f),
                    topLeft = Offset(padX, topY),
                    size = ComposeSize(size.width - padX * 2f, botY - topY),
                    style = Stroke(width = 1.4.dp.toPx())
                )
            } else {
                val padX = size.width * 0.06f
                val topY = size.height * 0.12f
                val botY = size.height * 0.74f
                val midX = size.width * 0.5f
                drawLine(
                    color = Color(0xFF00E676),
                    start = Offset(midX, topY),
                    end = Offset(midX, botY),
                    strokeWidth = 2.4.dp.toPx(),
                    pathEffect = dash
                )
                drawRect(
                    color = Color.White.copy(alpha = 0.42f),
                    topLeft = Offset(padX, topY),
                    size = ComposeSize(size.width - padX * 2f, botY - topY),
                    style = Stroke(width = 1.4.dp.toPx())
                )
            }
        }

        if (splitHoriz) {
            Column(
                modifier = Modifier
                    .align(Alignment.Center)
                    .padding(bottom = 52.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(120.dp)
            ) {
                Surface(shape = RoundedCornerShape(10.dp), color = Color.Black.copy(alpha = 0.48f)) {
                    Text(
                        text = "Trang 1 (Trên)",
                        color = Color.White.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                    )
                }
                Surface(shape = RoundedCornerShape(10.dp), color = Color.Black.copy(alpha = 0.48f)) {
                    Text(
                        text = "Trang 2 (Dưới)",
                        color = Color.White.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .align(Alignment.Center)
                    .padding(horizontal = 36.dp),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Surface(shape = RoundedCornerShape(10.dp), color = Color.Black.copy(alpha = 0.48f)) {
                    Text(
                        text = "Trang Trái",
                        color = Color.White.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                    )
                }
                Surface(shape = RoundedCornerShape(10.dp), color = Color.Black.copy(alpha = 0.48f)) {
                    Text(
                        text = "Trang Phải",
                        color = Color.White.copy(alpha = 0.9f),
                        fontSize = 11.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 3.dp)
                    )
                }
            }
        }

        Surface(
            shape = RoundedCornerShape(16.dp),
            color = Color.Black.copy(alpha = 0.68f),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 52.dp, start = 20.dp, end = 20.dp)
        ) {
            Text(
                text = "Căn gáy sách vào vạch đứt · 1 lần chụp tách 2 trang phẳng",
                color = Color(0xFF00E676),
                fontSize = 11.sp,
                fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center,
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
            )
        }
    }
}

// =========================================================================
// THANH CHỌN ỐNG KÍNH / GÓC SIÊU RỘNG 1 CHẠM (0.6× | 1× | 2×)
// =========================================================================
@Composable
private fun CameraLensPillBar(
    options: List<CameraLensOption>,
    activePhysicalCameraId: String?,
    currentZoomRatio: Float,
    onSelectLens: (CameraLensOption) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        shape = RoundedCornerShape(22.dp),
        color = Color.Black.copy(alpha = 0.65f),
        modifier = modifier
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            options.forEach { opt ->
                val isSelected = if (opt.physicalCameraId != null) {
                    activePhysicalCameraId == opt.physicalCameraId
                } else {
                    activePhysicalCameraId == null && kotlin.math.abs(currentZoomRatio - opt.zoomRatio) < 0.16f
                }
                val displayText = if (isSelected && opt.physicalCameraId == null && kotlin.math.abs(currentZoomRatio - opt.zoomRatio) >= 0.08f) {
                    CameraLensHelper.formatZoomLabel(currentZoomRatio)
                } else {
                    opt.label
                }
                Surface(
                    shape = CircleShape,
                    color = if (isSelected) Color(0xFF00BFA5) else Color.Transparent,
                    modifier = Modifier
                        .clip(CircleShape)
                        .clickable { onSelectLens(opt) }
                ) {
                    Text(
                        text = displayText,
                        color = if (isSelected) Color.White else Color.White.copy(alpha = 0.85f),
                        fontSize = 11.sp,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp)
                    )
                }
            }
        }
    }
}
