package com.scanvl.app.data

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.SystemClock
import androidx.core.util.AtomicFile
import com.scanvl.app.camera.DocumentCornersNorm
import com.scanvl.app.camera.NormPoint
import com.scanvl.app.pdf.FastPdfWriter
import com.scanvl.app.pdf.JpegInfo
import com.scanvl.app.util.PerfMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Lưu trữ tài liệu 100% offline trong bộ nhớ riêng của app (Scoped Storage, không cần quyền bộ nhớ):
 *   files/docs/<docId>/<pageId>.jpg       ảnh thành phẩm từng trang
 *   files/docs/<docId>/raw_<pageId>.jpg   bản gốc (≤ 2560px) cho phép chỉnh lại 4 góc / đổi bộ lọc sau khi lưu
 *   files/docs_index.json                 danh sách tài liệu (ghi nguyên tử, không hỏng khi tắt đột ngột)
 *   cache/scan_session/                   ảnh tạm trong phiên camera & import
 *   cache/share/<thời gian>/              file PDF / ảnh tạm để gửi
 */
class DocumentStore(context: Context) {

    private val appContext = context.applicationContext
    private val docsRoot = File(appContext.filesDir, "docs")
    private val shareRoot = File(appContext.cacheDir, "share")
    private val sessionRoot = File(appContext.cacheDir, SESSION_CACHE_DIR)
    private val indexFile = AtomicFile(File(appContext.filesDir, "docs_index.json"))
    private val prefs = appContext.getSharedPreferences("scanvl_prefs", Context.MODE_PRIVATE)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val imageDispatcher = Dispatchers.Default.limitedParallelism(
        Runtime.getRuntime().availableProcessors().coerceIn(2, 3)
    )

    fun pageFile(docId: String, page: ScanPage): File = File(File(docsRoot, docId), page.fileName)

    fun rawPageFile(docId: String, page: ScanPage): File {
        val rawName = page.rawFileName
        if (!rawName.isNullOrBlank()) {
            val f = File(File(docsRoot, docId), rawName)
            if (f.exists()) return f
        }
        return pageFile(docId, page)
    }

    fun trimmedCacheFile(docId: String, pageId: String): File =
        File(sessionCacheDir(), "trim_${docId}_${pageId}.jpg")

    fun sessionCacheDir(): File = sessionRoot.apply { if (!exists()) mkdirs() }

    // ---------------------------------------------------------------------
    // Tùy chọn người dùng
    // ---------------------------------------------------------------------
    var autoLaunchCamera: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CAMERA, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CAMERA, value).apply()

    var isShutterSoundEnabled: Boolean
        get() = prefs.getBoolean(KEY_SHUTTER_SOUND, false)
        set(value) = prefs.edit().putBoolean(KEY_SHUTTER_SOUND, value).apply()

    var isAutoCropEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_CROP, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_CROP, value).apply()

    var isAutoSnapLevelEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_SNAP_LEVEL, false)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_SNAP_LEVEL, value).apply()

    var showLevelIndicator: Boolean
        get() = prefs.getBoolean(KEY_SHOW_LEVEL, true)
        set(value) = prefs.edit().putBoolean(KEY_SHOW_LEVEL, value).apply()

    var isAutoRotateEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_ROTATE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_ROTATE, value).apply()

    var defaultFilter: DocumentFilter
        get() = DocumentFilter.fromStoredName(prefs.getString(KEY_DEFAULT_FILTER, null))
        set(value) = prefs.edit().putString(KEY_DEFAULT_FILTER, value.name).apply()

    var exportQuality: ExportQuality
        get() = prefs.getString(KEY_QUALITY, null)?.let { name ->
            ExportQuality.entries.firstOrNull { it.name == name }
        } ?: ExportQuality.BALANCED
        set(value) = prefs.edit().putString(KEY_QUALITY, value.name).apply()

    var pdfPageSize: PdfPageSize
        get() = prefs.getString(KEY_PDF_PAGE_SIZE, null)?.let { name ->
            PdfPageSize.entries.firstOrNull { it.name == name }
        } ?: PdfPageSize.A4
        set(value) = prefs.edit().putString(KEY_PDF_PAGE_SIZE, value.name).apply()

    var pdfAddMargin: Boolean
        get() = prefs.getBoolean(KEY_PDF_MARGIN, false)
        set(value) = prefs.edit().putBoolean(KEY_PDF_MARGIN, value).apply()

    // ---------------------------------------------------------------------
    // Index (JSON thuần, tương thích ngược 100% với bản cũ)
    // ---------------------------------------------------------------------
    suspend fun load(): List<ScanDoc> = withContext(Dispatchers.IO) {
        try {
            if (!indexFile.baseFile.exists()) return@withContext emptyList()
            val now = System.currentTimeMillis()
            val array = JSONArray(String(indexFile.readFully(), Charsets.UTF_8))
            val loaded = ArrayList<ScanDoc>(array.length())
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val deletedAt = o.optLong("deletedAt", 0L).takeIf { it > 0L }
                if (deletedAt != null && now - deletedAt > TRASH_RETENTION_MS) continue
                val pagesJson = o.getJSONArray("pages")
                loaded.add(
                    ScanDoc(
                        id = o.getString("id"),
                        title = o.getString("title"),
                        createdAt = o.getLong("createdAt"),
                        pages = List(pagesJson.length()) { j ->
                            val p = pagesJson.getJSONObject(j)
                            val cArr = p.optJSONArray("corners")
                            val corners = if (cArr != null && cArr.length() == 8) {
                                DocumentCornersNorm(
                                    topLeft = NormPoint(cArr.getDouble(0).toFloat(), cArr.getDouble(1).toFloat()),
                                    topRight = NormPoint(cArr.getDouble(2).toFloat(), cArr.getDouble(3).toFloat()),
                                    bottomRight = NormPoint(cArr.getDouble(4).toFloat(), cArr.getDouble(5).toFloat()),
                                    bottomLeft = NormPoint(cArr.getDouble(6).toFloat(), cArr.getDouble(7).toFloat()),
                                    isDetected = true,
                                    confidence = 1f
                                )
                            } else null
                            ScanPage(
                                id = p.getString("id"),
                                fileName = p.getString("file"),
                                rotation = p.optInt("rot", 0),
                                rawFileName = p.optString("raw", "").takeIf { it.isNotBlank() },
                                filter = DocumentFilter.fromStoredName(p.optString("filter", "")),
                                corners = corners,
                                dewarpCurved = p.optBoolean("curved", false)
                            )
                        },
                        deletedAt = deletedAt
                    )
                )
            }
            loaded
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    @Synchronized
    fun save(docs: List<ScanDoc>) {
        val array = JSONArray()
        docs.forEach { doc ->
            val pages = JSONArray()
            doc.pages.forEach { p ->
                val pj = JSONObject()
                    .put("id", p.id)
                    .put("file", p.fileName)
                    .put("rot", p.rotation)
                    .put("filter", p.filter.name)
                if (!p.rawFileName.isNullOrBlank()) pj.put("raw", p.rawFileName)
                if (p.dewarpCurved) pj.put("curved", true)
                p.corners?.takeIf { !it.isFullFrame() }?.let { c ->
                    pj.put(
                        "corners",
                        JSONArray()
                            .put(c.topLeft.x.toDouble()).put(c.topLeft.y.toDouble())
                            .put(c.topRight.x.toDouble()).put(c.topRight.y.toDouble())
                            .put(c.bottomRight.x.toDouble()).put(c.bottomRight.y.toDouble())
                            .put(c.bottomLeft.x.toDouble()).put(c.bottomLeft.y.toDouble())
                    )
                }
                pages.put(pj)
            }
            val obj = JSONObject()
                .put("id", doc.id)
                .put("title", doc.title)
                .put("createdAt", doc.createdAt)
                .put("pages", pages)
            if (doc.deletedAt != null) obj.put("deletedAt", doc.deletedAt)
            array.put(obj)
        }
        val stream = indexFile.startWrite()
        try {
            stream.write(array.toString().toByteArray(Charsets.UTF_8))
            indexFile.finishWrite(stream)
        } catch (e: Exception) {
            indexFile.failWrite(stream)
            e.printStackTrace()
        }
    }

    // ---------------------------------------------------------------------
    // U3: Sao chép ảnh từ Android Photo Picker (URI) vào cache phiên (0 quyền bộ nhớ!)
    // ---------------------------------------------------------------------
    suspend fun copyUrisToSession(uris: List<Uri>): List<File> = withContext(Dispatchers.IO) {
        val dir = sessionCacheDir()
        val resolver = appContext.contentResolver
        uris.mapIndexedNotNull { idx, uri ->
            try {
                val dest = File(dir, "IMP_${System.currentTimeMillis()}_${idx}_${UUID.randomUUID().toString().take(6)}.jpg")
                resolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(dest).buffered(64 * 1024).use { output ->
                        input.copyTo(output, 64 * 1024)
                    }
                } ?: return@mapIndexedNotNull null
                if (dest.length() > 0L) dest else { dest.delete(); null }
            } catch (e: Exception) {
                e.printStackTrace()
                null
            }
        }
    }

    // ---------------------------------------------------------------------
    // Nhập ảnh từ phiên Camera vào thư mục tài liệu (GIỮ BẢN GỐC KHÔNG PHÁ HỦY)
    // ---------------------------------------------------------------------
    suspend fun importCapturedPhotos(docId: String, photos: List<CapturedPhoto>): List<ScanPage> = coroutineScope {
        val dir = File(docsRoot, docId).apply { mkdirs() }
        photos.map { photo ->
            async(imageDispatcher) {
                val pageId = UUID.randomUUID().toString().substring(0, 12)
                val dest = File(dir, "$pageId.jpg")
                val rawDest = File(dir, "raw_$pageId.jpg")
                val source = if (photo.file.exists()) photo.file else photo.rawFile
                val sameFile = photo.rawFile.absolutePath == source.absolutePath

                val ok = importFile(source, dest)
                if (ok) {
                    val savedRawName = if (!sameFile && photo.rawFile.exists()) {
                        if (importFile(photo.rawFile, rawDest, maxQuality = 82)) rawDest.name else null
                    } else if (sameFile && dest.exists()) {
                        // Ảnh gốc chưa cắt/lọc -> sao bản gốc để sau này vẫn có thể cắt/lọc không phá hủy
                        try {
                            dest.copyTo(rawDest, overwrite = true)
                            rawDest.name
                        } catch (_: Exception) { null }
                    } else null

                    // Dọn sạch các file tạm của phiên camera
                    if (photo.file.exists()) photo.file.delete()
                    if (!sameFile && photo.rawFile.exists()) photo.rawFile.delete()
                    photo.trimmedFile?.takeIf { it.exists() }?.delete()

                    ScanPage(
                        id = pageId,
                        fileName = dest.name,
                        rotation = photo.rotation,
                        rawFileName = savedRawName,
                        filter = photo.filter,
                        corners = photo.corners?.takeIf { !it.isFullFrame() },
                        dewarpCurved = photo.dewarpCurved,
                        revision = 1
                    )
                } else null
            }
        }.awaitAll().filterNotNull()
    }

    private fun importFile(src: File, dest: File, maxQuality: Int = ExportQuality.HIGH.jpegQuality): Boolean {
        if (!src.exists()) return false
        return try {
            val moved = src.renameTo(dest)
            if (!moved) {
                src.inputStream().buffered(64 * 1024).use { input ->
                    FileOutputStream(dest).buffered(64 * 1024).use { output ->
                        input.copyTo(output, 64 * 1024)
                    }
                }
            }

            val info = JpegInfo.read(dest) ?: return dest.exists()
            if (maxOf(info.width, info.height) > ExportQuality.HIGH.maxEdgePx) {
                val tmp = File(dest.parentFile, dest.name + ".tmp")
                if (reencodePage(dest, tmp, info, ExportQuality.HIGH.maxEdgePx, 0, maxQuality) && !tmp.renameTo(dest)) {
                    tmp.copyTo(dest, overwrite = true)
                }
                tmp.delete()
            }
            true
        } catch (e: Exception) {
            e.printStackTrace()
            false
        }
    }

    // ---------------------------------------------------------------------
    // Xuất file để gửi (U5: A4 chuẩn/lề + nén 1-bit CCITT G4 cho trang Đen trắng)
    // ---------------------------------------------------------------------
    private fun newShareDir(): File {
        shareRoot.listFiles()?.forEach { it.deleteRecursively() }
        return File(shareRoot, System.currentTimeMillis().toString()).apply { mkdirs() }
    }

    suspend fun exportPdf(
        doc: ScanDoc,
        quality: ExportQuality,
        pageSize: PdfPageSize = pdfPageSize,
        addMargin: Boolean = pdfAddMargin
    ): File? = withContext(Dispatchers.IO) {
        val startMs = SystemClock.elapsedRealtime()
        val dir = newShareDir()
        val file = File(dir, safeFileName(doc.title) + ".pdf")

        val inputs = coroutineScope {
            doc.pages.mapIndexed { idx, page ->
                async(imageDispatcher) {
                    val src = pageFile(doc.id, page)
                    // U5: Nếu trang ở chế độ Đen trắng (BW) -> nén 1-bit CCITT Group 4 (nhỏ hơn 5-8x, cực nét!)
                    if (page.filter == DocumentFilter.BW && src.exists()) {
                        val bwData = encodeBwPageForCcitt4(src, quality.maxEdgePx)
                        if (bwData != null) {
                            return@async FastPdfWriter.PageInput(
                                jpeg = src,
                                rotation = page.rotation,
                                ccittG4Bytes = bwData.bytes,
                                ccittWidth = bwData.width,
                                ccittHeight = bwData.height
                            )
                        }
                    }
                    if (quality == ExportQuality.HIGH) {
                        FastPdfWriter.PageInput(src, page.rotation)
                    } else {
                        val info = JpegInfo.read(src)
                        val needsScale = info != null && maxOf(info.width, info.height) > quality.maxEdgePx
                        if (!needsScale && src.length() <= 380 * 1024) {
                            FastPdfWriter.PageInput(src, page.rotation)
                        } else if (info != null) {
                            val scaled = File(dir, "_p$idx.jpg")
                            if (reencodePage(src, scaled, info, quality.maxEdgePx, 0, quality.jpegQuality)) {
                                FastPdfWriter.PageInput(scaled, page.rotation)
                            } else {
                                FastPdfWriter.PageInput(src, page.rotation)
                            }
                        } else {
                            FastPdfWriter.PageInput(src, page.rotation)
                        }
                    }
                }
            }.awaitAll()
        }

        val pdfMode = when (pageSize) {
            PdfPageSize.A4 -> FastPdfWriter.PageLayoutMode.A4_STANDARD
            PdfPageSize.FIT_IMAGE -> FastPdfWriter.PageLayoutMode.FIT_IMAGE
        }
        val written = FastPdfWriter.write(
            output = file,
            pages = inputs,
            layoutMode = pdfMode,
            marginPt = if (addMargin) 18f else 0f,
            title = doc.title
        )
        dir.listFiles()?.forEach { if (it.name.startsWith("_p")) it.delete() }
        if (written > 0) {
            PerfMetrics.logPdfExport(
                pages = written,
                ms = SystemClock.elapsedRealtime() - startMs,
                sizeBytes = file.length(),
                qualityName = "${quality.name}_${pageSize.name}"
            )
            file
        } else null
    }

    private data class CcittEncoded(val bytes: ByteArray, val width: Int, val height: Int)

    private fun encodeBwPageForCcitt4(src: File, maxEdge: Int): CcittEncoded? {
        val info = JpegInfo.read(src) ?: return null
        val longEdge = maxOf(info.width, info.height)
        var sample = 1
        while (longEdge / (sample * 2) >= maxEdge) sample *= 2
        val sampledEdge = longEdge / sample
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            if (sampledEdge > maxEdge) {
                inScaled = true
                inDensity = sampledEdge
                inTargetDensity = maxEdge
            }
        }
        val bmp = BitmapFactory.decodeFile(src.absolutePath, options) ?: return null
        return try {
            val w = bmp.width
            val h = bmp.height
            val px = IntArray(w * h)
            bmp.getPixels(px, 0, w, 0, 0, w, h)
            val isBlack = BooleanArray(w * h) { i -> (px[i] and 0xFF) < 168 }
            val g4 = FastPdfWriter.encodeCcittGroup4(isBlack, w, h)
            CcittEncoded(g4, w, h)
        } catch (_: Exception) {
            null
        } finally {
            bmp.recycle()
        }
    }

    suspend fun exportImages(doc: ScanDoc, quality: ExportQuality): List<File> = withContext(Dispatchers.IO) {
        val dir = newShareDir()
        val base = safeFileName(doc.title)
        val digits = doc.pages.size.toString().length.coerceAtLeast(2)
        coroutineScope {
            doc.pages.mapIndexed { index, page ->
                async(imageDispatcher) {
                    val src = pageFile(doc.id, page)
                    val name = if (doc.pages.size == 1) "$base.jpg"
                    else "${base}_${(index + 1).toString().padStart(digits, '0')}.jpg"
                    val dest = File(dir, name)
                    val rot = ((page.rotation % 360) + 360) % 360
                    val info = JpegInfo.read(src)
                    val needsScale = quality != ExportQuality.HIGH && info != null && maxOf(info.width, info.height) > quality.maxEdgePx
                    val ok = try {
                        if (rot == 0 && !needsScale) {
                            src.copyTo(dest, overwrite = true); true
                        } else if (info != null) {
                            reencodePage(src, dest, info, quality.maxEdgePx, rot, quality.jpegQuality)
                        } else {
                            src.copyTo(dest, overwrite = true); true
                        }
                    } catch (e: Exception) {
                        e.printStackTrace(); false
                    }
                    if (ok) dest else null
                }
            }.awaitAll().filterNotNull()
        }
    }

    private fun reencodePage(
        src: File,
        dest: File,
        info: JpegInfo,
        maxEdge: Int,
        rotation: Int,
        jpegQuality: Int
    ): Boolean {
        val longEdge = maxOf(info.width, info.height)
        var sample = 1
        while (longEdge / (sample * 2) >= maxEdge) sample *= 2
        val sampledEdge = longEdge / sample
        val options = BitmapFactory.Options().apply {
            inSampleSize = sample
            if (sampledEdge > maxEdge) {
                inScaled = true
                inDensity = sampledEdge
                inTargetDensity = maxEdge
            }
        }
        val decoded = BitmapFactory.decodeFile(src.absolutePath, options) ?: return false
        val finalBitmap = if (rotation % 360 != 0) {
            val rotated = Bitmap.createBitmap(
                decoded, 0, 0, decoded.width, decoded.height,
                Matrix().apply { postRotate(rotation.toFloat()) }, true
            )
            if (rotated !== decoded) decoded.recycle()
            rotated
        } else {
            decoded
        }
        return try {
            FileOutputStream(dest).buffered(64 * 1024).use {
                finalBitmap.compress(Bitmap.CompressFormat.JPEG, jpegQuality, it)
            }
        } finally {
            finalBitmap.recycle()
        }
    }

    suspend fun sweepOrphans(docs: List<ScanDoc>, startedAt: Long) = withContext(Dispatchers.IO) {
        val byId = docs.associateBy { it.id }
        docsRoot.listFiles()?.forEach { dir ->
            val doc = byId[dir.name]
            if (doc == null) {
                if (dir.lastModified() < startedAt) dir.deleteRecursively()
            } else {
                val keep = HashSet<String>(doc.pages.size * 2)
                doc.pages.forEach { p ->
                    keep.add(p.fileName)
                    if (!p.rawFileName.isNullOrBlank()) keep.add(p.rawFileName)
                }
                dir.listFiles()?.forEach { f ->
                    if (f.name !in keep && f.lastModified() < startedAt) f.delete()
                }
            }
        }
        shareRoot.listFiles()?.forEach { if (it.lastModified() < startedAt) it.deleteRecursively() }
        sessionRoot.listFiles()?.forEach { if (it.lastModified() < startedAt) it.delete() }
        File(appContext.cacheDir, "camera_session").takeIf { it.exists() }?.deleteRecursively()
    }

    suspend fun deleteDocFiles(docId: String) = withContext(Dispatchers.IO) {
        File(docsRoot, docId).deleteRecursively()
    }

    suspend fun cleanSessionCache() = withContext(Dispatchers.IO) {
        try {
            if (sessionRoot.exists()) {
                sessionRoot.listFiles()?.forEach { it.delete() }
            }
        } catch (_: Exception) {}
    }

    companion object {
        const val SESSION_CACHE_DIR = "scan_session"
        const val TRASH_RETENTION_DAYS = 30
        const val TRASH_RETENTION_MS = TRASH_RETENTION_DAYS * 24L * 3600L * 1000L
        private const val KEY_AUTO_CAMERA = "auto_launch_camera"
        private const val KEY_SHUTTER_SOUND = "shutter_sound_enabled"
        private const val KEY_AUTO_CROP = "auto_crop_enabled"
        private const val KEY_AUTO_SNAP_LEVEL = "auto_snap_level"
        private const val KEY_SHOW_LEVEL = "show_level_indicator"
        private const val KEY_AUTO_ROTATE = "auto_rotate_enabled"
        private const val KEY_DEFAULT_FILTER = "default_filter"
        private const val KEY_QUALITY = "export_quality"
        private const val KEY_PDF_PAGE_SIZE = "pdf_page_size"
        private const val KEY_PDF_MARGIN = "pdf_add_margin"

        fun safeFileName(title: String): String =
            title.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "_").trim().trim('.').ifEmpty { "ScanVL" }.take(80)
    }
}
