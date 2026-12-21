package com.example.service

import android.content.Context
import com.example.backend.DebianImageDownloader
import com.example.backend.DebianWorkspaceManager
import com.example.backend.ProotDebianBackend
import com.example.backend.ProotRuntimeStatus
import com.example.backend.RootfsExtractor
import com.example.data.AppPreferencesState
import com.example.data.BridgedFolder
import com.example.data.DebTermPreferencesRepository
import com.example.data.SavedTabMeta
import com.example.ui.TerminalSessionUi
import com.example.ui.terminal.TerminalKeySequences
import com.example.ui.terminal.TerminalScreenBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Process-scoped singleton owning every live PRoot session, backend process,
 * stdin/stdout stream collector, VT100 scrollback buffer, and command history.
 *
 * Completely decoupled from Activity/ViewModel lifecycles so minimizing the app,
 * locking the phone, or swiping from Recents leaves every running Linux process
 * and command buffer untouched.
 */
object SessionRegistry {

    private val registryScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val stdinDispatcher = Dispatchers.IO.limitedParallelism(1)

    private val _sessions = MutableStateFlow<List<TerminalSessionUi>>(emptyList())
    val sessions: StateFlow<List<TerminalSessionUi>> = _sessions.asStateFlow()

    private val _activeTabId = MutableStateFlow("tab_1")
    val activeTabId: StateFlow<String> = _activeTabId.asStateFlow()

    private val _showExitConfirmDialog = MutableStateFlow(false)
    val showExitConfirmDialog: StateFlow<Boolean> = _showExitConfirmDialog.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>(null)
    val statusMessage: StateFlow<String?> = _statusMessage.asStateFlow()

    private val _prootStatus = MutableStateFlow<ProotRuntimeStatus?>(null)
    val prootStatus: StateFlow<ProotRuntimeStatus?> = _prootStatus.asStateFlow()

    private val _isInitialized = MutableStateFlow(false)
    val isInitialized: StateFlow<Boolean> = _isInitialized.asStateFlow()

    private val backendsLock = Any()
    private val backends = linkedMapOf<String, ProotDebianBackend>()
    private val outputJobs = ConcurrentHashMap<String, Job>()
    private val screenBuffers = ConcurrentHashMap<String, TerminalScreenBuffer>()
    private val dirtyBufferIds: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    private val cachedTabHistories = ConcurrentHashMap<String, List<String>>()

    @Volatile
    private var appContext: Context? = null
    @Volatile
    private var repository: DebTermPreferencesRepository? = null
    @Volatile
    private var latestPrefs: AppPreferencesState = AppPreferencesState()
    @Volatile
    private var isUiAttached: Boolean = true
    @Volatile
    private var nextTabIndex: Int = 2
    @Volatile
    private var prefsObserverJob: Job? = null
    @Volatile
    private var initJob: Job? = null

    fun ensureInitialized(context: Context) {
        val ctx = context.applicationContext
        appContext = ctx
        if (repository == null) {
            repository = DebTermPreferencesRepository(ctx)
        }
        startPrefsObserverIfNeeded()

        synchronized(backendsLock) {
            if (_isInitialized.value && backends.isNotEmpty()) {
                return
            }
            if (initJob?.isActive == true) {
                return
            }
            initJob = registryScope.launch {
                val repo = repository ?: return@launch
                val initialPrefs = repo.preferencesFlow.first()
                latestPrefs = initialPrefs
                ProotDebianBackend.ensureLibTallocExtracted(ctx)
                _prootStatus.value = ProotDebianBackend.inspectRuntime(
                    ctx,
                    initialPrefs.imageMetadata.customRootfsPath
                )

                cachedTabHistories.clear()
                cachedTabHistories.putAll(initialPrefs.tabHistories)

                val rootDir = ProotDebianBackend.resolveActiveRootDir(
                    ctx,
                    initialPrefs.imageMetadata.customRootfsPath
                )
                ProotDebianBackend.syncBridgedFoldersInRootfs(ctx, rootDir, initialPrefs.bridgedFolders)

                val shouldCreateTabs = synchronized(backendsLock) { backends.isEmpty() }
                if (shouldCreateTabs) {
                    initSessions(initialPrefs.savedTabs, initialPrefs.activeTabId)
                }
                _isInitialized.value = true
                DebianBackgroundService.onSessionCountChanged(ctx, sessionCount())
            }
        }
    }

    private fun startPrefsObserverIfNeeded() {
        if (prefsObserverJob?.isActive == true) return
        val repo = repository ?: return
        prefsObserverJob = registryScope.launch {
            repo.preferencesFlow.collect { prefs ->
                latestPrefs = prefs
            }
        }
    }

    fun setUiAttached(attached: Boolean) {
        isUiAttached = attached
        if (attached) {
            flushDirtySnapshots()
        }
    }

    fun flushDirtySnapshots() {
        val ids = synchronized(dirtyBufferIds) {
            if (dirtyBufferIds.isEmpty()) return
            val copy = dirtyBufferIds.toList()
            dirtyBufferIds.clear()
            copy
        }
        _sessions.update { list ->
            list.map { s ->
                if (s.id in ids) {
                    val snap = screenBuffers[s.id]?.snapshot() ?: s.screenSnapshot
                    s.copy(screenSnapshot = snap)
                } else s
            }
        }
    }

    fun sessionCount(): Int = _sessions.value.size.coerceAtLeast(1)

    fun hasActiveBackend(): Boolean = synchronized(backendsLock) { backends.isNotEmpty() }

    fun activeBackend(): ProotDebianBackend? = synchronized(backendsLock) {
        backends[_activeTabId.value] ?: backends.values.firstOrNull()
    }

    fun isActiveSessionRunningJob(): Boolean {
        val activeId = _activeTabId.value
        val backendRunning = synchronized(backendsLock) { backends[activeId]?.isRunningCommand } == true
        val uiRunning = _sessions.value.firstOrNull { it.id == activeId }?.hasRunningJob == true
        return backendRunning || uiRunning
    }

    fun refreshProotStatus() {
        val ctx = appContext ?: return
        registryScope.launch {
            _prootStatus.value = ProotDebianBackend.inspectRuntime(
                ctx,
                latestPrefs.imageMetadata.customRootfsPath
            )
        }
    }

    fun updateStatusMessage(message: String?) {
        _statusMessage.value = message
    }

    fun dismissExitDialog() {
        _showExitConfirmDialog.value = false
    }

    fun createNewTab() {
        val ctx = appContext ?: return
        val idx = nextTabIndex++
        val id = "tab_$idx"
        val title = "shell-$idx"
        createBackendSession(id, title)
        _activeTabId.value = id
        persistTabs()
        DebianBackgroundService.onSessionCountChanged(ctx, sessionCount())
    }

    fun selectTab(id: String) {
        if (_sessions.value.any { it.id == id }) {
            _activeTabId.value = id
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
        val ctx = appContext ?: return
        val currentList = _sessions.value
        if (currentList.size <= 1) {
            val sole = synchronized(backendsLock) { backends[id] }
            registryScope.launch {
                sole?.write("\u000C".toByteArray(Charsets.UTF_8))
            }
            return
        }
        outputJobs.remove(id)?.cancel()
        val backend = synchronized(backendsLock) { backends.remove(id) }
        screenBuffers.remove(id)
        dirtyBufferIds.remove(id)
        cachedTabHistories.remove(id)

        val remaining = currentList.filterNot { it.id == id }
        _sessions.value = remaining
        if (_activeTabId.value == id) {
            _activeTabId.value = remaining.last().id
        }
        registryScope.launch {
            runCatching { backend?.close() }
            runCatching { repository?.removeTabHistory(id) }
        }
        persistTabs()
        DebianBackgroundService.onSessionCountChanged(ctx, remaining.size)
    }

    fun executeCommand(command: String) {
        val backend = activeBackend() ?: return
        registryScope.launch {
            backend.executeLine(command)
        }
    }

    fun writeToActive(bytes: ByteArray) {
        val backend = activeBackend() ?: return
        registryScope.launch(stdinDispatcher) {
            backend.write(bytes)
        }
    }

    /**
     * Routes special/navigation keys (`↑`, `↓`, `←`, `→`, `Home`, `End`, `Esc`, `Tab`)
     * straight to the active PRoot PTY stdin as raw VT100/ANSI escape sequences while
     * a command or TUI is actively running.
     */
    fun sendKeyToRunningCommand(key: String): Boolean {
        if (!isActiveSessionRunningJob()) return false
        val activeId = _activeTabId.value
        val appCursorMode = screenBuffers[activeId]?.isApplicationCursorKeysMode == true
        val sequence = TerminalKeySequences.resolve(key, appCursorMode) ?: return false
        val backend = activeBackend() ?: return false
        val bytes = sequence.toByteArray(Charsets.UTF_8)
        registryScope.launch(stdinDispatcher) {
            backend.write(bytes)
        }
        return true
    }

    fun emitSystemNoticeToActive(message: String) {
        val backend = activeBackend() ?: return
        registryScope.launch {
            backend.emitSystemNotice(message)
        }
    }

    fun getHistoryEntry(delta: Int, currentText: String): String =
        activeBackend()?.getHistoryEntry(delta, currentText) ?: currentText

    fun completeCommand(prefix: String): String =
        activeBackend()?.completeCommand(prefix) ?: prefix

    suspend fun handleTabKey(currentText: String): String =
        activeBackend()?.handleTabKey(currentText) ?: currentText

    fun syncBridgedFolders(folders: List<BridgedFolder>, notifyFolderName: String? = null) {
        val ctx = appContext ?: return
        registryScope.launch {
            val rootDir = ProotDebianBackend.resolveActiveRootDir(
                ctx,
                latestPrefs.imageMetadata.customRootfsPath
            )
            val synced = ProotDebianBackend.syncBridgedFoldersInRootfs(ctx, rootDir, folders)
            if (!notifyFolderName.isNullOrBlank()) {
                val active = synced.any { it.equals(notifyFolderName, ignoreCase = true) }
                if (active) {
                    emitSystemNoticeToActive(
                        "\u001B[32m[bridge]\u001B[0m Connected \u001B[34m$notifyFolderName/\u001B[0m — run \u001B[1mls\u001B[0m or \u001B[1mcd $notifyFolderName\u001B[0m (also at ~/android/$notifyFolderName)"
                    )
                }
            }
        }
    }

    suspend fun autoLaunchProotIfReady() {
        val ctx = appContext ?: return
        val status = withContext(Dispatchers.IO) {
            ProotDebianBackend.inspectRuntime(ctx, latestPrefs.imageMetadata.customRootfsPath)
        }
        _prootStatus.value = status
        if (!status.isActive) return

        val activeId = _activeTabId.value
        val existing = synchronized(backendsLock) { backends[activeId] }
        if (existing != null && existing.isUsingProot) return

        val title = _sessions.value.firstOrNull { it.id == activeId }?.title ?: "debian-1"
        outputJobs.remove(activeId)?.cancel()
        existing?.close()
        synchronized(backendsLock) { backends.remove(activeId) }

        val newBackend = createRawBackend(activeId, title)
        synchronized(backendsLock) { backends[activeId] = newBackend }
        newBackend.connect()
        _statusMessage.value = "Debian 13 · PRoot launched"
    }

    /**
     * Cleanly terminates every running PRoot process and resets session state.
     * Invoked ONLY when the user explicitly stops DebTerm from the notification
     * Stop action or Stop Server control.
     */
    suspend fun shutdownAllSessions() {
        val existingBackends: List<ProotDebianBackend>
        val jobs = outputJobs.values.toList()
        outputJobs.clear()
        jobs.forEach { it.cancel() }

        synchronized(backendsLock) {
            existingBackends = backends.values.toList()
            backends.clear()
        }
        screenBuffers.clear()
        dirtyBufferIds.clear()
        _sessions.value = emptyList()
        _isInitialized.value = false

        withContext(Dispatchers.IO) {
            existingBackends.forEach { backend ->
                runCatching { backend.close() }
            }
        }
    }

    private fun initSessions(savedTabs: List<SavedTabMeta>, activeId: String) {
        val tabsToCreate = savedTabs.ifEmpty { listOf(SavedTabMeta("tab_1", "debian-1")) }
        tabsToCreate.forEachIndexed { idx, meta ->
            createBackendSession(meta.id, meta.title)
            val num = meta.id.removePrefix("tab_").toIntOrNull()
            if (num != null && num >= nextTabIndex) nextTabIndex = num + 1
            if (idx + 1 >= nextTabIndex) nextTabIndex = idx + 2
        }
        _activeTabId.value = if (tabsToCreate.any { it.id == activeId }) activeId else tabsToCreate.first().id
    }

    private fun createBackendSession(id: String, title: String) {
        val sessionUi = TerminalSessionUi(id = id, title = title)
        _sessions.update { list ->
            if (list.any { it.id == id }) list else list + sessionUi
        }
        val backend = createRawBackend(id, title)
        synchronized(backendsLock) {
            backends[id] = backend
        }
        registryScope.launch {
            backend.connect()
        }
    }

    private fun createRawBackend(id: String, title: String): ProotDebianBackend {
        val ctx = requireNotNull(appContext) { "SessionRegistry not initialized" }
        val backend = ProotDebianBackend(
            context = ctx,
            sessionLabel = title,
            bridgedFoldersProvider = { latestPrefs.bridgedFolders },
            startupScriptProvider = { latestPrefs.startupScript },
            imageVersionProvider = { latestPrefs.imageMetadata.version },
            customRootfsPathProvider = { latestPrefs.imageMetadata.customRootfsPath },
            initialHistory = cachedTabHistories[id].orEmpty(),
            onHistoryUpdated = { updated ->
                cachedTabHistories[id] = updated
                registryScope.launch { repository?.saveTabHistory(id, updated) }
            },
            onJobStateChanged = { running, jobLabel ->
                if (!running) {
                    screenBuffers[id]?.setApplicationCursorKeysMode(false)
                }
                _sessions.update { list ->
                    list.map { s ->
                        if (s.id == id) s.copy(hasRunningJob = running, runningJobLabel = jobLabel) else s
                    }
                }
                val runningSessions = _sessions.value.filter { it.hasRunningJob }
                val primaryLabel = runningSessions.firstOrNull { it.id == _activeTabId.value }?.runningJobLabel
                    ?: runningSessions.firstOrNull()?.runningJobLabel
                DebianBackgroundService.onRunningJobsChanged(ctx, runningSessions.size, primaryLabel)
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
        val job = registryScope.launch {
            backend.outputFlow.collect { bytes ->
                val text = bytes.toString(Charsets.UTF_8)
                val snapshot = screenBuffer.append(text)
                if (!isUiAttached) {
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

    private fun persistTabs() {
        val repo = repository ?: return
        val saved = _sessions.value.map { SavedTabMeta(it.id, it.title) }
        if (saved.isEmpty()) return
        val active = _activeTabId.value
        registryScope.launch {
            runCatching { repo.saveTabs(saved, active) }
        }
    }
}
