package com.example.backend

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class SafDocumentEntry(
    val documentId: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModifiedMs: Long,
    val mimeType: String
)

class SafBridgeResolver(private val context: Context) {

    fun listFolderChildren(treeUriString: String, subPath: String = ""): Result<List<SafDocumentEntry>> {
        return runCatching {
            val treeUri = Uri.parse(treeUriString)
            var currentDocId = DocumentsContract.getTreeDocumentId(treeUri)

            val segments = subPath.split('/').filter { it.isNotBlank() && it != "." }
            for (segment in segments) {
                val children = queryChildren(treeUri, currentDocId)
                val match = children.firstOrNull { it.name == segment && it.isDirectory }
                    ?: throw IllegalStateException("Directory '$segment' not found.")
                currentDocId = match.documentId
            }

            queryChildren(treeUri, currentDocId)
                .sortedWith(compareByDescending<SafDocumentEntry> { it.isDirectory }.thenBy { it.name.lowercase() })
        }
    }

    fun readFileText(treeUriString: String, relativeFilePath: String, maxBytes: Int = 65_536): Result<String> {
        return runCatching {
            val treeUri = Uri.parse(treeUriString)
            val parts = relativeFilePath.split('/').filter { it.isNotBlank() && it != "." }
            require(parts.isNotEmpty()) { "Missing file name." }

            var currentDocId = DocumentsContract.getTreeDocumentId(treeUri)
            for (dir in parts.dropLast(1)) {
                val match = queryChildren(treeUri, currentDocId)
                    .firstOrNull { it.name == dir && it.isDirectory }
                    ?: throw IllegalStateException("Directory '$dir' not found.")
                currentDocId = match.documentId
            }

            val fileName = parts.last()
            val target = queryChildren(treeUri, currentDocId)
                .firstOrNull { it.name == fileName }
                ?: throw IllegalStateException("File '$fileName' not found.")

            if (target.isDirectory) {
                throw IllegalStateException("'$fileName' is a directory.")
            }

            val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, target.documentId)
            val stream = context.contentResolver.openInputStream(docUri)
                ?: throw IllegalStateException("Cannot open '$fileName' for reading.")
            stream.use { input ->
                val buffer = ByteArray(maxBytes)
                val read = input.read(buffer)
                if (read <= 0) "" else buffer.copyOf(read).toString(Charsets.UTF_8)
            }
        }
    }

    fun countItems(treeUriString: String): Int =
        listFolderChildren(treeUriString).getOrNull()?.size ?: -1

    /**
     * Attempts to map a SAF tree URI like `primary:Download` or `primary:Documents/Work`
     * to its corresponding POSIX path under `/storage/emulated/0/`.
     */
    fun resolveHostDirFromTreeUri(treeUriString: String?): java.io.File? {
        if (treeUriString.isNullOrBlank()) return null
        return runCatching {
            val treeUri = Uri.parse(treeUriString)
            val docId = DocumentsContract.getTreeDocumentId(treeUri) ?: return null
            if (!docId.startsWith("primary:")) return null
            val rel = docId.removePrefix("primary:").trimStart('/')
            val base = android.os.Environment.getExternalStorageDirectory()
            if (rel.isEmpty()) base else java.io.File(base, rel)
        }.getOrNull()
    }

    /**
     * Mirrors accessible files from a SAF document tree into [targetDir] when Android
     * scoped storage blocks direct POSIX `canRead()` bind mounts for PRoot.
     * Skips oversized files (> [maxFileBytes]) and leaves existing unchanged files intact.
     */
    fun syncFolderToRootfs(
        treeUriString: String,
        targetDir: java.io.File,
        maxFileBytes: Long = 25L * 1024L * 1024L,
        maxTotalFiles: Int = 150
    ): Int {
        var copied = 0
        runCatching {
            targetDir.mkdirs()
            val treeUri = Uri.parse(treeUriString)
            val rootDocId = DocumentsContract.getTreeDocumentId(treeUri) ?: return 0

            fun syncDir(parentDocId: String, destDir: java.io.File, depth: Int) {
                if (depth > 2 || copied >= maxTotalFiles) return
                destDir.mkdirs()
                val children = queryChildren(treeUri, parentDocId)
                for (entry in children) {
                    if (copied >= maxTotalFiles) break
                    val safeName = entry.name.replace('/', '_').trim()
                    if (safeName.isEmpty() || safeName == "." || safeName == "..") continue
                    val out = java.io.File(destDir, safeName)
                    if (entry.isDirectory) {
                        syncDir(entry.documentId, out, depth + 1)
                    } else if (entry.sizeBytes in 0L..maxFileBytes) {
                        val upToDate = out.exists() &&
                            out.isFile &&
                            out.length() == entry.sizeBytes &&
                            (entry.lastModifiedMs <= 0L || out.lastModified() >= entry.lastModifiedMs - 2000L)
                        if (upToDate) continue
                        val docUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, entry.documentId)
                        runCatching {
                            context.contentResolver.openInputStream(docUri)?.use { input ->
                                out.outputStream().use { output ->
                                    input.copyTo(output, bufferSize = 16 * 1024)
                                }
                            }
                            if (entry.lastModifiedMs > 0L) {
                                out.setLastModified(entry.lastModifiedMs)
                            }
                            copied++
                        }
                    }
                }
            }

            syncDir(rootDocId, targetDir, 0)
        }
        return copied
    }

    private fun queryChildren(treeUri: Uri, parentDocId: String): List<SafDocumentEntry> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val entries = mutableListOf<SafDocumentEntry>()
        context.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
            val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

            while (cursor.moveToNext()) {
                val docId = if (idIdx >= 0) cursor.getString(idIdx).orEmpty() else continue
                val name = if (nameIdx >= 0) cursor.getString(nameIdx).orEmpty() else continue
                val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx).orEmpty() else ""
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                val mod = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                entries.add(
                    SafDocumentEntry(
                        documentId = docId,
                        name = name,
                        isDirectory = mime == DocumentsContract.Document.MIME_TYPE_DIR,
                        sizeBytes = size,
                        lastModifiedMs = mod,
                        mimeType = mime
                    )
                )
            }
        }
        return entries
    }

    fun formatListing(entries: List<SafDocumentEntry>, longFormat: Boolean): String {
        if (entries.isEmpty()) return ""
        return if (longFormat) {
            val fmt = SimpleDateFormat("MMM dd HH:mm", Locale.US)
            val sb = StringBuilder("total ${entries.size}\n")
            entries.forEach { entry ->
                val perms = if (entry.isDirectory) "drwxr-xr-x" else "-rw-r--r--"
                val dateStr = if (entry.lastModifiedMs > 0L) fmt.format(Date(entry.lastModifiedMs)) else "  -   --:--"
                val sizeStr = String.format(Locale.US, "%9d", entry.sizeBytes)
                val nameStr = if (entry.isDirectory) "${ANSI_BLUE}${entry.name}/${ANSI_RESET}" else entry.name
                sb.append("${ANSI_DIM}$perms 1 debian sdcard_rw${ANSI_RESET} $sizeStr $dateStr $nameStr\n")
            }
            sb.toString()
        } else {
            entries.joinToString("  ") { entry ->
                if (entry.isDirectory) "${ANSI_BLUE}${entry.name}/${ANSI_RESET}" else entry.name
            } + "\n"
        }
    }

    companion object {
        private const val ANSI_RESET = "\u001B[0m"
        private const val ANSI_DIM = "\u001B[2m"
        private const val ANSI_BLUE = "\u001B[34m"
    }
}
