package com.scanvl.app.data

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import androidx.core.util.AtomicFile
import com.scanvl.app.camera.DocumentCornersNorm
import com.scanvl.app.camera.NormPoint
import com.scanvl.app.pdf.FastPdfWriter
import com.scanvl.app.pdf.JpegInfo
import com.scanvl.app.pdf.LongImageExporter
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
 * Lưu trữ tài liệu 100% offline trong bộ nhớ riêng của app (Scoped Storage, 0 quyền bộ nhớ):
 *   files/docs/<docId>/<pageId>.jpg       ảnh thành phẩm từng trang
 *   files/docs/<docId>/raw_<pageId>.jpg   bản gốc không phá hủy (≤ 2560px)
 *   files/signatures/<sigId>.png          thư viện chữ ký điện tử nền trong suốt
 *   files/docs_index.json                 danh sách tài liệu + metadata + OCR + overlay (ghi nguyên tử)
 *   files/folders.json                    danh sách thư mục người dùng tự tạo
 *   cache/scan_session/                   ảnh tạm phiên camera & import
 *   cache/share/<thời gian>/              file PDF / ảnh rời / ảnh dài tạm để gửi
 */
class DocumentStore(context: Context) {

    private val appContext = context.applicationContext
    private val docsRoot = File(appContext.filesDir, "docs")
    private val signaturesRoot = File(appContext.filesDir, "signatures")
    private val shareRoot = File(appContext.cacheDir, "share")
    private val sessionRoot = File(appContext.cacheDir, SESSION_CACHE_DIR)
    private val indexFile = AtomicFile(File(appContext.filesDir, "docs_index.json"))
    private val foldersFile = AtomicFile(File(appContext.filesDir, "folders.json"))
    private val prefs = appContext.getSharedPreferences("scanvl_prefs", Context.MODE_PRIVATE)

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val imageDispatcher = Dispatchers.Default.limitedParallelism(
        Runtime.getRuntime().availableProcessors().coerceIn(2, 3)
    )

    fun pageFile(docId: String, page: ScanPage): File = File(File(docsRoot, docId), page.fileName)

    fun docDir(docId: String): File = File(docsRoot, docId).apply { if (!exists()) mkdirs() }

    fun signaturesDir(): File = signaturesRoot.apply { if (!exists()) mkdirs() }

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

    var showCameraGrid: Boolean
        get() = prefs.getBoolean(KEY_CAMERA_GRID, false)
        set(value) = prefs.edit().putBoolean(KEY_CAMERA_GRID, value).apply()

    var isAutoRotateEnabled: Boolean
        get() = prefs.getBoolean(KEY_AUTO_ROTATE, true)
        set(value) = prefs.edit().putBoolean(KEY_AUTO_ROTATE, value).apply()

    var defaultFilter: DocumentFilter
        get() = DocumentFilter.fromStoredName(prefs.getString(KEY_DEFAULT_FILTER, null))
        set(value) = prefs.edit().putString(KEY_DEFAULT_FILTER, value.name).apply()

    var cameraResolutionMode: CameraResolutionMode
        get() = prefs.getString(KEY_CAMERA_RES_MODE, null)?.let { name ->
            CameraResolutionMode.entries.firstOrNull { it.name == name }
        } ?: CameraResolutionMode.ULTRA
        set(value) = prefs.edit().putString(KEY_CAMERA_RES_MODE, value.name).apply()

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

    var pdfOrientation: PdfOrientation
        get() = prefs.getString(KEY_PDF_ORIENTATION, null)?.let { name ->
            PdfOrientation.entries.firstOrNull { it.name == name }
        } ?: PdfOrientation.AUTO
        set(value) = prefs.edit().putString(KEY_PDF_ORIENTATION, value.name).apply()

    var pdfAddMargin: Boolean
        get() = prefs.getBoolean(KEY_PDF_MARGIN, false)
        set(value) = prefs.edit().putBoolean(KEY_PDF_MARGIN, value).apply()

    var pdfShowPageNumbers: Boolean
        get() = prefs.getBoolean(KEY_PDF_PAGE_NUMS, false)
        set(value) = prefs.edit().putBoolean(KEY_PDF_PAGE_NUMS, value).apply()

    var docNameTemplate: DocNameTemplate
        get() {
            val order = prefs.getString(KEY_NAME_ORDER, null)?.let { n ->
                DocDateOrder.entries.firstOrNull { it.name == n }
            } ?: DocDateOrder.DMY
            return DocNameTemplate(
                prefix = prefs.getString(KEY_NAME_PREFIX, "Scan") ?: "Scan",
                includeDay = prefs.getBoolean(KEY_NAME_DAY, true),
                includeMonth = prefs.getBoolean(KEY_NAME_MONTH, true),
                includeYear = prefs.getBoolean(KEY_NAME_YEAR, true),
                includeTime = prefs.getBoolean(KEY_NAME_TIME, false),
                dateOrder = order,
                separator = prefs.getString(KEY_NAME_SEP, "-") ?: "-"
            )
        }
        set(value) {
            prefs.edit()
                .putString(KEY_NAME_PREFIX, value.prefix)
                .putBoolean(KEY_NAME_DAY, value.includeDay)
                .putBoolean(KEY_NAME_MONTH, value.includeMonth)
                .putBoolean(KEY_NAME_YEAR, value.includeYear)
                .putBoolean(KEY_NAME_TIME, value.includeTime)
                .putString(KEY_NAME_ORDER, value.dateOrder.name)
                .putString(KEY_NAME_SEP, value.separator)
                .apply()
        }

    // ---------------------------------------------------------------------
    // Thư mục (Folders)
    // ---------------------------------------------------------------------
    suspend fun loadFolders(): List<DocFolder> = withContext(Dispatchers.IO) {
        try {
            if (!foldersFile.baseFile.exists()) return@withContext emptyList()
            val arr = JSONArray(String(foldersFile.readFully(), Charsets.UTF_8))
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                DocFolder(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    createdAt = o.optLong("createdAt", System.currentTimeMillis())
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    @Synchronized
    fun saveFolders(folders: List<DocFolder>) {
        val arr = JSONArray()
        folders.forEach { f ->
            arr.put(JSONObject().put("id", f.id).put("name", f.name).put("createdAt", f.createdAt))
        }
        val stream = foldersFile.startWrite()
        try {
            stream.write(arr.toString().toByteArray(Charsets.UTF_8))
            foldersFile.finishWrite(stream)
        } catch (e: Exception) {
            foldersFile.failWrite(stream)
            e.printStackTrace()
        }
    }

    // ---------------------------------------------------------------------
    // Thư viện Chữ ký điện tử (PNG trong suốt)
    // ---------------------------------------------------------------------
    suspend fun loadSignatures(): List<SavedSignature> = withContext(Dispatchers.IO) {
        val dir = signaturesDir()
        dir.listFiles { f -> f.isFile && f.name.endsWith(".png") }
            ?.sortedByDescending { it.lastModified() }
            ?.map { f ->
                SavedSignature(
                    id = f.nameWithoutExtension,
                    fileName = f.name,
                    createdAt = f.lastModified()
                )
            } ?: emptyList()
    }

    suspend fun saveSignatureBitmap(bitmap: Bitmap): SavedSignature? = withContext(Dispatchers.IO) {
        try {
            val id = "sig_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}"
            val dest = File(signaturesDir(), "$id.png")
            FileOutputStream(dest).buffered(32 * 1024).use { os ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 100, os)
            }
            SavedSignature(id = id, fileName = dest.name, createdAt = dest.lastModified())
        } catch (e: Exception) {
            e.printStackTrace()
            null
        }
    }

    suspend fun deleteSignature(fileName: String) = withContext(Dispatchers.IO) {
        File(signaturesDir(), fileName).takeIf { it.exists() }?.delete()
    }

    // ---------------------------------------------------------------------
    // Index Tài liệu (JSON thuần, tương thích ngược 100%)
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
                        pages = List(pagesJson.length()) { j -> parsePage(pagesJson.getJSONObject(j)) },
                        deletedAt = deletedAt,
                        folderId = o.optString("folderId", "").takeIf { it.isNotBlank() }
                    )
                )
            }
            loaded
        } catch (e: Exception) {
            e.printStackTrace()
            emptyList()
        }
    }

    private fun parsePage(p: JSONObject): ScanPage {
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

        val adjObj = p.optJSONObject("adj")
        val adjustments = if (adjObj != null) {
            ImageAdjustments(
                brightness = adjObj.optInt("b", 0),
                contrast = adjObj.optInt("c", 0),
                detail = adjObj.optInt("d", 50)
            )
        } else ImageAdjustments()

        val wmObj = p.optJSONObject("wm")
        val watermark = if (wmObj != null) {
            val txt = wmObj.optString("t", "")
            if (txt.isNotBlank()) {
                WatermarkSpec(
                    text = txt,
                    colorArgb = wmObj.optInt("c", 0xFF6B7280.toInt()),
                    alpha = wmObj.optDouble("a", 0.24).toFloat(),
                    tiled = wmObj.optBoolean("tile", true)
                )
            } else null
        } else null

        val sigArr = p.optJSONArray("sigs")
        val signatures = if (sigArr != null) {
            List(sigArr.length()) { k ->
                val s = sigArr.getJSONObject(k)
                SignaturePlacement(
                    id = s.optString("id", UUID.randomUUID().toString()),
                    signatureFileName = s.getString("f"),
                    cxNorm = s.optDouble("cx", 0.72).toFloat(),
                    cyNorm = s.optDouble("cy", 0.82).toFloat(),
                    widthNorm = s.optDouble("w", 0.28).toFloat(),
                    rotationDeg = s.optDouble("r", 0.0).toFloat()
                )
            }
        } else emptyList()

        val mkArr = p.optJSONArray("markups")
        val markups = if (mkArr != null) {
            List(mkArr.length()) { k ->
                val m = mkArr.getJSONObject(k)
                val tool = MarkupTool.entries.firstOrNull { it.name == m.optString("t", "") } ?: MarkupTool.PEN
                val ptsArr = m.optJSONArray("pts")
                val pts = if (ptsArr != null) {
                    List(ptsArr.length() / 2) { pi ->
                        NormPoint(ptsArr.getDouble(pi * 2).toFloat(), ptsArr.getDouble(pi * 2 + 1).toFloat())
                    }
                } else emptyList()
                MarkupStroke(
                    id = m.optString("id", UUID.randomUUID().toString()),
                    tool = tool,
                    colorArgb = m.optInt("c", 0xFFFFEB3B.toInt()),
                    widthNorm = m.optDouble("w", 0.03).toFloat(),
                    points = pts
                )
            }
        } else emptyList()

        val ocrArr = p.optJSONArray("ocrLines")
        val ocrLines = if (ocrArr != null) {
            List(ocrArr.length()) { k ->
                val o = ocrArr.getJSONObject(k)
                OcrLineBox(
                    text = o.optString("t", ""),
                    left = o.optDouble("l", 0.0).toFloat(),
                    top = o.optDouble("y0", 0.0).toFloat(),
                    right = o.optDouble("r", 1.0).toFloat(),
                    bottom = o.optDouble("y1", 1.0).toFloat()
                )
            }
        } else emptyList()

        return ScanPage(
            id = p.getString("id"),
            fileName = p.getString("file"),
            rotation = p.optInt("rot", 0),
            rawFileName = p.optString("raw", "").takeIf { it.isNotBlank() },
            filter = DocumentFilter.fromStoredName(p.optString("filter", "")),
            corners = corners,
            dewarpCurved = p.optBoolean("curved", false),
            adjustments = adjustments,
            watermark = watermark,
            signatures = signatures,
            markups = markups,
            ocrText = p.optString("ocrText", "").takeIf { it.isNotBlank() },
            ocrLines = ocrLines,
            note = p.optString("note", "").takeIf { it.isNotBlank() }
        )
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
                if (!p.adjustments.isDefault) {
                    pj.put(
                        "adj",
                        JSONObject()
                            .put("b", p.adjustments.brightness)
                            .put("c", p.adjustments.contrast)
                            .put("d", p.adjustments.detail)
                    )
                }
                p.watermark?.takeIf { it.text.isNotBlank() }?.let { wm ->
                    pj.put(
                        "wm",
                        JSONObject()
                            .put("t", wm.text)
                            .put("c", wm.colorArgb)
                            .put("a", wm.alpha.toDouble())
                            .put("tile", wm.tiled)
                    )
                }
                if (p.signatures.isNotEmpty()) {
                    val sArr = JSONArray()
                    p.signatures.forEach { s ->
                        sArr.put(
                            JSONObject()
                                .put("id", s.id)
                                .put("f", s.signatureFileName)
                                .put("cx", s.cxNorm.toDouble())
                                .put("cy", s.cyNorm.toDouble())
                                .put("w", s.widthNorm.toDouble())
                                .put("r", s.rotationDeg.toDouble())
                        )
                    }
                    pj.put("sigs", sArr)
                }
                if (p.markups.isNotEmpty()) {
                    val mArr = JSONArray()
                    p.markups.forEach { m ->
                        val ptsArr = JSONArray()
                        m.points.forEach { pt ->
                            ptsArr.put(pt.x.toDouble()).put(pt.y.toDouble())
                        }
                        mArr.put(
                            JSONObject()
                                .put("id", m.id)
                                .put("t", m.tool.name)
                                .put("c", m.colorArgb)
                                .put("w", m.widthNorm.toDouble())
                                .put("pts", ptsArr)
                        )
                    }
                    pj.put("markups", mArr)
                }
                if (!p.ocrText.isNullOrBlank()) pj.put("ocrText", p.ocrText)
                if (p.ocrLines.isNotEmpty()) {
                    val oArr = JSONArray()
                    p.ocrLines.forEach { ol ->
                        oArr.put(
                            JSONObject()
                                .put("t", ol.text)
                                .put("l", ol.left.toDouble())
                                .put("y0", ol.top.toDouble())
                                .put("r", ol.right.toDouble())
                                .put("y1", ol.bottom.toDouble())
                        )
                    }
                    pj.put("ocrLines", oArr)
                }
                if (!p.note.isNullOrBlank()) pj.put("note", p.note)
                pages.put(pj)
            }
            val obj = JSONObject()
                .put("id", doc.id)
                .put("title", doc.title)
                .put("createdAt", doc.createdAt)
                .put("pages", pages)
            if (doc.deletedAt != null) obj.put("deletedAt", doc.deletedAt)
            if (!doc.folderId.isNullOrBlank()) obj.put("folderId", doc.folderId)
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
    // Sao chép ảnh từ Android Photo Picker (URI) vào cache phiên (0 quyền bộ nhớ!)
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
    // Ghép trang từ nhiều tài liệu sang tài liệu mới (Merge Docs / Copy Pages)
    // ---------------------------------------------------------------------
    suspend fun copyPagesToDoc(targetDocId: String, sourcePairs: List<Pair<String, ScanPage>>): List<ScanPage> =
        withContext(Dispatchers.IO) {
            val destDir = docDir(targetDocId)
            sourcePairs.mapNotNull { (srcDocId, page) ->
                try {
                    val newId = UUID.randomUUID().toString().substring(0, 12)
                    val srcFile = pageFile(srcDocId, page)
                    if (!srcFile.exists()) return@mapNotNull null
                    val destFile = File(destDir, "$newId.jpg")
                    srcFile.copyTo(destFile, overwrite = true)

                    var newRawName: String? = null
                    val srcRaw = page.rawFileName?.let { File(File(docsRoot, srcDocId), it) }
                    if (srcRaw != null && srcRaw.exists()) {
                        val destRaw = File(destDir, "raw_$newId.jpg")
                        srcRaw.copyTo(destRaw, overwrite = true)
                        newRawName = destRaw.name
                    }
                    page.copy(id = newId, fileName = destFile.name, rawFileName = newRawName, revision = 1)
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
        val dir = docDir(docId)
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
                        try {
                            dest.copyTo(rawDest, overwrite = true)
                            rawDest.name
                        } catch (_: Exception) { null }
                    } else null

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
                        adjustments = photo.adjustments,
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
    // Xuất PDF Pro (5 khổ giấy + hướng + lề + số trang + mật khẩu + Searchable OCR + 1-bit CCITT G4)
    // ---------------------------------------------------------------------
    private fun newShareDir(): File {
        shareRoot.listFiles()?.forEach { it.deleteRecursively() }
        return File(shareRoot, System.currentTimeMillis().toString()).apply { mkdirs() }
    }

    suspend fun exportPdf(
        doc: ScanDoc,
        quality: ExportQuality,
        options: PdfExportOptions = PdfExportOptions(
            pageSize = pdfPageSize,
            orientation = pdfOrientation,
            marginPt = if (pdfAddMargin) 18f else 0f,
            showPageNumbers = pdfShowPageNumbers
        )
    ): File? = withContext(Dispatchers.IO) {
        val startMs = SystemClock.elapsedRealtime()
        val dir = newShareDir()
        val file = File(dir, safeFileName(doc.title) + ".pdf")

        val inputs = coroutineScope {
            doc.pages.mapIndexed { idx, page ->
                async(imageDispatcher) {
                    val src = pageFile(doc.id, page)
                    val ocr = if (options.embedOcrText) page.ocrLines else emptyList()
                    // Trang BW không có overlay màu -> nén 1-bit CCITT Group 4 (nhỏ hơn ~10x, cực sắc cạnh!)
                    val canCcitt = page.filter == DocumentFilter.BW && !page.hasAnyOverlay && src.exists()
                    if (canCcitt) {
                        val bwData = encodeBwPageForCcitt4(src, quality.maxEdgePx)
                        if (bwData != null) {
                            return@async FastPdfWriter.PageInput(
                                jpeg = src,
                                rotation = page.rotation,
                                ccittG4Bytes = bwData.bytes,
                                ccittWidth = bwData.width,
                                ccittHeight = bwData.height,
                                ocrLines = ocr
                            )
                        }
                    }
                    if (quality == ExportQuality.HIGH) {
                        FastPdfWriter.PageInput(src, page.rotation, ocrLines = ocr)
                    } else {
                        val info = JpegInfo.read(src)
                        val needsScale = info != null && maxOf(info.width, info.height) > quality.maxEdgePx
                        if (!needsScale && src.length() <= 380 * 1024) {
                            FastPdfWriter.PageInput(src, page.rotation, ocrLines = ocr)
                        } else if (info != null) {
                            val scaled = File(dir, "_p$idx.jpg")
                            if (reencodePage(src, scaled, info, quality.maxEdgePx, 0, quality.jpegQuality)) {
                                FastPdfWriter.PageInput(scaled, page.rotation, ocrLines = ocr)
                            } else {
                                FastPdfWriter.PageInput(src, page.rotation, ocrLines = ocr)
                            }
                        } else {
                            FastPdfWriter.PageInput(src, page.rotation, ocrLines = ocr)
                        }
                    }
                }
            }.awaitAll()
        }

        val written = FastPdfWriter.writePro(
            output = file,
            pages = inputs,
            options = options,
            title = doc.title
        )
        dir.listFiles()?.forEach { if (it.name.startsWith("_p")) it.delete() }
        if (written > 0) {
            PerfMetrics.logPdfExport(
                pages = written,
                ms = SystemClock.elapsedRealtime() - startMs,
                sizeBytes = file.length(),
                qualityName = "${quality.name}_${options.pageSize.name}"
            )
            file
        } else null
    }

    /**
     * Xuất Ảnh dài (Long Image): nối toàn bộ các trang thành 1 ảnh dọc duy nhất gửi Zalo đọc ngay.
     */
    suspend fun exportLongImage(doc: ScanDoc, quality: ExportQuality): File? = withContext(Dispatchers.IO) {
        val dir = newShareDir()
        val dest = File(dir, safeFileName(doc.title) + "_long.jpg")
        val sources = doc.pages.map { LongImageExporter.PageSource(pageFile(doc.id, it), it.rotation) }
        LongImageExporter.exportLongImage(dest, sources, quality)
    }

    /**
     * Lưu trực tiếp toàn bộ trang vào Thư viện ảnh (Pictures/ScanVL) bằng MediaStore (0 quyền bộ nhớ trên Android 10+!).
     */
    suspend fun saveImagesToGallery(doc: ScanDoc, quality: ExportQuality): Int = withContext(Dispatchers.IO) {
        val files = exportImages(doc, quality)
        if (files.isEmpty()) return@withContext 0
        val resolver = appContext.contentResolver
        var savedCount = 0
        for (f in files) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, f.name)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/ScanVL")
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                }
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: continue
                resolver.openOutputStream(uri)?.use { out ->
                    f.inputStream().buffered(64 * 1024).use { it.copyTo(out, 64 * 1024) }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    values.clear()
                    values.put(MediaStore.Images.Media.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                }
                savedCount++
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        savedCount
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
        private const val KEY_CAMERA_GRID = "camera_grid_overlay"
        private const val KEY_AUTO_ROTATE = "auto_rotate_enabled"
        private const val KEY_DEFAULT_FILTER = "default_filter"
        private const val KEY_CAMERA_RES_MODE = "camera_resolution_mode"
        private const val KEY_QUALITY = "export_quality"
        private const val KEY_PDF_PAGE_SIZE = "pdf_page_size"
        private const val KEY_PDF_ORIENTATION = "pdf_orientation"
        private const val KEY_PDF_MARGIN = "pdf_add_margin"
        private const val KEY_PDF_PAGE_NUMS = "pdf_show_page_nums"
        private const val KEY_NAME_PREFIX = "doc_name_prefix"
        private const val KEY_NAME_DAY = "doc_name_day"
        private const val KEY_NAME_MONTH = "doc_name_month"
        private const val KEY_NAME_YEAR = "doc_name_year"
        private const val KEY_NAME_TIME = "doc_name_time"
        private const val KEY_NAME_ORDER = "doc_name_order"
        private const val KEY_NAME_SEP = "doc_name_sep"

        fun safeFileName(title: String): String =
            title.replace(Regex("[\\\\/:*?\"<>|\\n\\r\\t]"), "_").trim().trim('.').ifEmpty { "ScanVL" }.take(80)
    }
}
