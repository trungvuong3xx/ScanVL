package com.scanvl.app.camera

import android.content.Context
import androidx.camera.lifecycle.ProcessCameraProvider
import com.google.common.util.concurrent.ListenableFuture

/**
 * Nạp trước ProcessCameraProvider ngay đầu MainActivity.onCreate() để Camera2 HAL
 * khởi tạo song song với khung hình Compose đầu tiên, rút ngắn thời gian camera sẵn sàng.
 */
object CameraWarmup {
    @Volatile
    private var cachedFuture: ListenableFuture<ProcessCameraProvider>? = null

    fun preload(context: Context): ListenableFuture<ProcessCameraProvider> {
        val existing = cachedFuture
        if (existing != null && !existing.isCancelled) {
            return existing
        }
        return synchronized(this) {
            cachedFuture?.takeIf { !it.isCancelled }
                ?: ProcessCameraProvider.getInstance(context.applicationContext).also {
                    cachedFuture = it
                }
        }
    }
}
