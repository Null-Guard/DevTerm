package com.example.backend

import android.content.Context
import android.net.ConnectivityManager
import android.os.Environment
import android.system.Os
import android.system.OsConstants
import com.example.data.BridgedFolder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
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
    private val onCwdChanged: (String) -> Unit = {},
    private val onRootStateChanged: (Boolean) -> Unit = {},
    private val onRequestExitApp: () -> Unit = {}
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
    private var currentRawPwd: String = "/root"
    @Volatile
    private var isCommandRunning: Boolean = false
    @Volatile
    private var commandSeq: Long = 0L
    @Volatile
    private var isPtyActive: Boolean = false
    @Volatile
    private var rootDepth: Int = 0
    @Volatile
    private var isClosed: Boolean = false

    val isRoot: Boolean
        get() = rootDepth > 0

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
            val bridgedFolders = bridgedFoldersProvider()
            withContext(Dispatchers.IO) {
                configureRootfsEnvironment(context, rootDir)
                syncBridgedFoldersInRootfs(context, rootDir, bridgedFolders)
            }

            val cmd = buildProotCommand(prootBin, rootDir, bridgedFolders)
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
            currentRawPwd = "/root"
            isCommandRunning = false
            isPtyActive = false
            rootDepth = 0
            onCwdChanged("~")
            onRootStateChanged(false)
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
            val doneIdx = pending.indexOf(DONE_MARKER_START)
            val ptyIdx = pending.indexOf(PTY_MARKER_START)
            val startIdx: Int
            val isPtyMarker: Boolean
            when {
                doneIdx >= 0 && (ptyIdx < 0 || doneIdx < ptyIdx) -> {
                    startIdx = doneIdx
                    isPtyMarker = false
                }
                ptyIdx >= 0 -> {
                    startIdx = ptyIdx
                    isPtyMarker = true
                }
                else -> {
                    startIdx = -1
                    isPtyMarker = false
                }
            }

            if (startIdx >= 0) {
                val markerStart = if (isPtyMarker) PTY_MARKER_START else DONE_MARKER_START
                if (startIdx > 0) {
                    val before = pending.substring(0, startIdx)
                    emitText(before)
                    lastChar = before.last()
                }
                val endIdx = pending.indexOf(DONE_MARKER_END, startIdx + markerStart.length)
                if (endIdx < 0) {
                    if (startIdx > 0) pending.delete(0, startIdx)
                    return lastChar
                }
                val payload = pending.substring(startIdx + markerStart.length, endIdx)
                pending.delete(0, endIdx + DONE_MARKER_END.length)
                if (isPtyMarker) {
                    isPtyActive = payload.trim() == "1"
                } else {
                    handleDoneSentinel(payload, lastChar)
                    lastChar = '\n'
                }
            } else {
                val keepLen = maxOf(
                    trailingPrefixLength(pending, DONE_MARKER_START),
                    trailingPrefixLength(pending, PTY_MARKER_START)
                )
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

    private fun trailingPrefixLength(text: CharSequence, marker: String): Int {
        val maxCheck = minOf(text.length, marker.length - 1)
        for (len in maxCheck downTo 1) {
            var match = true
            val startOffset = text.length - len
            for (i in 0 until len) {
                if (text[startOffset + i] != marker[i]) {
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
                currentRawPwd = rawPwd
                val formatted = formatProotCwd(rawPwd)
                currentCwdLabel = formatted
                onCwdChanged(formatted)
            }
        }
        if (isCommandRunning && lastEmittedChar != '\n' && lastEmittedChar != '\r') {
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
            val wasRunning = isCommandRunning
            val activeSeq = commandSeq
            withContext(Dispatchers.IO) {
                runCatching {
                    prootStdin?.apply {
                        write(bytes)
                        flush()
                    }
                }
            }
            if (!isPtyActive) {
                emitText("^C\n")
            }
            if (wasRunning) {
                val proc = prootProcess
                val signaledAny = if (proc != null) {
                    withContext(Dispatchers.IO) { interruptRunningChildren(proc) }
                } else {
                    false
                }
                if (!signaledAny && !isPtyActive) {
                    isCommandRunning = false
                    onJobStateChanged(false, null)
                } else {
                    scope.launch {
                        delay(750)
                        if (isCommandRunning && commandSeq == activeSeq) {
                            isCommandRunning = false
                            onJobStateChanged(false, null)
                        }
                    }
                }
            } else {
                isCommandRunning = false
                onJobStateChanged(false, null)
            }
            return
        }
        if (raw == "\u000C") {
            emitText("\u001B[2J\u001B[H")
            return
        }
        withContext(Dispatchers.IO) {
            runCatching {
                prootStdin?.apply {
                    write(bytes)
                    flush()
                }
            }
        }
    }

    private fun interruptRunningChildren(proc: Process): Boolean {
        val prootPid = extractProcessPid(proc) ?: return false
        val childrenByParent = mutableMapOf<Int, MutableList<Int>>()
        runCatching {
            val procDirs = File("/proc").listFiles() ?: return false
            for (dir in procDirs) {
                val pid = dir.name.toIntOrNull() ?: continue
                val statText = runCatching { File(dir, "stat").readText() }.getOrNull() ?: continue
                val closeParen = statText.lastIndexOf(')')
                if (closeParen < 0 || closeParen + 2 >= statText.length) continue
                val rest = statText.substring(closeParen + 2).trim().split(' ')
                if (rest.size < 2) continue
                val ppid = rest[1].toIntOrNull() ?: continue
                childrenByParent.getOrPut(ppid) { mutableListOf() }.add(pid)
            }
        }

        val directChildren = childrenByParent[prootPid].orEmpty()
        if (directChildren.isEmpty()) return false

        // Prefer signaling grandchildren+ (the running command) so bash -l stays alive
        val targets = mutableListOf<Int>()
        val queue = ArrayDeque<Int>()
        for (bashCandidate in directChildren) {
            queue.addAll(childrenByParent[bashCandidate].orEmpty())
        }
        while (queue.isNotEmpty()) {
            val pid = queue.removeFirst()
            targets.add(pid)
            queue.addAll(childrenByParent[pid].orEmpty())
        }

        if (targets.isEmpty()) return false

        var sent = false
        for (pid in targets.asReversed()) {
            val ok = runCatching {
                Os.kill(pid, OsConstants.SIGINT)
                true
            }.getOrDefault(false)
            if (ok) sent = true
        }
        return sent
    }

    private fun extractProcessPid(proc: Process): Int? {
        val fromToString = PID_REGEX.find(proc.toString())?.groupValues?.getOrNull(1)?.toIntOrNull()
        if (fromToString != null) return fromToString
        return runCatching {
            val field = proc.javaClass.getDeclaredField("pid")
            field.isAccessible = true
            (field.get(proc) as? Number)?.toInt()
        }.getOrNull()
    }

    suspend fun executeLine(command: String) {
        if (isClosed) return
        val cleanCmd = command.trimEnd('\r', '\n')

        // Interactive stdin forwarding while a PRoot command is actively running (e.g. [Y/n], node REPL, nano)
        if (isUsingProot && isCommandRunning) {
            if (!isPtyActive) {
                emitText("$cleanCmd\n")
            }
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    prootStdin?.apply {
                        write("$cleanCmd\n".toByteArray(Charsets.UTF_8))
                        flush()
                    } != null
                }.getOrDefault(false)
            }
            if (!ok) {
                isCommandRunning = false
                onJobStateChanged(false, null)
            }
            return
        }

        val trimmed = cleanCmd.trim()
        if (trimmed.isNotEmpty()) {
            recordCommandHistory(trimmed)
        }

        // Handle exit consistently: leave root shell first; at default prompt ask to close app
        if (trimmed == "exit" || trimmed == "logout") {
            emitPromptEcho("$cleanCmd\n")
            if (rootDepth > 0) {
                rootDepth = (rootDepth - 1).coerceAtLeast(0)
                if (rootDepth == 0) {
                    onRootStateChanged(false)
                }
            } else {
                onRequestExitApp()
            }
            return
        }

        if (!isUsingProot) {
            fallbackBackend.executeLine(cleanCmd)
            return
        }

        if (trimmed.isEmpty()) {
            emitPromptEcho("\n")
            return
        }

        // Handle sudo su / su to enter root prompt cleanly inside PRoot (-0)
        if (isRootShellCommand(trimmed)) {
            emitPromptEcho("$cleanCmd\n")
            rootDepth++
            onRootStateChanged(true)
            return
        }

        if (trimmed == "clear") {
            emitText("\u001B[2J\u001B[H")
            isCommandRunning = false
            onJobStateChanged(false, null)
            return
        }

        // Strip leading "sudo " if /usr/bin/sudo is absent (PRoot already runs with -0 UID 0)
        val rootDir = resolveActiveRootDir(context, customRootfsPathProvider())
        val effectiveCmd = if (trimmed.startsWith("sudo ") && !File(rootDir, "usr/bin/sudo").exists()) {
            cleanCmd.trimStart().removePrefix("sudo").trimStart()
        } else {
            cleanCmd
        }

        commandSeq++
        isCommandRunning = true
        onJobStateChanged(true, trimmed.take(24))

        if (isPtyActive) {
            // In PTY mode, emit only the colored prompt prefix; the kernel PTY echoes the command + newline
            emitPromptEcho("")
            val wrote = withContext(Dispatchers.IO) {
                runCatching {
                    prootStdin?.apply {
                        write("$effectiveCmd\n".toByteArray(Charsets.UTF_8))
                        flush()
                    } != null
                }.getOrDefault(false)
            }
            if (!wrote) {
                emitText("$effectiveCmd\n")
                isCommandRunning = false
                onJobStateChanged(false, null)
            }
        } else {
            emitPromptEcho("$cleanCmd\n")
            val wrapped = "$effectiveCmd\n$SENTINEL_CMD\n"
            val wrote = withContext(Dispatchers.IO) {
                runCatching {
                    prootStdin?.apply {
                        write(wrapped.toByteArray(Charsets.UTF_8))
                        flush()
                    } != null
                }.getOrDefault(false)
            }
            if (!wrote) {
                isCommandRunning = false
                onJobStateChanged(false, null)
            }
        }
    }

    private suspend fun emitPromptEcho(suffix: String) {
        val userPart = if (rootDepth > 0) {
            "\u001B[31mroot@local\u001B[0m"
        } else {
            "\u001B[32mdebian@local\u001B[0m"
        }
        val sigil = if (rootDepth > 0) "#" else "$"
        emitText("$userPart:\u001B[34m$currentCwdLabel\u001B[0m$sigil $suffix")
    }

    private fun isRootShellCommand(trimmed: String): Boolean {
        val normalized = trimmed.replace(Regex("\\s+"), " ")
        return normalized in ROOT_SHELL_COMMANDS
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

    fun completeCommand(prefix: String): String {
        if (!isUsingProot) return fallbackBackend.completeCommand(prefix)
        return resolveTabCompletion(prefix).completedText
    }

    /**
     * Handles the Tab key:
     * - When a command or interactive TUI (`nano`, `node`, REPL) is running, forwards
     *   a real `\t` (0x09) byte straight to the PTY `stdin`.
     * - At the shell prompt, performs real bash-style completion against the live
     *   Debian 13 filesystem, bridged Android folders, and PATH executables, printing
     *   matching candidates when ambiguous.
     */
    suspend fun handleTabKey(currentText: String): String {
        if (!isUsingProot) return fallbackBackend.completeCommand(currentText)
        if (isCommandRunning) {
            write("\t".toByteArray(Charsets.UTF_8))
            return currentText
        }
        val result = withContext(Dispatchers.IO) { resolveTabCompletion(currentText) }
        if (result.ambiguousCandidates.isNotEmpty() && result.completedText == currentText) {
            emitPromptEcho("$currentText\n")
            val line = result.ambiguousCandidates.joinToString("  ")
            emitText("\u001B[36m$line\u001B[0m\n")
        }
        return result.completedText
    }

    private data class TabCompletionResult(
        val completedText: String,
        val ambiguousCandidates: List<String> = emptyList()
    )

    private fun resolveTabCompletion(input: String): TabCompletionResult {
        val rootDir = resolveActiveRootDir(context, customRootfsPathProvider())
        val lastSpace = input.lastIndexOfAny(charArrayOf(' ', '\t'))
        val isCommandToken = lastSpace < 0
        val head = if (isCommandToken) "" else input.substring(0, lastSpace + 1)
        val token = if (isCommandToken) input else input.substring(lastSpace + 1)

        if (!isCommandToken || token.contains('/') || token.startsWith('~') || token.startsWith('.')) {
            val slashIdx = token.lastIndexOf('/')
            val dirPart = if (slashIdx >= 0) token.substring(0, slashIdx + 1) else ""
            val namePrefix = if (slashIdx >= 0) token.substring(slashIdx + 1) else token
            val targetLinuxDir = when {
                dirPart.isEmpty() -> currentRawPwd
                dirPart.startsWith("~/") -> "/root/" + dirPart.removePrefix("~/")
                dirPart == "~" -> "/root"
                dirPart.startsWith("/") -> dirPart
                else -> currentRawPwd.trimEnd('/') + "/" + dirPart
            }
            val hostDir = File(rootDir, targetLinuxDir.trimStart('/'))
            val entries = runCatching { hostDir.listFiles()?.toList().orEmpty() }.getOrDefault(emptyList())
                .filter { namePrefix.startsWith('.') || !it.name.startsWith('.') }

            var matches = entries.filter { it.name.startsWith(namePrefix) }
            if (matches.isEmpty() && namePrefix.isNotEmpty()) {
                matches = entries.filter { it.name.startsWith(namePrefix, ignoreCase = true) }
            }
            if (matches.isEmpty()) return TabCompletionResult(input)

            val sorted = matches.sortedBy { it.name.lowercase() }
            if (sorted.size == 1) {
                val entry = sorted.first()
                val suffix = if (entry.isDirectory) "/" else " "
                return TabCompletionResult(head + dirPart + entry.name + suffix)
            }
            val lcp = longestCommonPrefix(sorted.map { it.name })
            val extended = if (lcp.length > namePrefix.length) head + dirPart + lcp else input
            val labels = sorted.take(24).map { if (it.isDirectory) "${it.name}/" else it.name }
            return TabCompletionResult(extended, labels)
        }

        // Command completion from shell builtins + real Debian PATH bins
        val candidates = linkedSetOf<String>()
        SHELL_BUILTINS.filter { it.startsWith(token, ignoreCase = true) }.forEach { candidates.add(it) }
        val binDirs = listOf("usr/local/bin", "usr/bin", "bin", "usr/local/sbin", "usr/sbin", "sbin")
        for (rel in binDirs) {
            val dir = File(rootDir, rel)
            val list = runCatching { dir.list() }.getOrNull() ?: continue
            for (name in list) {
                if (name.startsWith(token)) candidates.add(name)
            }
        }
        if (candidates.isEmpty()) return TabCompletionResult(input)
        val sorted = candidates.sorted()
        if (sorted.size == 1) {
            return TabCompletionResult(sorted.first() + " ")
        }
        val lcp = longestCommonPrefix(sorted)
        val extended = if (lcp.length > token.length) lcp else input
        return TabCompletionResult(extended, sorted.take(24))
    }

    private fun longestCommonPrefix(values: List<String>): String {
        if (values.isEmpty()) return ""
        var prefix = values.first()
        for (i in 1 until values.size) {
            val s = values[i]
            var j = 0
            val max = minOf(prefix.length, s.length)
            while (j < max && prefix[j] == s[j]) j++
            prefix = prefix.substring(0, j)
            if (prefix.isEmpty()) break
        }
        return prefix
    }

    override suspend fun resize(cols: Int, rows: Int) {
        if (!isUsingProot) fallbackBackend.resize(cols, rows)
    }

    override suspend fun close() {
        isClosed = true
        readerJob?.cancel()
        fallbackForwardJob?.cancel()
        val proc = prootProcess
        prootProcess = null
        prootStdin = null
        withContext(Dispatchers.IO) {
            runCatching { proc?.destroyForcibly() }
            runCatching { fallbackBackend.close() }
        }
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
            "-b", "/dev"
        )
        if (File("/dev/pts").exists()) {
            args.addAll(listOf("-b", "/dev/pts"))
        }
        args.addAll(
            listOf(
                "-b", "/proc",
                "-b", "/sys"
            )
        )

        val safResolver = SafBridgeResolver(context)
        val mountedTargets = mutableSetOf<String>()
        bridgedFolders.filter { it.isEnabled && it.hasPersistedPermission }.forEach { folder ->
            val hostDir = resolveReadableHostDir(safResolver, folder)
            if (hostDir != null && hostDir.exists() && hostDir.canRead()) {
                val mntTarget = "/mnt/android/${folder.folderName}"
                val androidHomeTarget = "/root/android/${folder.folderName}"
                val directHomeTarget = "/root/${folder.folderName}"
                if (mountedTargets.add(mntTarget)) {
                    args.addAll(listOf("-b", "${hostDir.absolutePath}:$mntTarget"))
                    args.addAll(listOf("-b", "${hostDir.absolutePath}:$androidHomeTarget"))
                    args.addAll(listOf("-b", "${hostDir.absolutePath}:$directHomeTarget"))
                }
            }
        }

        // Also bind any directly readable standard public folders into /mnt/android/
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
        val ptyLaunchScript = if (shell == "/bin/bash") {
            "if [ -x /usr/bin/script ] && /usr/bin/script -q -e -f -c true /dev/null >/dev/null 2>&1; then " +
                "exec /usr/bin/script -q -e -f -c 'exec /bin/bash --rcfile /tmp/.debterm_bashrc -i' /dev/null; " +
                "else exec /bin/bash -l; fi"
        } else {
            "exec $shell -l"
        }
        args.addAll(
            listOf(
                "-w", "/root",
                "/usr/bin/env", "-i",
                "HOME=/root",
                "TERM=xterm-256color",
                "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin",
                "LANG=C.UTF-8",
                shell, "-c", ptyLaunchScript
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
        private const val PTY_MARKER_START = "\u001B]999;__DEBTERM_PTY__:"
        private const val DONE_MARKER_END = "\u0007"
        private const val SENTINEL_CMD =
            "__dt_ec=\$?; printf '\\033]999;__DEBTERM_DONE__:%d:%s\\007' \"\$__dt_ec\" \"\$PWD\""
        private val PID_REGEX = Regex("""pid=(\d+)""")
        private val ROOT_SHELL_COMMANDS = setOf(
            "sudo su",
            "sudo su -",
            "sudo su root",
            "sudo su - root",
            "sudo -i",
            "sudo -s",
            "sudo bash",
            "sudo sh",
            "su",
            "su -",
            "su root",
            "su - root"
        )
        private val SHELL_BUILTINS = listOf(
            "apt", "bash", "cat", "cd", "chmod", "clear", "cp", "curl", "echo",
            "exit", "export", "fastfetch", "find", "git", "grep", "ls", "mkdir",
            "mv", "nano", "node", "npm", "ps", "pwd", "python3", "rm", "sh", "sudo", "top"
        )
        private val FOLDER_ENV_MAP = mapOf(
            "Download" to Environment.DIRECTORY_DOWNLOADS,
            "Downloads" to Environment.DIRECTORY_DOWNLOADS,
            "Documents" to Environment.DIRECTORY_DOCUMENTS,
            "Pictures" to Environment.DIRECTORY_PICTURES,
            "Music" to Environment.DIRECTORY_MUSIC
        )

        private fun resolveReadableHostDir(safResolver: SafBridgeResolver, folder: BridgedFolder): File? {
            val fromUri = safResolver.resolveHostDirFromTreeUri(folder.treeUri)
            if (fromUri != null && fromUri.exists() && fromUri.canRead()) return fromUri
            val envType = FOLDER_ENV_MAP[folder.folderName] ?: return null
            val std = Environment.getExternalStoragePublicDirectory(envType)
            return if (std != null && std.exists() && std.canRead()) std else null
        }

        private fun isSymlink(file: File): Boolean = runCatching {
            OsConstants.S_ISLNK(Os.lstat(file.absolutePath).st_mode)
        }.getOrDefault(false)

        private fun ensureSymlink(link: File, targetPath: String) {
            runCatching {
                link.parentFile?.mkdirs()
                if (isSymlink(link)) {
                    val curTarget = runCatching { Os.readlink(link.absolutePath) }.getOrNull()
                    if (curTarget == targetPath) return
                    link.delete()
                } else if (link.exists()) {
                    // Do not delete a non-empty real directory containing user files
                    if (link.isDirectory && link.list()?.isNotEmpty() == true) return
                    link.delete()
                }
                Os.symlink(targetPath, link.absolutePath)
            }
        }

        private fun removeSymlinkIfOurs(link: File, expectedTargetPrefix: String) {
            runCatching {
                if (isSymlink(link)) {
                    val target = runCatching { Os.readlink(link.absolutePath) }.getOrNull().orEmpty()
                    if (target.startsWith(expectedTargetPrefix)) {
                        link.delete()
                    }
                }
            }
        }

        /**
         * Ensures connected Android File Bridge folders always appear directly in `ls`
         * inside `~` (`/root/<Folder>`), `~/android/<Folder>`, and `/mnt/android/<Folder>`
         * so `ls` and `cd <Folder>` work immediately. Mirrors accessible SAF files when
         * Android scoped storage blocks direct POSIX bind mounts.
         */
        fun syncBridgedFoldersInRootfs(
            context: Context,
            rootDir: File,
            bridgedFolders: List<BridgedFolder>
        ): List<String> {
            if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
            val safResolver = SafBridgeResolver(context)
            val mntAndroidDir = File(rootDir, "mnt/android").apply { mkdirs() }
            val homeDir = File(rootDir, "root").apply { mkdirs() }
            val homeAndroidDir = File(homeDir, "android").apply { mkdirs() }
            val syncedNames = mutableListOf<String>()

            bridgedFolders.forEach { folder ->
                val name = folder.folderName
                val mntTarget = File(mntAndroidDir, name)
                val homeAndroidEntry = File(homeAndroidDir, name)
                val homeDirectEntry = File(homeDir, name)
                val mntLinuxPath = "/mnt/android/$name"

                if (folder.isEnabled && folder.hasPersistedPermission) {
                    val readableHost = resolveReadableHostDir(safResolver, folder)
                    if (readableHost != null) {
                        // Direct PRoot bind targets must be directories (remove symlink if previously created)
                        if (isSymlink(homeAndroidEntry)) homeAndroidEntry.delete()
                        if (isSymlink(homeDirectEntry)) homeDirectEntry.delete()
                        mntTarget.mkdirs()
                        homeAndroidEntry.mkdirs()
                        homeDirectEntry.mkdirs()
                    } else {
                        // Scoped storage fallback: mirror accessible SAF files into /mnt/android/<Folder>
                        // and expose symlinks at ~/<Folder> and ~/android/<Folder>
                        mntTarget.mkdirs()
                        folder.treeUri?.let { uriStr ->
                            safResolver.syncFolderToRootfs(uriStr, mntTarget)
                        }
                        ensureSymlink(homeAndroidEntry, mntLinuxPath)
                        ensureSymlink(homeDirectEntry, mntLinuxPath)
                    }
                    syncedNames.add(name)
                } else {
                    removeSymlinkIfOurs(homeAndroidEntry, "/mnt/android/")
                    removeSymlinkIfOurs(homeDirectEntry, "/mnt/android/")
                }
            }
            return syncedNames
        }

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

            // 5. /tmp/.debterm_bashrc — PTY-aware shell integration with invisible PROMPT_COMMAND sentinel
            val bashrcContent = buildString {
                appendLine("[ -f /etc/profile ] && . /etc/profile")
                appendLine("[ -f \"\$HOME/.bashrc\" ] && . \"\$HOME/.bashrc\"")
                appendLine("export TERM=xterm-256color")
                appendLine("export LANG=C.UTF-8")
                appendLine("export PS1=\"\"")
                appendLine("if [ -t 0 ]; then")
                appendLine("    stty rows 28 cols 52 2>/dev/null || true")
                appendLine("    printf '\\033]999;__DEBTERM_PTY__:1\\007'")
                appendLine("fi")
                appendLine("export PROMPT_COMMAND='__dt_ec=\$?; printf \"\\033]999;__DEBTERM_DONE__:%d:%s\\007\" \"\$__dt_ec\" \"\$PWD\"'")
            }
            replaceFileSafely(File(tmpDir, ".debterm_bashrc"), bashrcContent)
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
