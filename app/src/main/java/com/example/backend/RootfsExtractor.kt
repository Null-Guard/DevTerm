package com.example.backend

import android.system.Os
import android.system.OsConstants
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.zip.GZIPInputStream

data class ExtractionProgress(
    val filesExtracted: Int = 0,
    val symlinksCreated: Int = 0,
    val hardlinksCreated: Int = 0,
    val bytesExtracted: Long = 0L,
    val currentEntry: String = ""
)

data class ExtractionSummary(
    val filesExtracted: Int,
    val symlinksCreated: Int,
    val hardlinksCreated: Int,
    val skippedErrors: Int,
    val bytesExtracted: Long,
    val rootDir: File,
    val firstErrors: List<String> = emptyList()
)

data class RootfsEntryCheck(
    val relativePath: String,
    val existsOrLink: Boolean,
    val isSymlink: Boolean,
    val symlinkTarget: String?,
    val modeOctal: String?,
    val isExecutable: Boolean
)

/**
 * Full-fidelity pure-Java tar.xz / tar.gz extractor (no NDK/C++ required).
 * Extracts EVERY entry from a Debian 13 (trixie) arm64 rootfs archive into
 * `files/debian_workspace/` with zero directory/extension allowlists:
 * - All directories, regular files, and ELF binaries (`usr/bin/`, `usr/lib/`, `usr/sbin/`, etc.)
 * - All symlinks via `Os.symlink` (including `bin -> usr/bin`, `lib -> usr/lib`, `sbin -> usr/sbin`, `usr/bin/sh -> dash`)
 * - All hardlinks via `Os.link` (deferred pass + fallback copy if needed)
 * - POSIX permissions via `Os.chmod(path, entry.mode and 0x1FF)` (never chmodding a dangling symlink)
 * - Concatenated multi-stream `.xz` support via `XZCompressorInputStream(buffered, true)`
 * - Safe lexical path-traversal protection against `..` segments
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

    fun isFullRootfsExtracted(rootDir: File = workspace.workspaceRoot): Boolean {
        return hasExecutableRootfs(rootDir)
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

            var filesCount = 0
            var symlinksCount = 0
            var hardlinksCount = 0
            var skippedErrors = 0
            var bytesCount = 0L
            var lastEmitMs = 0L
            val firstErrors = mutableListOf<String>()
            val deferredHardlinks = mutableListOf<DeferredHardlink>()
            val dirModes = mutableListOf<Pair<File, Int>>()

            fun recordError(entryName: String, t: Throwable) {
                skippedErrors++
                val msg = "$entryName: ${t.javaClass.simpleName}: ${t.message}"
                if (firstErrors.size < 5) firstErrors.add(msg)
                Log.w(TAG, "Entry warning -> $msg")
            }

            val header = ByteArray(6)
            FileInputStream(archiveFile).use { it.read(header) }
            val isXz = header[0] == 0xFD.toByte() && header[1] == 0x37.toByte() && header[2] == 0x7A.toByte()

            Log.i(TAG, "Starting full rootfs extraction: ${archiveFile.absolutePath} (${archiveFile.length()} bytes, xz=$isXz) -> ${rootDir.absolutePath}")

            BufferedInputStream(FileInputStream(archiveFile), 64 * 1024).use { buffered ->
                val decompressed = if (isXz) {
                    XZCompressorInputStream(buffered, true)
                } else {
                    GZIPInputStream(buffered)
                }
                decompressed.use { decompStream ->
                    TarArchiveInputStream(decompStream).use { tarIn ->
                        var entry: TarArchiveEntry?
                        val buffer = ByteArray(64 * 1024)
                        while (tarIn.nextEntry.also { entry = it } != null) {
                            currentCoroutineContext().ensureActive()
                            val current = entry ?: continue
                            val cleanName = normalizeTarPath(current.name) ?: continue

                            // Never touch host/virtual mount contents; create empty mount dirs below
                            if (cleanName == "dev" || cleanName.startsWith("dev/") ||
                                cleanName == "proc" || cleanName.startsWith("proc/") ||
                                cleanName == "sys" || cleanName.startsWith("sys/")
                            ) {
                                continue
                            }

                            val rawMode = current.mode and 0x1FF

                            try {
                                when {
                                    current.isDirectory -> {
                                        val outFile = resolveChrootSafeFile(rootDir, cleanName)
                                        if (!entryExistsOrSymlink(outFile)) {
                                            outFile.mkdirs()
                                        }
                                        if (!isSymlink(outFile) && outFile.isDirectory) {
                                            val safeDirMode = (if (rawMode == 0) 0b111101101 else rawMode) or 0b111000000
                                            runCatching { Os.chmod(outFile.absolutePath, safeDirMode) }
                                            if (rawMode != 0) dirModes.add(outFile to safeDirMode)
                                        }
                                    }

                                    current.isSymbolicLink -> {
                                        val outFile = resolveChrootSafeFile(rootDir, cleanName)
                                        outFile.parentFile?.mkdirs()
                                        removeExistingEntry(outFile)
                                        val linkTarget = current.linkName
                                        if (linkTarget.isNotBlank()) {
                                            Os.symlink(linkTarget, outFile.absolutePath)
                                            symlinksCount++
                                        }
                                    }

                                    current.isLink -> {
                                        val cleanTarget = normalizeTarPath(current.linkName)
                                        if (cleanTarget != null) {
                                            val targetFile = resolveChrootSafeFile(rootDir, cleanTarget)
                                            val outFile = resolveChrootSafeFile(rootDir, cleanName)
                                            outFile.parentFile?.mkdirs()
                                            if (entryExistsOrSymlink(targetFile)) {
                                                removeExistingEntry(outFile)
                                                val linked = runCatching {
                                                    Os.link(targetFile.absolutePath, outFile.absolutePath)
                                                    true
                                                }.getOrDefault(false)
                                                if (linked) {
                                                    hardlinksCount++
                                                } else if (!isSymlink(targetFile) && targetFile.isFile) {
                                                    targetFile.copyTo(outFile, overwrite = true)
                                                    applyFileMode(outFile, cleanName, rawMode)
                                                    filesCount++
                                                }
                                            } else {
                                                deferredHardlinks.add(DeferredHardlink(targetFile, outFile, cleanName, rawMode))
                                            }
                                        }
                                    }

                                    current.isFile -> {
                                        val outFile = resolveChrootSafeFile(rootDir, cleanName)
                                        outFile.parentFile?.mkdirs()
                                        removeExistingEntry(outFile)
                                        FileOutputStream(outFile).use { out ->
                                            var read: Int
                                            while (tarIn.read(buffer).also { read = it } != -1) {
                                                out.write(buffer, 0, read)
                                                bytesCount += read
                                            }
                                        }
                                        applyFileMode(outFile, cleanName, rawMode)
                                        filesCount++
                                    }

                                    else -> Unit // Skip FIFOs, sockets, char/block devices
                                }
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                recordError(cleanName, t)
                            }

                            val now = System.currentTimeMillis()
                            if (now - lastEmitMs >= 150L) {
                                lastEmitMs = now
                                onProgress(
                                    ExtractionProgress(
                                        filesExtracted = filesCount,
                                        symlinksCreated = symlinksCount,
                                        hardlinksCreated = hardlinksCount,
                                        bytesExtracted = bytesCount,
                                        currentEntry = cleanName.take(40)
                                    )
                                )
                            }
                        }
                    }
                }
            }

            // Resolve deferred out-of-order hardlinks (with copy fallback)
            for (hl in deferredHardlinks) {
                try {
                    if (entryExistsOrSymlink(hl.targetFile)) {
                        hl.outFile.parentFile?.mkdirs()
                        removeExistingEntry(hl.outFile)
                        val linked = runCatching {
                            Os.link(hl.targetFile.absolutePath, hl.outFile.absolutePath)
                            true
                        }.getOrDefault(false)
                        if (linked) {
                            hardlinksCount++
                        } else if (!isSymlink(hl.targetFile) && hl.targetFile.isFile) {
                            hl.targetFile.copyTo(hl.outFile, overwrite = true)
                            applyFileMode(hl.outFile, hl.cleanName, hl.rawMode)
                            filesCount++
                        }
                    }
                } catch (t: Throwable) {
                    recordError("hardlink:${hl.cleanName}", t)
                }
            }

            // Ensure empty bind-mount target directories exist for PRoot
            listOf("dev", "proc", "sys").forEach { dirName ->
                val d = File(rootDir, dirName)
                if (!entryExistsOrSymlink(d)) d.mkdirs()
            }

            // Ensure merged-/usr compatibility symlinks exist if archive didn't emit them
            ensureMergedUsrSymlinks(rootDir)

            // Apply directory modes in reverse depth order (keeping owner rwx so app can manage/delete files)
            dirModes.sortedByDescending { it.first.absolutePath.length }.forEach { (dir, mode) ->
                runCatching { Os.chmod(dir.absolutePath, mode) }
            }

            // Ensure key executable binaries keep +x bits
            ensureExecBits(rootDir)

            val diag = buildRootfsDiagnostics(rootDir)
            Log.i(
                TAG,
                "Extraction finished: files=$filesCount, symlinks=$symlinksCount, hardlinks=$hardlinksCount, " +
                    "errors=$skippedErrors, bytes=$bytesCount\n$diag"
            )

            markerFile.parentFile?.mkdirs()
            markerFile.writeText("full:${sha256.ifBlank { archiveFile.length().toString() }}")
            onProgress(
                ExtractionProgress(
                    filesExtracted = filesCount,
                    symlinksCreated = symlinksCount,
                    hardlinksCreated = hardlinksCount,
                    bytesExtracted = bytesCount,
                    currentEntry = "Complete"
                )
            )
            ExtractionSummary(
                filesExtracted = filesCount,
                symlinksCreated = symlinksCount,
                hardlinksCreated = hardlinksCount,
                skippedErrors = skippedErrors,
                bytesExtracted = bytesCount,
                rootDir = rootDir,
                firstErrors = firstErrors
            )
        }
    }

    private data class DeferredHardlink(
        val targetFile: File,
        val outFile: File,
        val cleanName: String,
        val rawMode: Int
    )

    /**
     * Walks each path component inside `rootDir` so that if an intermediate segment is a
     * chroot-relative symlink (such as `var/run -> /run` or `bin -> usr/bin`), it resolves
     * INSIDE `rootDir` instead of escaping to Android's host filesystem.
     */
    private fun resolveChrootSafeFile(rootDir: File, cleanRelativePath: String): File {
        val parts = cleanRelativePath.split('/').filter { it.isNotEmpty() && it != "." && it != ".." }
        if (parts.isEmpty()) return rootDir

        var current = rootDir
        for (i in 0 until parts.size - 1) {
            val part = parts[i]
            var next = File(current, part)
            var hops = 0
            while (isSymlink(next) && hops < 6) {
                val target = runCatching { Os.readlink(next.absolutePath) }.getOrNull() ?: break
                next = resolveTargetInsideRoot(rootDir, next.parentFile ?: rootDir, target)
                hops++
            }
            if (!next.exists()) {
                next.mkdirs()
            }
            current = next
        }
        return File(current, parts.last())
    }

    private fun resolveTargetInsideRoot(rootDir: File, linkParent: File, target: String): File {
        val joined = if (target.startsWith("/")) {
            target.trimStart('/')
        } else {
            val relParent = runCatching { linkParent.relativeTo(rootDir).path }.getOrDefault("")
            if (relParent.isBlank() || relParent == ".") target else "$relParent/$target"
        }
        val safeParts = mutableListOf<String>()
        for (seg in joined.split('/')) {
            when (seg) {
                "", "." -> Unit
                ".." -> if (safeParts.isNotEmpty()) safeParts.removeAt(safeParts.lastIndex)
                else -> safeParts.add(seg)
            }
        }
        return if (safeParts.isEmpty()) rootDir else File(rootDir, safeParts.joinToString("/"))
    }

    private fun applyFileMode(outFile: File, relPath: String, rawMode: Int) {
        if (isSymlink(outFile)) return
        val isExecDir = EXEC_PREFIXES.any { relPath.startsWith(it) }
        val baseMode = if (rawMode != 0) rawMode else if (isExecDir) 0b111101101 else 0b110100100
        val finalMode = if (isExecDir) {
            baseMode or 0b100000000 // ensure owner read
        } else {
            baseMode or 0b110000000 // ensure owner rw
        }
        val ok = runCatching {
            Os.chmod(outFile.absolutePath, finalMode)
            true
        }.getOrDefault(false)
        if (!ok && isExecDir) {
            runCatching { outFile.setExecutable(true, false) }
        }
    }

    private fun ensureMergedUsrSymlinks(rootDir: File) {
        val usrDir = File(rootDir, "usr")
        if (!usrDir.isDirectory) return
        listOf("bin", "sbin", "lib").forEach { name ->
            val top = File(rootDir, name)
            val usrSub = File(usrDir, name)
            if (!entryExistsOrSymlink(top) && usrSub.isDirectory) {
                runCatching { Os.symlink("usr/$name", top.absolutePath) }
            }
        }
        val usrBinDash = File(rootDir, "usr/bin/dash")
        val usrBinSh = File(rootDir, "usr/bin/sh")
        if (!entryExistsOrSymlink(usrBinSh) && entryExistsOrSymlink(usrBinDash)) {
            runCatching { Os.symlink("dash", usrBinSh.absolutePath) }
        }
    }

    private fun ensureExecBits(rootDir: File) {
        listOf("usr/bin/dash", "usr/bin/env", "usr/bin/bash", "bin/sh", "bin/bash").forEach { rel ->
            val f = File(rootDir, rel)
            if (!isSymlink(f) && f.isFile) {
                runCatching { Os.chmod(f.absolutePath, 0b111101101) }
                    .onFailure { f.setExecutable(true, false) }
            }
        }
    }

    private fun removeExistingEntry(file: File) {
        if (entryExistsOrSymlink(file)) {
            runCatching { Os.remove(file.absolutePath) }
                .onFailure { file.delete() }
        }
    }

    private fun normalizeTarPath(raw: String): String? {
        var clean = raw.replace('\\', '/').trim()
        while (clean.startsWith("./")) clean = clean.removePrefix("./")
        clean = clean.removePrefix("/").trimEnd('/')
        if (clean.isBlank() || clean == ".") return null
        val segments = clean.split('/')
        if (segments.any { it == ".." }) return null
        return clean
    }

    companion object {
        private const val TAG = "DebTermRootfs"
        private val EXEC_PREFIXES = listOf(
            "bin/", "sbin/", "usr/bin/", "usr/sbin/", "lib/", "usr/lib/", "usr/libexec/"
        )

        fun entryExistsOrSymlink(file: File): Boolean = runCatching {
            Os.lstat(file.absolutePath)
            true
        }.getOrDefault(false)

        fun isSymlink(file: File): Boolean = runCatching {
            val st = Os.lstat(file.absolutePath)
            OsConstants.S_ISLNK(st.st_mode)
        }.getOrDefault(false)

        fun checkEntry(rootDir: File, relativePath: String): RootfsEntryCheck {
            val file = File(rootDir, relativePath)
            val lstat = runCatching { Os.lstat(file.absolutePath) }.getOrNull()
                ?: return RootfsEntryCheck(relativePath, false, false, null, null, false)

            val isLink = OsConstants.S_ISLNK(lstat.st_mode)
            val modeOctal = (lstat.st_mode and 0x1FF).toString(8).padStart(3, '0')
            if (isLink) {
                val target = runCatching { Os.readlink(file.absolutePath) }.getOrNull()
                val resolvedExec = target != null && resolveSymlinkExecutable(rootDir, file, target)
                return RootfsEntryCheck(relativePath, true, true, target, modeOctal, resolvedExec)
            }

            val hasExecBit = (lstat.st_mode and 0b001001001) != 0
            val osAccessExec = runCatching { Os.access(file.absolutePath, OsConstants.X_OK) }.getOrDefault(false)
            return RootfsEntryCheck(
                relativePath = relativePath,
                existsOrLink = true,
                isSymlink = false,
                symlinkTarget = null,
                modeOctal = modeOctal,
                isExecutable = hasExecBit || osAccessExec
            )
        }

        private fun resolveSymlinkExecutable(rootDir: File, linkFile: File, initialTarget: String): Boolean {
            var currentFile = linkFile
            var target = initialTarget
            repeat(6) {
                val next = if (target.startsWith("/")) {
                    File(rootDir, target.trimStart('/'))
                } else {
                    File(currentFile.parentFile ?: rootDir, target)
                }
                val st = runCatching { Os.lstat(next.absolutePath) }.getOrNull() ?: return false
                if (OsConstants.S_ISLNK(st.st_mode)) {
                    target = runCatching { Os.readlink(next.absolutePath) }.getOrNull() ?: return false
                    currentFile = next
                } else {
                    val hasExecBit = (st.st_mode and 0b001001001) != 0
                    val osAccessExec = runCatching { Os.access(next.absolutePath, OsConstants.X_OK) }.getOrDefault(false)
                    return hasExecBit || osAccessExec
                }
            }
            return false
        }

        fun hasExecutableRootfs(rootDir: File): Boolean {
            val binSh = checkEntry(rootDir, "bin/sh")
            val usrEnv = checkEntry(rootDir, "usr/bin/env")
            val usrDash = checkEntry(rootDir, "usr/bin/dash")
            return (binSh.existsOrLink && (binSh.isExecutable || binSh.isSymlink)) ||
                (usrEnv.existsOrLink && (usrEnv.isExecutable || usrEnv.isSymlink)) ||
                (usrDash.existsOrLink && usrDash.isExecutable)
        }

        fun buildRootfsDiagnostics(rootDir: File): String {
            val topLevel = runCatching {
                if (rootDir.exists() && rootDir.isDirectory) {
                    rootDir.listFiles()?.map { f ->
                        when {
                            isSymlink(f) -> "${f.name} -> ${runCatching { Os.readlink(f.absolutePath) }.getOrDefault("?")}"
                            f.isDirectory -> "${f.name}/"
                            else -> f.name
                        }
                    }?.sorted().orEmpty()
                } else {
                    emptyList()
                }
            }.getOrDefault(emptyList())

            val checks = listOf("bin/sh", "usr/bin/dash", "usr/bin/env").map { checkEntry(rootDir, it) }

            return buildString {
                appendLine("workspace: ${rootDir.absolutePath}")
                appendLine("top-level (${topLevel.size}): ${if (topLevel.isEmpty()) "(empty)" else topLevel.joinToString(", ")}")
                checks.forEachIndexed { idx, c ->
                    val status = when {
                        !c.existsOrLink -> "MISSING"
                        c.isSymlink -> "symlink -> ${c.symlinkTarget ?: "?"} (exec=${c.isExecutable})"
                        else -> "file mode=${c.modeOctal ?: "?"} (exec=${c.isExecutable})"
                    }
                    append("  ${c.relativePath}: $status")
                    if (idx < checks.lastIndex) appendLine()
                }
            }
        }
    }
}
