package com.example.backend

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.FileReader
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

data class DebianPackageInfo(
    val name: String,
    val version: String,
    val architecture: String,
    val section: String,
    val installedSizeKb: String,
    val description: String,
    val filename: String,
    val sha256: String,
    val mirrorBase: String,
    val rawStanza: String
)

data class UpgradablePackage(
    val installed: DebianPackageInfo,
    val candidate: DebianPackageInfo
)

data class AptIndexStats(
    val indexedPackageCount: Int,
    val repoFileCount: Int
)

/**
 * Real HTTP APT mirror & dpkg status client.
 * Reads the real /etc/apt/sources.list and /var/lib/dpkg/status extracted from
 * the user's downloaded Debian tarball and fetches live package indexes from
 * deb.debian.org / security.debian.org over HTTP. Zero simulated data.
 */
class DebianAptClient(
    private val workspace: DebianWorkspaceManager
) {
    private val client = OkHttpClient.Builder()
        .followRedirects(true)
        .followSslRedirects(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private val aptListsDir: File
        get() = File(workspace.workspaceRoot, "var/lib/apt/lists").apply { mkdirs() }

    val aptCacheDir: File
        get() = File(workspace.workspaceRoot, "var/cache/apt/archives").apply { mkdirs() }

    private val dpkgStatusFile: File
        get() = File(workspace.workspaceRoot, "var/lib/dpkg/status")

    private val sourcesListFile: File
        get() = File(workspace.etcDir, "apt/sources.list")

    suspend fun aptUpdate(onLine: suspend (String) -> Unit): Int = withContext(Dispatchers.IO) {
        val suite = detectReleaseSuite()
        val arch = "arm64"
        val targets = listOf(
            MirrorTarget(
                label = "deb.debian.org/debian $suite InRelease",
                urls = listOf("https://deb.debian.org/debian/dists/$suite/InRelease"),
                cacheName = "deb.debian.org_debian_dists_${suite}_InRelease"
            ),
            MirrorTarget(
                label = "deb.debian.org/debian $suite-updates InRelease",
                urls = listOf("https://deb.debian.org/debian/dists/$suite-updates/InRelease"),
                cacheName = "deb.debian.org_debian_dists_${suite}-updates_InRelease"
            ),
            MirrorTarget(
                label = "security.debian.org/debian-security $suite-security InRelease",
                urls = listOf("https://security.debian.org/debian-security/dists/$suite-security/InRelease"),
                cacheName = "security.debian.org_debian-security_dists_${suite}-security_InRelease"
            ),
            MirrorTarget(
                label = "deb.debian.org/debian $suite/main $arch Packages",
                urls = listOf(
                    "https://deb.debian.org/debian/dists/$suite/main/binary-$arch/Packages.xz",
                    "https://deb.debian.org/debian/dists/$suite/main/binary-$arch/Packages.gz"
                ),
                cacheName = "deb.debian.org_debian_dists_${suite}_main_binary-${arch}_Packages",
                isCompressed = true
            ),
            MirrorTarget(
                label = "deb.debian.org/debian $suite-updates/main $arch Packages",
                urls = listOf(
                    "https://deb.debian.org/debian/dists/$suite-updates/main/binary-$arch/Packages.xz",
                    "https://deb.debian.org/debian/dists/$suite-updates/main/binary-$arch/Packages.gz"
                ),
                cacheName = "deb.debian.org_debian_dists_${suite}-updates_main_binary-${arch}_Packages",
                isCompressed = true
            ),
            MirrorTarget(
                label = "security.debian.org/debian-security $suite-security/main $arch Packages",
                urls = listOf(
                    "https://security.debian.org/debian-security/dists/$suite-security/main/binary-$arch/Packages.xz",
                    "https://security.debian.org/debian-security/dists/$suite-security/main/binary-$arch/Packages.gz"
                ),
                cacheName = "security.debian.org_debian-security_dists_${suite}-security_main_binary-${arch}_Packages",
                isCompressed = true
            )
        )

        var totalBytes = 0L
        var failures = 0
        val startMs = System.currentTimeMillis()
        var hitCount = 0

        targets.forEach { target ->
            coroutineContext.ensureActive()
            hitCount++
            var succeeded = false
            var lastError = "network error"

            for (url in target.urls) {
                coroutineContext.ensureActive()
                try {
                    val req = Request.Builder()
                        .url(url)
                        .header("User-Agent", "DebTerm-APT/1.0")
                        .header("Accept-Encoding", "identity")
                        .build()
                    client.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) {
                            lastError = "HTTP ${resp.code}"
                            return@use
                        }
                        val body = resp.body ?: run {
                            lastError = "empty body"
                            return@use
                        }
                        val outFile = File(aptListsDir, target.cacheName)
                        val tmpFile = File(aptListsDir, "${target.cacheName}.tmp")
                        if (target.isCompressed) {
                            val ext = when {
                                url.endsWith(".xz", ignoreCase = true) -> ".xz"
                                else -> ".gz"
                            }
                            val arcTmp = File(aptListsDir, "${target.cacheName}$ext")
                            var dlBytes = 0L
                            var unpackedBytes = 0L
                            try {
                                FileOutputStream(arcTmp).use { out ->
                                    dlBytes = copyStreamCancellable(body.byteStream(), out) {
                                        coroutineContext.ensureActive()
                                    }
                                }
                                val streamIn = BufferedInputStream(arcTmp.inputStream(), IO_BUF_SIZE)
                                val decompressor = if (ext == ".xz") {
                                    XZCompressorInputStream(streamIn, true)
                                } else {
                                    GzipCompressorInputStream(streamIn, true)
                                }
                                decompressor.use { decIn ->
                                    FileOutputStream(tmpFile).use { out ->
                                        unpackedBytes = copyStreamCancellable(decIn, out) {
                                            coroutineContext.ensureActive()
                                        }
                                    }
                                }
                                replaceFile(tmpFile, outFile)
                            } finally {
                                arcTmp.delete()
                                tmpFile.delete()
                            }
                            totalBytes += dlBytes
                            val fmtTag = if (ext == ".xz") "xz" else "gz"
                            onLine("\u001B[36mGet:$hitCount\u001B[0m ${target.label} [$fmtTag ${formatBytes(dlBytes)} → ${formatBytes(unpackedBytes)}]")
                        } else {
                            val bytes = try {
                                FileOutputStream(tmpFile).use { out ->
                                    copyStreamCancellable(body.byteStream(), out) {
                                        coroutineContext.ensureActive()
                                    }
                                }.also {
                                    replaceFile(tmpFile, outFile)
                                }
                            } finally {
                                tmpFile.delete()
                            }
                            totalBytes += bytes
                            onLine("\u001B[36mGet:$hitCount\u001B[0m ${target.label} [${formatBytes(bytes)}]")
                        }
                        succeeded = true
                    }
                    if (succeeded) break
                } catch (ce: kotlinx.coroutines.CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    lastError = t.message ?: "network error"
                }
            }

            if (!succeeded) {
                onLine("\u001B[31mErr:$hitCount\u001B[0m ${target.label} ($lastError)")
                failures++
            }
        }

        val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.1)
        val rate = totalBytes / elapsedSec
        onLine("Fetched ${formatBytes(totalBytes)} in ${String.format(Locale.US, "%.1fs", elapsedSec)} (${formatBytes(rate.toLong())}/s)")

        val stats = computeIndexStats()
        val installedCount = listInstalledPackages().size
        onLine(
            "Reading package lists... \u001B[32mDone\u001B[0m " +
                "(${formatCount(stats.indexedPackageCount)} packages across ${stats.repoFileCount} indexes · $installedCount installed)"
        )
        if (failures > 0) 100 else 0
    }

    suspend fun getIndexStats(): AptIndexStats = withContext(Dispatchers.IO) {
        computeIndexStats()
    }

    suspend fun listInstalledPackages(filter: String? = null): List<DebianPackageInfo> = withContext(Dispatchers.IO) {
        if (!dpkgStatusFile.exists()) return@withContext emptyList()
        val q = filter?.lowercase()?.trim().orEmpty()
        parseStanzas(dpkgStatusFile, DEBIAN_MIRROR)
            .filter { q.isEmpty() || it.name.lowercase().contains(q) || it.description.lowercase().contains(q) }
            .sortedBy { it.name }
    }

    suspend fun searchCachedPackages(query: String, limit: Int = 30): Result<List<DebianPackageInfo>> = withContext(Dispatchers.IO) {
        val indexFiles = findAllPackageIndexFiles()
        if (indexFiles.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("Package index not downloaded yet. Run 'apt update' first."))
        }
        val q = query.lowercase().trim()
        val bestByName = LinkedHashMap<String, DebianPackageInfo>()

        fun considerStanza(raw: String, mirrorBase: String) {
            val info = parseSingleStanza(raw, mirrorBase) ?: return
            val lowerName = info.name.lowercase()
            if (!lowerName.contains(q) && !info.description.lowercase().contains(q)) return
            val prev = bestByName[lowerName]
            if (prev == null || compareDebianVersions(info.version, prev.version) > 0) {
                bestByName[lowerName] = info
            }
        }

        for (index in indexFiles) {
            BufferedReader(FileReader(index.file), IO_BUF_SIZE).use { reader ->
                val current = StringBuilder()
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    coroutineContext.ensureActive()
                    if (line.isNullOrEmpty()) {
                        if (current.isNotEmpty()) {
                            considerStanza(current.toString(), index.mirrorBase)
                            current.clear()
                        }
                    } else {
                        current.append(line).append('\n')
                    }
                }
                if (current.isNotEmpty()) {
                    considerStanza(current.toString(), index.mirrorBase)
                }
            }
        }

        val sorted = bestByName.values.sortedWith(
            compareBy<DebianPackageInfo> { !it.name.equals(q, ignoreCase = true) }
                .thenBy { !it.name.lowercase().startsWith(q) }
                .thenBy { !it.name.lowercase().contains(q) }
                .thenBy { it.name }
        )
        Result.success(sorted.take(limit))
    }

    suspend fun findPackage(name: String): Result<DebianPackageInfo?> = withContext(Dispatchers.IO) {
        val target = name.trim().lowercase()
        val installed = listInstalledPackages().firstOrNull { it.name.lowercase() == target }
        val indexFiles = findAllPackageIndexFiles()
        if (indexFiles.isEmpty()) {
            return@withContext if (installed != null) Result.success(installed)
            else Result.failure(IllegalStateException("Package index missing (0 indexed packages). Run 'apt update' first."))
        }

        var bestMatch: DebianPackageInfo? = null
        for (index in indexFiles) {
            BufferedReader(FileReader(index.file), IO_BUF_SIZE).use { reader ->
                val current = StringBuilder()
                var isMatch = false
                var line: String?

                fun flush() {
                    if (isMatch && current.isNotEmpty()) {
                        val candidate = parseSingleStanza(current.toString(), index.mirrorBase)
                        if (candidate != null && (bestMatch == null || compareDebianVersions(candidate.version, bestMatch!!.version) > 0)) {
                            bestMatch = candidate
                        }
                    }
                    current.clear()
                    isMatch = false
                }

                while (reader.readLine().also { line = it } != null) {
                    coroutineContext.ensureActive()
                    val l = line!!
                    if (l.isEmpty()) {
                        flush()
                    } else {
                        if (l.startsWith("Package:", ignoreCase = true)) {
                            val pkgName = l.substringAfter(':').trim().lowercase()
                            if (pkgName == target) isMatch = true
                        }
                        current.append(l).append('\n')
                    }
                }
                flush()
            }
        }

        Result.success(bestMatch ?: installed)
    }

    suspend fun findUpgradablePackages(): Result<List<UpgradablePackage>> = withContext(Dispatchers.IO) {
        val indexFiles = findAllPackageIndexFiles()
        if (indexFiles.isEmpty()) {
            return@withContext Result.failure(IllegalStateException("Package index missing. Run 'apt update' first."))
        }
        val installedMap = listInstalledPackages().associateBy { it.name.lowercase() }
        if (installedMap.isEmpty()) return@withContext Result.success(emptyList())

        val bestCandidateMap = HashMap<String, DebianPackageInfo>()
        for (index in indexFiles) {
            BufferedReader(FileReader(index.file), IO_BUF_SIZE).use { reader ->
                val current = StringBuilder()
                var matchedName: String? = null
                var line: String?

                fun flush() {
                    val key = matchedName
                    if (key != null && current.isNotEmpty()) {
                        val candidate = parseSingleStanza(current.toString(), index.mirrorBase)
                        if (candidate != null) {
                            val prev = bestCandidateMap[key]
                            if (prev == null || compareDebianVersions(candidate.version, prev.version) > 0) {
                                bestCandidateMap[key] = candidate
                            }
                        }
                    }
                    current.clear()
                    matchedName = null
                }

                while (reader.readLine().also { line = it } != null) {
                    coroutineContext.ensureActive()
                    val l = line!!
                    if (l.isEmpty()) {
                        flush()
                    } else {
                        if (l.startsWith("Package:", ignoreCase = true)) {
                            val pkgName = l.substringAfter(':').trim().lowercase()
                            if (pkgName in installedMap) matchedName = pkgName
                        }
                        if (matchedName != null) {
                            current.append(l).append('\n')
                        }
                    }
                }
                flush()
            }
        }

        val upgradable = bestCandidateMap.mapNotNull { (key, candidate) ->
            val installed = installedMap[key] ?: return@mapNotNull null
            if (compareDebianVersions(candidate.version, installed.version) > 0) {
                UpgradablePackage(installed, candidate)
            } else {
                null
            }
        }.sortedBy { it.installed.name }

        Result.success(upgradable)
    }

    suspend fun fetchDebPackage(pkg: DebianPackageInfo, onLine: suspend (String) -> Unit): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(pkg.filename.isNotBlank()) { "No downloadable .deb Filename listed for ${pkg.name}." }
            val cleanFilename = pkg.filename.trim().trimStart('/')
            require(
                !cleanFilename.contains('\\') &&
                    !cleanFilename.contains('?') &&
                    !cleanFilename.contains('#') &&
                    cleanFilename.none { it.isWhitespace() } &&
                    cleanFilename.split('/').none { it == ".." || it == "." || it.isEmpty() }
            ) {
                "Invalid package Filename path for ${pkg.name}."
            }
            val effectiveMirror = resolveMirrorBaseForFilename(cleanFilename, pkg.mirrorBase)
            require(
                effectiveMirror.startsWith("https://", ignoreCase = true) ||
                    effectiveMirror.startsWith("http://", ignoreCase = true)
            ) {
                "Invalid APT mirror URL scheme."
            }
            val url = "${effectiveMirror.trimEnd('/')}/$cleanFilename"
            val leafName = cleanFilename
                .substringAfterLast('/')
                .replace(Regex("[^a-zA-Z0-9._+-]"), "_")
            require(leafName.isNotBlank() && leafName != "." && leafName != ".." && !leafName.startsWith(".")) {
                "Invalid .deb filename for ${pkg.name}."
            }
            val cacheDir = aptCacheDir
            val outFile = File(cacheDir, leafName)
            require(outFile.canonicalPath.startsWith("${cacheDir.canonicalPath}${File.separator}")) {
                "Refusing to write package outside apt cache directory."
            }
            val tmpFile = File(cacheDir, "${outFile.name}.part")
            onLine("\u001B[36mGet:\u001B[0m $url")
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "DebTerm-APT/1.0")
                .header("Accept-Encoding", "identity")
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        val hint = if (resp.code == 404) " — package version may be superseded; run 'apt update' to refresh" else ""
                        throw IllegalStateException("HTTP ${resp.code} ${resp.message} fetching ${pkg.name}$hint\n  URL: $url")
                    }
                    val body = resp.body ?: throw IllegalStateException("Empty body from $url")
                    val bytes = FileOutputStream(tmpFile).use { out ->
                        copyStreamCancellable(body.byteStream(), out) {
                            coroutineContext.ensureActive()
                        }
                    }
                    replaceFile(tmpFile, outFile)
                    onLine("Saved ${outFile.name} (${formatBytes(bytes)})")
                }
            } finally {
                tmpFile.delete()
            }
            if (pkg.sha256.length == 64) {
                val actual = sha256(outFile)
                if (!actual.equals(pkg.sha256, ignoreCase = true)) {
                    outFile.delete()
                    throw IllegalStateException("SHA-256 mismatch for ${outFile.name}")
                }
                onLine("\u001B[32mVerified SHA-256:\u001B[0m ${actual.take(20)}…")
            }
            outFile
        }
    }

    fun findCachedDeb(packageName: String): File? {
        val prefix = "${packageName.trim().lowercase()}_"
        return aptCacheDir.listFiles()
            ?.filter { it.isFile && it.name.endsWith(".deb") && it.name.lowercase().startsWith(prefix) }
            ?.maxByOrNull { it.lastModified() }
    }

    suspend fun countAvailablePackages(): Int = withContext(Dispatchers.IO) {
        computeIndexStats().indexedPackageCount
    }

    fun detectReleaseSuite(): String {
        val osRelease = File(workspace.etcDir, "os-release")
        if (osRelease.exists()) {
            val content = osRelease.readText()
            when {
                content.contains("trixie", ignoreCase = true) -> return "trixie"
                content.contains("bookworm", ignoreCase = true) -> return "bookworm"
            }
        }
        if (sourcesListFile.exists()) {
            val src = sourcesListFile.readText()
            when {
                src.contains("trixie", ignoreCase = true) -> return "trixie"
                src.contains("bookworm", ignoreCase = true) -> return "bookworm"
            }
        }
        return "trixie"
    }

    private fun findAllPackageIndexFiles(): List<PackageIndexFile> =
        aptListsDir.listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.endsWith("_Packages") && it.length() > 0L }
            .sortedBy { file ->
                // Scan main first, then updates, then security (all are merged keeping highest version)
                when {
                    file.name.contains("security.debian.org") -> 2
                    file.name.contains("-updates_") -> 1
                    else -> 0
                }
            }
            .map { file ->
                PackageIndexFile(file = file, mirrorBase = mirrorBaseForIndexName(file.name))
            }

    private fun mirrorBaseForIndexName(fileName: String): String =
        if (fileName.contains("security.debian.org") || fileName.contains("debian-security")) {
            SECURITY_MIRROR
        } else {
            DEBIAN_MIRROR
        }

    private fun resolveMirrorBaseForFilename(cleanFilename: String, fallbackMirror: String): String =
        when {
            cleanFilename.startsWith("pool/updates/") -> SECURITY_MIRROR
            fallbackMirror.isNotBlank() -> fallbackMirror
            else -> DEBIAN_MIRROR
        }

    private fun computeIndexStats(): AptIndexStats {
        val files = findAllPackageIndexFiles()
        var total = 0
        for (index in files) {
            BufferedReader(FileReader(index.file), IO_BUF_SIZE).use { reader ->
                var line: String?
                while (reader.readLine().also { line = it } != null) {
                    if (line!!.startsWith("Package: ")) total++
                }
            }
        }
        return AptIndexStats(indexedPackageCount = total, repoFileCount = files.size)
    }

    private fun parseStanzas(file: File, mirrorBase: String): List<DebianPackageInfo> {
        val list = mutableListOf<DebianPackageInfo>()
        BufferedReader(FileReader(file), IO_BUF_SIZE).use { reader ->
            val current = StringBuilder()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                if (line.isNullOrEmpty()) {
                    if (current.isNotEmpty()) {
                        parseSingleStanza(current.toString(), mirrorBase)?.let(list::add)
                        current.clear()
                    }
                } else {
                    current.append(line).append('\n')
                }
            }
            if (current.isNotEmpty()) {
                parseSingleStanza(current.toString(), mirrorBase)?.let(list::add)
            }
        }
        return list
    }

    private fun parseSingleStanza(raw: String, sourceMirrorBase: String): DebianPackageInfo? {
        var name = ""
        var version = ""
        var arch = ""
        var section = ""
        var size = ""
        var desc = ""
        var filename = ""
        var sha = ""
        for (line in raw.lineSequence()) {
            when {
                line.startsWith("Package: ") -> name = line.removePrefix("Package: ").trim()
                line.startsWith("Version: ") -> version = line.removePrefix("Version: ").trim()
                line.startsWith("Architecture: ") -> arch = line.removePrefix("Architecture: ").trim()
                line.startsWith("Section: ") -> section = line.removePrefix("Section: ").trim()
                line.startsWith("Installed-Size: ") -> size = line.removePrefix("Installed-Size: ").trim()
                line.startsWith("Description: ") -> desc = line.removePrefix("Description: ").trim()
                line.startsWith("Filename: ") -> filename = line.removePrefix("Filename: ").trim()
                line.startsWith("SHA256: ") -> sha = line.removePrefix("SHA256: ").trim()
            }
        }
        if (name.isEmpty()) return null
        val effectiveMirror = resolveMirrorBaseForFilename(filename.trimStart('/'), sourceMirrorBase)
        return DebianPackageInfo(name, version, arch, section, size, desc, filename, sha, effectiveMirror, raw.trimEnd())
    }

    private fun replaceFile(src: File, dst: File) {
        if (dst.exists()) dst.delete()
        if (!src.renameTo(dst)) {
            src.copyTo(dst, overwrite = true)
            src.delete()
        }
    }

    private fun copyStreamCancellable(
        input: java.io.InputStream,
        output: java.io.OutputStream,
        checkActive: () -> Unit
    ): Long {
        val buf = ByteArray(IO_BUF_SIZE)
        var total = 0L
        while (true) {
            checkActive()
            val read = input.read(buf)
            if (read == -1) break
            output.write(buf, 0, read)
            total += read
        }
        output.flush()
        return total
    }

    /**
     * Debian Policy §5.6.12 version comparison (epoch:upstream-revision).
     */
    private fun compareDebianVersions(v1: String, v2: String): Int {
        if (v1 == v2) return 0
        val (e1, r1) = splitEpoch(v1)
        val (e2, r2) = splitEpoch(v2)
        if (e1 != e2) return e1.compareTo(e2)

        val (u1, rev1) = splitRevision(r1)
        val (u2, rev2) = splitRevision(r2)
        val upCmp = compareDebPart(u1, u2)
        if (upCmp != 0) return upCmp
        return compareDebPart(rev1, rev2)
    }

    private fun splitEpoch(v: String): Pair<Int, String> {
        val idx = v.indexOf(':')
        return if (idx > 0) (v.substring(0, idx).toIntOrNull() ?: 0) to v.substring(idx + 1)
        else 0 to v
    }

    private fun splitRevision(v: String): Pair<String, String> {
        val idx = v.lastIndexOf('-')
        return if (idx >= 0) v.substring(0, idx) to v.substring(idx + 1)
        else v to ""
    }

    private fun compareDebPart(a: String, b: String): Int {
        var i = 0
        var j = 0
        while (i < a.length || j < b.length) {
            while ((i < a.length && !a[i].isDigit()) || (j < b.length && !b[j].isDigit())) {
                val ac = if (i < a.length && !a[i].isDigit()) debCharOrder(a[i]) else 0
                val bc = if (j < b.length && !b[j].isDigit()) debCharOrder(b[j]) else 0
                if (ac != bc) return ac.compareTo(bc)
                if (i < a.length && !a[i].isDigit()) i++
                if (j < b.length && !b[j].isDigit()) j++
            }
            val iStart = i
            while (i < a.length && a[i].isDigit()) i++
            val jStart = j
            while (j < b.length && b[j].isDigit()) j++
            val n1 = a.substring(iStart, i).trimStart('0')
            val n2 = b.substring(jStart, j).trimStart('0')
            if (n1.length != n2.length) return n1.length.compareTo(n2.length)
            val cmp = n1.compareTo(n2)
            if (cmp != 0) return cmp
        }
        return 0
    }

    private fun debCharOrder(c: Char): Int = when {
        c == '~' -> -1
        c.isLetter() -> c.code
        else -> c.code + 256
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(32 * 1024)
            var read: Int
            while (input.read(buf).also { read = it } != -1) md.update(buf, 0, read)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun formatBytes(bytes: Long): String = when {
        bytes >= 1_048_576 -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
        bytes >= 1024 -> String.format(Locale.US, "%.1f kB", bytes / 1024.0)
        else -> "$bytes B"
    }

    private fun formatCount(n: Int): String = String.format(Locale.US, "%,d", n)

    private data class MirrorTarget(
        val label: String,
        val urls: List<String>,
        val cacheName: String,
        val isCompressed: Boolean = false
    )

    private data class PackageIndexFile(
        val file: File,
        val mirrorBase: String
    )

    companion object {
        const val DEBIAN_MIRROR = "https://deb.debian.org/debian"
        const val SECURITY_MIRROR = "https://security.debian.org/debian-security"
        private const val IO_BUF_SIZE = 64 * 1024
    }
}
