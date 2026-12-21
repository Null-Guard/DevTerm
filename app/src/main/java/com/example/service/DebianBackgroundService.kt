package com.example.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Binder
import android.os.Build
import android.os.Debug
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.example.MainActivity
import com.example.R
import com.example.backend.DebianWorkspaceManager
import com.example.data.BackgroundMode
import com.example.data.DebTermPreferencesRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File

data class ServiceRuntimeStatus(
    val isRunning: Boolean = false,
    val startedAtMs: Long = 0L,
    val uptimeSeconds: Long = 0L,
    val activeSessions: Int = 1,
    val processMemoryMb: Int = 0,
    val mode: BackgroundMode = BackgroundMode.KEEP_ALIVE,
    val isWakeLockHeld: Boolean = false,
    val isWifiLockHeld: Boolean = false,
    val wakeLockTag: String = "DebTerm::ServerWakeLock",
    val wifiLockTag: String = "DebTerm::WifiLock",
    val wakeLockAcquireCount: Int = 0,
    val wifiLockAcquireCount: Int = 0,
    val isPowerSaveMode: Boolean = false,
    val isDeviceIdleMode: Boolean = false,
    val isBatterySaverPaused: Boolean = false,
    val lastLockError: String? = null,
    val lastLockCheckMs: Long = 0L,
    val runningJobCount: Int = 0,
    val runningJobLabel: String? = null,
    val activeServices: List<String> = emptyList(),
    val stopReason: String? = null
)

class DebianBackgroundService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): DebianBackgroundService = this@DebianBackgroundService
    }

    private val binder = LocalBinder()
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lockSync = Any()
    private var monitorJob: Job? = null
    private var startedAtMs: Long = 0L
    private var batteryThresholdPercent: Int = 15
    private var activeMode: BackgroundMode = BackgroundMode.KEEP_ALIVE
    private var activeSessions: Int = 1
    private var runningJobCount: Int = 0
    private var runningJobLabel: String? = null
    @Volatile
    private var wakeLockRequested: Boolean = false
    @Volatile
    private var policySetByCommand: Boolean = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null
    private var wakeLockAcquireCount: Int = 0
    private var wifiLockAcquireCount: Int = 0
    private var lastLockError: String? = null
    private var lastNotifSignature: String = ""
    private var hasRunStartupScript = false
    private var isManuallyStopping = false

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        isManuallyStopping = false
        policySetByCommand = false
        createNotificationChannel()
        if (startedAtMs == 0L) startedAtMs = System.currentTimeMillis()
        activeSessions = SessionRegistry.sessionCount()
        // Immediately enter foreground well within Android's 5-second limit
        startForegroundCompat(buildNotification())
        SessionRegistry.ensureInitialized(applicationContext)
        updateRuntimeState(isRunning = true, pausedForEco = isEcoPaused())
        syncPolicyFromDataStoreOnCreate()
    }

    private fun syncPolicyFromDataStoreOnCreate() {
        serviceScope.launch {
            val prefs = runCatching {
                DebTermPreferencesRepository(applicationContext).preferencesFlow.first()
            }.getOrNull() ?: return@launch
            if (isManuallyStopping) return@launch
            synchronized(lockSync) {
                if (!policySetByCommand) {
                    activeMode = prefs.backgroundMode
                    activeSessions = SessionRegistry.sessionCount()
                    batteryThresholdPercent = prefs.batteryStopThreshold
                    wakeLockRequested = prefs.wakeLockEnabled
                }
            }
            val ecoPaused = isEcoPaused()
            syncLocks(pausedForEco = ecoPaused)
            notifyUpdate()
            if (monitorJob?.isActive != true) {
                startMonitoringLoop()
            } else {
                updateRuntimeState(isRunning = true, pausedForEco = ecoPaused)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServiceAndSessions("Stopped by user")
                return START_NOT_STICKY
            }
            ACTION_REPOST_NOTIFICATION -> {
                if (isManuallyStopping) return START_NOT_STICKY
                startForegroundCompat(buildNotification())
                notifyUpdate()
                return START_STICKY
            }
            ACTION_TEST_NOTIFICATION -> {
                postTestNotification()
                notifyUpdate()
                return START_STICKY
            }
            ACTION_RESTART -> {
                isManuallyStopping = false
                policySetByCommand = true
                if (startedAtMs == 0L) startedAtMs = System.currentTimeMillis()
                SessionRegistry.ensureInitialized(applicationContext)
                synchronized(lockSync) {
                    activeSessions = SessionRegistry.sessionCount()
                    activeMode = BackgroundMode.fromId(intent.getStringExtra(EXTRA_MODE) ?: activeMode.id)
                    batteryThresholdPercent = intent.getIntExtra(EXTRA_BATTERY_THRESHOLD, batteryThresholdPercent)
                    wakeLockRequested = intent.getBooleanExtra(EXTRA_WAKELOCK, wakeLockRequested)
                }
                syncLocks(pausedForEco = isEcoPaused())
                startForegroundCompat(buildNotification())
                startMonitoringLoop()
                return START_STICKY
            }
            ACTION_UPDATE_META -> {
                policySetByCommand = true
                synchronized(lockSync) {
                    if (intent.hasExtra(EXTRA_SESSION_COUNT)) {
                        activeSessions = intent.getIntExtra(EXTRA_SESSION_COUNT, SessionRegistry.sessionCount())
                    }
                    if (intent.hasExtra(EXTRA_RUNNING_JOB_COUNT)) {
                        runningJobCount = intent.getIntExtra(EXTRA_RUNNING_JOB_COUNT, 0).coerceAtLeast(0)
                        runningJobLabel = if (runningJobCount > 0) {
                            intent.getStringExtra(EXTRA_RUNNING_JOB_LABEL)?.takeIf { it.isNotBlank() }
                        } else null
                    }
                    if (intent.hasExtra(EXTRA_BATTERY_THRESHOLD)) {
                        batteryThresholdPercent = intent.getIntExtra(EXTRA_BATTERY_THRESHOLD, batteryThresholdPercent)
                    }
                    if (intent.hasExtra(EXTRA_MODE)) {
                        activeMode = BackgroundMode.fromId(intent.getStringExtra(EXTRA_MODE) ?: activeMode.id)
                    }
                    if (intent.hasExtra(EXTRA_WAKELOCK)) {
                        wakeLockRequested = intent.getBooleanExtra(EXTRA_WAKELOCK, wakeLockRequested)
                    }
                }
                syncLocks(pausedForEco = isEcoPaused())
                notifyUpdate()
                updateRuntimeState(isRunning = true, pausedForEco = isEcoPaused())
                return START_STICKY
            }
            null -> {
                // Service restarted by OS under START_STICKY — restore saved preferences cleanly
                isManuallyStopping = false
                if (startedAtMs == 0L) startedAtMs = System.currentTimeMillis()
                SessionRegistry.ensureInitialized(applicationContext)
                startForegroundCompat(buildNotification())
                serviceScope.launch {
                    val prefs = runCatching {
                        DebTermPreferencesRepository(applicationContext).preferencesFlow.first()
                    }.getOrNull()
                    if (prefs != null) {
                        synchronized(lockSync) {
                            activeMode = if (prefs.backgroundMode == BackgroundMode.OFF) BackgroundMode.KEEP_ALIVE else prefs.backgroundMode
                            activeSessions = SessionRegistry.sessionCount()
                            batteryThresholdPercent = prefs.batteryStopThreshold
                            wakeLockRequested = prefs.wakeLockEnabled
                        }
                        if (!hasRunStartupScript && prefs.runStartupOnLaunch) {
                            hasRunStartupScript = true
                            runStartupScriptAsync()
                        }
                    }
                    syncLocks(pausedForEco = isEcoPaused())
                    notifyUpdate()
                    startMonitoringLoop()
                }
                return START_STICKY
            }
            else -> {
                isManuallyStopping = false
                policySetByCommand = true
                SessionRegistry.ensureInitialized(applicationContext)
                synchronized(lockSync) {
                    activeSessions = intent.getIntExtra(EXTRA_SESSION_COUNT, SessionRegistry.sessionCount())
                    batteryThresholdPercent = intent.getIntExtra(EXTRA_BATTERY_THRESHOLD, 15)
                    activeMode = BackgroundMode.fromId(intent.getStringExtra(EXTRA_MODE) ?: BackgroundMode.KEEP_ALIVE.id)
                    wakeLockRequested = intent.getBooleanExtra(EXTRA_WAKELOCK, false)
                }
                val shouldRunStartup = intent.getBooleanExtra(EXTRA_RUN_STARTUP, true)
                if (startedAtMs == 0L) startedAtMs = System.currentTimeMillis()
                syncLocks(pausedForEco = isEcoPaused())
                startForegroundCompat(buildNotification())
                if (shouldRunStartup && !hasRunStartupScript) {
                    hasRunStartupScript = true
                    runStartupScriptAsync()
                }
                startMonitoringLoop()
                return START_STICKY
            }
        }
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Intentionally do NOT stop the service, release locks, or kill PRoot sessions when swiped from Recents.
        // android:stopWithTask="false" + START_STICKY keeps Debian running 24/7.
        if (!isManuallyStopping) {
            syncLocks(pausedForEco = isEcoPaused())
            runCatching {
                startForegroundCompat(buildNotification())
                notifyUpdate()
            }
            updateRuntimeState(isRunning = true, pausedForEco = isEcoPaused())
        }
        super.onTaskRemoved(rootIntent)
    }

    private fun runStartupScriptAsync() {
        serviceScope.launch {
            runCatching {
                val workspace = DebianWorkspaceManager(applicationContext)
                val scriptFile = workspace.startupScriptFile
                if (scriptFile.exists() && scriptFile.length() > 0L) {
                    val logFile = File(workspace.varLogDir, "startup.log")
                    ProcessBuilder("/system/bin/sh", scriptFile.absolutePath)
                        .directory(workspace.homeDir)
                        .redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
                        .apply {
                            environment()["HOME"] = workspace.homeDir.absolutePath
                            environment()["TMPDIR"] = workspace.tmpDir.absolutePath
                        }
                        .start()
                        .waitFor()
                }
            }
        }
    }

    private fun syncLocks(pausedForEco: Boolean) {
        synchronized(lockSync) {
            val shouldHold = wakeLockRequested && !pausedForEco && activeMode != BackgroundMode.OFF
            if (shouldHold) {
                acquireWakeLock()
                acquireWifiLock()
            } else {
                releaseWakeLock()
                releaseWifiLock()
            }
        }
    }

    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                    ?: error("PowerManager unavailable")
                wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG).apply {
                    setReferenceCounted(false)
                }
            }
            val wl = wakeLock ?: error("WakeLock creation returned null")
            if (!wl.isHeld) {
                wl.setReferenceCounted(false)
                // Untimed acquire: held continuously until Stop or WakeLock toggle off
                wl.acquire()
                wakeLockAcquireCount++
            }
            if (!wl.isHeld) {
                lastLockError = "WakeLock acquire() returned isHeld=false"
            } else if (lastLockError?.startsWith("WakeLock") == true) {
                lastLockError = null
            }
        }.onFailure { err ->
            lastLockError = "WakeLock error: ${err.javaClass.simpleName}: ${err.message}"
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        runCatching {
            if (wifiLock == null) {
                val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    ?: error("WifiManager unavailable")
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, WIFILOCK_TAG).apply {
                    setReferenceCounted(false)
                }
            }
            val wfl = wifiLock ?: error("WifiLock creation returned null")
            if (!wfl.isHeld) {
                wfl.setReferenceCounted(false)
                wfl.acquire()
                wifiLockAcquireCount++
            }
            if (!wfl.isHeld) {
                lastLockError = "WifiLock acquire() returned isHeld=false"
            } else if (lastLockError?.startsWith("WifiLock") == true) {
                lastLockError = null
            }
        }.onFailure { err ->
            lastLockError = "WifiLock error: ${err.javaClass.simpleName}: ${err.message}"
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            if (wifiLock?.isHeld == true) {
                wifiLock?.release()
            }
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun notifyUpdate() {
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIFICATION_ID, buildNotification())
        }
    }

    private fun postTestNotification() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        runCatching {
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            }
            val openPending = PendingIntent.getActivity(
                this,
                10,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val testNotif = NotificationCompat.Builder(this, CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_stat_terminal)
                .setContentTitle("DebTerm notification test")
                .setContentText("Persistent status notifications are working (${SessionRegistry.sessionCount()} live tab(s)).")
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setAutoCancel(true)
                .setSilent(true)
                .setContentIntent(openPending)
                .build()
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(TEST_NOTIFICATION_ID, testNotif)
        }
    }

    private fun startMonitoringLoop() {
        monitorJob?.cancel()
        updateRuntimeState(isRunning = true, pausedForEco = isEcoPaused())
        monitorJob = serviceScope.launch {
            while (isActive) {
                val batteryPercent = readBatteryPercent()
                if (batteryPercent in 1 until batteryThresholdPercent) {
                    stopServiceAndSessions("Auto-stopped: battery below $batteryThresholdPercent%")
                    break
                }
                activeSessions = SessionRegistry.sessionCount()
                val ecoPaused = isEcoPaused()
                syncLocks(pausedForEco = ecoPaused)
                ensurePersistentNotificationVisible()
                // Refresh notification immediately whenever live lock state changes
                val sig = currentNotifSignature()
                if (sig != lastNotifSignature) {
                    notifyUpdate()
                }
                updateRuntimeState(isRunning = true, pausedForEco = ecoPaused)
                val intervalMs = if (activeMode == BackgroundMode.ECO) 30_000L else 5_000L
                delay(intervalMs)
            }
        }
    }

    private fun currentNotifSignature(): String =
        "${wakeLock?.isHeld == true}:${wifiLock?.isHeld == true}:${activeMode.id}:$activeSessions:$runningJobCount:${runningJobLabel.orEmpty()}"

    private fun ensurePersistentNotificationVisible() {
        if (isManuallyStopping) return
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val visible = nm.activeNotifications.any { it.id == NOTIFICATION_ID }
            if (!visible) {
                startForegroundCompat(buildNotification())
                nm.notify(NOTIFICATION_ID, buildNotification())
            }
        }
    }

    private fun updateRuntimeState(isRunning: Boolean, pausedForEco: Boolean, stopReason: String? = null) {
        val elapsedSec = if (isRunning && startedAtMs > 0L) {
            ((System.currentTimeMillis() - startedAtMs) / 1000L).coerceAtLeast(0L)
        } else 0L
        val realMemoryMb = if (isRunning) {
            runCatching {
                val info = Debug.MemoryInfo()
                Debug.getMemoryInfo(info)
                (info.totalPss / 1024).coerceAtLeast(1)
            }.getOrElse {
                val rt = Runtime.getRuntime()
                (((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).toInt()).coerceAtLeast(1)
            }
        } else 0

        val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
        val powerSave = pm?.isPowerSaveMode == true
        val deviceIdle = pm?.isDeviceIdleMode == true

        val holdingWake = isRunning && wakeLock?.isHeld == true
        val holdingWifi = isRunning && wifiLock?.isHeld == true
        val servicesList = if (isRunning) {
            buildList {
                add("Foreground Service")
                if (activeMode == BackgroundMode.ECO) add("Eco Throttle")
                if (holdingWake) add("Partial WakeLock")
                if (holdingWifi) add("WifiLock")
                if (hasRunStartupScript) add("~/.startup.sh")
            }
        } else emptyList()

        _runtimeStatus.value = ServiceRuntimeStatus(
            isRunning = isRunning,
            startedAtMs = if (isRunning) startedAtMs else 0L,
            uptimeSeconds = elapsedSec,
            activeSessions = activeSessions,
            processMemoryMb = realMemoryMb,
            mode = activeMode,
            isWakeLockHeld = holdingWake,
            isWifiLockHeld = holdingWifi,
            wakeLockTag = WAKELOCK_TAG,
            wifiLockTag = WIFILOCK_TAG,
            wakeLockAcquireCount = wakeLockAcquireCount,
            wifiLockAcquireCount = wifiLockAcquireCount,
            isPowerSaveMode = powerSave,
            isDeviceIdleMode = deviceIdle,
            isBatterySaverPaused = pausedForEco,
            lastLockError = lastLockError,
            lastLockCheckMs = System.currentTimeMillis(),
            runningJobCount = runningJobCount,
            runningJobLabel = runningJobLabel,
            activeServices = servicesList,
            stopReason = stopReason
        )
    }

    private fun isEcoPaused(): Boolean {
        if (activeMode != BackgroundMode.ECO) return false
        val powerManager = getSystemService(Context.POWER_SERVICE) as? PowerManager
        return powerManager?.isPowerSaveMode == true
    }

    private fun readBatteryPercent(): Int {
        val batteryManager = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        return batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
    }

    private fun stopServiceAndSessions(reason: String) {
        isManuallyStopping = true
        monitorJob?.cancel()
        releaseWakeLock()
        releaseWifiLock()
        startedAtMs = 0L
        hasRunStartupScript = false
        updateRuntimeState(isRunning = false, pausedForEco = false, stopReason = reason)
        serviceScope.launch {
            runCatching { SessionRegistry.shutdownAllSessions() }
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        runCatching {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.cancel(NOTIFICATION_ID)
        }
        stopSelf()
    }

    override fun onDestroy() {
        if (activeInstance === this) activeInstance = null
        monitorJob?.cancel()
        releaseWakeLock()
        releaseWifiLock()
        serviceScope.cancel()
        if (_runtimeStatus.value.isRunning) {
            updateRuntimeState(isRunning = false, pausedForEco = false, stopReason = "Service stopped")
        }
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_desc)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
                setShowBadge(false)
                enableLights(false)
                enableVibration(false)
                setSound(null, null)
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        // Immediately re-post if Android 14+ or an OEM shade allows swiping or clearing the notification
        val repostIntent = Intent(this, DebianBackgroundService::class.java).apply {
            action = ACTION_REPOST_NOTIFICATION
        }
        val repostPending = PendingIntent.getService(
            this,
            2,
            repostIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val count = activeSessions.coerceAtLeast(1)
        val hasRunningJob = runningJobCount > 0
        val title = when {
            runningJobCount == 1 && !runningJobLabel.isNullOrBlank() ->
                "DebTerm · Running: ${runningJobLabel!!.take(26)}"
            runningJobCount > 1 ->
                "DebTerm · Running $runningJobCount commands"
            hasRunningJob ->
                "DebTerm · Command running"
            else ->
                getString(R.string.notification_title)
        }
        val subtitle = buildString {
            if (hasRunningJob) {
                append("● Active process · ")
            }
            append("$count session${if (count == 1) "" else "s"}")
            append(" · ")
            append(if (activeMode == BackgroundMode.ECO) "Eco Mode" else "Keep Alive")
            if (wakeLock?.isHeld == true) append(" · WakeLock")
            if (wifiLock?.isHeld == true) append("+WiFi")
        }

        val builder = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_terminal)
            .setContentTitle(title)
            .setContentText(subtitle)
            .setSubText(if (hasRunningJob) "RUNNING" else "IDLE")
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setOngoing(true)
            .setAutoCancel(false)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setProgress(0, 0, hasRunningJob)
            .setContentIntent(openPending)
            .setDeleteIntent(repostPending)
            .addAction(0, getString(R.string.notification_action_open), openPending)

        val notification = builder.build()

        lastNotifSignature = currentNotifSignature()
        notification.flags = notification.flags or
            Notification.FLAG_NO_CLEAR or
            Notification.FLAG_ONGOING_EVENT
        return notification
    }

    companion object {
        const val CHANNEL_ID = "debterm_bg_server"
        const val NOTIFICATION_ID = 1042
        private const val TEST_NOTIFICATION_ID = 1043
        const val WAKELOCK_TAG = "DebTerm::ServerWakeLock"
        const val WIFILOCK_TAG = "DebTerm::WifiLock"
        const val ACTION_START = "com.example.action.START_DEBIAN"
        const val ACTION_STOP = "com.example.action.STOP_DEBIAN"
        const val ACTION_RESTART = "com.example.action.RESTART_DEBIAN"
        const val ACTION_REPOST_NOTIFICATION = "com.example.action.REPOST_NOTIFICATION"
        const val ACTION_UPDATE_META = "com.example.action.UPDATE_DEBIAN_META"
        const val ACTION_TEST_NOTIFICATION = "com.example.action.TEST_NOTIFICATION"
        const val EXTRA_SESSION_COUNT = "extra_session_count"
        const val EXTRA_RUNNING_JOB_COUNT = "extra_running_job_count"
        const val EXTRA_RUNNING_JOB_LABEL = "extra_running_job_label"
        const val EXTRA_BATTERY_THRESHOLD = "extra_battery_threshold"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_WAKELOCK = "extra_wakelock"
        const val EXTRA_RUN_STARTUP = "extra_run_startup"

        @Volatile
        private var activeInstance: DebianBackgroundService? = null

        private val _runtimeStatus = MutableStateFlow(ServiceRuntimeStatus())
        val runtimeStatus: StateFlow<ServiceRuntimeStatus> = _runtimeStatus.asStateFlow()

        /**
         * Reads live `wakeLock.isHeld`, `wifiLock.isHeld`, Doze, and Battery Saver
         * directly from the running service instance and refreshes [runtimeStatus].
         */
        fun pollLiveStatus(): ServiceRuntimeStatus {
            val svc = activeInstance ?: return _runtimeStatus.value
            val ecoPaused = svc.isEcoPaused()
            svc.syncLocks(pausedForEco = ecoPaused)
            svc.updateRuntimeState(isRunning = true, pausedForEco = ecoPaused)
            return _runtimeStatus.value
        }

        fun start(
            context: Context,
            mode: BackgroundMode,
            sessionCount: Int,
            batteryThreshold: Int,
            wakeLockEnabled: Boolean = false,
            runStartupScript: Boolean = true
        ) {
            val intent = Intent(context, DebianBackgroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODE, mode.id)
                putExtra(EXTRA_SESSION_COUNT, sessionCount)
                putExtra(EXTRA_BATTERY_THRESHOLD, batteryThreshold)
                putExtra(EXTRA_WAKELOCK, wakeLockEnabled)
                putExtra(EXTRA_RUN_STARTUP, runStartupScript)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun restart(
            context: Context,
            mode: BackgroundMode,
            batteryThreshold: Int,
            wakeLockEnabled: Boolean
        ) {
            val intent = Intent(context, DebianBackgroundService::class.java).apply {
                action = ACTION_RESTART
                putExtra(EXTRA_MODE, mode.id)
                putExtra(EXTRA_BATTERY_THRESHOLD, batteryThreshold)
                putExtra(EXTRA_WAKELOCK, wakeLockEnabled)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun sendTestNotification(context: Context) {
            val intent = Intent(context, DebianBackgroundService::class.java).apply {
                action = ACTION_TEST_NOTIFICATION
            }
            runCatching {
                if (_runtimeStatus.value.isRunning) {
                    context.startService(intent)
                } else {
                    ContextCompat.startForegroundService(context, intent)
                }
            }
        }

        fun onSessionCountChanged(context: Context, count: Int) {
            if (!_runtimeStatus.value.isRunning) return
            val intent = Intent(context, DebianBackgroundService::class.java).apply {
                action = ACTION_UPDATE_META
                putExtra(EXTRA_SESSION_COUNT, count.coerceAtLeast(1))
            }
            runCatching { context.startService(intent) }
        }

        fun onRunningJobsChanged(context: Context, runningCount: Int, activeJobLabel: String?) {
            val svc = activeInstance
            if (svc != null) {
                svc.runningJobCount = runningCount.coerceAtLeast(0)
                svc.runningJobLabel = if (runningCount > 0) activeJobLabel?.takeIf { it.isNotBlank() } else null
                svc.notifyUpdate()
                svc.updateRuntimeState(isRunning = true, pausedForEco = svc.isEcoPaused())
                return
            }
            if (!_runtimeStatus.value.isRunning) return
            val intent = Intent(context, DebianBackgroundService::class.java).apply {
                action = ACTION_UPDATE_META
                putExtra(EXTRA_RUNNING_JOB_COUNT, runningCount.coerceAtLeast(0))
                if (runningCount > 0 && !activeJobLabel.isNullOrBlank()) {
                    putExtra(EXTRA_RUNNING_JOB_LABEL, activeJobLabel)
                }
            }
            runCatching { context.startService(intent) }
        }

        fun updateMeta(
            context: Context,
            mode: BackgroundMode,
            sessionCount: Int,
            batteryThreshold: Int,
            wakeLockEnabled: Boolean = _runtimeStatus.value.isWakeLockHeld
        ) {
            val svc = activeInstance
            if (svc != null && _runtimeStatus.value.isRunning) {
                svc.policySetByCommand = true
                synchronized(svc.lockSync) {
                    svc.activeMode = mode
                    svc.activeSessions = sessionCount.coerceAtLeast(1)
                    svc.batteryThresholdPercent = batteryThreshold
                    svc.wakeLockRequested = wakeLockEnabled
                }
                val ecoPaused = svc.isEcoPaused()
                svc.syncLocks(pausedForEco = ecoPaused)
                svc.notifyUpdate()
                svc.updateRuntimeState(isRunning = true, pausedForEco = ecoPaused)
                return
            }
            if (!_runtimeStatus.value.isRunning) return
            val intent = Intent(context, DebianBackgroundService::class.java).apply {
                action = ACTION_UPDATE_META
                putExtra(EXTRA_MODE, mode.id)
                putExtra(EXTRA_SESSION_COUNT, sessionCount)
                putExtra(EXTRA_BATTERY_THRESHOLD, batteryThreshold)
                putExtra(EXTRA_WAKELOCK, wakeLockEnabled)
            }
            runCatching { ContextCompat.startForegroundService(context, intent) }
        }

        fun stop(context: Context) {
            if (!_runtimeStatus.value.isRunning) return
            val intent = Intent(context, DebianBackgroundService::class.java).apply {
                action = ACTION_STOP
            }
            runCatching { context.startService(intent) }
        }
    }
}
