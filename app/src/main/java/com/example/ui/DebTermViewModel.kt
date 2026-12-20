package com.example.ui

import android.app.Application
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.example.backend.DebianImageDownloader
import com.example.backend.DebianWorkspaceManager
import com.example.backend.ImageDownloadProgress
import com.example.backend.ImageStage
import com.example.backend.ProotDebianBackend
import com.example.backend.ProotRuntimeStatus
import com.example.backend.RootfsExtractor
import com.example.backend.SafBridgeResolver
import com.example.backend.StorageSnapshot
import com.example.ui.terminal.TerminalScreenBuffer
import com.example.ui.terminal.TerminalScreenSnapshot
import com.example.data.AppPreferencesState
import com.example.data.BackgroundMode
import com.example.data.BridgedFolder
import com.example.data.CursorStyle
import com.example.data.DebTermPreferencesRepository
import com.example.data.DebianImageMetadata
import com.example.data.SavedTabMeta
import com.example.service.DebianBackgroundService
import com.example.service.ServiceRuntimeStatus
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
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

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

    private val _isPreferencesLoaded = MutableStateFlow(false)
    val isPreferencesLoaded: StateFlow<Boolean> = _isPreferencesLoaded.asStateFlow()

    private val _isImageInstalled = MutableStateFlow(false)
    val isImageInstalled: StateFlow<Boolean> = _isImageInstalled.asStateFlow()

    private val _currentDestination = MutableStateFlow(AppDestination.TERMINAL)
    val currentDestination: StateFlow<AppDestination> = _currentDestination.asStateFlow()

    private val _sessions = MutableStateFlow<List<TerminalSessionUi>>(emptyList())
    val sessions: StateFlow<List<TerminalSessionUi>> = _sessions.asStateFlow()

    private val _activeTabId = MutableStateFlow("tab_1")
    val activeTabId: StateFlow<String> = _activeTabId.asStateFlow()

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

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _prootStatus = MutableStateFlow(ProotDebianBackend.inspectRuntime(appContext))
    val prootStatus: StateFlow<ProotRuntimeStatus> = _prootStatus.asStateFlow()

    private val _showExitConfirmDialog = MutableStateFlow(false)
    val showExitConfirmDialog: StateFlow<Boolean> = _showExitConfirmDialog.asStateFlow()

    private val backends = linkedMapOf<String, ProotDebianBackend>()
    private val outputJobs = ConcurrentHashMap<String, Job>()
    private val screenBuffers = ConcurrentHashMap<String, TerminalScreenBuffer>()
    private val dirtyBufferIds: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    private val cachedTabHistories = ConcurrentHashMap<String, List<String>>()
    private var downloadJob: Job? = null
    private var nextTabIndex = 2
    private var initialized = false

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

            cachedTabHistories.clear()
            cachedTabHistories.putAll(initialPrefs.tabHistories)

            // Always open directly into the live shell without blocking on a setup wizard
            initSessions(initialPrefs.savedTabs, initialPrefs.activeTabId)
            _currentDestination.value = AppDestination.TERMINAL

            if (installed && !extractor.isFullRootfsExtracted()) {
                ensureRootfsExtractedAsync(
                    File(initialPrefs.imageMetadata.storagePath),
                    initialPrefs.imageMetadata.verifiedSha256
                )
            }

            refreshSafCounts(initialPrefs.bridgedFolders)
            initialized = true
            _isPreferencesLoaded.value = true
        }
    }

    private fun ensureRootfsExtractedAsync(archiveFile: File, sha256: String) {
        viewModelScope.launch {
            val activeBackend = backends[_activeTabId.value]
            activeBackend?.emitSystemNotice(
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
                val diag = com.example.backend.RootfsExtractor.buildRootfsDiagnostics(summary.rootDir)
                val warnText = if (summary.skippedErrors > 0) {
                    " (${summary.skippedErrors} warnings: ${summary.firstErrors.take(2).joinToString("; ")})"
                } else ""
                backends[_activeTabId.value]?.emitSystemNotice(
                    "\u001B[32m[rootfs]\u001B[0m Extracted ${summary.filesExtracted} files, ${summary.symlinksCreated} symlinks, ${summary.hardlinksCreated} hardlinks$warnText.\n\u001B[2m$diag\u001B[0m"
                )
                _statusMessage.value = "Full rootfs extracted (${summary.filesExtracted} files, ${summary.symlinksCreated} symlinks)"
                autoLaunchProotIfReady()
            }.onFailure { err ->
                _downloadProgress.value = _downloadProgress.value.copy(
                    stage = ImageStage.ERROR,
                    errorMessage = "Extraction failed: ${err.message}"
                )
                backends[_activeTabId.value]?.emitSystemNotice(
                    "\u001B[31m[rootfs]\u001B[0m Extraction warning: ${err.message}"
                )
            }
        }
    }

    private suspend fun autoLaunchProotIfReady() {
        val status = withContext(Dispatchers.IO) {
            ProotDebianBackend.inspectRuntime(appContext, preferences.value.imageMetadata.customRootfsPath)
        }
        _prootStatus.value = status
        if (!status.isActive) return

        val activeId = _activeTabId.value
        val existing = backends[activeId]
        if (existing != null && existing.isUsingProot) return

        val title = _sessions.value.firstOrNull { it.id == activeId }?.title ?: "debian-1"
        outputJobs.remove(activeId)?.cancel()
        existing?.close()
        backends.remove(activeId)

        val newBackend = createRawBackend(activeId, title)
        backends[activeId] = newBackend
        newBackend.connect()
        _statusMessage.value = "Debian 13 · PRoot launched"
    }

    fun reextractRootfs() {
        val meta = preferences.value.imageMetadata
        val archiveFile = File(meta.storagePath)
        if (!archiveFile.exists() || archiveFile.length() == 0L) {
            _statusMessage.value = "No verified .tar.xz archive found on disk"
            return
        }
        ensureRootfsExtractedAsync(archiveFile, meta.verifiedSha256)
        _statusMessage.value = "Re-extracting full Debian 13 rootfs…"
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

    private fun initSessions(savedTabs: List<SavedTabMeta>, activeId: String) {
        if (backends.isNotEmpty()) return
        val tabsToCreate = savedTabs.ifEmpty { listOf(SavedTabMeta("tab_1", "shell-1")) }
        tabsToCreate.forEachIndexed { idx, meta ->
            createBackendSession(meta.id, meta.title)
            val num = meta.id.removePrefix("tab_").toIntOrNull()
            if (num != null && num >= nextTabIndex) nextTabIndex = num + 1
            if (idx + 1 >= nextTabIndex) nextTabIndex = idx + 2
        }
        _activeTabId.value = if (tabsToCreate.any { it.id == activeId }) activeId else tabsToCreate.first().id
    }

    private fun tearDownAllSessions() {
        val existing = backends.values.toList()
        val jobs = outputJobs.values.toList()
        outputJobs.clear()
        jobs.forEach { it.cancel() }
        backends.clear()
        screenBuffers.clear()
        dirtyBufferIds.clear()
        _sessions.value = emptyList()
        _currentInput.value = TextFieldValue("")
        viewModelScope.launch(Dispatchers.IO) {
            existing.forEach { runCatching { it.close() } }
        }
    }

    private fun createBackendSession(id: String, title: String) {
        val sessionUi = TerminalSessionUi(id = id, title = title)
        _sessions.update { it + sessionUi }

        val backend = createRawBackend(id, title)
        backends[id] = backend

        viewModelScope.launch {
            backend.connect()
        }
    }

    private fun createRawBackend(id: String, title: String): ProotDebianBackend {
        val backend = ProotDebianBackend(
            context = appContext,
            sessionLabel = title,
            bridgedFoldersProvider = { preferences.value.bridgedFolders },
            startupScriptProvider = { preferences.value.startupScript },
            imageVersionProvider = { preferences.value.imageMetadata.version },
            customRootfsPathProvider = { preferences.value.imageMetadata.customRootfsPath },
            initialHistory = cachedTabHistories[id].orEmpty(),
            onHistoryUpdated = { updated ->
                cachedTabHistories[id] = updated
                viewModelScope.launch { repository.saveTabHistory(id, updated) }
            },
            onJobStateChanged = { running, jobLabel ->
                _sessions.update { list ->
                    list.map { s ->
                        if (s.id == id) s.copy(hasRunningJob = running, runningJobLabel = jobLabel) else s
                    }
                }
            },
            onCwdChanged = { shortCwd ->
                _sessions.update { list ->
                    list.map { s ->
                        if (s.id == id) {
                            val sigil = if (s.isRoot) "#" else "$"
                            s.copy(cwd = shortCwd, promptText = "$shortCwd $sigil")
                        } else s
                    }
                }
            },
            onRootStateChanged = { isRoot ->
                _sessions.update { list ->
                    list.map { s ->
                        if (s.id == id) {
                            val sigil = if (isRoot) "#" else "$"
                            s.copy(isRoot = isRoot, promptText = "${s.cwd} $sigil")
                        } else s
                    }
                }
            },
            onRequestExitApp = {
                _showExitConfirmDialog.value = true
            }
        )

        val screenBuffer = screenBuffers.getOrPut(id) { TerminalScreenBuffer() }
        outputJobs.remove(id)?.cancel()
        val job = viewModelScope.launch {
            backend.outputFlow.collect { bytes ->
                val text = bytes.toString(Charsets.UTF_8)
                val snapshot = screenBuffer.append(text)
                if (!_isUiInForeground.value) {
                    dirtyBufferIds.add(id)
                } else {
                    _sessions.update { list ->
                        list.map { s ->
                            if (s.id == id) s.copy(screenSnapshot = snapshot) else s
                        }
                    }
                }
            }
        }
        outputJobs[id] = job
        return backend
    }

    fun onForegroundChanged(inForeground: Boolean) {
        _isUiInForeground.value = inForeground
        if (inForeground) {
            if (dirtyBufferIds.isNotEmpty()) {
                val ids = dirtyBufferIds.toList()
                dirtyBufferIds.clear()
                _sessions.update { list ->
                    list.map { s ->
                        if (s.id in ids) {
                            val snap = screenBuffers[s.id]?.snapshot() ?: s.screenSnapshot
                            s.copy(screenSnapshot = snap)
                        } else s
                    }
                }
            }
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
        _statusMessage.value = null
    }

    fun dismissExitDialog() {
        _showExitConfirmDialog.value = false
    }

    fun createNewTab() {
        val id = "tab_${nextTabIndex++}"
        val title = "shell-${nextTabIndex - 1}"
        createBackendSession(id, title)
        _activeTabId.value = id
        _currentInput.value = TextFieldValue("")
        persistTabs()
        DebianBackgroundService.updateMeta(
            appContext,
            preferences.value.backgroundMode,
            _sessions.value.size,
            preferences.value.batteryStopThreshold,
            preferences.value.wakeLockEnabled
        )
    }

    fun selectTab(id: String) {
        if (_sessions.value.any { it.id == id }) {
            _activeTabId.value = id
            _currentInput.value = TextFieldValue("")
            persistTabs()
        }
    }

    fun renameTab(id: String, newTitle: String) {
        val clean = newTitle.trim().take(20)
        if (clean.isEmpty()) return
        _sessions.update { list -> list.map { s -> if (s.id == id) s.copy(title = clean) else s } }
        persistTabs()
    }

    fun closeTab(id: String) {
        val currentList = _sessions.value
        if (currentList.size <= 1) {
            viewModelScope.launch {
                backends[id]?.write("\u000C".toByteArray(Charsets.UTF_8))
            }
            return
        }
        outputJobs.remove(id)?.cancel()
        val backend = backends.remove(id)
        screenBuffers.remove(id)
        dirtyBufferIds.remove(id)
        cachedTabHistories.remove(id)
        val remaining = currentList.filterNot { it.id == id }
        _sessions.value = remaining
        if (_activeTabId.value == id) {
            _activeTabId.value = remaining.last().id
            _currentInput.value = TextFieldValue("")
        }
        viewModelScope.launch(Dispatchers.IO) {
            runCatching { backend?.close() }
            runCatching { repository.removeTabHistory(id) }
        }
        persistTabs()
        DebianBackgroundService.updateMeta(
            appContext,
            preferences.value.backgroundMode,
            remaining.size,
            preferences.value.batteryStopThreshold,
            preferences.value.wakeLockEnabled
        )
    }

    private fun persistTabs() {
        if (!initialized) return
        val saved = _sessions.value.map { SavedTabMeta(it.id, it.title) }
        val active = _activeTabId.value
        viewModelScope.launch {
            repository.saveTabs(saved, active)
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
        val backend = backends[_activeTabId.value] ?: return
        val lower = ch.lowercaseChar()
        val isRunning = _sessions.value.firstOrNull { it.id == _activeTabId.value }?.hasRunningJob == true
        viewModelScope.launch {
            when (lower) {
                'c' -> {
                    _currentInput.value = TextFieldValue("")
                    backend.write("\u0003".toByteArray(Charsets.UTF_8))
                }
                'l' -> backend.write("\u000C".toByteArray(Charsets.UTF_8))
                'd' -> backend.write("\u0004".toByteArray(Charsets.UTF_8))
                'u' -> {
                    if (isRunning) {
                        backend.write(byteArrayOf(0x15))
                    } else {
                        _currentInput.value = TextFieldValue("")
                    }
                }
                in 'a'..'z' -> {
                    val ctrlByte = (lower.code - 'a'.code + 1).toByte()
                    backend.write(byteArrayOf(ctrlByte))
                }
                else -> insertAtCursor("^${ch.uppercaseChar()}")
            }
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
        val backend = backends[_activeTabId.value] ?: return
        viewModelScope.launch {
            backend.executeLine(command)
        }
    }

    fun toggleCtrl() {
        _ctrlArmed.value = !_ctrlArmed.value
    }

    fun toggleAlt() {
        _altArmed.value = !_altArmed.value
    }

    fun onExtraKey(key: String) {
        val backend = backends[_activeTabId.value]
        val cur = _currentInput.value
        when (key) {
            "Ctrl" -> toggleCtrl()
            "Alt" -> toggleAlt()
            "Esc" -> {
                _ctrlArmed.value = false
                _altArmed.value = false
                viewModelScope.launch { backend?.write("\u001B".toByteArray(Charsets.UTF_8)) }
            }
            "Tab" -> {
                val completed = backend?.completeCommand(cur.text) ?: cur.text
                _currentInput.value = TextFieldValue(completed, TextRange(completed.length))
            }
            "↑" -> {
                val entry = backend?.getHistoryEntry(-1, cur.text) ?: cur.text
                _currentInput.value = TextFieldValue(entry, TextRange(entry.length))
            }
            "↓" -> {
                val entry = backend?.getHistoryEntry(1, cur.text) ?: cur.text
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
                    val diag = com.example.backend.RootfsExtractor.buildRootfsDiagnostics(summary.rootDir)
                    backends[_activeTabId.value]?.emitSystemNotice(
                        "\u001B[32m[rootfs]\u001B[0m Extracted ${summary.filesExtracted} files, ${summary.symlinksCreated} symlinks, ${summary.hardlinksCreated} hardlinks.\n\u001B[2m$diag\u001B[0m"
                    )
                }
                autoLaunchProotIfReady()
                _statusMessage.value = "${resolved.versionLabel} verified and ready"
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
                    val diag = com.example.backend.RootfsExtractor.buildRootfsDiagnostics(summary.rootDir)
                    backends[_activeTabId.value]?.emitSystemNotice(
                        "\u001B[32m[rootfs]\u001B[0m Extracted ${summary.filesExtracted} files, ${summary.symlinksCreated} symlinks, ${summary.hardlinksCreated} hardlinks.\n\u001B[2m$diag\u001B[0m"
                    )
                }
                autoLaunchProotIfReady()
                _statusMessage.value = "Imported ${resolved.file.name}"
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
            _statusMessage.value = when {
                hasRootfs -> "Selected Debian rootfs folder"
                resolvedPath.startsWith("content://") -> "Saved SAF folder reference (import .tar.xz for direct PRoot path)"
                else -> "Folder saved (no bin/sh or usr/bin/env detected)"
            }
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
            _statusMessage.value = "Debian 13 rootfs cleared"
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
        _statusMessage.value = "$folderName mounted to ~/android/$folderName"
    }

    fun toggleFolderEnabled(folderName: String, enabled: Boolean) {
        val updated = preferences.value.bridgedFolders.map { folder ->
            if (folder.folderName == folderName) folder.copy(isEnabled = enabled) else folder
        }
        viewModelScope.launch { repository.saveBridgedFolders(updated) }
        refreshSafCounts(updated)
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
        _statusMessage.value = "Unlinked $folderName"
    }

    // --- Real Background & Startup ---

    fun setStartupScript(script: String) {
        viewModelScope.launch {
            repository.setStartupScript(script)
            withContext(Dispatchers.IO) { workspace.syncStartupScript(script) }
            _statusMessage.value = "Saved ~/.startup.sh"
        }
    }

    fun setRunStartupOnLaunch(enabled: Boolean) {
        viewModelScope.launch { repository.setRunStartupOnLaunch(enabled) }
    }

    fun setAutoStartOnBoot(enabled: Boolean) {
        viewModelScope.launch { repository.setAutoStartOnBoot(enabled) }
    }

    fun setWakeLockEnabled(enabled: Boolean) {
        viewModelScope.launch { repository.setWakeLockEnabled(enabled) }
        if (serviceStatus.value.isRunning) {
            DebianBackgroundService.updateMeta(
                appContext,
                preferences.value.backgroundMode,
                _sessions.value.size.coerceAtLeast(1),
                preferences.value.batteryStopThreshold,
                enabled
            )
        }
    }

    fun setBackgroundMode(mode: BackgroundMode) {
        viewModelScope.launch { repository.setBackgroundMode(mode) }
        if (mode == BackgroundMode.OFF && serviceStatus.value.isRunning) {
            DebianBackgroundService.stop(appContext)
        } else if (serviceStatus.value.isRunning) {
            DebianBackgroundService.updateMeta(
                appContext,
                mode,
                _sessions.value.size.coerceAtLeast(1),
                preferences.value.batteryStopThreshold,
                preferences.value.wakeLockEnabled
            )
        }
    }

    fun setBatteryStopThreshold(percent: Int) {
        val clamped = percent.coerceIn(5, 50)
        viewModelScope.launch { repository.setBatteryStopThreshold(clamped) }
        DebianBackgroundService.updateMeta(
            appContext,
            preferences.value.backgroundMode,
            _sessions.value.size.coerceAtLeast(1),
            clamped,
            preferences.value.wakeLockEnabled
        )
    }

    fun startBackgroundServer() {
        val prefs = preferences.value
        val mode = if (prefs.backgroundMode == BackgroundMode.OFF) BackgroundMode.KEEP_ALIVE else prefs.backgroundMode
        if (prefs.backgroundMode == BackgroundMode.OFF) {
            viewModelScope.launch { repository.setBackgroundMode(mode) }
        }
        DebianBackgroundService.start(
            appContext,
            mode,
            _sessions.value.size.coerceAtLeast(1),
            prefs.batteryStopThreshold,
            prefs.wakeLockEnabled,
            prefs.runStartupOnLaunch
        )
    }

    fun stopBackgroundServer() {
        DebianBackgroundService.stop(appContext)
    }

    fun dismissOnboardingChecklist() {
        viewModelScope.launch { repository.setOnboardingChecklistDismissed(true) }
    }

    override fun onCleared() {
        backends.values.forEach { backend ->
            viewModelScope.launch { backend.close() }
        }
        super.onCleared()
    }

    companion object {
        private const val MAX_BUFFER_CHARS = 32_000
    }
}
