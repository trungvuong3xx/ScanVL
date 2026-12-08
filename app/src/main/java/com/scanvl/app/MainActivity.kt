package com.scanvl.app

import android.content.ClipData
import android.content.Intent
import android.graphics.Color as AndroidColor
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.FileProvider
import com.scanvl.app.camera.CameraWarmup
import com.scanvl.app.ui.ScanVLApp
import com.scanvl.app.util.PerfMetrics
import java.io.File

class MainActivity : ComponentActivity() {

    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        PerfMetrics.markAppCreate()
        // Khởi tạo Camera2 HAL song song với Compose ngay từ những mili-giây đầu tiên
        CameraWarmup.preload(applicationContext)

        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT)
        )
        super.onCreate(savedInstanceState)

        setContent {
            SideEffect { PerfMetrics.markFirstCompose() }
            val dark = isSystemInDarkTheme()
            val colors = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S ->
                    if (dark) dynamicDarkColorScheme(LocalContext.current) else dynamicLightColorScheme(LocalContext.current)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = colors) {
                ScanVLApp(
                    vm = vm,
                    onSendPdf = { docId, pdfOptions ->
                        vm.exportPdf(docId, pdfOptions) { file -> shareFiles(listOf(file), "application/pdf") }
                    },
                    onSendImages = { docId -> vm.exportImages(docId) { files -> shareFiles(files, "image/jpeg") } },
                    onSendLongImage = { docId -> vm.exportLongImage(docId) { file -> shareFiles(listOf(file), "image/jpeg") } },
                    onShareText = { text -> sharePlainText(text) }
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        // Lưu dữ liệu đang chờ ở luồng IO, không chặn Main Thread khi thoát app
        vm.flushPendingSave()
    }

    // ------------------------------------------------------------------
    // Gửi file (Zalo, Gmail, Drive, Messenger…) qua FileProvider
    // ------------------------------------------------------------------
    private fun shareFiles(files: List<File>, mimeType: String) {
        if (files.isEmpty()) return
        try {
            val authority = "$packageName.fileprovider"
            val uris = files.map { FileProvider.getUriForFile(this, authority, it) }

            val intent = if (uris.size == 1) {
                Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
            } else {
                Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            }
            intent.type = mimeType
            // ClipData bắt buộc để cấp quyền đọc cho TẤT CẢ file khi gửi nhiều ảnh
            intent.clipData = ClipData.newRawUri(null, uris[0]).apply {
                uris.drop(1).forEach { addItem(ClipData.Item(it)) }
            }
            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)

            startActivity(Intent.createChooser(intent, null))
        } catch (e: Exception) {
            Toast.makeText(this, "Không gửi được: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun sharePlainText(text: String) {
        if (text.isBlank()) return
        try {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, text)
            }
            startActivity(Intent.createChooser(intent, "Chia sẻ văn bản OCR"))
        } catch (e: Exception) {
            Toast.makeText(this, "Không chia sẻ được: ${e.localizedMessage}", Toast.LENGTH_SHORT).show()
        }
    }
}
