package com.example.ui

import android.app.Application
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.backend.DebianImageDownloader
import com.example.backend.DebianWorkspaceManager
import com.example.backend.ImageDownloadProgress
import com.example.backend.ImageStage
import com.example.backend.ProotDebianBackend
import com.example.backend.ProotRuntimeStatus
import com.example.backend.RootfsExtractor
import com.example.backend.SafBridgeResolver
import com.example.backend.StorageSnapshot
import com.example.data.AppPreferencesState
import com.example.data.BackgroundMode
import com.example.data.BridgedFolder
import com.example.data.CursorStyle
import com.example.data.DebTermPreferencesRepository
import com.example.data.DebianImageMetadata
import com.example.service.DebianBackgroundService
import com.example.service.ServiceRuntimeStatus
import com.example.service.SessionRegistry
import com.example.ui.terminal.TerminalScreenSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class AppDestination(val route: String, val label: String) {
    TERMINAL("terminal", "Terminal"),
    FILES("files", "File Bridge"),
    BACKGROUND("background", "Background"),
    SETTINGS("settings", "Settings")
}

data class TerminalSessionUi(
    val id: String,
    val title: String,
    val screenSnapshot: TerminalScreenSnapshot = TerminalScreenSnapshot(),
    val promptText: String = "~ $",
    val cwd: String = "~",
    val isRoot: Boolean = false,
    val hasRunningJob: Boolean = false,
    val runningJobLabel: String? = null
)

/**
 * Thin UI ViewModel that attaches to the process-scoped [SessionRegistry] and
 * [DebianBackgroundService]. It intentionally does NOT own or terminate any
 * PRoot processes in [onCleared], keeping Debian running 24/7 across app
 * minimizes, screen locks, and swipes from Recents.
 */
class DebTermViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    private val repository = DebTermPreferencesRepository(appContext)
    private val downloader = DebianImageDownloader(appContext)
    private val workspace = DebianWorkspaceManager(appContext)
    private val extractor = RootfsExtractor(workspace)
    private val safResolver = SafBridgeResolver(appContext)

    val preferences: StateFlow<AppPreferencesState> = repository.preferencesFlow.stateIn(
        scope = viewModelScope,
        started = SharingStarted.Eagerly,
        initialValue = AppPreferencesState()
    )

    val serviceStatus: StateFlow<ServiceRuntimeStatus> = DebianBackgroundService.runtimeStatus
    val sessions: StateFlow<List<TerminalSessionUi>> = SessionRegistry.sessions
    val activeTabId: StateFlow<String> = SessionRegistry.activeTabId
    val showExitConfirmDialog: StateFlow<Boolean> = SessionRegistry.showExitConfirmDialog
    val statusMessage: StateFlow<String?> = SessionRegistry.statusMessage

    private val _isPreferencesLoaded = MutableStateFlow(false)
    val isPreferencesLoaded: StateFlow<Boolean> = _isPreferencesLoaded.asStateFlow()

    private val _isImageInstalled = MutableStateFlow(false)
    val isImageInstalled: StateFlow<Boolean> = _isImageInstalled.asStateFlow()

    private val _currentDestination = MutableStateFlow(AppDestination.TERMINAL)
    val currentDestination: StateFlow<AppDestination> = _currentDestination.asStateFlow()

    private val _ctrlArmed = MutableStateFlow(false)
    val ctrlArmed: StateFlow<Boolean> = _ctrlArmed.asStateFlow()

    private val _altArmed = MutableStateFlow(false)
    val altArmed: StateFlow<Boolean> = _altArmed.asStateFlow()

    private val _currentInput = MutableStateFlow(TextFieldValue(""))
    val currentInput: StateFlow<TextFieldValue> = _currentInput.asStateFlow()

    private val _downloadProgress = MutableStateFlow(ImageDownloadProgress(ImageStage.NOT_INSTALLED))
    val downloadProgress: StateFlow<ImageDownloadProgress> = _downloadProgress.asStateFlow()

    private val _storageSnapshot = MutableStateFlow(StorageSnapshot(0L, 0L, 0L))
    val storageSnapshot: StateFlow<StorageSnapshot> = _storageSnapshot.asStateFlow()

    private val _folderItemCounts = MutableStateFlow<Map<String, Int>>(emptyMap())
    val folderItemCounts: StateFlow<Map<String, Int>> = _folderItemCounts.asStateFlow()

    private val _isUiInForeground = MutableStateFlow(true)
    val isUiInForeground: StateFlow<Boolean> = _isUiInForeground.asStateFlow()

    private val _prootStatus = MutableStateFlow(ProotDebianBackend.inspectRuntime(appContext))
    val prootStatus: StateFlow<ProotRuntimeStatus> = _prootStatus.asStateFlow()

    private var downloadJob: Job? = null
    @Volatile
    private var latestBackgroundMode: BackgroundMode = BackgroundMode.KEEP_ALIVE
    @Volatile
    private var latestWakeLockEnabled: Boolean = false
    @Volatile
    private var latestBatteryThreshold: Int = 15

    init {
        viewModelScope.launch {
            refreshStorageStats()
            val initialPrefs = repository.preferencesFlow.first()
            ProotDebianBackend.ensureLibTallocExtracted(appContext)
            val installed = workspace.isRealImageInstalled(initialPrefs.imageMetadata.storagePath)
            _isImageInstalled.value = installed
            _prootStatus.value = ProotDebianBackend.inspectRuntime(
                appContext,
                initialPrefs.imageMetadata.customRootfsPath
            )

            _downloadProgress.value = ImageDownloadProgress(
                stage = if (installed) ImageStage.READY else initialPrefs.imageMetadata.stage,
                progress = if (installed) 1f else 0f,
                downloadedBytes = if (installed) initialPrefs.imageMetadata.compressedSizeBytes else 0L,
                totalBytes = if (installed) initialPrefs.imageMetadata.compressedSizeBytes else 0L,
                computedSha256 = if (installed) initialPrefs.imageMetadata.verifiedSha256 else ""
            )

            latestBackgroundMode = initialPrefs.backgroundMode
            latestWakeLockEnabled = initialPrefs.wakeLockEnabled
            latestBatteryThreshold = initialPrefs.batteryStopThreshold

            // Attach to existing live sessions in SessionRegistry (never restarts Debian if already alive)
            SessionRegistry.ensureInitialized(appContext)
            SessionRegistry.setUiAttached(true)

            // Always startForegroundService on launch when Background Mode is enabled so
            // the service is genuinely started (not merely bound by MainActivity.onStart)
            // and immediately acquires WakeLock/WifiLock when enabled.
            if (initialPrefs.backgroundMode != BackgroundMode.OFF) {
                runCatching {
                    DebianBackgroundService.start(
                        context = appContext,
                        mode = initialPrefs.backgroundMode,
                        sessionCount = initialPrefs.savedTabs.size.coerceAtLeast(1),
                        batteryThreshold = initialPrefs.batteryStopThreshold,
                        wakeLockEnabled = initialPrefs.wakeLockEnabled,
                        runStartupScript = initialPrefs.runStartupOnLaunch
                    )
                }
            }

            _currentDestination.value = AppDestination.TERMINAL

            if (installed && !extractor.isFullRootfsExtracted()) {
                ensureRootfsExtractedAsync(
                    File(initialPrefs.imageMetadata.storagePath),
                    initialPrefs.imageMetadata.verifiedSha256
                )
            }

            refreshSafCounts(initialPrefs.bridgedFolders)
            _isPreferencesLoaded.value = true
        }
    }

    private fun ensureRootfsExtractedAsync(archiveFile: File, sha256: String) {
        viewModelScope.launch {
            SessionRegistry.emitSystemNoticeToActive(
                "\u001B[36m[rootfs]\u001B[0m Extracting full Debian 13 tree (symlinks + permissions) from ${archiveFile.name}…"
            )
            _downloadProgress.value = _downloadProgress.value.copy(
                stage = ImageStage.VERIFYING_SHA256,
                progress = 1f
            )
            val result = extractor.extractRealRootfs(archiveFile, sha256)
            result.onSuccess { summary ->
                withContext(Dispatchers.IO) {
                    ProotDebianBackend.configureRootfsEnvironment(appContext, summary.rootDir)
                }
                _downloadProgress.value = ImageDownloadProgress(
                    stage = ImageStage.READY,
                    progress = 1f,
                    downloadedBytes = archiveFile.length(),
                    totalBytes = archiveFile.length(),
                    computedSha256 = sha256
                )
                refreshStorageStats()
                val diag = RootfsExtractor.buildRootfsDiagnostics(summary.rootDir)
                val warnText = if (summary.skippedErrors > 0) {
                    " (${summary.skippedErrors} warnings: ${summary.firstErrors.take(2).joinToString("; ")})"
                } else ""
                SessionRegistry.emitSystemNoticeToActive(
                    "\u001B[32m[rootfs]\u001B[0m Extracted ${summary.filesExtracted} files, ${summary.symlinksCreated} symlinks, ${summary.hardlinksCreated} hardlinks$warnText.\n\u001B[2m$diag\u001B[0m"
                )
                SessionRegistry.updateStatusMessage(
                    "Full rootfs extracted (${summary.filesExtracted} files, ${summary.symlinksCreated} symlinks)"
                )
                SessionRegistry.autoLaunchProotIfReady()
            }.onFailure { err ->
                _downloadProgress.value = _downloadProgress.value.copy(
                    stage = ImageStage.ERROR,
                    errorMessage = "Extraction failed: ${err.message}"
                )
                SessionRegistry.emitSystemNoticeToActive(
                    "\u001B[31m[rootfs]\u001B[0m Extraction warning: ${err.message}"
                )
            }
        }
    }

    fun reextractRootfs() {
        val meta = preferences.value.imageMetadata
        val archiveFile = File(meta.storagePath)
        if (!archiveFile.exists() || archiveFile.length() == 0L) {
            SessionRegistry.updateStatusMessage("No verified .tar.xz archive found on disk")
            return
        }
        ensureRootfsExtractedAsync(archiveFile, meta.verifiedSha256)
        SessionRegistry.updateStatusMessage("Re-extracting full Debian 13 rootfs…")
    }

    fun refreshRootfsDiagnostics() {
        refreshStorageStats()
    }

    private fun refreshStorageStats() {
        viewModelScope.launch(Dispatchers.IO) {
            _storageSnapshot.value = workspace.readStorageSnapshot()
            _prootStatus.value = ProotDebianBackend.inspectRuntime(
                appContext,
                preferences.value.imageMetadata.customRootfsPath
            )
            SessionRegistry.refreshProotStatus()
        }
    }

    private fun refreshSafCounts(folders: List<BridgedFolder>) {
        viewModelScope.launch(Dispatchers.IO) {
            val counts = mutableMapOf<String, Int>()
            folders.forEach { folder ->
                if (folder.hasPersistedPermission && !folder.treeUri.isNullOrBlank()) {
                    counts[folder.folderName] = safResolver.countItems(folder.treeUri)
                }
            }
            _folderItemCounts.value = counts
        }
    }

    fun onForegroundChanged(inForeground: Boolean) {
        _isUiInForeground.value = inForeground
        SessionRegistry.setUiAttached(inForeground)
        if (inForeground) {
            SessionRegistry.ensureInitialized(appContext)
            refreshStorageStats()
            refreshSafCounts(preferences.value.bridgedFolders)
        }
    }

    fun navigateTo(destination: AppDestination) {
        _currentDestination.value = destination
        if (destination == AppDestination.SETTINGS) refreshStorageStats()
        if (destination == AppDestination.FILES) refreshSafCounts(preferences.value.bridgedFolders)
    }

    fun clearStatusMessage() {
        SessionRegistry.updateStatusMessage(null)
    }

    fun dismissExitDialog() {
        SessionRegistry.dismissExitDialog()
    }

    fun createNewTab() {
        SessionRegistry.createNewTab()
        _currentInput.value = TextFieldValue("")
    }

    fun selectTab(id: String) {
        SessionRegistry.selectTab(id)
        _currentInput.value = TextFieldValue("")
    }

    fun renameTab(id: String, newTitle: String) {
        SessionRegistry.renameTab(id, newTitle)
    }

    fun closeTab(id: String) {
        val wasActive = activeTabId.value == id
        SessionRegistry.closeTab(id)
        if (wasActive) {
            _currentInput.value = TextFieldValue("")
        }
    }

    fun updateInputText(newValue: TextFieldValue) {
        val previous = _currentInput.value
        val addedChar = if (newValue.text.length == previous.text.length + 1) {
            val pos = (newValue.selection.end - 1).coerceIn(0, newValue.text.length - 1)
            newValue.text[pos]
        } else null
        if (addedChar != null && (_ctrlArmed.value || _altArmed.value)) {
            if (_ctrlArmed.value) {
                handleCtrlCombo(addedChar)
                _ctrlArmed.value = false
                _altArmed.value = false
                return
            }
            if (_altArmed.value) {
                _altArmed.value = false
                _currentInput.value = newValue
                return
            }
        }
        _currentInput.value = newValue
    }

    private fun handleCtrlCombo(ch: Char) {
        val lower = ch.lowercaseChar()
        val isRunning = SessionRegistry.isActiveSessionRunningJob()
        when (lower) {
            'c' -> {
                _currentInput.value = TextFieldValue("")
                SessionRegistry.writeToActive("\u0003".toByteArray(Charsets.UTF_8))
            }
            'l' -> SessionRegistry.writeToActive("\u000C".toByteArray(Charsets.UTF_8))
            'd' -> SessionRegistry.writeToActive("\u0004".toByteArray(Charsets.UTF_8))
            'u' -> {
                if (isRunning) {
                    SessionRegistry.writeToActive(byteArrayOf(0x15))
                } else {
                    _currentInput.value = TextFieldValue("")
                }
            }
            in 'a'..'z' -> {
                val ctrlByte = (lower.code - 'a'.code + 1).toByte()
                SessionRegistry.writeToActive(byteArrayOf(ctrlByte))
            }
            else -> insertAtCursor("^${ch.uppercaseChar()}")
        }
    }

    private fun insertAtCursor(inserted: String) {
        val cur = _currentInput.value
        val start = cur.selection.min.coerceIn(0, cur.text.length)
        val end = cur.selection.max.coerceIn(start, cur.text.length)
        val updated = cur.text.substring(0, start) + inserted + cur.text.substring(end)
        val newCursor = start + inserted.length
        _currentInput.value = TextFieldValue(updated, TextRange(newCursor))
    }

    fun submitCurrentInput() {
        val cmd = _currentInput.value.text
        _currentInput.value = TextFieldValue("")
        _ctrlArmed.value = false
        _altArmed.value = false
        executeCommand(cmd)
    }

    fun executeCommand(command: String) {
        SessionRegistry.executeCommand(command)
    }

    fun toggleCtrl() {
        _ctrlArmed.value = !_ctrlArmed.value
    }

    fun toggleAlt() {
        _altArmed.value = !_altArmed.value
    }

    fun onExtraKey(key: String) {
        val cur = _currentInput.value
        if (SessionRegistry.isActiveSessionRunningJob() && key in RUNNING_PASSTHROUGH_KEYS) {
            _ctrlArmed.value = false
            _altArmed.value = false
            if (SessionRegistry.sendKeyToRunningCommand(key)) {
                return
            }
        }
        when (key) {
            "Ctrl" -> toggleCtrl()
            "Alt" -> toggleAlt()
            "Esc" -> {
                _ctrlArmed.value = false
                _altArmed.value = false
                SessionRegistry.writeToActive("\u001B".toByteArray(Charsets.UTF_8))
            }
            "Tab" -> {
                val inputBefore = cur.text
                viewModelScope.launch {
                    val completed = SessionRegistry.handleTabKey(inputBefore)
                    if (completed != inputBefore && _currentInput.value.text == inputBefore) {
                        _currentInput.value = TextFieldValue(completed, TextRange(completed.length))
                    }
                }
            }
            "Clear" -> {
                _ctrlArmed.value = false
                _altArmed.value = false
                SessionRegistry.writeToActive("\u000C".toByteArray(Charsets.UTF_8))
            }
            "↑" -> {
                val entry = SessionRegistry.getHistoryEntry(-1, cur.text)
                _currentInput.value = TextFieldValue(entry, TextRange(entry.length))
            }
            "↓" -> {
                val entry = SessionRegistry.getHistoryEntry(1, cur.text)
                _currentInput.value = TextFieldValue(entry, TextRange(entry.length))
            }
            "←" -> {
                val nextPos = (cur.selection.start - 1).coerceAtLeast(0)
                _currentInput.value = cur.copy(selection = TextRange(nextPos))
            }
            "→" -> {
                val nextPos = (cur.selection.end + 1).coerceAtMost(cur.text.length)
                _currentInput.value = cur.copy(selection = TextRange(nextPos))
            }
            "Home" -> _currentInput.value = cur.copy(selection = TextRange(0))
            "End" -> _currentInput.value = cur.copy(selection = TextRange(cur.text.length))
            "|", "/", "-", "~" -> {
                _ctrlArmed.value = false
                _altArmed.value = false
                insertAtCursor(key)
            }
        }
    }

    fun pasteText(text: String) {
        val cleaned = text.replace("\r\n", " ").replace('\n', ' ')
        insertAtCursor(cleaned)
    }

    fun setTerminalTheme(themeId: String) {
        viewModelScope.launch { repository.setTerminalTheme(themeId) }
    }

    fun setFontSize(sizeSp: Float) {
        viewModelScope.launch { repository.setFontSize(sizeSp.coerceIn(9f, 22f)) }
    }

    fun setCursorStyle(style: CursorStyle) {
        viewModelScope.launch { repository.setCursorStyle(style) }
    }

    fun setShowExtraKeys(show: Boolean) {
        viewModelScope.launch { repository.setShowExtraKeys(show) }
    }

    // --- Real Debian Image Manager ---

    fun startImageDownload(url: String, expectedSha256: String) {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank() || (!cleanUrl.startsWith("http://") && !cleanUrl.startsWith("https://"))) {
            _downloadProgress.value = ImageDownloadProgress(
                stage = ImageStage.ERROR,
                errorMessage = "Enter a valid http:// or https:// Debian arm64 image URL."
            )
            return
        }
        downloadJob?.cancel()
        val meta = preferences.value.imageMetadata.copy(
            stage = ImageStage.DOWNLOADING,
            url = cleanUrl,
            expectedSha256 = expectedSha256.trim(),
            storagePath = ""
        )
        viewModelScope.launch { repository.saveImageMetadata(meta) }

        downloadJob = viewModelScope.launch {
            _downloadProgress.value = ImageDownloadProgress(ImageStage.DOWNLOADING, progress = 0f)
            val result = downloader.downloadAndVerify(
                url = cleanUrl,
                expectedSha256 = expectedSha256,
                startupScript = preferences.value.startupScript
            ) { prog ->
                _downloadProgress.value = prog
            }
            result.onSuccess { resolved ->
                val readyMeta = meta.copy(
                    stage = ImageStage.READY,
                    version = resolved.versionLabel,
                    url = cleanUrl,
                    compressedSizeBytes = resolved.file.length(),
                    verifiedSha256 = resolved.sha256,
                    storagePath = resolved.file.absolutePath
                )
                repository.saveImageMetadata(readyMeta, markSetupComplete = true)
                _isImageInstalled.value = true
                refreshStorageStats()
                resolved.extractionSummary?.let { summary ->
                    withContext(Dispatchers.IO) {
                        ProotDebianBackend.configureRootfsEnvironment(appContext, summary.rootDir)
                    }
                    val diag = RootfsExtractor.buildRootfsDiagnostics(summary.rootDir)
                    SessionRegistry.emitSystemNoticeToActive(
                        "\u001B[32m[rootfs]\u001B[0m Extracted ${summary.filesExtracted} files, ${summary.symlinksCreated} symlinks, ${summary.hardlinksCreated} hardlinks.\n\u001B[2m$diag\u001B[0m"
                    )
                }
                SessionRegistry.autoLaunchProotIfReady()
                SessionRegistry.updateStatusMessage("${resolved.versionLabel} verified and ready")
            }.onFailure { err ->
                val message = err.message ?: "Download failed"
                _downloadProgress.value = ImageDownloadProgress(
                    stage = ImageStage.ERROR,
                    errorMessage = message
                )
                repository.saveImageMetadata(meta.copy(stage = ImageStage.ERROR))
            }
        }
    }

    fun importRootfsArchive(uri: Uri, displayName: String, expectedSha256: String) {
        downloadJob?.cancel()
        val meta = preferences.value.imageMetadata.copy(
            stage = ImageStage.DOWNLOADING,
            expectedSha256 = expectedSha256.trim(),
            storagePath = "",
            customRootfsPath = ""
        )
        viewModelScope.launch { repository.saveImageMetadata(meta) }

        downloadJob = viewModelScope.launch {
            _downloadProgress.value = ImageDownloadProgress(ImageStage.DOWNLOADING, progress = 0f)
            val result = downloader.importLocalArchive(
                uri = uri,
                displayName = displayName,
                expectedSha256 = expectedSha256,
                startupScript = preferences.value.startupScript
            ) { prog ->
                _downloadProgress.value = prog
            }
            result.onSuccess { resolved ->
                val readyMeta = meta.copy(
                    stage = ImageStage.READY,
                    version = resolved.versionLabel,
                    url = preferences.value.imageMetadata.url,
                    compressedSizeBytes = resolved.file.length(),
                    verifiedSha256 = resolved.sha256,
                    storagePath = resolved.file.absolutePath,
                    customRootfsPath = ""
                )
                repository.saveImageMetadata(readyMeta, markSetupComplete = true)
                _isImageInstalled.value = true
                refreshStorageStats()
                resolved.extractionSummary?.let { summary ->
                    withContext(Dispatchers.IO) {
                        ProotDebianBackend.configureRootfsEnvironment(appContext, summary.rootDir)
                    }
                    val diag = RootfsExtractor.buildRootfsDiagnostics(summary.rootDir)
                    SessionRegistry.emitSystemNoticeToActive(
                        "\u001B[32m[rootfs]\u001B[0m Extracted ${summary.filesExtracted} files, ${summary.symlinksCreated} symlinks, ${summary.hardlinksCreated} hardlinks.\n\u001B[2m$diag\u001B[0m"
                    )
                }
                SessionRegistry.autoLaunchProotIfReady()
                SessionRegistry.updateStatusMessage("Imported ${resolved.file.name}")
            }.onFailure { err ->
                _downloadProgress.value = ImageDownloadProgress(
                    stage = ImageStage.ERROR,
                    errorMessage = err.message ?: "Import failed"
                )
                repository.saveImageMetadata(meta.copy(stage = ImageStage.ERROR))
            }
        }
    }

    fun selectExistingRootfsFolder(treeUri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val resolvedPath = resolveTreeUriToPath(treeUri) ?: treeUri.toString()
            val updatedMeta = preferences.value.imageMetadata.copy(
                customRootfsPath = resolvedPath,
                stage = if (!resolvedPath.startsWith("content://")) ImageStage.READY else preferences.value.imageMetadata.stage
            )
            repository.saveImageMetadata(updatedMeta)
            _prootStatus.value = ProotDebianBackend.inspectRuntime(appContext, resolvedPath)
            val hasRootfs = _prootStatus.value.isFullRootfsPresent
            SessionRegistry.updateStatusMessage(
                when {
                    hasRootfs -> "Selected Debian rootfs folder"
                    resolvedPath.startsWith("content://") -> "Saved SAF folder reference (import .tar.xz for direct PRoot path)"
                    else -> "Folder saved (no bin/sh or usr/bin/env detected)"
                }
            )
        }
    }

    private fun resolveTreeUriToPath(treeUri: Uri): String? {
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parts = docId.split(':', limit = 2)
            if (parts.size == 2 && parts[0].equals("primary", ignoreCase = true)) {
                val base = Environment.getExternalStorageDirectory().absolutePath
                "$base/${parts[1].trimStart('/')}"
            } else {
                null
            }
        }.getOrNull()
    }

    fun pauseImageDownload() {
        downloadJob?.cancel()
        downloadJob = null
        val cur = _downloadProgress.value
        _downloadProgress.value = cur.copy(stage = ImageStage.PAUSED, speedBytesPerSec = 0L)
        viewModelScope.launch {
            repository.saveImageMetadata(preferences.value.imageMetadata.copy(stage = ImageStage.PAUSED))
        }
    }

    fun deleteImage() {
        downloadJob?.cancel()
        downloadJob = null
        viewModelScope.launch {
            withContext(Dispatchers.IO) { downloader.deleteImageFiles() }
            _isImageInstalled.value = false
            _downloadProgress.value = ImageDownloadProgress(ImageStage.NOT_INSTALLED)
            repository.saveImageMetadata(
                DebianImageMetadata(
                    stage = ImageStage.NOT_INSTALLED,
                    url = preferences.value.imageMetadata.url,
                    storagePath = "",
                    customRootfsPath = ""
                ),
                markSetupComplete = false
            )
            refreshStorageStats()
            SessionRegistry.updateStatusMessage("Debian 13 rootfs cleared")
        }
    }

    // --- Real Android SAF File Bridge ---

    fun attachFolderUri(folderName: String, treeUri: String, displayPath: String) {
        val updated = preferences.value.bridgedFolders.map { folder ->
            if (folder.folderName == folderName) {
                folder.copy(
                    treeUri = treeUri,
                    androidDisplayPath = displayPath,
                    isEnabled = true,
                    hasPersistedPermission = true
                )
            } else folder
        }
        viewModelScope.launch { repository.saveBridgedFolders(updated) }
        refreshSafCounts(updated)
        SessionRegistry.syncBridgedFolders(updated, notifyFolderName = folderName)
        SessionRegistry.updateStatusMessage("$folderName bridged — run 'ls' then 'cd $folderName'")
    }

    fun toggleFolderEnabled(folderName: String, enabled: Boolean) {
        val updated = preferences.value.bridgedFolders.map { folder ->
            if (folder.folderName == folderName) folder.copy(isEnabled = enabled) else folder
        }
        viewModelScope.launch { repository.saveBridgedFolders(updated) }
        refreshSafCounts(updated)
        SessionRegistry.syncBridgedFolders(updated, notifyFolderName = if (enabled) folderName else null)
        if (enabled) {
            SessionRegistry.updateStatusMessage("$folderName enabled — visible in 'ls' as $folderName/")
        }
    }

    fun removeFolderBridge(folderName: String) {
        val updated = preferences.value.bridgedFolders.map { folder ->
            if (folder.folderName == folderName) {
                folder.copy(
                    treeUri = null,
                    isEnabled = false,
                    hasPersistedPermission = false
                )
            } else folder
        }
        viewModelScope.launch { repository.saveBridgedFolders(updated) }
        _folderItemCounts.update { it - folderName }
        SessionRegistry.syncBridgedFolders(updated)
        SessionRegistry.updateStatusMessage("Unlinked $folderName")
    }

    // --- Real Background & Startup ---

    fun setStartupScript(script: String) {
        viewModelScope.launch {
            repository.setStartupScript(script)
            withContext(Dispatchers.IO) { workspace.syncStartupScript(script) }
            SessionRegistry.updateStatusMessage("Saved ~/.startup.sh")
        }
    }

    fun setRunStartupOnLaunch(enabled: Boolean) {
        viewModelScope.launch { repository.setRunStartupOnLaunch(enabled) }
    }

    fun setAutoStartOnBoot(enabled: Boolean) {
        viewModelScope.launch { repository.setAutoStartOnBoot(enabled) }
    }

    fun setWakeLockEnabled(enabled: Boolean) {
        latestWakeLockEnabled = enabled
        viewModelScope.launch { repository.setWakeLockEnabled(enabled) }
        val mode = if (preferences.value.backgroundMode == BackgroundMode.OFF && latestBackgroundMode != BackgroundMode.OFF) {
            latestBackgroundMode
        } else {
            preferences.value.backgroundMode
        }
        val threshold = latestBatteryThreshold
        if (serviceStatus.value.isRunning) {
            DebianBackgroundService.updateMeta(
                appContext,
                mode,
                SessionRegistry.sessionCount(),
                threshold,
                enabled
            )
        } else if (enabled && mode != BackgroundMode.OFF) {
            DebianBackgroundService.start(
                appContext,
                mode,
                SessionRegistry.sessionCount(),
                threshold,
                enabled,
                preferences.value.runStartupOnLaunch
            )
        }
    }

    fun setBackgroundMode(mode: BackgroundMode) {
        latestBackgroundMode = mode
        viewModelScope.launch { repository.setBackgroundMode(mode) }
        if (mode == BackgroundMode.OFF && serviceStatus.value.isRunning) {
            DebianBackgroundService.stop(appContext)
        } else if (serviceStatus.value.isRunning) {
            DebianBackgroundService.updateMeta(
                appContext,
                mode,
                SessionRegistry.sessionCount(),
                latestBatteryThreshold,
                latestWakeLockEnabled
            )
        } else if (mode != BackgroundMode.OFF) {
            startBackgroundServer()
        }
    }

    fun setBatteryStopThreshold(percent: Int) {
        val clamped = percent.coerceIn(5, 50)
        latestBatteryThreshold = clamped
        viewModelScope.launch { repository.setBatteryStopThreshold(clamped) }
        DebianBackgroundService.updateMeta(
            appContext,
            latestBackgroundMode,
            SessionRegistry.sessionCount(),
            clamped,
            latestWakeLockEnabled
        )
    }

    fun startBackgroundServer() {
        val prefs = preferences.value
        val baseMode = if (latestBackgroundMode == BackgroundMode.OFF) prefs.backgroundMode else latestBackgroundMode
        val mode = if (baseMode == BackgroundMode.OFF) BackgroundMode.KEEP_ALIVE else baseMode
        latestBackgroundMode = mode
        if (prefs.backgroundMode == BackgroundMode.OFF) {
            viewModelScope.launch { repository.setBackgroundMode(mode) }
        }
        val useWakeLock = latestWakeLockEnabled || prefs.wakeLockEnabled
        DebianBackgroundService.start(
            appContext,
            mode,
            SessionRegistry.sessionCount(),
            latestBatteryThreshold,
            useWakeLock,
            prefs.runStartupOnLaunch
        )
    }

    fun restartBackgroundService() {
        val prefs = preferences.value
        val baseMode = if (latestBackgroundMode == BackgroundMode.OFF) prefs.backgroundMode else latestBackgroundMode
        val mode = if (baseMode == BackgroundMode.OFF) BackgroundMode.KEEP_ALIVE else baseMode
        val useWakeLock = latestWakeLockEnabled || prefs.wakeLockEnabled
        DebianBackgroundService.restart(
            appContext,
            mode,
            latestBatteryThreshold,
            useWakeLock
        )
        SessionRegistry.updateStatusMessage("DebianBackgroundService restarted")
    }

    fun sendTestNotification() {
        DebianBackgroundService.sendTestNotification(appContext)
        SessionRegistry.updateStatusMessage("Test notification posted")
    }

    fun stopBackgroundServer() {
        DebianBackgroundService.stop(appContext)
    }

    fun dismissOnboardingChecklist() {
        viewModelScope.launch { repository.setOnboardingChecklistDismissed(true) }
    }

    override fun onCleared() {
        // Intentionally do NOT close SessionRegistry backends here so Debian keeps
        // running 24/7 in DebianBackgroundService when the UI or task is removed.
        SessionRegistry.setUiAttached(false)
        super.onCleared()
    }

    private companion object {
        val RUNNING_PASSTHROUGH_KEYS = setOf("↑", "↓", "←", "→", "Home", "End", "Esc", "Tab")
    }
}
