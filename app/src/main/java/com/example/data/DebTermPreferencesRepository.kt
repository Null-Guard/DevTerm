package com.example.data

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.backend.DebianWorkspaceManager
import com.example.backend.ImageStage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject

private val Context.debTermDataStore by preferencesDataStore(name = "debterm_preferences")

class DebTermPreferencesRepository(private val context: Context) {

    private val workspace = DebianWorkspaceManager(context)

    private object Keys {
        val TERMINAL_THEME_ID = stringPreferencesKey("terminal_theme_id")
        val FONT_SIZE_SP = floatPreferencesKey("font_size_sp")
        val CURSOR_STYLE = stringPreferencesKey("cursor_style")
        val SHOW_EXTRA_KEYS = booleanPreferencesKey("show_extra_keys")
        val ACTIVE_TAB_ID = stringPreferencesKey("active_tab_id")
        val SAVED_TABS_JSON = stringPreferencesKey("saved_tabs_json")
        val TAB_HISTORIES_JSON = stringPreferencesKey("tab_histories_json")
        val BRIDGED_FOLDERS_JSON = stringPreferencesKey("bridged_folders_json")
        val IMAGE_STAGE = stringPreferencesKey("image_stage")
        val IMAGE_VERSION = stringPreferencesKey("image_version")
        val IMAGE_URL = stringPreferencesKey("image_url")
        val IMAGE_EXPECTED_SHA = stringPreferencesKey("image_expected_sha")
        val IMAGE_VERIFIED_SHA = stringPreferencesKey("image_verified_sha")
        val IMAGE_SIZE_BYTES = longPreferencesKey("image_size_bytes")
        val IMAGE_STORAGE_PATH = stringPreferencesKey("image_storage_path")
        val CUSTOM_ROOTFS_PATH = stringPreferencesKey("custom_rootfs_path")
        val STARTUP_SCRIPT = stringPreferencesKey("startup_script")
        val RUN_STARTUP_ON_LAUNCH = booleanPreferencesKey("run_startup_on_launch")
        val AUTO_START_ON_BOOT = booleanPreferencesKey("auto_start_on_boot")
        val WAKE_LOCK_ENABLED = booleanPreferencesKey("wake_lock_enabled")
        val LAST_BOOT_TRIGGER_MS = longPreferencesKey("last_boot_trigger_ms")
        val BACKGROUND_MODE = stringPreferencesKey("background_mode")
        val BATTERY_STOP_THRESHOLD = intPreferencesKey("battery_stop_threshold")
        val ONBOARDING_DISMISSED = booleanPreferencesKey("onboarding_dismissed")
        val HAS_COMPLETED_SETUP = booleanPreferencesKey("has_completed_setup")
    }

    val preferencesFlow: Flow<AppPreferencesState> = context.debTermDataStore.data.map { prefs ->
        val tabs = parseTabs(prefs[Keys.SAVED_TABS_JSON])
        val histories = parseTabHistories(prefs[Keys.TAB_HISTORIES_JSON])
        val folders = parseFolders(prefs[Keys.BRIDGED_FOLDERS_JSON])
        val stageStr = prefs[Keys.IMAGE_STAGE] ?: ImageStage.NOT_INSTALLED.name
        val stage = runCatching { ImageStage.valueOf(stageStr) }.getOrDefault(ImageStage.NOT_INSTALLED)

        val rawSavedUrl = prefs[Keys.IMAGE_URL] ?: DEFAULT_TRIXIE_URL
        val isLegacyPlaceholder = rawSavedUrl.contains("deb.example.org")
        val savedPath = prefs[Keys.IMAGE_STORAGE_PATH] ?: ""
        val isRealFileOnDisk = workspace.isRealImageInstalled(savedPath)

        val resolvedSavedStage = when {
            isRealFileOnDisk -> ImageStage.READY
            isLegacyPlaceholder && stage == ImageStage.ERROR -> ImageStage.NOT_INSTALLED
            stage == ImageStage.READY && !isRealFileOnDisk -> ImageStage.NOT_INSTALLED
            else -> stage
        }

        AppPreferencesState(
            terminalThemeId = prefs[Keys.TERMINAL_THEME_ID] ?: "oled_black",
            fontSizeSp = (prefs[Keys.FONT_SIZE_SP] ?: 12.5f).coerceIn(9f, 22f),
            cursorStyle = CursorStyle.fromId(prefs[Keys.CURSOR_STYLE] ?: "block"),
            showExtraKeys = prefs[Keys.SHOW_EXTRA_KEYS] ?: true,
            activeTabId = prefs[Keys.ACTIVE_TAB_ID] ?: tabs.first().id,
            savedTabs = tabs,
            tabHistories = histories,
            bridgedFolders = folders,
            imageMetadata = DebianImageMetadata(
                stage = resolvedSavedStage,
                version = prefs[Keys.IMAGE_VERSION] ?: "Debian 13 (Trixie) arm64",
                url = if (isLegacyPlaceholder) DEFAULT_TRIXIE_URL else rawSavedUrl,
                expectedSha256 = prefs[Keys.IMAGE_EXPECTED_SHA] ?: "",
                verifiedSha256 = if (isRealFileOnDisk) (prefs[Keys.IMAGE_VERIFIED_SHA] ?: "") else "",
                compressedSizeBytes = if (isRealFileOnDisk) (prefs[Keys.IMAGE_SIZE_BYTES] ?: 0L) else 0L,
                storagePath = if (isRealFileOnDisk) savedPath else "",
                customRootfsPath = prefs[Keys.CUSTOM_ROOTFS_PATH] ?: ""
            ),
            startupScript = prefs[Keys.STARTUP_SCRIPT] ?: DebianWorkspaceManager.DEFAULT_STARTUP_SCRIPT,
            runStartupOnLaunch = prefs[Keys.RUN_STARTUP_ON_LAUNCH] ?: true,
            autoStartOnBoot = prefs[Keys.AUTO_START_ON_BOOT] ?: false,
            wakeLockEnabled = prefs[Keys.WAKE_LOCK_ENABLED] ?: false,
            lastBootTriggerMs = prefs[Keys.LAST_BOOT_TRIGGER_MS] ?: 0L,
            backgroundMode = BackgroundMode.fromId(prefs[Keys.BACKGROUND_MODE] ?: "keep_alive"),
            batteryStopThreshold = (prefs[Keys.BATTERY_STOP_THRESHOLD] ?: 15).coerceIn(5, 50),
            onboardingChecklistDismissed = prefs[Keys.ONBOARDING_DISMISSED] ?: false,
            hasCompletedFirstSetup = isRealFileOnDisk
        )
    }

    suspend fun setTerminalTheme(themeId: String) {
        context.debTermDataStore.edit { it[Keys.TERMINAL_THEME_ID] = themeId }
    }

    suspend fun setFontSize(sizeSp: Float) {
        context.debTermDataStore.edit { it[Keys.FONT_SIZE_SP] = sizeSp.coerceIn(9f, 22f) }
    }

    suspend fun setCursorStyle(style: CursorStyle) {
        context.debTermDataStore.edit { it[Keys.CURSOR_STYLE] = style.id }
    }

    suspend fun setShowExtraKeys(show: Boolean) {
        context.debTermDataStore.edit { it[Keys.SHOW_EXTRA_KEYS] = show }
    }

    suspend fun saveTabs(tabs: List<SavedTabMeta>, activeTabId: String) {
        val array = JSONArray()
        tabs.forEach { tab ->
            array.put(
                JSONObject()
                    .put("id", tab.id)
                    .put("title", tab.title)
            )
        }
        context.debTermDataStore.edit {
            it[Keys.SAVED_TABS_JSON] = array.toString()
            it[Keys.ACTIVE_TAB_ID] = activeTabId
        }
    }

    suspend fun saveTabHistory(tabId: String, history: List<String>) {
        val capped = history.takeLast(MAX_PERSISTED_HISTORY)
        context.debTermDataStore.edit { prefs ->
            val root = runCatching {
                JSONObject(prefs[Keys.TAB_HISTORIES_JSON] ?: "{}")
            }.getOrDefault(JSONObject())
            val arr = JSONArray()
            capped.forEach { arr.put(it) }
            root.put(tabId, arr)
            prefs[Keys.TAB_HISTORIES_JSON] = root.toString()
        }
    }

    suspend fun removeTabHistory(tabId: String) {
        context.debTermDataStore.edit { prefs ->
            val raw = prefs[Keys.TAB_HISTORIES_JSON] ?: return@edit
            val root = runCatching { JSONObject(raw) }.getOrNull() ?: return@edit
            root.remove(tabId)
            prefs[Keys.TAB_HISTORIES_JSON] = root.toString()
        }
    }

    suspend fun saveBridgedFolders(folders: List<BridgedFolder>) {
        val array = JSONArray()
        folders.forEach { f ->
            array.put(
                JSONObject()
                    .put("folderName", f.folderName)
                    .put("linuxPath", f.linuxPath)
                    .put("symlinkPath", f.symlinkPath)
                    .put("treeUri", f.treeUri ?: "")
                    .put("androidDisplayPath", f.androidDisplayPath)
                    .put("isEnabled", f.isEnabled)
                    .put("hasPersistedPermission", f.hasPersistedPermission)
            )
        }
        context.debTermDataStore.edit { it[Keys.BRIDGED_FOLDERS_JSON] = array.toString() }
    }

    suspend fun saveImageMetadata(meta: DebianImageMetadata, markSetupComplete: Boolean? = null) {
        context.debTermDataStore.edit {
            it[Keys.IMAGE_STAGE] = meta.stage.name
            it[Keys.IMAGE_VERSION] = meta.version
            it[Keys.IMAGE_URL] = meta.url
            it[Keys.IMAGE_EXPECTED_SHA] = meta.expectedSha256
            it[Keys.IMAGE_VERIFIED_SHA] = meta.verifiedSha256
            it[Keys.IMAGE_SIZE_BYTES] = meta.compressedSizeBytes
            it[Keys.IMAGE_STORAGE_PATH] = meta.storagePath
            it[Keys.CUSTOM_ROOTFS_PATH] = meta.customRootfsPath
            if (markSetupComplete != null) {
                it[Keys.HAS_COMPLETED_SETUP] = markSetupComplete
            }
        }
    }

    suspend fun setStartupScript(script: String) {
        context.debTermDataStore.edit { it[Keys.STARTUP_SCRIPT] = script }
    }

    suspend fun setRunStartupOnLaunch(enabled: Boolean) {
        context.debTermDataStore.edit { it[Keys.RUN_STARTUP_ON_LAUNCH] = enabled }
    }

    suspend fun setAutoStartOnBoot(enabled: Boolean) {
        context.debTermDataStore.edit { it[Keys.AUTO_START_ON_BOOT] = enabled }
    }

    suspend fun setWakeLockEnabled(enabled: Boolean) {
        context.debTermDataStore.edit { it[Keys.WAKE_LOCK_ENABLED] = enabled }
    }

    suspend fun recordBootTrigger(timestampMs: Long = System.currentTimeMillis()) {
        context.debTermDataStore.edit { it[Keys.LAST_BOOT_TRIGGER_MS] = timestampMs }
    }

    suspend fun setBackgroundMode(mode: BackgroundMode) {
        context.debTermDataStore.edit { it[Keys.BACKGROUND_MODE] = mode.id }
    }

    suspend fun setBatteryStopThreshold(percent: Int) {
        context.debTermDataStore.edit { it[Keys.BATTERY_STOP_THRESHOLD] = percent.coerceIn(5, 50) }
    }

    suspend fun setOnboardingChecklistDismissed(dismissed: Boolean) {
        context.debTermDataStore.edit { it[Keys.ONBOARDING_DISMISSED] = dismissed }
    }

    private fun parseTabs(json: String?): List<SavedTabMeta> {
        if (json.isNullOrBlank()) return listOf(SavedTabMeta("tab_1", "debian-1"))
        return runCatching {
            val arr = JSONArray(json)
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    add(SavedTabMeta(obj.getString("id"), obj.getString("title")))
                }
            }
            list.ifEmpty { listOf(SavedTabMeta("tab_1", "debian-1")) }
        }.getOrDefault(listOf(SavedTabMeta("tab_1", "debian-1")))
    }

    private fun parseFolders(json: String?): List<BridgedFolder> {
        if (json.isNullOrBlank()) return defaultBridgedFolders()
        return runCatching {
            val arr = JSONArray(json)
            val list = buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    val uriRaw = obj.optString("treeUri", "")
                    add(
                        BridgedFolder(
                            folderName = obj.getString("folderName"),
                            linuxPath = obj.optString("linuxPath", "/mnt/android/${obj.getString("folderName")}"),
                            symlinkPath = obj.optString("symlinkPath", "~/android/${obj.getString("folderName")}"),
                            treeUri = uriRaw.ifBlank { null },
                            androidDisplayPath = obj.optString("androidDisplayPath", "Internal storage/${obj.getString("folderName")}"),
                            isEnabled = obj.optBoolean("isEnabled", false),
                            hasPersistedPermission = obj.optBoolean("hasPersistedPermission", false)
                        )
                    )
                }
            }
            list.ifEmpty { defaultBridgedFolders() }
        }.getOrDefault(defaultBridgedFolders())
    }

    private fun parseTabHistories(json: String?): Map<String, List<String>> {
        if (json.isNullOrBlank()) return emptyMap()
        return runCatching {
            val obj = JSONObject(json)
            val result = mutableMapOf<String, List<String>>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val tabId = keys.next()
                val arr = obj.optJSONArray(tabId) ?: continue
                val items = buildList {
                    for (i in 0 until arr.length()) {
                        val entry = arr.optString(i, "")
                        if (entry.isNotEmpty()) add(entry)
                    }
                }
                if (items.isNotEmpty()) result[tabId] = items.takeLast(MAX_PERSISTED_HISTORY)
            }
            result
        }.getOrDefault(emptyMap())
    }

    companion object {
        const val DEFAULT_TRIXIE_URL = "https://images.linuxcontainers.org/images/debian/trixie/arm64/default/"
        private const val MAX_PERSISTED_HISTORY = 100
    }
}
