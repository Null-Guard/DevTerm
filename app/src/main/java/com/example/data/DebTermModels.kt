package com.example.data

import com.example.backend.DebianWorkspaceManager
import com.example.backend.ImageStage

enum class CursorStyle(val id: String, val label: String) {
    BLOCK("block", "Block"),
    UNDERLINE("underline", "Underline"),
    BAR("bar", "Bar");

    companion object {
        fun fromId(id: String): CursorStyle = entries.firstOrNull { it.id == id } ?: BLOCK
    }
}

enum class BackgroundMode(val id: String, val label: String, val description: String) {
    OFF("off", "Off", "Pause background service when app leaves the foreground."),
    KEEP_ALIVE("keep_alive", "Keep Alive", "Always-on headless server via persistent notification."),
    ECO("eco", "Eco Mode", "Throttle checks & auto-pause when Battery Saver is active.");

    companion object {
        fun fromId(id: String): BackgroundMode = entries.firstOrNull { it.id == id } ?: KEEP_ALIVE
    }
}

data class SavedTabMeta(
    val id: String,
    val title: String
)

data class BridgedFolder(
    val folderName: String,
    val linuxPath: String = "/mnt/android/$folderName",
    val symlinkPath: String = "~/android/$folderName",
    val treeUri: String? = null,
    val androidDisplayPath: String = "Internal storage/$folderName",
    val isEnabled: Boolean = false,
    val hasPersistedPermission: Boolean = false
)

data class DebianImageMetadata(
    val stage: ImageStage = ImageStage.NOT_INSTALLED,
    val version: String = "Debian 13 (Trixie) arm64",
    val url: String = "https://images.linuxcontainers.org/images/debian/trixie/arm64/default/",
    val expectedSha256: String = "",
    val verifiedSha256: String = "",
    val compressedSizeBytes: Long = 0L,
    val storagePath: String = "",
    val customRootfsPath: String = ""
)

data class AppPreferencesState(
    val terminalThemeId: String = "oled_black",
    val fontSizeSp: Float = 12.5f,
    val cursorStyle: CursorStyle = CursorStyle.BLOCK,
    val showExtraKeys: Boolean = true,
    val activeTabId: String = "tab_1",
    val savedTabs: List<SavedTabMeta> = listOf(SavedTabMeta("tab_1", "debian-1")),
    val tabHistories: Map<String, List<String>> = emptyMap(),
    val bridgedFolders: List<BridgedFolder> = defaultBridgedFolders(),
    val imageMetadata: DebianImageMetadata = DebianImageMetadata(),
    val startupScript: String = DebianWorkspaceManager.DEFAULT_STARTUP_SCRIPT,
    val runStartupOnLaunch: Boolean = true,
    val autoStartOnBoot: Boolean = false,
    val wakeLockEnabled: Boolean = false,
    val lastBootTriggerMs: Long = 0L,
    val backgroundMode: BackgroundMode = BackgroundMode.KEEP_ALIVE,
    val batteryStopThreshold: Int = 15,
    val onboardingChecklistDismissed: Boolean = false,
    val hasCompletedFirstSetup: Boolean = false
)

fun defaultBridgedFolders(): List<BridgedFolder> = listOf(
    BridgedFolder(
        folderName = "Downloads",
        androidDisplayPath = "Internal storage/Download",
        isEnabled = false,
        hasPersistedPermission = false
    ),
    BridgedFolder(
        folderName = "Documents",
        androidDisplayPath = "Internal storage/Documents",
        isEnabled = false,
        hasPersistedPermission = false
    ),
    BridgedFolder(
        folderName = "Pictures",
        androidDisplayPath = "Internal storage/Pictures",
        isEnabled = false,
        hasPersistedPermission = false
    ),
    BridgedFolder(
        folderName = "Music",
        androidDisplayPath = "Internal storage/Music",
        isEnabled = false,
        hasPersistedPermission = false
    )
)
