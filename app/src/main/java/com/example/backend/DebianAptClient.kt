package com.example.backend

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.apache.commons.compress.compressors.gzip.GzipCompressorInputStream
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

    private val aptCacheDir: File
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
                url = "https://deb.debian.org/debian/dists/$suite/InRelease",
                cacheName = "deb.debian.org_debian_dists_${suite}_InRelease"
            ),
            MirrorTarget(
                label = "deb.debian.org/debian $suite-updates InRelease",
                url = "https://deb.debian.org/debian/dists/$suite-updates/InRelease",
                cacheName = "deb.debian.org_debian_dists_${suite}-updates_InRelease"
            ),
            MirrorTarget(
                label = "security.debian.org/debian-security $suite-security InRelease",
                url = "https://security.debian.org/debian-security/dists/$suite-security/InRelease",
                cacheName = "security.debian.org_debian-security_dists_${suite}-security_InRelease"
            ),
            MirrorTarget(
                label = "deb.debian.org/debian $suite/main $arch Packages",
                url = "https://deb.debian.org/debian/dists/$suite/main/binary-$arch/Packages.gz",
                cacheName = "deb.debian.org_debian_dists_${suite}_main_binary-${arch}_Packages",
                isGzipped = true
            )
        )

        var totalBytes = 0L
        var failures = 0
        val startMs = System.currentTimeMillis()
        var hitCount = 0

        targets.forEach { target ->
            coroutineContext.ensureActive()
            hitCount++
            try {
                val req = Request.Builder()
                    .url(target.url)
                    .header("User-Agent", "DebTerm-APT/1.0")
                    .header("Accept-Encoding", "identity")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        onLine("\u001B[31mErr:$hitCount\u001B[0m ${target.label} (HTTP ${resp.code})")
                        failures++
                        return@use
                    }
                    val body = resp.body ?: run {
                        onLine("\u001B[31mErr:$hitCount\u001B[0m ${target.label} (empty body)")
                        failures++
                        return@use
                    }
                    val outFile = File(aptListsDir, target.cacheName)
                    val tmpFile = File(aptListsDir, "${target.cacheName}.tmp")
                    if (target.isGzipped) {
                        val gzTmp = File(aptListsDir, "${target.cacheName}.gz")
                        var dlBytes = 0L
                        var unpackedBytes = 0L
                        try {
                            FileOutputStream(gzTmp).use { out ->
                                dlBytes = copyStreamCancellable(body.byteStream(), out) {
                                    coroutineContext.ensureActive()
                                }
                            }
                            // decompressConcatenated = true ensures multi-member Debian Packages.gz streams are never truncated
                            GzipCompressorInputStream(BufferedInputStream(gzTmp.inputStream(), IO_BUF_SIZE), true).use { gzIn ->
                                FileOutputStream(tmpFile).use { out ->
                                    unpackedBytes = copyStreamCancellable(gzIn, out) {
                                        coroutineContext.ensureActive()
                                    }
                                }
                            }
                            if (unpackedBytes <= 0L) {
                                throw IllegalStateException("Decompressed Packages index is empty")
                            }
                            if (outFile.exists()) outFile.delete()
                            if (!tmpFile.renameTo(outFile)) {
                                tmpFile.copyTo(outFile, overwrite = true)
                                tmpFile.delete()
                            }
                        } finally {
                            gzTmp.delete()
                            tmpFile.delete()
                        }
                        totalBytes += dlBytes
                        onLine("\u001B[36mGet:$hitCount\u001B[0m ${target.label} [${formatBytes(dlBytes)} → ${formatBytes(unpackedBytes)}]")
                    } else {
                        val bytes = try {
                            FileOutputStream(tmpFile).use { out ->
                                copyStreamCancellable(body.byteStream(), out) {
                                    coroutineContext.ensureActive()
                                }
                            }.also {
                                if (outFile.exists()) outFile.delete()
                                if (!tmpFile.renameTo(outFile)) {
                                    tmpFile.copyTo(outFile, overwrite = true)
                                    tmpFile.delete()
                                }
                            }
                        } finally {
                            tmpFile.delete()
                        }
                        totalBytes += bytes
                        onLine("\u001B[36mGet:$hitCount\u001B[0m ${target.label} [${formatBytes(bytes)}]")
                    }
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                onLine("\u001B[31mErr:$hitCount\u001B[0m ${target.label}: ${t.message ?: "network error"}")
                failures++
            }
        }

        val elapsedSec = ((System.currentTimeMillis() - startMs) / 1000.0).coerceAtLeast(0.1)
        val rate = totalBytes / elapsedSec
        onLine("Fetched ${formatBytes(totalBytes)} in ${String.format(Locale.US, "%.1fs", elapsedSec)} (${formatBytes(rate.toLong())}/s)")

        val pkgCount = countCachedPackages()
        val installedCount = listInstalledPackages().size
        onLine("Reading package lists... \u001B[32mDone\u001B[0m ($pkgCount available · $installedCount installed)")
        if (failures > 0) 100 else 0
    }

    suspend fun listInstalledPackages(filter: String? = null): List<DebianPackageInfo> = withContext(Dispatchers.IO) {
        if (!dpkgStatusFile.exists()) return@withContext emptyList()
        val q = filter?.lowercase()?.trim().orEmpty()
        parseStanzas(dpkgStatusFile, DEBIAN_MIRROR)
            .filter { q.isEmpty() || it.name.lowercase().contains(q) || it.description.lowercase().contains(q) }
            .sortedBy { it.name }
    }

    suspend fun searchCachedPackages(query: String, limit: Int = 30): Result<List<DebianPackageInfo>> = withContext(Dispatchers.IO) {
        val indexFile = findPrimaryPackagesFile()
            ?: return@withContext Result.failure(IllegalStateException("Package index not downloaded yet. Run 'apt update' first."))
        val q = query.lowercase().trim()
        val nameMatches = mutableListOf<DebianPackageInfo>()
        val descMatches = mutableListOf<DebianPackageInfo>()

        fun processStanza(raw: String) {
            val info = parseSingleStanza(raw, DEBIAN_MIRROR) ?: return
            val lowerName = info.name.lowercase()
            when {
                lowerName.contains(q) -> if (nameMatches.size < limit) nameMatches.add(info)
                info.description.lowercase().contains(q) -> if (descMatches.size < limit) descMatches.add(info)
            }
        }

        BufferedReader(FileReader(indexFile), IO_BUF_SIZE).use { reader ->
            val current = StringBuilder()
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                coroutineContext.ensureActive()
                if (line.isNullOrEmpty()) {
                    if (current.isNotEmpty()) {
                        processStanza(current.toString())
                        current.clear()
                    }
                } else {
                    current.append(line).append('\n')
                }
            }
            if (current.isNotEmpty()) {
                processStanza(current.toString())
            }
        }

        val sortedNameMatches = nameMatches.sortedWith(
            compareBy<DebianPackageInfo> { !it.name.equals(q, ignoreCase = true) }
                .thenBy { !it.name.lowercase().startsWith(q) }
                .thenBy { it.name }
        )
        Result.success((sortedNameMatches + descMatches).take(limit))
    }

    suspend fun findPackage(name: String): Result<DebianPackageInfo?> = withContext(Dispatchers.IO) {
        val target = name.trim().lowercase()
        val installed = listInstalledPackages().firstOrNull { it.name.lowercase() == target }
        val indexFile = findPrimaryPackagesFile()
        if (indexFile == null) {
            return@withContext if (installed != null) Result.success(installed)
            else Result.failure(IllegalStateException("Package index missing. Run 'apt update' first."))
        }

        BufferedReader(FileReader(indexFile), IO_BUF_SIZE).use { reader ->
            val current = StringBuilder()
            var isMatch = false
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                coroutineContext.ensureActive()
                val l = line!!
                if (l.isEmpty()) {
                    if (isMatch && current.isNotEmpty()) {
                        return@withContext Result.success(parseSingleStanza(current.toString(), DEBIAN_MIRROR))
                    }
                    current.clear()
                    isMatch = false
                } else {
                    if (l.startsWith("Package:", ignoreCase = true)) {
                        val pkgName = l.substringAfter(':').trim().lowercase()
                        if (pkgName == target) isMatch = true
                    }
                    current.append(l).append('\n')
                }
            }
            if (isMatch && current.isNotEmpty()) {
                return@withContext Result.success(parseSingleStanza(current.toString(), DEBIAN_MIRROR))
            }
        }

        Result.success(installed)
    }

    suspend fun findUpgradablePackages(): Result<List<UpgradablePackage>> = withContext(Dispatchers.IO) {
        val indexFile = findPrimaryPackagesFile()
            ?: return@withContext Result.failure(IllegalStateException("Package index missing. Run 'apt update' first."))
        val installedMap = listInstalledPackages().associateBy { it.name.lowercase() }
        if (installedMap.isEmpty()) return@withContext Result.success(emptyList())

        val upgradable = mutableListOf<UpgradablePackage>()
        BufferedReader(FileReader(indexFile), IO_BUF_SIZE).use { reader ->
            val current = StringBuilder()
            var matchedName: String? = null
            var line: String?

            fun flush() {
                val key = matchedName
                if (key != null && current.isNotEmpty()) {
                    val candidate = parseSingleStanza(current.toString(), DEBIAN_MIRROR)
                    val installed = installedMap[key]
                    if (candidate != null && installed != null &&
                        compareDebianVersions(candidate.version, installed.version) > 0
                    ) {
                        upgradable.add(UpgradablePackage(installed, candidate))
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

        Result.success(upgradable.sortedBy { it.installed.name })
    }

    suspend fun fetchDebPackage(pkg: DebianPackageInfo, onLine: suspend (String) -> Unit): Result<File> = withContext(Dispatchers.IO) {
        runCatching {
            require(pkg.filename.isNotBlank()) { "No downloadable .deb Filename listed for ${pkg.name}." }
            val url = "${pkg.mirrorBase.trimEnd('/')}/${pkg.filename.trimStart('/')}"
            val outFile = File(aptCacheDir, pkg.filename.substringAfterLast('/'))
            val tmpFile = File(aptCacheDir, "${outFile.name}.part")
            onLine("\u001B[36mGet:\u001B[0m $url")
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "DebTerm-APT/1.0")
                .header("Accept-Encoding", "identity")
                .build()
            try {
                client.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code} downloading ${pkg.name}")
                    val body = resp.body ?: throw IllegalStateException("Empty body")
                    val bytes = FileOutputStream(tmpFile).use { out ->
                        copyStreamCancellable(body.byteStream(), out) {
                            coroutineContext.ensureActive()
                        }
                    }
                    if (outFile.exists()) outFile.delete()
                    if (!tmpFile.renameTo(outFile)) {
                        tmpFile.copyTo(outFile, overwrite = true)
                        tmpFile.delete()
                    }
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

    suspend fun countAvailablePackages(): Int = withContext(Dispatchers.IO) {
        countCachedPackages()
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
            if (src.contains("trixie", ignoreCase = true)) return "trixie"
        }
        return "bookworm"
    }

    private fun findPrimaryPackagesFile(): File? =
        aptListsDir.listFiles()?.firstOrNull { it.name.endsWith("_main_binary-arm64_Packages") && it.length() > 0L }

    private fun countCachedPackages(): Int {
        val file = findPrimaryPackagesFile() ?: return 0
        var count = 0
        BufferedReader(FileReader(file), IO_BUF_SIZE).use { reader ->
            var line: String?
            while (reader.readLine().also { line = it } != null) {
                if (line!!.startsWith("Package: ")) count++
            }
        }
        return count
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

    private fun parseSingleStanza(raw: String, mirrorBase: String): DebianPackageInfo? {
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
        return DebianPackageInfo(name, version, arch, section, size, desc, filename, sha, mirrorBase, raw.trimEnd())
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
            // Non-digit segment
            while ((i < a.length && !a[i].isDigit()) || (j < b.length && !b[j].isDigit())) {
                val ac = if (i < a.length && !a[i].isDigit()) debCharOrder(a[i]) else 0
                val bc = if (j < b.length && !b[j].isDigit()) debCharOrder(b[j]) else 0
                if (ac != bc) return ac.compareTo(bc)
                if (i < a.length && !a[i].isDigit()) i++
                if (j < b.length && !b[j].isDigit()) j++
            }
            // Digit segment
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

    private data class MirrorTarget(
        val label: String,
        val url: String,
        val cacheName: String,
        val isGzipped: Boolean = false
    )

    companion object {
        private const val DEBIAN_MIRROR = "https://deb.debian.org/debian"
        private const val IO_BUF_SIZE = 64 * 1024
    }
}
