package com.example.backend

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream

data class ExtractionProgress(
    val filesExtracted: Int = 0,
    val bytesExtracted: Long = 0L,
    val currentEntry: String = ""
)

data class ExtractionSummary(
    val filesExtracted: Int,
    val bytesExtracted: Long,
    val rootDir: File
)

/**
 * Pure-Java tar.xz / tar.gz extractor (no NDK/C++ required).
 * Safely extracts real Debian rootfs files, configs, dpkg status, and directory
 * structure into app-internal storage while strictly blocking path traversal.
 */
class RootfsExtractor(
    private val workspace: DebianWorkspaceManager
) {
    private val markerFile: File
        get() = File(workspace.etcDir, ".rootfs_extracted_sha")

    fun isExtracted(): Boolean {
        val osRelease = File(workspace.etcDir, "os-release")
        val dpkgStatus = File(workspace.workspaceRoot, "var/lib/dpkg/status")
        return osRelease.exists() && dpkgStatus.exists() && markerFile.exists()
    }

    suspend fun extractRealRootfs(
        archiveFile: File,
        sha256: String,
        onProgress: (ExtractionProgress) -> Unit = {}
    ): Result<ExtractionSummary> = withContext(Dispatchers.IO) {
        runCatching {
            require(archiveFile.exists() && archiveFile.length() > 0L) {
                "Archive file not found on disk: ${archiveFile.name}"
            }
            workspace.ensureBaseDirectories()
            val rootDir = workspace.workspaceRoot
            val rootCanonical = rootDir.canonicalPath

            var filesCount = 0
            var bytesCount = 0L
            var lastEmitMs = 0L

            val header = ByteArray(6)
            FileInputStream(archiveFile).use { it.read(header) }
            val isXz = header[0] == 0xFD.toByte() && header[1] == 0x37.toByte() && header[2] == 0x7A.toByte()

            BufferedInputStream(FileInputStream(archiveFile), 64 * 1024).use { buffered ->
                val decompressed = if (isXz) XZInputStream(buffered) else GZIPInputStream(buffered)
                decompressed.use { decompStream ->
                    TarArchiveInputStream(decompStream).use { tarIn ->
                        var entry: TarArchiveEntry?
                        val buffer = ByteArray(32 * 1024)
                        while (tarIn.nextEntry.also { entry = it } != null) {
                            currentCoroutineContext().ensureActive()
                            val current = entry ?: continue
                            val cleanName = current.name
                                .removePrefix("./")
                                .removePrefix("/")
                            if (cleanName.isBlank()) continue

                            // Skip kernel virtual filesystems & device nodes
                            if (cleanName.startsWith("dev/") || cleanName.startsWith("proc/") || cleanName.startsWith("sys/")) {
                                continue
                            }
                            // Only extract core configs, package database, docs, home, and directory metadata
                            // so extraction finishes quickly and stays friendly to mobile storage
                            if (!shouldExtractPath(cleanName)) continue

                            val outFile = File(rootDir, cleanName)
                            val outCanonical = runCatching { outFile.canonicalPath }.getOrNull() ?: continue
                            if (!outCanonical.startsWith("$rootCanonical${File.separator}") && outCanonical != rootCanonical) {
                                // Strictly block Zip-Slip / path traversal entries
                                continue
                            }

                            when {
                                current.isDirectory -> {
                                    outFile.mkdirs()
                                }
                                current.isFile -> {
                                    if (bytesCount + current.size > MAX_EXTRACTED_BYTES) continue
                                    outFile.parentFile?.mkdirs()
                                    FileOutputStream(outFile).use { out ->
                                        var read: Int
                                        while (tarIn.read(buffer).also { read = it } != -1) {
                                            out.write(buffer, 0, read)
                                            bytesCount += read
                                        }
                                    }
                                    filesCount++
                                }
                                else -> Unit // Skip FIFOs/char devices/symlinks safely on app_data_file
                            }

                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 150L) {
                                lastEmitMs = now
                                onProgress(
                                    ExtractionProgress(
                                        filesExtracted = filesCount,
                                        bytesExtracted = bytesCount,
                                        currentEntry = cleanName.take(40)
                                    )
                                )
                            }
                        }
                    }
                }
            }

            markerFile.parentFile?.mkdirs()
            markerFile.writeText(sha256.ifBlank { archiveFile.length().toString() })
            onProgress(
                ExtractionProgress(
                    filesExtracted = filesCount,
                    bytesExtracted = bytesCount,
                    currentEntry = "Complete"
                )
            )
            ExtractionSummary(filesCount, bytesCount, rootDir)
        }
    }

    private fun shouldExtractPath(path: String): Boolean {
        return path.startsWith("etc/") ||
            path.startsWith("var/lib/dpkg/") ||
            path.startsWith("var/lib/apt/") ||
            path.startsWith("var/cache/apt/") ||
            path.startsWith("usr/share/base-files/") ||
            path.startsWith("usr/share/common-licenses/") ||
            path.startsWith("root/") ||
            path.startsWith("home/") ||
            path == "etc" ||
            path == "var" ||
            path == "var/lib" ||
            path == "var/lib/dpkg" ||
            path == "var/lib/apt"
    }

    companion object {
        private const val MAX_EXTRACTED_BYTES = 180L * 1024L * 1024L
    }
}
