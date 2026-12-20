package com.example.backend

import android.content.Context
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
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.Locale

/**
 * Real interactive shell backend backed by Android's native /system/bin/sh process,
 * real extracted Debian rootfs files (/etc/os-release, /etc/apt/sources.list,
 * /var/lib/dpkg/status), real HTTP APT mirror queries (deb.debian.org), and real
 * SAF DocumentsContract folder listings. Zero fake or simulated output.
 */
class LocalShellBackend(
    private val context: Context,
    private val sessionLabel: String = "shell-1",
    private val bridgedFoldersProvider: () -> List<BridgedFolder> = { emptyList() },
    private val startupScriptProvider: () -> String = { DebianWorkspaceManager.DEFAULT_STARTUP_SCRIPT },
    private val imageVersionProvider: () -> String = { "Debian arm64" },
    private val customRootfsPathProvider: () -> String = { "" },
    private val onJobStateChanged: (Boolean, String?) -> Unit = { _, _ -> },
    private val onCwdChanged: (String) -> Unit = {}
) : TerminalBackend {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _outputFlow = MutableSharedFlow<ByteArray>(extraBufferCapacity = 512)
    override val outputFlow: Flow<ByteArray> = _outputFlow.asSharedFlow()

    private val workspace = DebianWorkspaceManager(context)
    private val safResolver = SafBridgeResolver(context)
    private val aptClient = DebianAptClient(workspace)
    private val curlClient = CurlClient(workspace.homeDir)
    private val extractor = RootfsExtractor(workspace)

    @Volatile
    private var status: BackendStatus = BackendStatus.DISCONNECTED

    @Volatile
    private var activeProcess: Process? = null
    private var activeJob: Job? = null
    private var currentDir: File = workspace.homeDir
    private val commandHistory = mutableListOf<String>()
    private var historyIndex: Int = -1
    private val inputBuffer = StringBuilder()

    override fun getStatus(): BackendStatus = status

    override suspend fun connect() {
        if (status == BackendStatus.CONNECTED || status == BackendStatus.BACKGROUND_JOB_RUNNING) return
        status = BackendStatus.CONNECTING
        workspace.ensureBaseDirectories()
        currentDir = workspace.homeDir
        status = BackendStatus.CONNECTED

        val rootfsReady = extractor.isExtracted()
        val prootInfo = ProotDebianBackend.inspectRuntime(context, customRootfsPathProvider())
        val banner = buildString {
            when {
                !prootInfo.isProotBinaryPresent || !prootInfo.isProotExecutable || !prootInfo.isLoaderPresent -> {
                    append("${ANSI_YELLOW}${prootInfo.badgeLabel}${ANSI_RESET}\n")
                    append("${ANSI_DIM}${prootInfo.diagnosticReport}${ANSI_RESET}\n")
                }
                !prootInfo.isFullRootfsPresent -> {
                    append("${ANSI_GREEN}libproot.so ready${ANSI_RESET} ${ANSI_DIM}· full rootfs missing (bin/sh or usr/bin/env)${ANSI_RESET}\n")
                }
                else -> {
                    append("${ANSI_YELLOW}PRoot fallback active${ANSI_RESET}")
                    if (rootfsReady) append("${ANSI_DIM} · rootfs loaded${ANSI_RESET}")
                    append("\n")
                }
            }
            append("${ANSI_DIM}Debian 13 APT, built-in curl & /system/bin/sh active · $sessionLabel${ANSI_RESET}\n\n")
        }
        emitText(banner)
        onCwdChanged(workspace.formatPromptPath(currentDir))
    }

    override suspend fun resize(cols: Int, rows: Int) = Unit

    override suspend fun close() {
        activeProcess?.destroyForcibly()
        activeProcess = null
        activeJob?.cancel()
        activeJob = null
        onJobStateChanged(false, null)
        status = BackendStatus.CLOSED
        scope.cancel()
    }

    override suspend fun write(bytes: ByteArray) {
        if (status == BackendStatus.CLOSED) return
        val raw = bytes.toString(Charsets.UTF_8)
        when {
            raw == "\u0003" -> handleCtrlC()
            raw == "\u000C" -> _outputFlow.emit("\u001B[2J\u001B[H".toByteArray(Charsets.UTF_8))
            raw == "\u0004" -> emitText("^D\n${ANSI_DIM}Close this session from the tab menu above.${ANSI_RESET}\n")
            raw.endsWith("\r") || raw.endsWith("\n") -> executeLine(raw.trimEnd('\r', '\n'))
            else -> inputBuffer.append(raw)
        }
    }

    suspend fun emitSystemNotice(message: String) {
        emitText("$message\n")
    }

    suspend fun executeLine(commandLine: String) {
        if (status == BackendStatus.CLOSED) return
        val trimmed = commandLine.trim()
        inputBuffer.clear()
        val promptDisplay = workspace.formatPromptPath(currentDir)
        emitText("${ANSI_GREEN}debian@local${ANSI_RESET}:${ANSI_BLUE}$promptDisplay${ANSI_RESET}$ $commandLine\n")

        if (trimmed.isNotEmpty()) {
            commandHistory.add(trimmed)
            historyIndex = commandHistory.size
        } else {
            return
        }

        if (activeProcess != null || activeJob?.isActive == true) {
            emitText("${ANSI_YELLOW}[busy]${ANSI_RESET} A command is already running — press Ctrl+C to stop it.\n")
            return
        }

        val tokens = tokenize(trimmed)
        val cmd = tokens.firstOrNull() ?: return
        val args = tokens.drop(1)

        when (cmd) {
            "clear" -> _outputFlow.emit("\u001B[2J\u001B[H".toByteArray(Charsets.UTF_8))
            "pwd" -> emitText("${currentDir.absolutePath}\n")
            "cd" -> handleCd(args)
            "history" -> {
                val sb = StringBuilder()
                commandHistory.forEachIndexed { idx, line ->
                    sb.append(String.format(Locale.US, "%4d  %s\n", idx + 1, line))
                }
                emitText(sb.toString())
            }
            "help" -> emitText(buildHelpText())
            "exit" -> emitText("${ANSI_DIM}Session stays alive. Close this tab from the top bar when finished.${ANSI_RESET}\n")
            "sudo" -> handleSudo(args)
            "apt", "apt-get" -> handleRealApt(args)
            "dpkg" -> handleRealDpkg(args)
            "curl" -> handleCurl(args)
            "free" -> handleRealFree(trimmed)
            "ls" -> if (!tryHandleSafLs(args)) runRealShellCommand(rewriteRootfsPaths(trimmed), cmd)
            "cat" -> if (!tryHandleSafCat(args)) runRealShellCommand(rewriteRootfsPaths(trimmed), cmd)
            else -> {
                if (trimmed == "./.startup.sh" || trimmed == "sh ~/.startup.sh") {
                    workspace.syncStartupScript(startupScriptProvider())
                    runRealShellCommand("sh ${workspace.startupScriptFile.absolutePath}", "sh")
                } else {
                    runRealShellCommand(rewriteRootfsPaths(trimmed), cmd)
                }
            }
        }
    }

    fun getHistoryEntry(delta: Int, currentText: String): String {
        if (commandHistory.isEmpty()) return currentText
        if (historyIndex == -1) historyIndex = commandHistory.size
        historyIndex = (historyIndex + delta).coerceIn(0, commandHistory.size)
        return if (historyIndex == commandHistory.size) "" else commandHistory[historyIndex]
    }

    fun completeCommand(prefix: String): String {
        if (prefix.isBlank()) return prefix
        val lastToken = prefix.substringAfterLast(' ')
        val basePrefix = if (prefix.contains(' ')) prefix.substringBeforeLast(' ') + " " else ""
        val fileNames = currentDir.listFiles()?.map { if (it.isDirectory) "${it.name}/" else it.name }.orEmpty()
        val commands = listOf(
            "help", "ls", "ls -la", "ls ~/android/Downloads", "cd", "pwd", "clear", "curl ",
            "apt update", "apt upgrade", "apt list", "apt search ", "apt show ", "apt download ", "apt install ", "dpkg -l",
            "cat /etc/os-release", "cat /etc/debian_version", "cat /etc/apt/sources.list",
            "cat README.md", "cat ~/.startup.sh", "cat /etc/image-manifest.json",
            "uname -a", "whoami", "id", "date", "df -h", "free -h", "ps", "env",
            "mkdir", "touch", "rm", "echo", "find", "grep", "history", "sh ~/.startup.sh"
        )
        val candidates = if (prefix.contains(' ')) fileNames else commands + fileNames
        val match = candidates.firstOrNull { it.startsWith(lastToken) && it != lastToken }
        return if (match != null) basePrefix + match else prefix
    }

    private suspend fun handleCtrlC() {
        val proc = activeProcess
        if (proc != null) {
            proc.destroyForcibly()
            activeProcess = null
            activeJob?.cancel()
            activeJob = null
            status = BackendStatus.CONNECTED
            onJobStateChanged(false, null)
            emitText("^C\n${ANSI_RED}[terminated]${ANSI_RESET} Process interrupted.\n")
        } else {
            activeJob?.cancel()
            activeJob = null
            status = BackendStatus.CONNECTED
            onJobStateChanged(false, null)
            inputBuffer.clear()
            emitText("${ANSI_GREEN}debian@local${ANSI_RESET}:${ANSI_BLUE}${workspace.formatPromptPath(currentDir)}${ANSI_RESET}$ ^C\n")
        }
    }

    private suspend fun handleSudo(args: List<String>) {
        val prootInfo = ProotDebianBackend.inspectRuntime(context, customRootfsPathProvider())
        val header = when {
            !prootInfo.isProotBinaryPresent -> "PRoot binary missing (libproot.so)."
            !prootInfo.isProotExecutable -> "libproot.so found but not executable."
            !prootInfo.isLoaderPresent -> "libproot-loader.so missing in nativeLibraryDir."
            !prootInfo.isFullRootfsPresent -> "libproot.so ready, but full executable rootfs (bin/sh or usr/bin/env) is missing."
            else -> "PRoot is installed, but this session fell back to /system/bin/sh."
        }
        emitText("${ANSI_YELLOW}sudo:${ANSI_RESET} $header\n")
        emitText("${ANSI_DIM}${prootInfo.diagnosticReport}${ANSI_RESET}\n")
        if (args.isNotEmpty()) {
            emitText("${ANSI_DIM}Without an active PRoot session, run apt update, apt search, and curl directly.${ANSI_RESET}\n")
        }
    }

    private suspend fun handleRealApt(args: List<String>) {
        val sub = args.firstOrNull()?.lowercase()
        when (sub) {
            "update" -> {
                status = BackendStatus.BACKGROUND_JOB_RUNNING
                onJobStateChanged(true, "apt update")
                activeJob = scope.launch {
                    try {
                        val exit = aptClient.aptUpdate { line -> emitText("$line\n") }
                        if (exit != 0) emitText("${ANSI_DIM}[exit $exit]${ANSI_RESET}\n")
                    } finally {
                        activeJob = null
                        if (status != BackendStatus.CLOSED) {
                            status = BackendStatus.CONNECTED
                            onJobStateChanged(false, null)
                        }
                    }
                }
            }
            "list" -> {
                val filter = args.drop(1).firstOrNull { !it.startsWith("-") }
                val pkgs = aptClient.listInstalledPackages(filter)
                if (pkgs.isEmpty()) {
                    if (!extractor.isExtracted()) {
                        emitText("${ANSI_YELLOW}apt:${ANSI_RESET} Debian rootfs metadata is still extracting. Try again in a moment.\n")
                    } else {
                        emitText("${ANSI_DIM}(no matching installed packages in var/lib/dpkg/status)${ANSI_RESET}\n")
                    }
                } else {
                    emitText("${ANSI_DIM}Listing real packages from extracted var/lib/dpkg/status (${pkgs.size}):${ANSI_RESET}\n")
                    pkgs.take(60).forEach { p ->
                        emitText("${ANSI_GREEN}${p.name}${ANSI_RESET}/${p.architecture} ${p.version} [installed]\n")
                    }
                    if (pkgs.size > 60) {
                        emitText("${ANSI_DIM}… and ${pkgs.size - 60} more (use 'apt list <filter>' to narrow).${ANSI_RESET}\n")
                    }
                }
            }
            "search" -> {
                val query = args.drop(1).joinToString(" ").trim()
                if (query.isEmpty()) {
                    emitText("Usage: apt search <keyword>\n")
                    return
                }
                status = BackendStatus.BACKGROUND_JOB_RUNNING
                onJobStateChanged(true, "apt search")
                activeJob = scope.launch {
                    try {
                        val res = aptClient.searchCachedPackages(query, limit = 25)
                        res.onSuccess { matches ->
                            if (matches.isEmpty()) {
                                emitText("${ANSI_DIM}No matching packages for '$query'.${ANSI_RESET}\n")
                            } else {
                                matches.forEach { p ->
                                    emitText("${ANSI_GREEN}${p.name}${ANSI_RESET} (${p.version}, ${p.architecture})\n")
                                    if (p.description.isNotBlank()) {
                                        emitText("  ${ANSI_DIM}${p.description}${ANSI_RESET}\n")
                                    }
                                }
                            }
                        }.onFailure { err ->
                            emitText("${ANSI_RED}E:${ANSI_RESET} ${err.message}\n")
                        }
                    } finally {
                        activeJob = null
                        if (status != BackendStatus.CLOSED) {
                            status = BackendStatus.CONNECTED
                            onJobStateChanged(false, null)
                        }
                    }
                }
            }
            "upgrade", "full-upgrade", "dist-upgrade" -> {
                val autoDownload = args.any { it == "-y" || it == "--yes" }
                status = BackendStatus.BACKGROUND_JOB_RUNNING
                onJobStateChanged(true, "apt upgrade")
                activeJob = scope.launch {
                    try {
                        val upgradableRes = aptClient.findUpgradablePackages()
                        upgradableRes.onSuccess { list ->
                            val availableCount = aptClient.countAvailablePackages()
                            val installedCount = aptClient.listInstalledPackages().size
                            if (list.isEmpty()) {
                                emitText("${ANSI_GREEN}All packages are up to date.${ANSI_RESET} ${ANSI_DIM}($installedCount checked · $availableCount available)${ANSI_RESET}\n")
                            } else {
                                emitText("${ANSI_CYAN}${list.size} upgradable${ANSI_RESET} ${ANSI_DIM}($installedCount installed · $availableCount available)${ANSI_RESET}\n")
                                list.take(40).forEach { up ->
                                    emitText("  ${ANSI_GREEN}${up.installed.name}${ANSI_RESET}: ${up.installed.version} → ${up.candidate.version}\n")
                                }
                                if (list.size > 40) {
                                    emitText("  ${ANSI_DIM}… and ${list.size - 40} more${ANSI_RESET}\n")
                                }
                                if (autoDownload) {
                                    var ok = 0
                                    var fail = 0
                                    for (up in list) {
                                        aptClient.fetchDebPackage(up.candidate) { line -> emitText("$line\n") }
                                            .onSuccess { ok++ }
                                            .onFailure { err ->
                                                emitText("${ANSI_RED}E:${ANSI_RESET} ${up.installed.name}: ${err.message}\n")
                                                fail++
                                            }
                                    }
                                    emitText("${ANSI_GREEN}Fetched $ok .deb${ANSI_RESET}${if (fail > 0) " · ${ANSI_RED}$fail failed${ANSI_RESET}" else ""}\n")
                                    emitText("${ANSI_YELLOW}Note:${ANSI_RESET} Archives saved & SHA-256 verified in var/cache/apt/archives/. Unpacking/running Debian ELF binaries requires PRoot/QEMU or root (blocked by Android SELinux W^X).\n")
                                } else {
                                    emitText("${ANSI_DIM}Run 'apt upgrade -y' to download & verify these .deb archives.${ANSI_RESET}\n")
                                }
                            }
                        }.onFailure { err ->
                            emitText("${ANSI_RED}E:${ANSI_RESET} ${err.message}\n")
                        }
                    } finally {
                        activeJob = null
                        if (status != BackendStatus.CLOSED) {
                            status = BackendStatus.CONNECTED
                            onJobStateChanged(false, null)
                        }
                    }
                }
            }
            "show" -> {
                val name = args.getOrNull(1)
                if (name.isNullOrBlank()) {
                    emitText("Usage: apt show <package>\n")
                    return
                }
                status = BackendStatus.BACKGROUND_JOB_RUNNING
                onJobStateChanged(true, "apt show $name")
                activeJob = scope.launch {
                    try {
                        aptClient.findPackage(name).onSuccess { pkg ->
                            if (pkg == null) {
                                val stats = aptClient.getIndexStats()
                                emitText(
                                    "${ANSI_RED}E:${ANSI_RESET} Unable to locate package '$name' " +
                                        "${ANSI_DIM}(searched ${String.format(Locale.US, "%,d", stats.indexedPackageCount)} indexed packages across ${stats.repoFileCount} indexes — run 'apt update' to refresh)${ANSI_RESET}\n"
                                )
                            } else {
                                emitText(pkg.rawStanza + "\n")
                            }
                        }.onFailure { err ->
                            emitText("${ANSI_RED}E:${ANSI_RESET} ${err.message}\n")
                        }
                    } finally {
                        activeJob = null
                        if (status != BackendStatus.CLOSED) {
                            status = BackendStatus.CONNECTED
                            onJobStateChanged(false, null)
                        }
                    }
                }
            }
            "download", "install" -> {
                val name = args.drop(1).firstOrNull { !it.startsWith("-") }
                if (name.isNullOrBlank()) {
                    emitText("Usage: apt $sub <package>\n")
                    return
                }
                status = BackendStatus.BACKGROUND_JOB_RUNNING
                onJobStateChanged(true, "apt $sub $name")
                activeJob = scope.launch {
                    try {
                        val pkgRes = aptClient.findPackage(name)
                        pkgRes.onFailure { err ->
                            emitText("${ANSI_RED}E:${ANSI_RESET} ${err.message ?: "Package index missing. Run 'apt update' first."}\n")
                        }.onSuccess { pkg ->
                            if (pkg == null) {
                                val stats = aptClient.getIndexStats()
                                emitText(
                                    "${ANSI_RED}E:${ANSI_RESET} Unable to locate package '$name' " +
                                        "${ANSI_DIM}(searched ${String.format(Locale.US, "%,d", stats.indexedPackageCount)} indexed packages across ${stats.repoFileCount} indexes — run 'apt update' to refresh)${ANSI_RESET}\n"
                                )
                            } else {
                                aptClient.fetchDebPackage(pkg) { line -> emitText("$line\n") }
                                    .onSuccess {
                                        if (sub == "install") {
                                            emitText("${ANSI_YELLOW}Note:${ANSI_RESET} Real .deb downloaded & SHA-256 verified in var/cache/apt/archives/. Executing Debian ELF binaries/postinst scripts requires PRoot/QEMU or root (blocked by Android SELinux W^X).\n")
                                            if (name.equals("curl", ignoreCase = true)) {
                                                emitText("${ANSI_GREEN}Tip:${ANSI_RESET} DebTerm includes a built-in 'curl' command (try: curl -I https://example.com).\n")
                                            }
                                        }
                                    }
                                    .onFailure { err ->
                                        emitText("${ANSI_RED}E:${ANSI_RESET} ${err.message}\n")
                                    }
                            }
                        }
                    } finally {
                        activeJob = null
                        if (status != BackendStatus.CLOSED) {
                            status = BackendStatus.CONNECTED
                            onJobStateChanged(false, null)
                        }
                    }
                }
            }
            else -> emitText(
                """
                ${ANSI_GREEN}DebTerm Live APT${ANSI_RESET} ${ANSI_DIM}(deb.debian.org · arm64)${ANSI_RESET}
                apt update — Fetch live package index
                apt upgrade — Check upgradable packages
                apt list [filter] — List rootfs packages
                apt search <query> — Search package index
                apt show <pkg> — Show package details
                apt download <pkg> — Download & verify .deb
                apt install <pkg> — Download .deb (non-root note)
                """.trimIndent() + "\n"
            )
        }
    }

    private suspend fun handleRealDpkg(args: List<String>) {
        if (args.contains("-l") || args.contains("--list")) {
            val filter = args.firstOrNull { !it.startsWith("-") }
            val pkgs = aptClient.listInstalledPackages(filter)
            if (pkgs.isEmpty()) {
                emitText("${ANSI_YELLOW}dpkg:${ANSI_RESET} No entries found in var/lib/dpkg/status.\n")
                return
            }
            emitText("${ANSI_DIM}Desired=Unknown/Install/Remove/Purge/Hold | Status=Not/Inst/Conf-files${ANSI_RESET}\n")
            pkgs.take(80).forEach { p ->
                emitText(String.format(Locale.US, "ii  %-24s %-22s %-8s %s\n", p.name.take(24), p.version.take(22), p.architecture.take(8), p.description.take(36)))
            }
            if (pkgs.size > 80) {
                emitText("${ANSI_DIM}… (${pkgs.size} total real packages — pass a filter to narrow)${ANSI_RESET}\n")
            }
        } else {
            emitText("Usage: dpkg -l [filter]\n")
        }
    }

    private suspend fun handleCurl(args: List<String>) {
        status = BackendStatus.BACKGROUND_JOB_RUNNING
        onJobStateChanged(true, "curl")
        activeJob = scope.launch {
            try {
                val exit = curlClient.execute(args, currentDir) { chunk -> emitText(chunk) }
                if (exit != 0) {
                    emitText("${ANSI_DIM}[exit $exit]${ANSI_RESET}\n")
                }
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } finally {
                activeJob = null
                if (status != BackendStatus.CLOSED) {
                    status = BackendStatus.CONNECTED
                    onJobStateChanged(false, null)
                }
            }
        }
    }

    private suspend fun handleRealFree(rawCmd: String) {
        // Use real /proc/meminfo if Android Toybox `free` does not support -h
        val script = "free -h 2>/dev/null || cat /proc/meminfo | head -n 6"
        runRealShellCommand(script, "free")
    }

    private suspend fun handleCd(args: List<String>) {
        val targetRaw = args.firstOrNull() ?: "~"
        val resolved = resolvePath(targetRaw)
        if (resolved.exists() && resolved.isDirectory) {
            currentDir = resolved.canonicalFile
            onCwdChanged(workspace.formatPromptPath(currentDir))
        } else {
            emitText("${ANSI_RED}sh:${ANSI_RESET} cd: $targetRaw: No such directory\n")
        }
    }

    private suspend fun tryHandleSafLs(args: List<String>): Boolean {
        val longFmt = args.any { it.startsWith("-") && it.contains("l") }
        val targetArg = args.firstOrNull { !it.startsWith("-") } ?: return false
        val safTarget = parseSafTarget(targetArg) ?: return false

        val (folderName, subPath) = safTarget
        val folders = bridgedFoldersProvider()
        if (folderName.isEmpty()) {
            val active = folders.filter { it.isEnabled && it.hasPersistedPermission && !it.treeUri.isNullOrBlank() }
            if (active.isEmpty()) {
                emitText("${ANSI_DIM}(no Android folders bridged yet — open File Bridge from the menu)${ANSI_RESET}\n")
            } else {
                emitText(active.joinToString("  ") { "${ANSI_CYAN}${it.folderName}@${ANSI_RESET}" } + "\n")
            }
            return true
        }

        val bridge = folders.firstOrNull { it.folderName.equals(folderName, ignoreCase = true) }
        if (bridge == null || !bridge.isEnabled || !bridge.hasPersistedPermission || bridge.treeUri.isNullOrBlank()) {
            emitText("${ANSI_RED}ls:${ANSI_RESET} $targetArg: Not mounted. Grant access in File Bridge first.\n")
            return true
        }

        val result = withContext(Dispatchers.IO) {
            safResolver.listFolderChildren(bridge.treeUri, subPath)
        }
        result.onSuccess { entries ->
            if (entries.isEmpty()) emitText("${ANSI_DIM}(folder is empty)${ANSI_RESET}\n")
            else emitText(safResolver.formatListing(entries, longFmt))
        }.onFailure { err ->
            emitText("${ANSI_RED}ls:${ANSI_RESET} ${err.message ?: "Failed to read SAF directory"}\n")
        }
        return true
    }

    private suspend fun tryHandleSafCat(args: List<String>): Boolean {
        val targetArg = args.firstOrNull() ?: return false
        val safTarget = parseSafTarget(targetArg) ?: return false
        val (folderName, subPath) = safTarget
        if (folderName.isEmpty() || subPath.isEmpty()) return false

        val bridge = bridgedFoldersProvider().firstOrNull { it.folderName.equals(folderName, ignoreCase = true) }
        if (bridge == null || !bridge.isEnabled || !bridge.hasPersistedPermission || bridge.treeUri.isNullOrBlank()) {
            emitText("${ANSI_RED}cat:${ANSI_RESET} $targetArg: Folder not mounted in File Bridge.\n")
            return true
        }

        val result = withContext(Dispatchers.IO) {
            safResolver.readFileText(bridge.treeUri, subPath)
        }
        result.onSuccess { content ->
            emitText(if (content.endsWith("\n")) content else "$content\n")
        }.onFailure { err ->
            emitText("${ANSI_RED}cat:${ANSI_RESET} ${err.message ?: "Failed to read file"}\n")
        }
        return true
    }

    private fun rewriteRootfsPaths(cmd: String): String {
        val root = workspace.workspaceRoot.absolutePath
        return cmd
            .replace("~/.startup.sh", workspace.startupScriptFile.absolutePath)
            .replace("/etc/image-manifest.json", workspace.imageManifestFile.absolutePath)
            .replace("/etc/os-release", "$root/etc/os-release")
            .replace("/etc/debian_version", "$root/etc/debian_version")
            .replace("/etc/apt/sources.list", "$root/etc/apt/sources.list")
            .replace("/var/lib/dpkg/status", "$root/var/lib/dpkg/status")
    }

    private suspend fun runRealShellCommand(commandLine: String, invokedCmd: String = "") {
        status = BackendStatus.BACKGROUND_JOB_RUNNING
        onJobStateChanged(true, commandLine.take(24))

        activeJob = scope.launch {
            try {
                val pb = ProcessBuilder("/system/bin/sh", "-c", commandLine)
                    .directory(currentDir)
                    .redirectErrorStream(true)

                val env = pb.environment()
                env["HOME"] = workspace.homeDir.absolutePath
                env["TMPDIR"] = workspace.tmpDir.absolutePath
                env["TERM"] = "xterm-256color"
                env["USER"] = "debian"
                env["DEBTERM_SESSION"] = sessionLabel
                env["DEBTERM_WORKSPACE"] = workspace.workspaceRoot.absolutePath

                val proc = pb.start()
                activeProcess = proc

                var notFoundSeen = false
                BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        val l = line!!
                        if (l.contains("inaccessible or not found") || l.contains(": not found")) {
                            notFoundSeen = true
                        }
                        emitText(l + "\n")
                    }
                }
                val exitCode = proc.waitFor()
                if (exitCode == 127 && notFoundSeen && invokedCmd.isNotBlank()) {
                    val cachedDeb = aptClient.findCachedDeb(invokedCmd)
                    if (cachedDeb != null) {
                        emitText(
                            "${ANSI_YELLOW}DebTerm:${ANSI_RESET} '$invokedCmd' is downloaded & verified in " +
                                "var/cache/apt/archives/${cachedDeb.name}, but Android's non-root /system/bin/sh " +
                                "cannot execute Debian glibc ELF binaries natively.\n"
                        )
                    } else {
                        emitText("${ANSI_DIM}[exit $exitCode]${ANSI_RESET}\n")
                    }
                } else if (exitCode != 0) {
                    emitText("${ANSI_DIM}[exit $exitCode]${ANSI_RESET}\n")
                }
            } catch (t: Throwable) {
                if (t !is kotlinx.coroutines.CancellationException) {
                    emitText("${ANSI_RED}exec error:${ANSI_RESET} ${t.message ?: "Command failed"}\n")
                }
            } finally {
                activeProcess = null
                activeJob = null
                if (status != BackendStatus.CLOSED) {
                    status = BackendStatus.CONNECTED
                    onJobStateChanged(false, null)
                }
            }
        }
    }

    private fun parseSafTarget(pathArg: String): Pair<String, String>? {
        val prefixes = listOf("~/android", "/home/debian/android", "/mnt/android")
        val matchPrefix = prefixes.firstOrNull { pathArg == it || pathArg.startsWith("$it/") } ?: return null
        val rest = pathArg.removePrefix(matchPrefix).trimStart('/')
        if (rest.isEmpty()) return "" to ""
        val folderName = rest.substringBefore('/')
        val subPath = if (rest.contains('/')) rest.substringAfter('/') else ""
        return folderName to subPath
    }

    private fun resolvePath(raw: String): File = when {
        raw == "~" -> workspace.homeDir
        raw.startsWith("~/") -> File(workspace.homeDir, raw.removePrefix("~/"))
        raw == "/" -> workspace.workspaceRoot
        raw.startsWith("/etc") -> File(workspace.workspaceRoot, raw.removePrefix("/"))
        raw.startsWith("/var") -> File(workspace.workspaceRoot, raw.removePrefix("/"))
        raw.startsWith("/usr") -> File(workspace.workspaceRoot, raw.removePrefix("/"))
        raw.startsWith("/tmp") -> workspace.tmpDir
        raw.startsWith("/") -> File(raw)
        else -> File(currentDir, raw)
    }

    private fun buildHelpText(): String = """
        ${ANSI_GREEN}DebTerm Commands${ANSI_RESET} ${ANSI_DIM}(real shell + deb.debian.org)${ANSI_RESET}

        ${ANSI_CYAN}APT / Packages${ANSI_RESET}
        apt update — Fetch live package index
        apt upgrade — Check upgradable packages
        apt list [filter] — List rootfs packages
        apt search <query> — Search package index
        apt show <pkg> — Show package details
        apt download <pkg> — Download & verify .deb
        apt install <pkg> — Download .deb (non-root note)
        dpkg -l [filter] — Table of rootfs packages

        ${ANSI_CYAN}Files & Shell (/system/bin/sh)${ANSI_RESET}
        curl [-I|-L|-s|-o file] <url> — Built-in HTTPS client
        cat /etc/os-release — Read Debian metadata
        ls [-la] [path] — List workspace files
        ls ~/android/<Folder> — List SAF folder
        uname -a · df -h · free -h — System stats
        Ctrl+C — Stop active command
    """.trimIndent() + "\n"

    private fun tokenize(input: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        var quoteChar = '"'
        for (ch in input) {
            when {
                inQuotes && ch == quoteChar -> inQuotes = false
                !inQuotes && (ch == '"' || ch == '\'') -> {
                    inQuotes = true
                    quoteChar = ch
                }
                !inQuotes && ch.isWhitespace() -> {
                    if (current.isNotEmpty()) {
                        result.add(current.toString())
                        current.clear()
                    }
                }
                else -> current.append(ch)
            }
        }
        if (current.isNotEmpty()) result.add(current.toString())
        return result
    }

    private suspend fun emitText(text: String) {
        _outputFlow.emit(text.toByteArray(Charsets.UTF_8))
    }

    companion object {
        const val ANSI_RESET = "\u001B[0m"
        const val ANSI_DIM = "\u001B[2m"
        const val ANSI_RED = "\u001B[31m"
        const val ANSI_GREEN = "\u001B[32m"
        const val ANSI_YELLOW = "\u001B[33m"
        const val ANSI_BLUE = "\u001B[34m"
        const val ANSI_CYAN = "\u001B[36m"
    }
}
