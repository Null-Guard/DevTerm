package com.example.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.BatteryManager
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
    val estimatedMemoryMb: Int = 0,
    val mode: BackgroundMode = BackgroundMode.KEEP_ALIVE,
    val isWakeLockHeld: Boolean = false,
    val isBatterySaverPaused: Boolean = false,
    val activeServices: List<String> = emptyList(),
    val stopReason: String? = null
)

class DebianBackgroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var startedAtMs: Long = 0L
    private var batteryThresholdPercent: Int = 15
    private var activeMode: BackgroundMode = BackgroundMode.KEEP_ALIVE
    private var activeSessions: Int = 1
    private var wakeLockRequested: Boolean = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var hasRunStartupScript = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServiceGracefully("Stopped from notification")
                return START_NOT_STICKY
            }
            ACTION_UPDATE_META -> {
                activeSessions = intent.getIntExtra(EXTRA_SESSION_COUNT, activeSessions)
                batteryThresholdPercent = intent.getIntExtra(EXTRA_BATTERY_THRESHOLD, batteryThresholdPercent)
                activeMode = BackgroundMode.fromId(intent.getStringExtra(EXTRA_MODE) ?: activeMode.id)
                wakeLockRequested = intent.getBooleanExtra(EXTRA_WAKELOCK, wakeLockRequested)
                syncWakeLock(pausedForEco = isEcoPaused())
                notifyUpdate()
                updateRuntimeState(isRunning = true, pausedForEco = isEcoPaused())
                return START_STICKY
            }
            null -> {
                // Service restarted by OS under START_STICKY — restore saved preferences cleanly
                if (startedAtMs == 0L) startedAtMs = System.currentTimeMillis()
                startForegroundCompat(buildNotification())
                serviceScope.launch {
                    val prefs = runCatching {
                        DebTermPreferencesRepository(applicationContext).preferencesFlow.first()
                    }.getOrNull()
                    if (prefs != null) {
                        activeMode = if (prefs.backgroundMode == BackgroundMode.OFF) BackgroundMode.KEEP_ALIVE else prefs.backgroundMode
                        activeSessions = prefs.savedTabs.size.coerceAtLeast(1)
                        batteryThresholdPercent = prefs.batteryStopThreshold
                        wakeLockRequested = prefs.wakeLockEnabled
                        if (!hasRunStartupScript && prefs.runStartupOnLaunch) {
                            hasRunStartupScript = true
                            runStartupScriptAsync()
                        }
                    }
                    syncWakeLock(pausedForEco = isEcoPaused())
                    notifyUpdate()
                    startMonitoringLoop()
                }
                return START_STICKY
            }
            else -> {
                activeSessions = intent.getIntExtra(EXTRA_SESSION_COUNT, 1)
                batteryThresholdPercent = intent.getIntExtra(EXTRA_BATTERY_THRESHOLD, 15)
                activeMode = BackgroundMode.fromId(intent.getStringExtra(EXTRA_MODE) ?: BackgroundMode.KEEP_ALIVE.id)
                wakeLockRequested = intent.getBooleanExtra(EXTRA_WAKELOCK, false)
                val shouldRunStartup = intent.getBooleanExtra(EXTRA_RUN_STARTUP, true)
                if (startedAtMs == 0L) startedAtMs = System.currentTimeMillis()
                startForegroundCompat(buildNotification())
                syncWakeLock(pausedForEco = isEcoPaused())
                if (shouldRunStartup && !hasRunStartupScript) {
                    hasRunStartupScript = true
                    runStartupScriptAsync()
                }
                startMonitoringLoop()
                return START_STICKY
            }
        }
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

    private fun syncWakeLock(pausedForEco: Boolean) {
        val shouldHold = wakeLockRequested && !pausedForEco && activeMode != BackgroundMode.OFF
        if (shouldHold) {
            if (wakeLock == null) {
                val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
                wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, WAKELOCK_TAG)?.apply {
                    setReferenceCounted(false)
                }
            }
            if (wakeLock?.isHeld == false) {
                runCatching { wakeLock?.acquire() }
            }
        } else {
            releaseWakeLock()
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) {
                wakeLock?.release()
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

    private fun startMonitoringLoop() {
        monitorJob?.cancel()
        updateRuntimeState(isRunning = true, pausedForEco = isEcoPaused())
        monitorJob = serviceScope.launch {
            while (isActive) {
                val batteryPercent = readBatteryPercent()
                if (batteryPercent in 1 until batteryThresholdPercent) {
                    stopServiceGracefully("Auto-stopped: battery below $batteryThresholdPercent%")
                    break
                }
                val ecoPaused = isEcoPaused()
                syncWakeLock(pausedForEco = ecoPaused)
                updateRuntimeState(isRunning = true, pausedForEco = ecoPaused)
                // Eco Mode uses longer idle sleep intervals to avoid unnecessary CPU wakeups
                val intervalMs = if (activeMode == BackgroundMode.ECO) 30_000L else 5_000L
                delay(intervalMs)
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

        val holdingLock = isRunning && wakeLock?.isHeld == true
        val servicesList = if (isRunning) {
            buildList {
                add("Foreground Service")
                if (activeMode == BackgroundMode.ECO) add("Eco Throttle")
                if (holdingLock) add("Partial WakeLock")
                if (hasRunStartupScript) add("~/.startup.sh")
            }
        } else emptyList()

        _runtimeStatus.value = ServiceRuntimeStatus(
            isRunning = isRunning,
            startedAtMs = if (isRunning) startedAtMs else 0L,
            uptimeSeconds = elapsedSec,
            activeSessions = activeSessions,
            estimatedMemoryMb = realMemoryMb,
            mode = activeMode,
            isWakeLockHeld = holdingLock,
            isBatterySaverPaused = pausedForEco,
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

    private fun stopServiceGracefully(reason: String) {
        monitorJob?.cancel()
        releaseWakeLock()
        startedAtMs = 0L
        hasRunStartupScript = false
        updateRuntimeState(isRunning = false, pausedForEco = false, stopReason = reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        monitorJob?.cancel()
        releaseWakeLock()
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

        val stopIntent = Intent(this, DebianBackgroundService::class.java).apply {
            action = ACTION_STOP
        }
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val subtitle = buildString {
            append(if (activeMode == BackgroundMode.ECO) "Eco Mode" else "Keep Alive")
            if (wakeLockRequested && !isEcoPaused()) append(" · WakeLock")
            append(" · ")
            append("$activeSessions session${if (activeSessions == 1) "" else "s"}")
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_terminal)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(subtitle)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.notification_action_open), openPending)
            .addAction(0, getString(R.string.notification_action_stop), stopPending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "debterm_bg_server"
        const val NOTIFICATION_ID = 1042
        private const val WAKELOCK_TAG = "DebTerm::DebianServerLock"
        const val ACTION_START = "com.example.action.START_DEBIAN"
        const val ACTION_STOP = "com.example.action.STOP_DEBIAN"
        const val ACTION_UPDATE_META = "com.example.action.UPDATE_DEBIAN_META"
        const val EXTRA_SESSION_COUNT = "extra_session_count"
        const val EXTRA_BATTERY_THRESHOLD = "extra_battery_threshold"
        const val EXTRA_MODE = "extra_mode"
        const val EXTRA_WAKELOCK = "extra_wakelock"
        const val EXTRA_RUN_STARTUP = "extra_run_startup"

        private val _runtimeStatus = MutableStateFlow(ServiceRuntimeStatus())
        val runtimeStatus: StateFlow<ServiceRuntimeStatus> = _runtimeStatus.asStateFlow()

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

        fun updateMeta(
            context: Context,
            mode: BackgroundMode,
            sessionCount: Int,
            batteryThreshold: Int,
            wakeLockEnabled: Boolean = _runtimeStatus.value.isWakeLockHeld
        ) {
            if (!_runtimeStatus.value.isRunning) return
            val intent = Intent(context, DebianBackgroundService::class.java).apply {
                action = ACTION_UPDATE_META
                putExtra(EXTRA_MODE, mode.id)
                putExtra(EXTRA_SESSION_COUNT, sessionCount)
                putExtra(EXTRA_BATTERY_THRESHOLD, batteryThreshold)
                putExtra(EXTRA_WAKELOCK, wakeLockEnabled)
            }
            context.startService(intent)
        }

        fun stop(context: Context) {
            if (!_runtimeStatus.value.isRunning) return
            val intent = Intent(context, DebianBackgroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
