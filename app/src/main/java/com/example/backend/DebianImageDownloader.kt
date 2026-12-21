package com.example.backend

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

enum class ImageStage {
    NOT_INSTALLED,
    DOWNLOADING,
    PAUSED,
    VERIFYING_SHA256,
    READY,
    ERROR
}

data class ImageDownloadProgress(
    val stage: ImageStage,
    val progress: Float = 0f,
    val downloadedBytes: Long = 0L,
    val totalBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val computedSha256: String = "",
    val errorMessage: String? = null
)

data class ResolvedImageResult(
    val file: File,
    val resolvedUrl: String,
    val versionLabel: String,
    val sha256: String,
    val extractionSummary: ExtractionSummary? = null
)

private data class ResolvedTarget(
    val tarballUrl: String,
    val sha256SumsUrl: String?,
    val versionLabel: String
)

class DebianImageDownloader(
    private val context: Context
) {
    private val workspace = DebianWorkspaceManager(context)

    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    fun getImagesDir(): File = File(context.filesDir, "debian_images").apply { mkdirs() }

    fun getTargetFile(fileName: String = "debian-arm64-rootfs.tar.xz"): File {
        val imagesDir = getImagesDir()
        val sanitized = sanitizeArchiveLeafName(fileName, "debian-arm64-rootfs.tar.xz")
        val candidate = File(imagesDir, sanitized)
        val baseCanonical = imagesDir.canonicalPath
        val targetCanonical = candidate.canonicalPath
        require(targetCanonical.startsWith("$baseCanonical${File.separator}")) {
            "Invalid archive path outside images directory."
        }
        return candidate
    }

    /**
     * Resolves official Linux Containers directory URLs (e.g.
     * https://images.linuxcontainers.org/images/debian/trixie/arm64/default/)
     * to the latest live rootfs.tar.xz build and its published SHA256SUMS file.
     */
    private fun resolveDownloadTarget(rawUrl: String): ResolvedTarget {
        val trimmed = rawUrl.trim()
        val lxcMatch = LXC_DIR_REGEX.find(trimmed)
            ?: return ResolvedTarget(trimmed, null, labelFromUrl(trimmed))

        val release = lxcMatch.groupValues[1]
        val arch = lxcMatch.groupValues[2]
        val variant = lxcMatch.groupValues[3]
        val prefix = "debian;$release;$arch;$variant;"

        val request = Request.Builder()
            .url(LXC_INDEX_USER_URL)
            .header("User-Agent", "DebTerm-Android/1.0")
            .build()

        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IllegalStateException("Could not reach image catalog (HTTP ${response.code}).")
            }
            val bodyText = response.body?.string().orEmpty()
            val latestEntry = bodyText.lineSequence()
                .filter { it.startsWith(prefix) }
                .map { it.split(';') }
                .filter { it.size >= 6 && it[5].isNotBlank() }
                .maxByOrNull { it[4] }
                ?: throw IllegalStateException("No Debian $release ($arch/$variant) build found in Linux Containers index.")

            val buildDate = latestEntry[4]
            val relPath = latestEntry[5].trimStart('/').trimEnd('/')
            val baseUrl = "https://images.linuxcontainers.org/$relPath"
            val label = "Debian ${release.replaceFirstChar { it.uppercase() }} ($arch · $buildDate)"
            return ResolvedTarget(
                tarballUrl = "$baseUrl/rootfs.tar.xz",
                sha256SumsUrl = "$baseUrl/SHA256SUMS",
                versionLabel = label
            )
        }
    }

    private fun fetchPublishedSha256(sha256SumsUrl: String?, archiveFileName: String): String? {
        if (sha256SumsUrl.isNullOrBlank()) return null
        return runCatching {
            val req = Request.Builder()
                .url(sha256SumsUrl)
                .header("User-Agent", "DebTerm-Android/1.0")
                .build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return@use null
                val body = resp.body?.string().orEmpty()
                body.lineSequence()
                    .map { it.trim() }
                    .firstOrNull { line ->
                        line.endsWith(" $archiveFileName") || line.endsWith("*$archiveFileName") ||
                            line.endsWith(" rootfs.tar.xz") || line.endsWith("*rootfs.tar.xz")
                    }
                    ?.substringBefore(' ')
                    ?.lowercase()
                    ?.takeIf { it.length == 64 }
            }
        }.getOrNull()
    }

    /**
     * Streams a real external Debian arm64 rootfs tarball into app-internal storage,
     * validates archive magic bytes, verifies SHA-256 against the user checksum or the
     * official SHA256SUMS file, and initializes the real on-disk workspace.
     */
    suspend fun downloadAndVerify(
        url: String,
        expectedSha256: String,
        startupScript: String,
        onProgress: (ImageDownloadProgress) -> Unit
    ): Result<ResolvedImageResult> = withContext(Dispatchers.IO) {
        try {
            onProgress(ImageDownloadProgress(stage = ImageStage.DOWNLOADING, progress = 0f))

            val trimmedUrl = url.trim()
            require(
                trimmedUrl.startsWith("https://", ignoreCase = true) ||
                    trimmedUrl.startsWith("http://", ignoreCase = true)
            ) {
                "Only http:// and https:// URLs are supported for rootfs downloads."
            }

            val target = resolveDownloadTarget(trimmedUrl)
            require(
                target.tarballUrl.startsWith("https://", ignoreCase = true) ||
                    target.tarballUrl.startsWith("http://", ignoreCase = true)
            ) {
                "Resolved rootfs URL must use http:// or https://."
            }
            val fileName = safeFileNameFromUrl(target.tarballUrl)
            val targetFile = getTargetFile(fileName)
            val partFile = File(targetFile.parentFile, "${targetFile.name}.part")
            val existingBytes = if (partFile.exists()) partFile.length() else 0L

            val requestBuilder = Request.Builder()
                .url(target.tarballUrl)
                .header("User-Agent", "DebTerm-Android/1.0")
            if (existingBytes > 0L) {
                requestBuilder.header("Range", "bytes=$existingBytes-")
            }

            client.newCall(requestBuilder.build()).execute().use { response ->
                if (response.code == 416 && partFile.exists()) {
                    partFile.delete()
                    return@withContext downloadAndVerify(url, expectedSha256, startupScript, onProgress)
                }
                if (!response.isSuccessful && response.code != 206) {
                    return@withContext Result.failure(
                        IllegalStateException("HTTP ${response.code}: ${response.message.ifBlank { "Download failed" }}")
                    )
                }

                val isResume = response.code == 206 && existingBytes > 0L
                val body = response.body ?: return@withContext Result.failure(
                    IllegalStateException("Empty response body from server.")
                )
                val contentLength = body.contentLength()
                val totalBytes = if (isResume && contentLength > 0L) {
                    existingBytes + contentLength
                } else {
                    contentLength.coerceAtLeast(0L)
                }

                var downloaded = if (isResume) existingBytes else 0L
                var windowBytes = 0L
                var windowStartMs = System.currentTimeMillis()
                var lastEmitMs = 0L
                var currentSpeed = 0L
                val buffer = ByteArray(32 * 1024)

                FileOutputStream(partFile, isResume).use { output ->
                    body.byteStream().use { input ->
                        var read: Int
                        while (input.read(buffer).also { read = it } != -1) {
                            currentCoroutineContext().ensureActive()
                            output.write(buffer, 0, read)
                            downloaded += read
                            windowBytes += read
                            val now = System.currentTimeMillis()
                            val elapsed = (now - windowStartMs).coerceAtLeast(1L)
                            if (elapsed >= 400L) {
                                currentSpeed = (windowBytes * 1000L) / elapsed
                                windowBytes = 0L
                                windowStartMs = now
                            }
                            if (now - lastEmitMs >= 100L || (totalBytes > 0L && downloaded == totalBytes)) {
                                lastEmitMs = now
                                val fraction = if (totalBytes > 0L) {
                                    (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                                } else 0f
                                onProgress(
                                    ImageDownloadProgress(
                                        stage = ImageStage.DOWNLOADING,
                                        progress = fraction,
                                        downloadedBytes = downloaded,
                                        totalBytes = totalBytes,
                                        speedBytesPerSec = currentSpeed
                                    )
                                )
                            }
                        }
                    }
                }

                onProgress(
                    ImageDownloadProgress(
                        stage = ImageStage.VERIFYING_SHA256,
                        progress = 1f,
                        downloadedBytes = downloaded,
                        totalBytes = totalBytes.coerceAtLeast(downloaded)
                    )
                )

                // Confirm downloaded bytes are a real XZ or GZIP tarball archive
                if (!hasValidArchiveHeader(partFile)) {
                    partFile.delete()
                    return@withContext Result.failure(
                        IllegalStateException("Downloaded file is not a valid .tar.xz or .tar.gz archive.")
                    )
                }

                val digest = computeSha256(partFile)
                val manualExpected = expectedSha256.trim().lowercase()
                val officialExpected = if (manualExpected.isEmpty()) {
                    fetchPublishedSha256(target.sha256SumsUrl, target.tarballUrl.substringAfterLast('/'))
                } else null
                val checkAgainst = manualExpected.ifEmpty { officialExpected.orEmpty() }

                if (checkAgainst.isNotEmpty() && digest.lowercase() != checkAgainst) {
                    partFile.delete()
                    return@withContext Result.failure(
                        IllegalStateException(
                            "SHA-256 verification failed.\nExpected: ${checkAgainst.take(16)}…\nGot: ${digest.take(16)}…"
                        )
                    )
                }

                if (targetFile.exists()) targetFile.delete()
                if (!partFile.renameTo(targetFile)) {
                    partFile.copyTo(targetFile, overwrite = true)
                    partFile.delete()
                }

                // Initialize real app-internal workspace directory & metadata manifest
                workspace.initializeFromVerifiedImage(
                    archiveFile = targetFile,
                    versionLabel = target.versionLabel,
                    sourceUrl = target.tarballUrl,
                    sha256 = digest,
                    startupScript = startupScript
                )

                // Extract real Debian rootfs configs & dpkg package database
                val extractor = RootfsExtractor(workspace)
                onProgress(
                    ImageDownloadProgress(
                        stage = ImageStage.VERIFYING_SHA256,
                        progress = 1f,
                        downloadedBytes = targetFile.length(),
                        totalBytes = targetFile.length(),
                        computedSha256 = digest
                    )
                )
                val extractResult = extractor.extractRealRootfs(targetFile, digest)
                val summary = extractResult.getOrElse { err ->
                    return@withContext Result.failure(
                        IllegalStateException("Rootfs extraction failed: ${err.message}", err)
                    )
                }

                onProgress(
                    ImageDownloadProgress(
                        stage = ImageStage.READY,
                        progress = 1f,
                        downloadedBytes = targetFile.length(),
                        totalBytes = targetFile.length(),
                        computedSha256 = digest
                    )
                )
                Result.success(
                    ResolvedImageResult(
                        file = targetFile,
                        resolvedUrl = target.tarballUrl,
                        versionLabel = target.versionLabel,
                        sha256 = digest,
                        extractionSummary = summary
                    )
                )
            }
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Result.failure(t)
        }
    }

    /**
     * Imports a user-selected local Debian rootfs tarball (.tar.xz or .tar.gz)
     * via Storage Access Framework URI, validates archive magic bytes, verifies
     * SHA-256 when provided, and extracts real Debian metadata into app storage.
     */
    suspend fun importLocalArchive(
        uri: Uri,
        displayName: String,
        expectedSha256: String,
        startupScript: String,
        onProgress: (ImageDownloadProgress) -> Unit
    ): Result<ResolvedImageResult> = withContext(Dispatchers.IO) {
        try {
            val safeName = sanitizeArchiveLeafName(
                displayName.substringAfterLast('/'),
                "debian-trixie-arm64-rootfs.tar.xz"
            )
            val targetFile = getTargetFile(safeName)
            val partFile = File(targetFile.parentFile, "${targetFile.name}.part")

            onProgress(ImageDownloadProgress(stage = ImageStage.DOWNLOADING, progress = 0f))

            val totalBytes = runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
            }.getOrDefault(0L).coerceAtLeast(0L)

            val input = context.contentResolver.openInputStream(uri)
                ?: return@withContext Result.failure(IllegalStateException("Could not open selected archive."))

            var copied = 0L
            var lastEmitMs = 0L
            val buffer = ByteArray(32 * 1024)
            input.use { src ->
                FileOutputStream(partFile, false).use { dst ->
                    var read: Int
                    while (src.read(buffer).also { read = it } != -1) {
                        currentCoroutineContext().ensureActive()
                        dst.write(buffer, 0, read)
                        copied += read
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 100L || (totalBytes > 0L && copied == totalBytes)) {
                            lastEmitMs = now
                            val fraction = if (totalBytes > 0L) {
                                (copied.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                            } else 0.5f
                            onProgress(
                                ImageDownloadProgress(
                                    stage = ImageStage.DOWNLOADING,
                                    progress = fraction,
                                    downloadedBytes = copied,
                                    totalBytes = totalBytes
                                )
                            )
                        }
                    }
                }
            }

            onProgress(
                ImageDownloadProgress(
                    stage = ImageStage.VERIFYING_SHA256,
                    progress = 1f,
                    downloadedBytes = copied,
                    totalBytes = copied
                )
            )

            if (!hasValidArchiveHeader(partFile)) {
                partFile.delete()
                return@withContext Result.failure(
                    IllegalStateException("Selected file is not a valid .tar.xz or .tar.gz archive.")
                )
            }

            val digest = computeSha256(partFile)
            val expected = expectedSha256.trim().lowercase()
            if (expected.isNotEmpty() && digest.lowercase() != expected) {
                partFile.delete()
                return@withContext Result.failure(
                    IllegalStateException(
                        "SHA-256 verification failed.\nExpected: ${expected.take(16)}…\nGot: ${digest.take(16)}…"
                    )
                )
            }

            if (targetFile.exists()) targetFile.delete()
            if (!partFile.renameTo(targetFile)) {
                partFile.copyTo(targetFile, overwrite = true)
                partFile.delete()
            }

            val versionLabel = labelFromUrl(safeName)
            workspace.initializeFromVerifiedImage(
                archiveFile = targetFile,
                versionLabel = versionLabel,
                sourceUrl = "local://$safeName",
                sha256 = digest,
                startupScript = startupScript
            )
            val extractResult = RootfsExtractor(workspace).extractRealRootfs(targetFile, digest)
            val summary = extractResult.getOrElse { err ->
                return@withContext Result.failure(
                    IllegalStateException("Rootfs extraction failed: ${err.message}", err)
                )
            }

            onProgress(
                ImageDownloadProgress(
                    stage = ImageStage.READY,
                    progress = 1f,
                    downloadedBytes = targetFile.length(),
                    totalBytes = targetFile.length(),
                    computedSha256 = digest
                )
            )
            Result.success(
                ResolvedImageResult(
                    file = targetFile,
                    resolvedUrl = "local://$safeName",
                    versionLabel = versionLabel,
                    sha256 = digest,
                    extractionSummary = summary
                )
            )
        } catch (t: Throwable) {
            if (t is kotlinx.coroutines.CancellationException) throw t
            Result.failure(t)
        }
    }

    fun deleteImageFiles() {
        getImagesDir().listFiles()?.forEach { it.delete() }
        workspace.clearWorkspaceManifest()
    }

    private fun hasValidArchiveHeader(file: File): Boolean {
        if (!file.exists() || file.length() < 6L) return false
        val header = ByteArray(6)
        file.inputStream().use { input ->
            if (input.read(header) < 6) return false
        }
        val isXz = header[0] == 0xFD.toByte() && header[1] == 0x37.toByte() &&
            header[2] == 0x7A.toByte() && header[3] == 0x58.toByte() &&
            header[4] == 0x5A.toByte() && header[5] == 0x00.toByte()
        val isGzip = header[0] == 0x1F.toByte() && header[1] == 0x8B.toByte()
        return isXz || isGzip
    }

    private fun computeSha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(32 * 1024)
            var read: Int
            while (input.read(buffer).also { read = it } != -1) {
                md.update(buffer, 0, read)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun safeFileNameFromUrl(url: String): String = when {
        url.contains("trixie", ignoreCase = true) -> "debian-trixie-arm64-rootfs.tar.xz"
        url.contains("bookworm", ignoreCase = true) -> "debian-bookworm-arm64-rootfs.tar.xz"
        else -> {
            val rawLeaf = url
                .substringBefore('#')
                .substringBefore('?')
                .substringAfterLast('/')
            sanitizeArchiveLeafName(rawLeaf, "debian-arm64-rootfs.tar.xz")
        }
    }

    private fun sanitizeArchiveLeafName(raw: String, fallback: String): String {
        val cleaned = raw
            .replace('\\', '_')
            .substringAfterLast('/')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .take(120)
        return if (cleaned.isBlank() || cleaned == "." || cleaned == ".." || cleaned.startsWith(".")) {
            fallback
        } else {
            cleaned
        }
    }

    private fun labelFromUrl(url: String): String = when {
        url.contains("trixie", ignoreCase = true) -> "Debian 13 (Trixie) arm64"
        url.contains("bookworm", ignoreCase = true) -> "Debian 12 (Bookworm) arm64"
        else -> "Debian arm64 Custom Image"
    }

    companion object {
        private const val LXC_INDEX_USER_URL = "https://images.linuxcontainers.org/meta/1.0/index-user"
        private val LXC_DIR_REGEX = Regex(
            "^https?://images\\.linuxcontainers\\.org/images/debian/([^/]+)/([^/]+)/([^/]+)/?$"
        )
    }
}
