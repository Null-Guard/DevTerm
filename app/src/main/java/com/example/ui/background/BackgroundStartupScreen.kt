package com.example.ui.background

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BatteryChargingFull
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Notifications
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Save
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.backend.ProotRuntimeStatus
import com.example.data.BackgroundMode
import com.example.service.DebianBackgroundService
import com.example.service.ServiceRuntimeStatus
import com.example.ui.components.CompactActionButton
import com.example.ui.components.DebTermSectionCard
import com.example.ui.components.HairlineDivider
import com.example.ui.components.MetricMiniTile
import com.example.ui.components.SectionEyebrow
import com.example.ui.components.ServicesAndDaemonsCard
import com.example.ui.components.StatusPill
import com.example.ui.components.SubScreenHeader
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTerminalTheme
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.StatusInfo
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.SurfaceElevated2
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun BackgroundStartupScreen(
    serviceStatus: ServiceRuntimeStatus,
    prootStatus: ProotRuntimeStatus,
    activeSessionCount: Int,
    backgroundMode: BackgroundMode,
    batteryThreshold: Int,
    wakeLockEnabled: Boolean,
    runStartupOnLaunch: Boolean,
    autoStartOnBoot: Boolean,
    lastBootTriggerMs: Long,
    startupScript: String,
    onSelectMode: (BackgroundMode) -> Unit,
    onBatteryThresholdChange: (Int) -> Unit,
    onToggleWakeLock: (Boolean) -> Unit,
    onToggleRunStartupOnLaunch: (Boolean) -> Unit,
    onToggleAutoStart: (Boolean) -> Unit,
    onSaveStartupScript: (String) -> Unit,
    onStartServer: () -> Unit,
    onStopServer: () -> Unit,
    onRestartService: () -> Unit = {},
    onTestNotification: () -> Unit = {},
    onRunStartupInTerminal: () -> Unit,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val accent = LocalTerminalTheme.current.accent
    var scriptDraft by remember(startupScript) { mutableStateOf(startupScript) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    var liveNotifGranted by remember { mutableStateOf(hasNotificationPermission(context)) }
    var liveBatteryIgnored by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                liveNotifGranted = hasNotificationPermission(context)
                liveBatteryIgnored = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(serviceStatus.isRunning) {
        while (serviceStatus.isRunning) {
            nowMs = System.currentTimeMillis()
            DebianBackgroundService.pollLiveStatus()
            delay(1000L)
        }
    }

    val liveUptimeSec = if (serviceStatus.isRunning && serviceStatus.startedAtMs > 0L) {
        ((nowMs - serviceStatus.startedAtMs) / 1000L).coerceAtLeast(0L)
    } else 0L

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
    ) {
        SubScreenHeader(
            title = "Background & Startup",
            subtitle = "Always-on headless service, boot trigger & battery guard",
            onMenuClick = onBackClick,
            trailing = {
                StatusPill(
                    text = when {
                        serviceStatus.isRunning && serviceStatus.isBatterySaverPaused -> "ECO PAUSED"
                        serviceStatus.isRunning -> "RUNNING"
                        else -> "STOPPED"
                    },
                    color = when {
                        serviceStatus.isRunning && serviceStatus.isBatterySaverPaused -> StatusWarning
                        serviceStatus.isRunning -> StatusSuccess
                        else -> TextMuted
                    }
                )
            }
        )
        HairlineDivider()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .widthIn(max = 600.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                // Live Foreground Service Status Card
                DebTermSectionCard(
                    title = "DebianBackgroundService",
                    subtitle = if (serviceStatus.isRunning) {
                        "Silent notification active · Tap notification to return"
                    } else {
                        serviceStatus.stopReason ?: "Service idle · Start to keep Debian alive in background"
                    }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricMiniTile(
                            label = "State",
                            value = if (serviceStatus.isRunning) "Active" else "Idle",
                            valueColor = if (serviceStatus.isRunning) StatusSuccess else TextMuted,
                            modifier = Modifier.weight(1f)
                        )
                        MetricMiniTile(
                            label = "Uptime",
                            value = formatUptime(liveUptimeSec),
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricMiniTile(
                            label = "Sessions",
                            value = "${activeSessionCount.coerceAtLeast(1)} active",
                            modifier = Modifier.weight(1f)
                        )
                        MetricMiniTile(
                            label = "Process RAM",
                            value = if (serviceStatus.isRunning) "${serviceStatus.processMemoryMb} MB" else "0 MB",
                            valueColor = if (serviceStatus.isRunning) accent else TextMuted,
                            modifier = Modifier.weight(1f)
                        )
                    }

                    if (serviceStatus.activeServices.isNotEmpty()) {
                        MetricMiniTile(
                            label = "Active Background Services",
                            value = serviceStatus.activeServices.joinToString(" · "),
                            valueColor = StatusSuccess,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    HairlineDivider()

                    // Live Persistence Checks
                    Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                        LiveCheckRow(
                            label = "Foreground service running",
                            ok = serviceStatus.isRunning,
                            statusText = if (serviceStatus.isRunning) "RUNNING" else "STOPPED"
                        )
                        LiveCheckRow(
                            label = "Notification permission",
                            ok = liveNotifGranted,
                            statusText = if (liveNotifGranted) "GRANTED" else "MISSING"
                        )
                        LiveCheckRow(
                            label = "Battery optimization ignored",
                            ok = liveBatteryIgnored,
                            statusText = if (liveBatteryIgnored) "IGNORED" else "RESTRICTED"
                        )
                        LiveCheckRow(
                            label = "wakeLock.isHeld (${serviceStatus.wakeLockTag})",
                            ok = serviceStatus.isWakeLockHeld,
                            statusText = serviceStatus.isWakeLockHeld.toString()
                        )
                        LiveCheckRow(
                            label = "wifiLock.isHeld (${serviceStatus.wifiLockTag})",
                            ok = serviceStatus.isWifiLockHeld,
                            statusText = serviceStatus.isWifiLockHeld.toString()
                        )
                        LiveCheckRow(
                            label = "Doze (isDeviceIdleMode)",
                            ok = !serviceStatus.isDeviceIdleMode,
                            statusText = serviceStatus.isDeviceIdleMode.toString()
                        )
                        LiveCheckRow(
                            label = "Battery Saver (isPowerSaveMode)",
                            ok = !serviceStatus.isPowerSaveMode,
                            statusText = serviceStatus.isPowerSaveMode.toString()
                        )
                        Text(
                            text = "Scope: SupervisorJob + Dispatchers.IO · Acquires: WL=${serviceStatus.wakeLockAcquireCount} WiFi=${serviceStatus.wifiLockAcquireCount}",
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 9.5.sp
                            ),
                            color = TextMuted
                        )
                        if (!serviceStatus.lastLockError.isNullOrBlank()) {
                            Text(
                                text = serviceStatus.lastLockError,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 10.sp
                                ),
                                color = StatusWarning
                            )
                        } else if (serviceStatus.isWakeLockHeld) {
                            Text(
                                text = "If locked processes still freeze (ColorOS/HyperOS/OxygenOS), enable Unrestricted battery & Allow background activity in App Info.",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.sp),
                                color = TextMuted
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (serviceStatus.isRunning) {
                            CompactActionButton(
                                label = "Stop Server",
                                icon = Icons.Outlined.Stop,
                                destructive = true,
                                onClick = onStopServer,
                                testTag = "stop_server_button"
                            )
                        } else {
                            CompactActionButton(
                                label = "Start Server",
                                icon = Icons.Outlined.PlayArrow,
                                filled = true,
                                onClick = onStartServer,
                                testTag = "start_server_button"
                            )
                        }
                        CompactActionButton(
                            label = "Restart Service",
                            icon = Icons.Outlined.Refresh,
                            onClick = onRestartService,
                            testTag = "restart_service_button"
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CompactActionButton(
                            label = "Show Test Notification",
                            icon = Icons.Outlined.Notifications,
                            onClick = onTestNotification,
                            testTag = "test_notification_button"
                        )
                    }
                }

                // Background Mode Selector
                SectionEyebrow("Resource Policy")
                DebTermSectionCard(
                    title = "Background Mode",
                    subtitle = "Choose how DebTerm behaves when minimized."
                ) {
                    BackgroundMode.entries.forEach { mode ->
                        val selected = mode == backgroundMode
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(8.dp))
                                .background(if (selected) accent.copy(alpha = 0.1f) else SurfaceElevated2)
                                .border(
                                    1.dp,
                                    if (selected) accent.copy(alpha = 0.55f) else HairlineBorder,
                                    RoundedCornerShape(8.dp)
                                )
                                .clickable { onSelectMode(mode) }
                                .padding(horizontal = 12.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontSize = 12.sp,
                                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                    ),
                                    color = if (selected) accent else TextPrimary
                                )
                                Text(
                                    text = mode.description,
                                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp),
                                    color = TextMuted
                                )
                            }
                            if (selected) {
                                StatusPill(text = "ACTIVE", color = accent, showDot = false)
                            }
                        }
                    }

                    Spacer(Modifier.height(2.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Auto-stop battery threshold",
                            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.5.sp),
                            color = TextSecondary
                        )
                        Text(
                            text = "$batteryThreshold%",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = accent
                        )
                    }
                    Slider(
                        value = batteryThreshold.toFloat(),
                        onValueChange = { onBatteryThresholdChange(it.toInt()) },
                        valueRange = 5f..50f,
                        steps = 8,
                        colors = SliderDefaults.colors(
                            thumbColor = accent,
                            activeTrackColor = accent,
                            inactiveTrackColor = SurfaceElevated2
                        )
                    )

                    HairlineDivider()

                    // Optional Partial WakeLock toggle with battery warning
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Keep CPU awake (Partial WakeLock)",
                                style = MaterialTheme.typography.titleSmall.copy(fontSize = 12.sp),
                                color = TextPrimary
                            )
                            Text(
                                text = "Prevents deep sleep for agents like OpenClaw — uses slightly more battery.",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp),
                                color = if (wakeLockEnabled) StatusWarning else TextMuted
                            )
                        }
                        Switch(
                            checked = wakeLockEnabled,
                            onCheckedChange = onToggleWakeLock,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = ObsidianBg,
                                checkedTrackColor = accent,
                                uncheckedThumbColor = TextMuted,
                                uncheckedTrackColor = SurfaceElevated2,
                                uncheckedBorderColor = HairlineBorder
                            ),
                            modifier = Modifier
                                .scale(0.82f)
                                .testTag("wakelock_switch")
                        )
                    }

                    // Quick Eco Mode toggle
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Eco Mode (idle wakeup throttling)",
                                style = MaterialTheme.typography.titleSmall.copy(fontSize = 12.sp),
                                color = TextPrimary
                            )
                            Text(
                                text = "Extends idle check intervals to avoid slowing down your phone.",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp),
                                color = TextMuted
                            )
                        }
                        Switch(
                            checked = backgroundMode == BackgroundMode.ECO,
                            onCheckedChange = { ecoOn ->
                                onSelectMode(if (ecoOn) BackgroundMode.ECO else BackgroundMode.KEEP_ALIVE)
                            },
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = ObsidianBg,
                                checkedTrackColor = accent,
                                uncheckedThumbColor = TextMuted,
                                uncheckedTrackColor = SurfaceElevated2,
                                uncheckedBorderColor = HairlineBorder
                            ),
                            modifier = Modifier
                                .scale(0.82f)
                                .testTag("eco_mode_switch")
                        )
                    }
                }

                // Services & Daemons helper card (non-systemd PRoot workarounds)
                SectionEyebrow("PRoot Runtime & Services")
                ServicesAndDaemonsCard(
                    prootStatus = prootStatus,
                    runStartupOnLaunch = runStartupOnLaunch,
                    onToggleRunStartupOnLaunch = onToggleRunStartupOnLaunch
                )

                // Auto-start on Boot & Startup Script
                SectionEyebrow("Boot & Startup")
                DebTermSectionCard(
                    title = "Auto-Start & ~/.startup.sh",
                    subtitle = "Automatically launch background services like pm2 or OpenClaw on boot.",
                    trailing = {
                        StatusPill(
                            text = if (autoStartOnBoot) "ENABLED" else "DISABLED",
                            color = if (autoStartOnBoot) StatusSuccess else TextMuted
                        )
                    }
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricMiniTile(
                            label = "Last Boot Trigger",
                            value = formatBootTime(lastBootTriggerMs),
                            valueColor = if (lastBootTriggerMs > 0L) accent else TextMuted,
                            modifier = Modifier.weight(1f)
                        )
                        MetricMiniTile(
                            label = "Active Services",
                            value = if (serviceStatus.isRunning) "${serviceStatus.activeServices.size} running" else "0 running",
                            valueColor = if (serviceStatus.isRunning) StatusSuccess else TextMuted,
                            modifier = Modifier.weight(1f)
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Auto-Start on Boot",
                                style = MaterialTheme.typography.titleSmall.copy(fontSize = 12.sp),
                                color = TextPrimary
                            )
                            Text(
                                text = "Uses BOOT_COMPLETED receiver when Keep Alive / Eco is on",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp),
                                color = TextMuted
                            )
                        }
                        Switch(
                            checked = autoStartOnBoot,
                            onCheckedChange = onToggleAutoStart,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = ObsidianBg,
                                checkedTrackColor = accent,
                                uncheckedThumbColor = TextMuted,
                                uncheckedTrackColor = SurfaceElevated2,
                                uncheckedBorderColor = HairlineBorder
                            ),
                            modifier = Modifier
                                .scale(0.82f)
                                .testTag("auto_start_boot_switch")
                        )
                    }

                    OutlinedTextField(
                        value = scriptDraft,
                        onValueChange = { scriptDraft = it },
                        label = { Text("Startup Command / Script (~/.startup.sh)", fontSize = 11.sp) },
                        minLines = 4,
                        maxLines = 8,
                        textStyle = TextStyle(
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = TextPrimary
                        ),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = accent,
                            unfocusedBorderColor = HairlineBorder,
                            focusedLabelColor = accent,
                            unfocusedLabelColor = TextMuted
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("startup_script_input")
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CompactActionButton(
                            label = "Save Script",
                            icon = Icons.Outlined.Save,
                            filled = scriptDraft != startupScript,
                            onClick = { onSaveStartupScript(scriptDraft) },
                            testTag = "save_startup_script_button"
                        )
                        CompactActionButton(
                            label = "Test Startup Script",
                            icon = Icons.Outlined.Terminal,
                            onClick = {
                                onSaveStartupScript(scriptDraft)
                                onRunStartupInTerminal()
                            },
                            testTag = "run_startup_script_button"
                        )
                    }
                }

                // Guided Battery Optimization Onboarding Checklist Card
                SectionEyebrow("System Reliability")
                BatteryOnboardingChecklistCard(onDismiss = null)
            }
        }
    }
}

@SuppressLint("BatteryLife")
@Composable
fun BatteryOnboardingChecklistCard(
    onDismiss: (() -> Unit)?
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val accent = LocalTerminalTheme.current.accent

    var notifGranted by remember { mutableStateOf(hasNotificationPermission(context)) }
    var batteryIgnored by remember { mutableStateOf(isIgnoringBatteryOptimizations(context)) }

    val notifLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        notifGranted = granted || hasNotificationPermission(context)
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                notifGranted = hasNotificationPermission(context)
                batteryIgnored = isIgnoringBatteryOptimizations(context)
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        DebTermSectionCard(
            title = "Always-On Setup Checklist",
            subtitle = "Keep background servers alive without Android pausing your session."
        ) {
            // Notification Permission Row
            ChecklistRow(
                icon = Icons.Outlined.Notifications,
                title = "Notification permission",
                subtitle = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    "Required on Android 13+ for the silent server notification."
                } else {
                    "Automatically enabled on this Android version."
                },
                isGranted = notifGranted,
                actionLabel = "Allow",
                onAction = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                },
                testTag = "checklist_notification_button"
            )

            HairlineDivider()

            // Battery Optimization Row
            ChecklistRow(
                icon = Icons.Outlined.BatteryChargingFull,
                title = "Ignore battery optimizations",
                subtitle = "Lets DebianBackgroundService run reliably in Doze mode.",
                isGranted = batteryIgnored,
                actionLabel = "Configure",
                onAction = {
                    val directIntent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:${context.packageName}")
                    }
                    val fallbackIntent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    runCatching { context.startActivity(directIntent) }
                        .onFailure { runCatching { context.startActivity(fallbackIntent) } }
                },
                testTag = "checklist_battery_button"
            )

            if (onDismiss != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End
                ) {
                    CompactActionButton(
                        label = "Done",
                        filled = notifGranted && batteryIgnored,
                        onClick = onDismiss,
                        testTag = "checklist_done_button"
                    )
                }
            }
        }

        // Friendly OEM Battery Tip Card with one-tap App Info launcher
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .background(StatusInfo.copy(alpha = 0.08f))
                .border(1.dp, StatusInfo.copy(alpha = 0.25f), RoundedCornerShape(10.dp))
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = null,
                    tint = StatusInfo,
                    modifier = Modifier
                        .padding(top = 1.dp)
                        .size(16.dp)
                )
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = "Unrestricted Battery (${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }})",
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = TextPrimary
                    )
                    Text(
                        text = "• Samsung: Battery → Unrestricted (remove from Deep Sleep)\n" +
                            "• Xiaomi / Redmi: Battery saver → No restrictions + Autostart ON\n" +
                            "• Oppo / Realme / Vivo: Allow background activity + Lock in recents",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp, lineHeight = 15.sp),
                        color = TextSecondary
                    )
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                CompactActionButton(
                    label = "Open App Info",
                    onClick = {
                        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                            data = Uri.parse("package:${context.packageName}")
                        }
                        runCatching { context.startActivity(intent) }
                    },
                    testTag = "open_app_info_battery_button"
                )
            }
        }
    }
}

@Composable
private fun ChecklistRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    isGranted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isGranted) StatusSuccess else TextSecondary,
            modifier = Modifier.size(18.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall.copy(fontSize = 12.sp),
                    color = TextPrimary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                StatusPill(
                    text = if (isGranted) "GRANTED" else "NEEDS ACTION",
                    color = if (isGranted) StatusSuccess else StatusWarning
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp),
                color = TextMuted
            )
        }
        if (!isGranted) {
            CompactActionButton(
                label = actionLabel,
                filled = true,
                onClick = onAction,
                testTag = testTag
            )
        }
    }
}

fun hasNotificationPermission(context: Context): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.POST_NOTIFICATIONS
        ) == PackageManager.PERMISSION_GRANTED
    } else true
}

fun isIgnoringBatteryOptimizations(context: Context): Boolean {
    val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
    return pm.isIgnoringBatteryOptimizations(context.packageName)
}

private fun formatUptime(totalSec: Long): String {
    val h = totalSec / 3600
    val m = (totalSec % 3600) / 60
    val s = totalSec % 60
    return if (h > 0) String.format(Locale.US, "%dh %02dm %02ds", h, m, s)
    else String.format(Locale.US, "%02dm %02ds", m, s)
}

@Composable
private fun LiveCheckRow(
    label: String,
    ok: Boolean,
    statusText: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
            color = TextSecondary,
            modifier = Modifier.weight(1f)
        )
        StatusPill(
            text = statusText,
            color = if (ok) StatusSuccess else StatusWarning,
            showDot = true
        )
    }
}

private fun formatBootTime(timestampMs: Long): String {
    if (timestampMs <= 0L) return "Never triggered"
    return SimpleDateFormat("MMM d, HH:mm", Locale.US).format(Date(timestampMs))
}
