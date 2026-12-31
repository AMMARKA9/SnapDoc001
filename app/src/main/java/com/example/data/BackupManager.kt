package com.example.data

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Backs up every document to a single ZIP and restores it. Paths are stored relative to filesDir.
 * Restoring only adds documents that are missing; it never overwrites or deletes anything.
 */
class BackupManager(
    private val context: Context,
    private val documentDao: DocumentDao,
    private val folderDao: FolderDao
) {
    private val root: File get() = context.filesDir

    private fun relative(path: String): String = path.removePrefix(root.absolutePath + "/")

    private fun absolute(path: String): String = if (path.isEmpty()) "" else File(root, path).absolutePath

    /** Returns the number of documents written. */
    suspend fun export(target: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            val folders = folderDao.getAllFolders().first()
            val documents = documentDao.getAllDocuments().first()
            val files = LinkedHashSet<String>()
            val docArray = JSONArray()
            for (d in documents) {
                val pages = JSONArray()
                for (p in documentDao.getPagesForDocument(d.id)) {
                    files += listOf(p.originalPath, p.displayPath, p.croppedPath)
                    pages.put(
                        JSONObject()
                            .put("id", p.id).put("order", p.pageOrder)
                            .put("original", relative(p.originalPath)).put("display", relative(p.displayPath))
                            .put("cropped", relative(p.croppedPath)).put("filter", p.filterName)
                            .put("rotation", p.rotationDegrees).put("ocr", p.ocrText)
                            .put("strength", p.strengthName).put("corners", p.corners)
                            .put("cropRotation", p.cropRotation).put("signature", p.hasSignature)
                    )
                }
                files += listOf(d.filePath, d.thumbnailPath)
                docArray.put(
                    JSONObject()
                        .put("id", d.id).put("title", d.title).put("file", relative(d.filePath))
                        .put("thumb", relative(d.thumbnailPath)).put("format", d.format)
                        .put("pageCount", d.pageCount).put("size", d.fileSizeBytes)
                        .put("created", d.createdAt).put("updated", d.updatedAt)
                        .put("favorite", d.isFavorite).put("folder", d.folderId ?: "")
                        .put("protected", d.isPasswordProtected).put("ocr", d.ocrTextCombined)
                        .put("pages", pages)
                )
            }
            val folderArray = JSONArray()
            folders.forEach {
                folderArray.put(
                    JSONObject().put("id", it.id).put("name", it.name)
                        .put("created", it.createdAt).put("isDefault", it.isDefault)
                )
            }
            val manifest = JSONObject().put("version", 1).put("folders", folderArray).put("documents", docArray)

            val output = context.contentResolver.openOutputStream(target, "wt")
                ?: throw IllegalStateException("تعذر إنشاء ملف النسخة الاحتياطية")
            ZipOutputStream(output.buffered()).use { zip ->
                zip.putNextEntry(ZipEntry(MANIFEST))
                zip.write(manifest.toString().toByteArray())
                zip.closeEntry()
                for (path in files) {
                    val file = File(path)
                    if (path.isEmpty() || !file.isFile) continue
                    zip.putNextEntry(ZipEntry(relative(path)))
                    file.inputStream().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
            documents.size
        }
    }

    /** Returns the number of documents added. */
    suspend fun restore(source: Uri): Result<Int> = withContext(Dispatchers.IO) {
        runCatching {
            var manifest: JSONObject? = null
            val input = context.contentResolver.openInputStream(source)
                ?: throw IllegalStateException("تعذر فتح الملف")
            val allowed = listOf("pages", "exports").map { File(root, it).canonicalPath + File.separator }
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) continue
                    if (entry.name == MANIFEST) {
                        manifest = JSONObject(zip.readBytes().toString(Charsets.UTF_8))
                        continue
                    }
                    val target = File(root, entry.name)
                    // Reject entries that would escape the document folders
                    if (allowed.none { target.canonicalPath.startsWith(it) } || target.exists()) continue
                    target.parentFile?.mkdirs()
                    target.outputStream().use { zip.copyTo(it) }
                }
            }
            val data = manifest ?: throw IllegalStateException("هذا الملف ليس نسخة احتياطية من SnapDoc")

            val folders = data.getJSONArray("folders")
            folderDao.insertFolders((0 until folders.length()).map { i ->
                val f = folders.getJSONObject(i)
                FolderEntity(f.getString("id"), f.getString("name"), f.getLong("created"), f.getBoolean("isDefault"))
            })

            var added = 0
            val documents = data.getJSONArray("documents")
            for (i in 0 until documents.length()) {
                val d = documents.getJSONObject(i)
                val id = d.getString("id")
                if (documentDao.getDocumentById(id) != null) continue
                documentDao.insertDocument(
                    DocumentEntity(
                        id = id,
                        title = d.getString("title"),
                        filePath = absolute(d.getString("file")),
                        thumbnailPath = absolute(d.getString("thumb")),
                        format = d.getString("format"),
                        pageCount = d.getInt("pageCount"),
                        fileSizeBytes = d.getLong("size"),
                        createdAt = d.getLong("created"),
                        updatedAt = d.getLong("updated"),
                        isFavorite = d.getBoolean("favorite"),
                        folderId = d.getString("folder").ifEmpty { null },
                        isPasswordProtected = d.getBoolean("protected"),
                        ocrTextCombined = d.getString("ocr")
                    )
                )
                val pages = d.getJSONArray("pages")
                documentDao.insertPages((0 until pages.length()).map { j ->
                    val p = pages.getJSONObject(j)
                    PageEntity(
                        id = p.getString("id"),
                        documentId = id,
                        pageOrder = p.getInt("order"),
                        originalPath = absolute(p.getString("original")),
                        displayPath = absolute(p.getString("display")),
                        filterName = p.getString("filter"),
                        rotationDegrees = p.getInt("rotation"),
                        ocrText = p.getString("ocr"),
                        croppedPath = absolute(p.getString("cropped")),
                        strengthName = p.getString("strength"),
                        corners = p.getString("corners"),
                        cropRotation = p.getInt("cropRotation"),
                        hasSignature = p.getBoolean("signature")
                    )
                })
                added++
            }
            added
        }
    }

    private companion object {
        const val MANIFEST = "snapdoc-backup.json"
    }
}
