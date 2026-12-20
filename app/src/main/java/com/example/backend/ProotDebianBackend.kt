package com.example.backend

import android.content.Context
import android.os.Environment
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
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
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
            onCwdChanged("~")
            emitText("\u001B[32mDebian 13 · PRoot Ready\u001B[0m\n")

            readerJob = scope.launch {
                val input: InputStream = proc.inputStream
                val buf = ByteArray(4096)
                try {
                    while (true) {
                        val read = input.read(buf)
                        if (read == -1) break
                        _outputFlow.emit(buf.copyOf(read))
                    }
                } finally {
                    onJobStateChanged(false, null)
                    if (status != BackendStatus.CLOSED) status = BackendStatus.DISCONNECTED
                }
            }
        } catch (t: Throwable) {
            prootProcess = null
            prootStdin = null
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

    override suspend fun write(bytes: ByteArray) {
        if (!isUsingProot) {
            fallbackBackend.write(bytes)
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
        if (!isUsingProot) {
            fallbackBackend.executeLine(command)
            return
        }
        val line = if (command.endsWith("\n")) command else "$command\n"
        write(line.toByteArray(Charsets.UTF_8))
    }

    suspend fun emitSystemNotice(message: String) {
        if (!isUsingProot) {
            fallbackBackend.emitSystemNotice(message)
        } else {
            emitText("$message\n")
        }
    }

    fun getHistoryEntry(delta: Int, currentText: String): String =
        fallbackBackend.getHistoryEntry(delta, currentText)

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
