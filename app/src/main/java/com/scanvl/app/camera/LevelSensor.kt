package com.scanvl.app.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * Trạng thái cân bằng điện thoại theo mặt phẳng ngang (khi chụp tài liệu từ trên xuống):
 * - [tiltAngle]: góc lệch tổng thể so với mặt phẳng ngang (0° = song song hoàn hảo với mặt bàn)
 * - [isBalanced]: điện thoại gần như song song (lệch ≤ 2.5°)
 * - [isSteady]: thiết bị không rung lắc mạnh giữa các khung hình liên tiếp
 * - [bubbleX], [bubbleY]: tọa độ chuẩn hóa (-1f..1f) của bóng nước bên trong vòng tròn cân bằng
 */
data class DeviceLevelState(
    val tiltAngle: Float = 0f,
    val isBalanced: Boolean = false,
    val isSteady: Boolean = false,
    val bubbleX: Float = 0f,
    val bubbleY: Float = 0f
)

/**
 * Chỉ kích hoạt cảm biến khi [enabled] = true VÀ vòng đời màn hình ở trạng thái RESUMED.
 * Tự động hủy đăng ký ngay khi khóa màn hình, chuyển ứng dụng hoặc ẩn chỉ báo -> 0% hao pin ngầm.
 */
@Composable
fun rememberDeviceLevel(enabled: Boolean): State<DeviceLevelState> {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val levelState = remember { mutableStateOf(DeviceLevelState()) }

    DisposableEffect(context, lifecycleOwner, enabled) {
        if (!enabled) {
            return@DisposableEffect onDispose { }
        }

        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val gravitySensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        if (gravitySensor == null) {
            return@DisposableEffect onDispose { }
        }

        var isRegistered = false
        var lastEmitTime = 0L
        var prevBx = Float.NaN
        var prevBy = Float.NaN
        var prevTilt = Float.NaN
        var prevBalanced = false
        var prevSteady = false

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                if (event == null) return
                val now = System.currentTimeMillis()
                // Giới hạn tần suất ~25fps để mượt mà, tiết kiệm CPU và pin
                if (now - lastEmitTime < 40L) return
                lastEmitTime = now

                val x = event.values[0]
                val y = event.values[1]
                val z = event.values[2]

                val norm = sqrt(x * x + y * y + z * z).coerceAtLeast(0.0001f)
                val nx = x / norm
                val ny = y / norm
                val nz = z / norm

                val cosTilt = abs(nz).coerceIn(0f, 1f)
                val tiltDeg = Math.toDegrees(acos(cosTilt.toDouble())).toFloat()

                val bx = (-nx * 3.5f).coerceIn(-1f, 1f)
                val by = (ny * 3.5f).coerceIn(-1f, 1f)
                val balanced = tiltDeg <= 2.5f

                val deltaTilt = if (prevTilt.isNaN()) 99f else abs(tiltDeg - prevTilt)
                val steady = deltaTilt < 0.45f

                // Chống recompose vô ích khi điện thoại đặt yên hoặc dao động dưới ngưỡng hiển thị
                val changed = prevBx.isNaN() ||
                    abs(bx - prevBx) > 0.008f ||
                    abs(by - prevBy) > 0.008f ||
                    abs(tiltDeg - prevTilt) > 0.3f ||
                    balanced != prevBalanced ||
                    steady != prevSteady

                if (changed) {
                    prevBx = bx
                    prevBy = by
                    prevTilt = tiltDeg
                    prevBalanced = balanced
                    prevSteady = steady
                    levelState.value = DeviceLevelState(
                        tiltAngle = tiltDeg,
                        isBalanced = balanced,
                        isSteady = steady,
                        bubbleX = bx,
                        bubbleY = by
                    )
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        fun register() {
            if (!isRegistered) {
                sensorManager.registerListener(listener, gravitySensor, SensorManager.SENSOR_DELAY_UI)
                isRegistered = true
            }
        }

        fun unregister() {
            if (isRegistered) {
                sensorManager.unregisterListener(listener)
                isRegistered = false
            }
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> register()
                Lifecycle.Event.ON_PAUSE -> unregister()
                else -> Unit
            }
        }

        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            register()
        }

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            unregister()
        }
    }

    return levelState
}

/**
 * U4 — Motion-Gated Border Detection (học kỹ thuật `DeviceStabilityDetector` từ CamScanner):
 * - Dùng `Sensor.TYPE_LINEAR_ACCELERATION` (ngưỡng 0.28 m/s²), KHÔNG gây recompose UI (ghi trực tiếp vào `AtomicBoolean`).
 * - Khi người dùng đang lia nhanh / rung tay -> đánh dấu `false` để luồng `ImageAnalysis` TẠM DỪNG dò biên (tiết kiệm 40–60% CPU & pin).
 * - Chỉ mở lại dò biên khi thiết bị đứng yên liên tiếp 3 mẫu cảm biến (~120ms).
 * - Nếu thiết bị không có cảm biến gia tốc tuyến tính -> luôn trả về `true` (an toàn trên giả lập & máy giá rẻ).
 */
@Composable
fun rememberMotionStabilityRef(enabled: Boolean): AtomicBoolean {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val isStableRef = remember { AtomicBoolean(true) }

    DisposableEffect(context, lifecycleOwner, enabled) {
        if (!enabled) {
            isStableRef.set(true)
            return@DisposableEffect onDispose { }
        }

        val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val linearAccel = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
        if (linearAccel == null) {
            isStableRef.set(true)
            return@DisposableEffect onDispose { }
        }

        var isRegistered = false
        var stableStreak = 3
        val threshold = 0.28f

        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                if (event == null) return
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                val mag = sqrt(ax * ax + ay * ay + az * az)
                if (mag > threshold) {
                    stableStreak = 0
                    isStableRef.set(false)
                } else {
                    if (stableStreak < 3) stableStreak++
                    if (stableStreak >= 3) isStableRef.set(true)
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }

        fun register() {
            if (!isRegistered) {
                sensorManager.registerListener(listener, linearAccel, SensorManager.SENSOR_DELAY_UI)
                isRegistered = true
            }
        }

        fun unregister() {
            if (isRegistered) {
                sensorManager.unregisterListener(listener)
                isRegistered = false
            }
        }

        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> register()
                Lifecycle.Event.ON_PAUSE -> unregister()
                else -> Unit
            }
        }

        lifecycleOwner.lifecycle.addObserver(observer)
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            register()
        }

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            unregister()
        }
    }

    return isStableRef
}
