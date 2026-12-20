package com.example.backend

import android.content.Context
import android.net.ConnectivityManager
import android.os.Environment
import android.system.Os
import com.example.data.BridgedFolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream

data class ProotRuntimeStatus(
    val prootBinaryFile: File?,
    val loaderBinaryFile: File?,
    val isProotBinaryPresent: Boolean,
    val isProotExecutable: Boolean,
    val isLoaderPresent: Boolean,
    val isFullRootfsPresent: Boolean,
    val isActive: Boolean,
    val badgeLabel: String,
    val detailText: String,
    val expectedNativePath: String,
    val nativeLibraryDir: String,
    val nativeDirFiles: List<String>,
    val rootDirPath: String,
    val diagnosticReport: String
)

/**
 * PRoot TerminalBackend for Debian 13 (trixie, arm64).
 *
 * Resolves prebuilt arm64-v8a `libproot.so` and `libproot-loader.so` directly
 * from `context.applicationInfo.nativeLibraryDir`, copies `assets/libtalloc.so.2`
 * to `files/lib/libtalloc.so.2`, and launches PRoot with the required loader,
 * library, and temp directory environment variables.
 *
 * Falls back to [LocalShellBackend] (real `/system/bin/sh` + live Debian 13
 * APT HTTP client + built-in `curl`) when PRoot or a full executable rootfs is
 * unavailable, printing exact runtime diagnostics.
 */
class ProotDebianBackend(
    private val context: Context,
    private val sessionLabel: String = "debian-1",
    private val bridgedFoldersProvider: () -> List<BridgedFolder> = { emptyList() },
    private val startupScriptProvider: () -> String = { DebianWorkspaceManager.DEFAULT_STARTUP_SCRIPT },
    private val imageVersionProvider: () -> String = { "Debian 13 (Trixie) arm64" },
    private val customRootfsPathProvider: () -> String = { "" },
    initialHistory: List<String> = emptyList(),
    private val onHistoryUpdated: (List<String>) -> Unit = {},
    private val onJobStateChanged: (Boolean, String?) -> Unit = { _, _ -> },
    private val onCwdChanged: (String) -> Unit = {}
) : TerminalBackend {

    private val workspace = DebianWorkspaceManager(context)
    private var runtimeStatus: ProotRuntimeStatus = inspectRuntime(context, customRootfsPathProvider())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _outputFlow = MutableSharedFlow<ByteArray>(extraBufferCapacity = 512)
    override val outputFlow: Flow<ByteArray> = _outputFlow.asSharedFlow()

    private val fallbackBackend = LocalShellBackend(
        context = context,
        sessionLabel = sessionLabel,
        bridgedFoldersProvider = bridgedFoldersProvider,
        startupScriptProvider = startupScriptProvider,
        imageVersionProvider = imageVersionProvider,
        customRootfsPathProvider = customRootfsPathProvider,
        onJobStateChanged = onJobStateChanged,
        onCwdChanged = onCwdChanged
    )

    @Volatile
    private var status: BackendStatus = BackendStatus.DISCONNECTED
    @Volatile
    private var prootProcess: Process? = null
    @Volatile
    private var prootStdin: OutputStream? = null
    private var readerJob: Job? = null
    private var fallbackForwardJob: Job? = null

    private val historyLock = Any()
    private val commandHistory = initialHistory.takeLast(MAX_HISTORY_SIZE).toMutableList()
    private var historyIndex: Int = commandHistory.size
    private var historyDraft: String = ""

    @Volatile
    private var currentCwdLabel: String = "~"
    @Volatile
    private var isCommandRunning: Boolean = false

    val isUsingProot: Boolean
        get() = runtimeStatus.isActive && prootProcess != null

    override fun getStatus(): BackendStatus =
        if (isUsingProot) status else fallbackBackend.getStatus()

    override suspend fun connect() {
        ensureLibTallocExtracted(context)
        runtimeStatus = inspectRuntime(context, customRootfsPathProvider())

        if (!runtimeStatus.isActive) {
            if (fallbackForwardJob == null) {
                fallbackForwardJob = scope.launch {
                    fallbackBackend.outputFlow.collect { _outputFlow.emit(it) }
                }
            }
            fallbackBackend.connect()
            status = fallbackBackend.getStatus()
            return
        }

        if (status == BackendStatus.CONNECTED || status == BackendStatus.BACKGROUND_JOB_RUNNING) return
        status = BackendStatus.CONNECTING

        val prootBin = runtimeStatus.prootBinaryFile ?: run {
            status = BackendStatus.ERROR
            return
        }

        try {
            val libFile = ensureLibTallocExtracted(context)
            val libDir = libFile?.parentFile ?: File(context.filesDir, "lib").apply { mkdirs() }
            val nativeDirPath = context.applicationInfo.nativeLibraryDir
            val loaderFile = runtimeStatus.loaderBinaryFile ?: File(nativeDirPath, "libproot-loader.so")
            val prootTmpDir = File(context.cacheDir, "proot-tmp").apply { mkdirs() }
            val rootDir = resolveActiveRootDir(context, customRootfsPathProvider())
            withContext(Dispatchers.IO) {
                configureRootfsEnvironment(context, rootDir)
            }

            val cmd = buildProotCommand(prootBin, rootDir, bridgedFoldersProvider())
            val pb = ProcessBuilder(cmd)
                .redirectErrorStream(true)
            val env = pb.environment()
            env["LD_LIBRARY_PATH"] = "${libDir.absolutePath}:$nativeDirPath"
            env["PROOT_LOADER"] = loaderFile.absolutePath
            env["PROOT_TMP_DIR"] = prootTmpDir.absolutePath
            env["HOME"] = "/root"
            env["TERM"] = "xterm-256color"
            env["LANG"] = "C.UTF-8"

            val proc = pb.start()
            prootProcess = proc
            prootStdin = proc.outputStream
            status = BackendStatus.CONNECTED
            currentCwdLabel = "~"
            isCommandRunning = false
            onCwdChanged("~")
            onJobStateChanged(false, null)
            emitText("\u001B[32mDebian 13 · PRoot Ready\u001B[0m\n")

            readerJob = scope.launch {
                val input: InputStream = proc.inputStream
                val reader = InputStreamReader(input, Charsets.UTF_8)
                val buf = CharArray(4096)
                val pending = StringBuilder()
                var lastEmittedChar = '\n'
                try {
                    while (true) {
                        val read = reader.read(buf)
                        if (read == -1) break
                        pending.append(buf, 0, read)
                        lastEmittedChar = processStreamChunk(pending, lastEmittedChar)
                    }
                    if (pending.isNotEmpty()) {
                        val tail = pending.toString()
                        pending.setLength(0)
                        emitText(tail)
                    }
                } finally {
                    isCommandRunning = false
                    onJobStateChanged(false, null)
                    if (status != BackendStatus.CLOSED) status = BackendStatus.DISCONNECTED
                }
            }
        } catch (t: Throwable) {
            prootProcess = null
            prootStdin = null
            isCommandRunning = false
            onJobStateChanged(false, null)
            emitText(
                "\u001B[31mPRoot start failed:\u001B[0m ${t.message}\n" +
                    "\u001B[2m${runtimeStatus.diagnosticReport}\u001B[0m\n"
            )
            if (fallbackForwardJob == null) {
                fallbackForwardJob = scope.launch {
                    fallbackBackend.outputFlow.collect { _outputFlow.emit(it) }
                }
            }
            fallbackBackend.connect()
            status = fallbackBackend.getStatus()
        }
    }

    private suspend fun processStreamChunk(pending: StringBuilder, initialLastChar: Char): Char {
        var lastChar = initialLastChar
        while (pending.isNotEmpty()) {
            val startIdx = pending.indexOf(DONE_MARKER_START)
            if (startIdx >= 0) {
                if (startIdx > 0) {
                    val before = pending.substring(0, startIdx)
                    emitText(before)
                    lastChar = before.last()
                }
                val endIdx = pending.indexOf(DONE_MARKER_END, startIdx + DONE_MARKER_START.length)
                if (endIdx < 0) {
                    // Wait for the remainder of the sentinel sequence
                    if (startIdx > 0) pending.delete(0, startIdx)
                    return lastChar
                }
                val payload = pending.substring(startIdx + DONE_MARKER_START.length, endIdx)
                pending.delete(0, endIdx + DONE_MARKER_END.length)
                handleDoneSentinel(payload, lastChar)
                lastChar = '\n'
            } else {
                val keepLen = trailingMarkerPrefixLength(pending)
                val emitLen = pending.length - keepLen
                if (emitLen > 0) {
                    val chunk = pending.substring(0, emitLen)
                    pending.delete(0, emitLen)
                    emitText(chunk)
                    lastChar = chunk.last()
                }
                return lastChar
            }
        }
        return lastChar
    }

    private fun trailingMarkerPrefixLength(text: CharSequence): Int {
        val maxCheck = minOf(text.length, DONE_MARKER_START.length - 1)
        for (len in maxCheck downTo 1) {
            var match = true
            val startOffset = text.length - len
            for (i in 0 until len) {
                if (text[startOffset + i] != DONE_MARKER_START[i]) {
                    match = false
                    break
                }
            }
            if (match) return len
        }
        return 0
    }

    private suspend fun handleDoneSentinel(payload: String, lastEmittedChar: Char) {
        val colonIdx = payload.indexOf(':')
        if (colonIdx >= 0 && colonIdx + 1 < payload.length) {
            val rawPwd = payload.substring(colonIdx + 1).trim()
            if (rawPwd.isNotEmpty()) {
                val formatted = formatProotCwd(rawPwd)
                currentCwdLabel = formatted
                onCwdChanged(formatted)
            }
        }
        if (lastEmittedChar != '\n' && lastEmittedChar != '\r') {
            emitText("\n")
        }
        isCommandRunning = false
        onJobStateChanged(false, null)
    }

    private fun formatProotCwd(rawPwd: String): String = when {
        rawPwd == "/root" -> "~"
        rawPwd.startsWith("/root/") -> "~" + rawPwd.removePrefix("/root")
        else -> rawPwd
    }

    override suspend fun write(bytes: ByteArray) {
        if (!isUsingProot) {
            fallbackBackend.write(bytes)
            return
        }
        val raw = bytes.toString(Charsets.UTF_8)
        if (raw == "\u0003") {
            runCatching {
                prootStdin?.apply {
                    write(bytes)
                    flush()
                }
            }
            emitText("^C\n")
            isCommandRunning = false
            onJobStateChanged(false, null)
            return
        }
        if (raw == "\u000C") {
            emitText("\u001B[2J\u001B[H")
            return
        }
        runCatching {
            prootStdin?.apply {
                write(bytes)
                flush()
            }
        }
    }

    suspend fun executeLine(command: String) {
        val cleanCmd = command.trimEnd('\r', '\n')
        val trimmed = cleanCmd.trim()
        if (trimmed.isNotEmpty()) {
            recordCommandHistory(trimmed)
        }

        if (!isUsingProot) {
            fallbackBackend.executeLine(cleanCmd)
            return
        }

        // Echo prompt + submitted command because bash over a non-PTY pipe does not echo stdin
        emitText("\u001B[32mdebian@local\u001B[0m:\u001B[34m$currentCwdLabel\u001B[0m$ $cleanCmd\n")

        if (trimmed.isEmpty()) {
            return
        }
        if (trimmed == "clear") {
            emitText("\u001B[2J\u001B[H")
            isCommandRunning = false
            onJobStateChanged(false, null)
            return
        }

        isCommandRunning = true
        onJobStateChanged(true, trimmed.take(24))

        if (trimmed == "exit" || trimmed == "logout") {
            write("$cleanCmd\n".toByteArray(Charsets.UTF_8))
            return
        }

        val wrapped = "$cleanCmd\n$SENTINEL_CMD\n"
        val wrote = runCatching {
            prootStdin?.apply {
                write(wrapped.toByteArray(Charsets.UTF_8))
                flush()
            } != null
        }.getOrDefault(false)

        if (!wrote) {
            isCommandRunning = false
            onJobStateChanged(false, null)
        }
    }

    private fun recordCommandHistory(command: String) {
        val snapshot: List<String> = synchronized(historyLock) {
            if (commandHistory.lastOrNull() != command) {
                commandHistory.add(command)
                if (commandHistory.size > MAX_HISTORY_SIZE) {
                    commandHistory.removeAt(0)
                }
            }
            historyIndex = commandHistory.size
            historyDraft = ""
            commandHistory.toList()
        }
        onHistoryUpdated(snapshot)
    }

    suspend fun emitSystemNotice(message: String) {
        if (!isUsingProot) {
            fallbackBackend.emitSystemNotice(message)
        } else {
            emitText("$message\n")
        }
    }

    fun getHistoryEntry(delta: Int, currentText: String): String {
        synchronized(historyLock) {
            if (commandHistory.isEmpty()) return currentText
            if (delta < 0) {
                if (historyIndex == commandHistory.size) {
                    historyDraft = currentText
                }
                historyIndex = (historyIndex - 1).coerceAtLeast(0)
                return commandHistory[historyIndex]
            } else if (delta > 0) {
                if (historyIndex >= commandHistory.size) return currentText
                historyIndex = (historyIndex + 1).coerceAtMost(commandHistory.size)
                return if (historyIndex == commandHistory.size) {
                    historyDraft
                } else {
                    commandHistory[historyIndex]
                }
            }
            return currentText
        }
    }

    fun completeCommand(prefix: String): String =
        fallbackBackend.completeCommand(prefix)

    override suspend fun resize(cols: Int, rows: Int) {
        if (!isUsingProot) fallbackBackend.resize(cols, rows)
    }

    override suspend fun close() {
        readerJob?.cancel()
        fallbackForwardJob?.cancel()
        prootProcess?.destroyForcibly()
        prootProcess = null
        prootStdin = null
        fallbackBackend.close()
        status = BackendStatus.CLOSED
        scope.cancel()
    }

    private fun buildProotCommand(
        prootBinary: File,
        rootDir: File,
        bridgedFolders: List<BridgedFolder>
    ): List<String> {
        val args = mutableListOf(
            prootBinary.absolutePath,
            "--link2symlink",
            "-0",
            "-r", rootDir.absolutePath,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys"
        )

        val folderMappings = mapOf(
            "Download" to Environment.DIRECTORY_DOWNLOADS,
            "Downloads" to Environment.DIRECTORY_DOWNLOADS,
            "Documents" to Environment.DIRECTORY_DOCUMENTS,
            "Pictures" to Environment.DIRECTORY_PICTURES,
            "Music" to Environment.DIRECTORY_MUSIC
        )

        val mountedTargets = mutableSetOf<String>()
        bridgedFolders.filter { it.isEnabled && it.hasPersistedPermission }.forEach { folder ->
            val envType = folderMappings[folder.folderName] ?: return@forEach
            val hostDir = Environment.getExternalStoragePublicDirectory(envType)
            if (hostDir != null && hostDir.exists() && hostDir.canRead()) {
                val mntTarget = "/mnt/android/${folder.folderName}"
                val homeTarget = "/root/android/${folder.folderName}"
                if (mountedTargets.add(mntTarget)) {
                    args.addAll(listOf("-b", "${hostDir.absolutePath}:$mntTarget"))
                    args.addAll(listOf("-b", "${hostDir.absolutePath}:$homeTarget"))
                }
            }
        }

        listOf(
            "Download" to Environment.DIRECTORY_DOWNLOADS,
            "Documents" to Environment.DIRECTORY_DOCUMENTS,
            "Pictures" to Environment.DIRECTORY_PICTURES,
            "Music" to Environment.DIRECTORY_MUSIC
        ).forEach { (mountName, dirType) ->
            val mntTarget = "/mnt/android/$mountName"
            val hostDir = Environment.getExternalStoragePublicDirectory(dirType)
            if (hostDir != null && hostDir.exists() && hostDir.canRead() && mountedTargets.add(mntTarget)) {
                args.addAll(listOf("-b", "${hostDir.absolutePath}:$mntTarget"))
            }
        }

        val shell = if (File(rootDir, "bin/bash").exists()) "/bin/bash" else "/bin/sh"
        args.addAll(
            listOf(
                "-w", "/root",
                "/usr/bin/env", "-i",
                "HOME=/root",
                "TERM=xterm-256color",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "LANG=C.UTF-8",
                shell, "-l"
            )
        )
        return args
    }

    private suspend fun emitText(text: String) {
        _outputFlow.emit(text.toByteArray(Charsets.UTF_8))
    }

    companion object {
        private const val LIBTALLOC_ASSET_NAME = "libtalloc.so.2"
        private const val PROOT_LIB_NAME = "libproot.so"
        private const val PROOT_LOADER_NAME = "libproot-loader.so"
        private const val MAX_HISTORY_SIZE = 200
        private const val DONE_MARKER_START = "\u001B]999;__DEBTERM_DONE__:"
        private const val DONE_MARKER_END = "\u0007"
        private const val SENTINEL_CMD =
            "__dt_ec=\$?; printf '\\033]999;__DEBTERM_DONE__:%d:%s\\007' \"\$__dt_ec\" \"\$PWD\""

        /**
         * Configures DNS (`etc/resolv.conf`), loopback (`etc/hosts`), Debian 13 APT
         * repositories (`etc/apt/sources.list`), and sticky `/tmp` (`01777`) inside
         * the extracted PRoot rootfs so networking, `apt`, and `dpkg` work reliably.
         */
        fun configureRootfsEnvironment(context: Context, rootDir: File) {
            if (!rootDir.exists() || !rootDir.isDirectory) return

            // 1. /etc/resolv.conf — remove any dangling symlink before writing a real file
            val dnsServers = LinkedHashSet<String>()
            runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val activeNet = cm?.activeNetwork
                val props = if (activeNet != null) cm.getLinkProperties(activeNet) else null
                props?.dnsServers?.forEach { addr ->
                    val ip = addr.hostAddress?.trim().orEmpty()
                    if (ip.isNotEmpty() && !ip.contains('%')) {
                        dnsServers.add(ip)
                    }
                }
            }
            dnsServers.add("8.8.8.8")
            dnsServers.add("1.1.1.1")
            val resolvContent = dnsServers.joinToString("\n") { "nameserver $it" } + "\n"
            replaceFileSafely(File(rootDir, "etc/resolv.conf"), resolvContent)

            // 2. /etc/hosts — ensure IPv4 and IPv6 localhost entries exist
            val hostsFile = File(rootDir, "etc/hosts")
            val isHostsSymlink = runCatching {
                android.system.OsConstants.S_ISLNK(Os.lstat(hostsFile.absolutePath).st_mode)
            }.getOrDefault(false)
            val existingHosts = if (!isHostsSymlink && hostsFile.exists() && hostsFile.isFile) {
                runCatching { hostsFile.readText(Charsets.UTF_8) }.getOrDefault("")
            } else {
                ""
            }
            val needsIpv4 = !existingHosts.contains("127.0.0.1") || !existingHosts.contains("localhost")
            val needsIpv6 = !existingHosts.contains("::1")
            if (isHostsSymlink || needsIpv4 || needsIpv6) {
                val newHosts = buildString {
                    appendLine("127.0.0.1 localhost")
                    appendLine("::1 localhost ip6-localhost ip6-loopback")
                    if (existingHosts.isNotBlank()) {
                        existingHosts.lineSequence()
                            .filterNot { line ->
                                val t = line.trim()
                                t.startsWith("127.0.0.1") || t.startsWith("::1")
                            }
                            .forEach { appendLine(it) }
                    }
                }
                replaceFileSafely(hostsFile, newHosts)
            }

            // 3. /etc/apt/sources.list — point trixie-security at security.debian.org
            val sourcesList = buildString {
                appendLine("deb http://deb.debian.org/debian trixie main contrib non-free-firmware")
                appendLine("deb http://deb.debian.org/debian trixie-updates main contrib non-free-firmware")
                appendLine("deb http://security.debian.org/debian-security trixie-security main contrib non-free-firmware")
            }
            replaceFileSafely(File(rootDir, "etc/apt/sources.list"), sourcesList)

            // Patch any deb822 debian.sources if it mistakenly routes debian-security through deb.debian.org
            val deb822File = File(rootDir, "etc/apt/sources.list.d/debian.sources")
            runCatching {
                if (deb822File.exists() && deb822File.isFile) {
                    val content = deb822File.readText(Charsets.UTF_8)
                    val patched = content.replace(
                        "http://deb.debian.org/debian-security",
                        "http://security.debian.org/debian-security"
                    ).replace(
                        "https://deb.debian.org/debian-security",
                        "http://security.debian.org/debian-security"
                    )
                    if (patched != content) {
                        replaceFileSafely(deb822File, patched)
                    }
                }
            }

            // 4. /tmp — ensure sticky world-writable 1777 permissions for apt/dpkg under PRoot -0
            val tmpDir = File(rootDir, "tmp").apply { mkdirs() }
            runCatching {
                Os.chmod(tmpDir.absolutePath, 0x3FF) // octal 01777
            }
        }

        private fun replaceFileSafely(target: File, content: String) {
            runCatching {
                target.parentFile?.mkdirs()
                runCatching {
                    Os.lstat(target.absolutePath)
                    Os.remove(target.absolutePath)
                }
                if (target.exists()) {
                    target.delete()
                }
                target.writeText(content, Charsets.UTF_8)
                runCatching { Os.chmod(target.absolutePath, 0x1A4) } // octal 0644
            }
        }

        /**
         * Copies `assets/libtalloc.so.2` into `files/lib/libtalloc.so.2` if missing or empty.
         */
        fun ensureLibTallocExtracted(context: Context): File? {
            return runCatching {
                val libDir = File(context.filesDir, "lib").apply { mkdirs() }
                val target = File(libDir, LIBTALLOC_ASSET_NAME)
                if (!target.exists() || target.length() == 0L) {
                    context.assets.open(LIBTALLOC_ASSET_NAME).use { input ->
                        FileOutputStream(target, false).use { output ->
                            input.copyTo(output)
                        }
                    }
                    target.setReadable(true, false)
                    target.setExecutable(true, false)
                }
                target
            }.getOrNull()
        }

        fun resolveActiveRootDir(context: Context, customRootfsPath: String = ""): File {
            val custom = customRootfsPath.trim()
            if (custom.isNotEmpty() && !custom.startsWith("content://")) {
                val dir = File(custom)
                if (dir.exists() && dir.isDirectory) return dir
            }
            return DebianWorkspaceManager(context).workspaceRoot
        }

        fun inspectRuntime(context: Context, customRootfsPath: String = ""): ProotRuntimeStatus {
            val nativeDirPath = context.applicationInfo.nativeLibraryDir.orEmpty()
            val nativeDir = File(nativeDirPath)
            val prootFile = File(nativeDir, PROOT_LIB_NAME)
            val loaderFile = File(nativeDir, PROOT_LOADER_NAME)

            val nativeDirFiles = runCatching {
                if (nativeDir.exists() && nativeDir.isDirectory) {
                    nativeDir.listFiles()?.map { it.name }?.sorted().orEmpty()
                } else {
                    emptyList()
                }
            }.getOrDefault(emptyList())

            val prootExists = prootFile.exists() && prootFile.isFile && prootFile.length() > 0L
            val prootExec = prootExists && prootFile.canExecute()
            val loaderExists = loaderFile.exists() && loaderFile.isFile && loaderFile.length() > 0L
            val loaderExec = loaderExists && loaderFile.canExecute()

            val workspaceRoot = resolveActiveRootDir(context, customRootfsPath)
            val hasFullRootfs = RootfsExtractor.hasExecutableRootfs(workspaceRoot)
            val isActive = prootExists && prootExec && loaderExists && hasFullRootfs

            val filesListText = if (nativeDirFiles.isEmpty()) "(none)" else nativeDirFiles.joinToString(", ")
            val diagnosticReport = buildString {
                appendLine("nativeLibraryDir: $nativeDirPath (exists=${nativeDir.exists()})")
                appendLine("$PROOT_LIB_NAME: exists=$prootExists, executable=$prootExec, size=${if (prootFile.exists()) prootFile.length() else 0}")
                appendLine("$PROOT_LOADER_NAME: exists=$loaderExists, executable=$loaderExec, size=${if (loaderFile.exists()) loaderFile.length() else 0}")
                appendLine("files in nativeLibraryDir: $filesListText")
                appendLine("rootfs: ${workspaceRoot.absolutePath} (executable=$hasFullRootfs)")
                append(RootfsExtractor.buildRootfsDiagnostics(workspaceRoot))
            }

            val badge = when {
                isActive -> "Debian 13 · PRoot Ready"
                prootExists && !prootExec -> "libproot.so not executable"
                prootExists && !loaderExists -> "libproot-loader.so missing"
                prootExists && !hasFullRootfs -> "Rootfs missing"
                else -> "PRoot binary missing (libproot.so)"
            }

            val detail = when {
                isActive -> "PRoot running with --link2symlink, -0 UID mapping, and Android bind mounts."
                prootExists && !prootExec -> "Found $PROOT_LIB_NAME in $nativeDirPath, but canExecute() is false."
                prootExists && !loaderExists -> "Found $PROOT_LIB_NAME, but $PROOT_LOADER_NAME is missing in $nativeDirPath."
                prootExists && !hasFullRootfs -> "Found $PROOT_LIB_NAME & $PROOT_LOADER_NAME. Waiting for full executable rootfs (bin/sh or usr/bin/env) in ${workspaceRoot.absolutePath}."
                else -> "Checked $nativeDirPath. Found: $filesListText"
            }

            return ProotRuntimeStatus(
                prootBinaryFile = if (prootExists) prootFile else null,
                loaderBinaryFile = if (loaderExists) loaderFile else null,
                isProotBinaryPresent = prootExists,
                isProotExecutable = prootExec,
                isLoaderPresent = loaderExists,
                isFullRootfsPresent = hasFullRootfs,
                isActive = isActive,
                badgeLabel = badge,
                detailText = detail,
                expectedNativePath = prootFile.absolutePath,
                nativeLibraryDir = nativeDirPath,
                nativeDirFiles = nativeDirFiles,
                rootDirPath = workspaceRoot.absolutePath,
                diagnosticReport = diagnosticReport
            )
        }
    }
}
