package com.example.backend

import android.app.ActivityManager
import android.content.Context
import android.os.StatFs
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class StorageSnapshot(
    val totalBytes: Long,
    val freeBytes: Long,
    val usedBytes: Long
)

class DebianWorkspaceManager(private val context: Context) {

    val workspaceRoot: File
        get() = File(context.filesDir, "debian_workspace").apply { mkdirs() }

    val homeDir: File
        get() = File(workspaceRoot, "home/debian").apply { mkdirs() }

    val etcDir: File
        get() = File(workspaceRoot, "etc").apply { mkdirs() }

    val varLogDir: File
        get() = File(workspaceRoot, "var/log").apply { mkdirs() }

    val tmpDir: File
        get() = File(workspaceRoot, "tmp").apply { mkdirs() }

    val androidMountDir: File
        get() = File(workspaceRoot, "mnt/android").apply { mkdirs() }

    val homeAndroidDir: File
        get() = File(homeDir, "android").apply { mkdirs() }

    val startupScriptFile: File
        get() = File(homeDir, ".startup.sh")

    val imageManifestFile: File
        get() = File(etcDir, "image-manifest.json")

    fun ensureBaseDirectories() {
        workspaceRoot
        homeDir
        File(homeDir, "projects").mkdirs()
        homeAndroidDir
        androidMountDir
        etcDir
        varLogDir
        tmpDir
    }

    fun isRealImageInstalled(storagePath: String): Boolean {
        if (storagePath.isBlank()) return false
        if (storagePath.endsWith(".manifest", ignoreCase = true)) return false
        val file = File(storagePath)
        return file.exists() && file.isFile && file.length() > 1024L
    }

    fun initializeFromVerifiedImage(
        archiveFile: File,
        versionLabel: String,
        sourceUrl: String,
        sha256: String,
        startupScript: String
    ) {
        ensureBaseDirectories()

        val manifest = JSONObject()
            .put("version", versionLabel)
            .put("sourceUrl", sourceUrl)
            .put("archivePath", archiveFile.absolutePath)
            .put("archiveSizeBytes", archiveFile.length())
            .put("sha256", sha256)
            .put("installedAt", SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.US).format(Date()))
        imageManifestFile.writeText(manifest.toString(2))

        val bashrcFile = File(homeDir, ".bashrc")
        if (!bashrcFile.exists()) {
            bashrcFile.writeText(
                """
                # ~/.bashrc
                export TERM=xterm-256color
                export LANG=C.UTF-8
                export HOME=${homeDir.absolutePath}
                export TMPDIR=${tmpDir.absolutePath}
                export DEBTERM_ARCHIVE=${archiveFile.absolutePath}
                """.trimIndent() + "\n"
            )
        }

        syncStartupScript(startupScript)

        val readmeFile = File(homeDir, "README.md")
        readmeFile.writeText(
            """
            # DebTerm Workspace

            - Image: $versionLabel
            - Archive: ${archiveFile.absolutePath}
            - Size: ${String.format(Locale.US, "%.1f MB", archiveFile.length() / 1_048_576.0)}
            - SHA-256: $sha256
            - Shell runtime: /system/bin/sh (device kernel)
            - Bridged Android folders: /mnt/android/<Folder> (and ~/android/<Folder>)
            """.trimIndent() + "\n"
        )

        val logFile = File(varLogDir, "debterm.log")
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        logFile.appendText("[$ts] Verified image installed: $versionLabel (${archiveFile.length()} bytes, sha256=${sha256.take(16)}...)\n")
    }

    fun syncStartupScript(script: String) {
        ensureBaseDirectories()
        startupScriptFile.writeText(script.ifBlank { DEFAULT_STARTUP_SCRIPT })
        startupScriptFile.setExecutable(true, true)
    }

    fun clearWorkspaceManifest() {
        if (imageManifestFile.exists()) imageManifestFile.delete()
    }

    fun readStorageSnapshot(): StorageSnapshot {
        return runCatching {
            val stat = StatFs(context.filesDir.absolutePath)
            val total = stat.totalBytes
            val free = stat.availableBytes
            StorageSnapshot(totalBytes = total, freeBytes = free, usedBytes = (total - free).coerceAtLeast(0L))
        }.getOrDefault(StorageSnapshot(0L, 0L, 0L))
    }

    fun readSystemAvailableMemoryMb(): Pair<Int, Int> {
        return runCatching {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            val info = ActivityManager.MemoryInfo()
            am.getMemoryInfo(info)
            val totalMb = (info.totalMem / (1024L * 1024L)).toInt()
            val availMb = (info.availMem / (1024L * 1024L)).toInt()
            availMb to totalMb
        }.getOrDefault(0 to 0)
    }

    fun formatPromptPath(currentDir: File): String {
        val abs = runCatching { currentDir.canonicalPath }.getOrDefault(currentDir.absolutePath)
        val homeAbs = runCatching { homeDir.canonicalPath }.getOrDefault(homeDir.absolutePath)
        val rootAbs = runCatching { workspaceRoot.canonicalPath }.getOrDefault(workspaceRoot.absolutePath)
        return when {
            abs == homeAbs -> "~"
            abs.startsWith("$homeAbs/") -> "~/" + abs.removePrefix("$homeAbs/")
            abs == rootAbs -> "/"
            abs.startsWith("$rootAbs/") -> abs.removePrefix(rootAbs)
            else -> abs
        }
    }

    companion object {
        const val DEFAULT_STARTUP_SCRIPT =
            "#!/system/bin/sh\n# Runs automatically when the workspace starts\necho \"[startup] Workspace ready at \$(date)\"\necho \"[startup] Home: \$HOME\"\n"
    }
}
