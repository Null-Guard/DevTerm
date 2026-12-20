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
import java.io.InputStream
import java.io.OutputStream

data class ProotRuntimeStatus(
    val prootBinaryFile: File?,
    val isProotBinaryPresent: Boolean,
    val isFullRootfsPresent: Boolean,
    val isActive: Boolean,
    val badgeLabel: String,
    val detailText: String,
    val expectedNativePath: String
)

/**
 * PRoot-ready TerminalBackend for Debian 13 (trixie, arm64).
 * Does NOT require compiling C/C++ or NDK code in Gradle.
 *
 * If a prebuilt arm64-v8a `libproot.so` binary exists in `nativeLibraryDir`
 * (or app-internal `files/proot/`) AND an executable Debian 13 rootfs is
 * available, it launches PRoot with `--link2symlink`, `-0` (root UID mapping),
 * `/dev`, `/proc`, `/sys`, and bridged Android folder bind mounts.
 *
 * Otherwise, it falls back to [LocalShellBackend] (real `/system/bin/sh` +
 * live Debian 13 APT HTTP client + built-in `curl`) with a minimal status line.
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
    private val runtimeStatus: ProotRuntimeStatus = inspectRuntime(context, customRootfsPathProvider())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _outputFlow = MutableSharedFlow<ByteArray>(extraBufferCapacity = 512)
    override val outputFlow: Flow<ByteArray> = _outputFlow.asSharedFlow()

    private val fallbackBackend = LocalShellBackend(
        context = context,
        sessionLabel = sessionLabel,
        bridgedFoldersProvider = bridgedFoldersProvider,
        startupScriptProvider = startupScriptProvider,
        imageVersionProvider = imageVersionProvider,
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
        get() = runtimeStatus.isActive

    override fun getStatus(): BackendStatus =
        if (runtimeStatus.isActive) status else fallbackBackend.getStatus()

    override suspend fun connect() {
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
            val rootDir = resolveActiveRootDir(context, customRootfsPathProvider())
            val tmpDir = workspace.tmpDir.apply { mkdirs() }
            val cmd = buildProotCommand(prootBin, rootDir, bridgedFoldersProvider())
            val pb = ProcessBuilder(cmd)
                .redirectErrorStream(true)
            val env = pb.environment()
            env["PROOT_TMP_DIR"] = tmpDir.absolutePath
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
            emitText("\u001B[33mPRoot start failed:\u001B[0m ${t.message}\n")
            fallbackForwardJob = scope.launch {
                fallbackBackend.outputFlow.collect { _outputFlow.emit(it) }
            }
            fallbackBackend.connect()
            status = fallbackBackend.getStatus()
        }
    }

    override suspend fun write(bytes: ByteArray) {
        if (!runtimeStatus.isActive || prootProcess == null) {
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
        if (!runtimeStatus.isActive || prootProcess == null) {
            fallbackBackend.executeLine(command)
            return
        }
        val line = if (command.endsWith("\n")) command else "$command\n"
        write(line.toByteArray(Charsets.UTF_8))
    }

    suspend fun emitSystemNotice(message: String) {
        if (!runtimeStatus.isActive || prootProcess == null) {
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
        if (!runtimeStatus.isActive) fallbackBackend.resize(cols, rows)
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

        // Mount bridged Android folders into /mnt/android/<Folder> and ~/android/<Folder>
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

        // Standard fallback bind mounts if host directories are readable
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
        fun resolveActiveRootDir(context: Context, customRootfsPath: String = ""): File {
            val custom = customRootfsPath.trim()
            if (custom.isNotEmpty() && !custom.startsWith("content://")) {
                val dir = File(custom)
                if (dir.exists() && dir.isDirectory) return dir
            }
            return DebianWorkspaceManager(context).workspaceRoot
        }

        fun inspectRuntime(context: Context, customRootfsPath: String = ""): ProotRuntimeStatus {
            val nativeDir = File(context.applicationInfo.nativeLibraryDir)
            val candidateBinaries = listOf(
                File(nativeDir, "libproot.so"),
                File(context.filesDir, "proot/libproot.so"),
                File(context.filesDir, "proot/proot")
            )
            val foundBinary = candidateBinaries.firstOrNull { it.exists() && it.isFile && it.length() > 0L }
            val workspaceRoot = resolveActiveRootDir(context, customRootfsPath)
            val hasFullRootfs = File(workspaceRoot, "bin/sh").exists() || File(workspaceRoot, "usr/bin/env").exists()
            val isActive = foundBinary != null && hasFullRootfs

            val badge = when {
                isActive -> "Debian 13 · PRoot Ready"
                foundBinary != null -> "Rootfs missing"
                else -> "PRoot binary missing (libproot.so)"
            }

            val detail = when {
                isActive -> "PRoot running with --link2symlink, -0 UID mapping, and Android bind mounts."
                foundBinary != null -> "Found ${foundBinary.name}. Download or import a Debian 13 (trixie) arm64 rootfs in Settings."
                else -> "Place arm64-v8a libproot.so in app/src/main/jniLibs/arm64-v8a/ for PRoot execution. Live Debian 13 APT, built-in curl, and Android shell are active."
            }

            return ProotRuntimeStatus(
                prootBinaryFile = foundBinary,
                isProotBinaryPresent = foundBinary != null,
                isFullRootfsPresent = hasFullRootfs,
                isActive = isActive,
                badgeLabel = badge,
                detailText = detail,
                expectedNativePath = File(nativeDir, "libproot.so").absolutePath
            )
        }
    }
}
