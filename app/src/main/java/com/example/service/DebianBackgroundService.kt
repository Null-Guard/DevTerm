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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    val isBatterySaverPaused: Boolean = false,
    val stopReason: String? = null
)

class DebianBackgroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var monitorJob: Job? = null
    private var startedAtMs: Long = 0L
    private var batteryThresholdPercent: Int = 15
    private var activeMode: BackgroundMode = BackgroundMode.KEEP_ALIVE
    private var activeSessions: Int = 1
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
                updateRuntimeState(isRunning = true, pausedForEco = isEcoPaused())
                return START_STICKY
            }
            else -> {
                activeSessions = intent?.getIntExtra(EXTRA_SESSION_COUNT, 1) ?: 1
                batteryThresholdPercent = intent?.getIntExtra(EXTRA_BATTERY_THRESHOLD, 15) ?: 15
                activeMode = BackgroundMode.fromId(intent?.getStringExtra(EXTRA_MODE) ?: BackgroundMode.KEEP_ALIVE.id)
                if (startedAtMs == 0L) startedAtMs = System.currentTimeMillis()
                startForegroundCompat(buildNotification())
                if (!hasRunStartupScript) {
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
                updateRuntimeState(isRunning = true, pausedForEco = ecoPaused)
                val intervalMs = if (activeMode == BackgroundMode.ECO) 10_000L else 2_000L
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
        _runtimeStatus.value = ServiceRuntimeStatus(
            isRunning = isRunning,
            startedAtMs = if (isRunning) startedAtMs else 0L,
            uptimeSeconds = elapsedSec,
            activeSessions = activeSessions,
            estimatedMemoryMb = realMemoryMb,
            mode = activeMode,
            isBatterySaverPaused = pausedForEco,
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
        startedAtMs = 0L
        updateRuntimeState(isRunning = false, pausedForEco = false, stopReason = reason)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        monitorJob?.cancel()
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

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_terminal)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(openPending)
            .addAction(0, getString(R.string.notification_action_stop), stopPending)
            .build()
    }

    companion object {
        const val CHANNEL_ID = "debterm_bg_server"
        const val NOTIFICATION_ID = 1042
        const val ACTION_START = "com.example.action.START_DEBIAN"
        const val ACTION_STOP = "com.example.action.STOP_DEBIAN"
        const val ACTION_UPDATE_META = "com.example.action.UPDATE_DEBIAN_META"
        const val EXTRA_SESSION_COUNT = "extra_session_count"
        const val EXTRA_BATTERY_THRESHOLD = "extra_battery_threshold"
        const val EXTRA_MODE = "extra_mode"

        private val _runtimeStatus = MutableStateFlow(ServiceRuntimeStatus())
        val runtimeStatus: StateFlow<ServiceRuntimeStatus> = _runtimeStatus.asStateFlow()

        fun start(context: Context, mode: BackgroundMode, sessionCount: Int, batteryThreshold: Int) {
            val intent = Intent(context, DebianBackgroundService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_MODE, mode.id)
                putExtra(EXTRA_SESSION_COUNT, sessionCount)
                putExtra(EXTRA_BATTERY_THRESHOLD, batteryThreshold)
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun updateMeta(context: Context, mode: BackgroundMode, sessionCount: Int, batteryThreshold: Int) {
            if (!_runtimeStatus.value.isRunning) return
            val intent = Intent(context, DebianBackgroundService::class.java).apply {
                action = ACTION_UPDATE_META
                putExtra(EXTRA_MODE, mode.id)
                putExtra(EXTRA_SESSION_COUNT, sessionCount)
                putExtra(EXTRA_BATTERY_THRESHOLD, batteryThreshold)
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
