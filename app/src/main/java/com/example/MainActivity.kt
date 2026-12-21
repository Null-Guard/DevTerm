package com.example

import android.Manifest
import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.material3.rememberDrawerState
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.ui.AppDestination
import com.example.ui.DebTermViewModel
import com.example.ui.background.BackgroundStartupScreen
import com.example.ui.background.BatteryOnboardingChecklistCard
import com.example.ui.background.hasNotificationPermission
import com.example.ui.background.isIgnoringBatteryOptimizations
import com.example.ui.components.HairlineDivider
import com.example.ui.components.StatusPill
import com.example.ui.files.FileBridgeScreen
import com.example.ui.settings.SettingsScreen
import com.example.ui.settings.TerminalAppearanceControls
import com.example.ui.terminal.TerminalScreen
import com.example.ui.theme.DebTermTheme
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTerminalTheme
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.SurfaceElevated1
import com.example.ui.theme.SurfaceElevated2
import com.example.ui.theme.TerminalColorTheme
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import com.example.data.BackgroundMode
import com.example.service.DebianBackgroundService
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private var boundService: DebianBackgroundService? = null
    private var isServiceBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            boundService = (service as? DebianBackgroundService.LocalBinder)?.getService()
            isServiceBound = boundService != null
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            boundService = null
            isServiceBound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(Color.TRANSPARENT)
        )
        setContent {
            DebTermApp()
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, DebianBackgroundService::class.java)
        runCatching {
            bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        }
    }

    override fun onStop() {
        if (isServiceBound) {
            runCatching { unbindService(serviceConnection) }
            isServiceBound = false
            boundService = null
        }
        super.onStop()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DebTermApp(
    viewModel: DebTermViewModel = viewModel()
) {
    val prefs by viewModel.preferences.collectAsStateWithLifecycle()
    val isPrefsLoaded by viewModel.isPreferencesLoaded.collectAsStateWithLifecycle()
    val serviceStatus by viewModel.serviceStatus.collectAsStateWithLifecycle()
    val destination by viewModel.currentDestination.collectAsStateWithLifecycle()
    val sessions by viewModel.sessions.collectAsStateWithLifecycle()
    val activeTabId by viewModel.activeTabId.collectAsStateWithLifecycle()
    val currentInput by viewModel.currentInput.collectAsStateWithLifecycle()
    val ctrlArmed by viewModel.ctrlArmed.collectAsStateWithLifecycle()
    val altArmed by viewModel.altArmed.collectAsStateWithLifecycle()
    val downloadProgress by viewModel.downloadProgress.collectAsStateWithLifecycle()
    val storageSnapshot by viewModel.storageSnapshot.collectAsStateWithLifecycle()
    val folderItemCounts by viewModel.folderItemCounts.collectAsStateWithLifecycle()
    val isUiForeground by viewModel.isUiInForeground.collectAsStateWithLifecycle()
    val statusMessage by viewModel.statusMessage.collectAsStateWithLifecycle()
    val prootStatus by viewModel.prootStatus.collectAsStateWithLifecycle()
    val showExitConfirmDialog by viewModel.showExitConfirmDialog.collectAsStateWithLifecycle()

    val termTheme = TerminalColorTheme.fromId(prefs.terminalThemeId)
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var showQuickSettingsSheet by remember { mutableStateOf(false) }
    var showOnboardingSheet by remember { mutableStateOf(false) }
    var requestedNotifOnLaunch by remember { mutableStateOf(false) }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted && prefs.backgroundMode != BackgroundMode.OFF) {
            viewModel.startBackgroundServer()
        }
    }

    // Request POST_NOTIFICATIONS once on launch (Android 13+) when background mode is active
    LaunchedEffect(isPrefsLoaded, prefs.backgroundMode) {
        if (isPrefsLoaded && !requestedNotifOnLaunch && prefs.backgroundMode != BackgroundMode.OFF) {
            requestedNotifOnLaunch = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !hasNotificationPermission(context)) {
                notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    // Detach terminal UI rendering cleanly when the app goes into the background
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> viewModel.onForegroundChanged(true)
                Lifecycle.Event.ON_STOP -> viewModel.onForegroundChanged(false)
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(statusMessage) {
        val msg = statusMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearStatusMessage()
    }

    // Back gesture from sub-screens or open drawer returns cleanly to the Terminal
    BackHandler(enabled = drawerState.isOpen || destination != AppDestination.TERMINAL) {
        if (drawerState.isOpen) {
            scope.launch { drawerState.close() }
        } else {
            viewModel.navigateTo(AppDestination.TERMINAL)
        }
    }

    val needsOnboarding = !prefs.onboardingChecklistDismissed &&
        (!hasNotificationPermission(context) || !isIgnoringBatteryOptimizations(context))

    DebTermTheme(terminalTheme = termTheme) {
        if (!isPrefsLoaded) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(ObsidianBg),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.material3.CircularProgressIndicator(
                    color = termTheme.accent,
                    strokeWidth = 2.dp,
                    modifier = Modifier.size(26.dp)
                )
            }
            return@DebTermTheme
        }

        ModalNavigationDrawer(
            drawerState = drawerState,
            gesturesEnabled = true,
            drawerContent = {
                DebTermDrawerSheet(
                    activeDestination = destination,
                    isServiceRunning = serviceStatus.isRunning,
                    mountedFoldersCount = prefs.bridgedFolders.count { it.isEnabled && it.hasPersistedPermission },
                    onSelectDestination = { target ->
                        viewModel.navigateTo(target)
                        scope.launch { drawerState.close() }
                    },
                    onOpenOnboarding = {
                        scope.launch { drawerState.close() }
                        showOnboardingSheet = true
                    }
                )
            }
        ) {
            Scaffold(
                containerColor = if (destination == AppDestination.TERMINAL) termTheme.background else ObsidianBg,
                contentWindowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                snackbarHost = {
                    SnackbarHost(
                        hostState = snackbarHostState,
                        modifier = Modifier.windowInsetsPadding(
                            WindowInsets.navigationBars.union(WindowInsets.ime).only(WindowInsetsSides.Bottom)
                        )
                    ) { data ->
                        Snackbar(
                            snackbarData = data,
                            containerColor = SurfaceElevated2,
                            contentColor = TextPrimary,
                            shape = RoundedCornerShape(8.dp)
                        )
                    }
                }
            ) { innerPadding ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(innerPadding)
                        .windowInsetsPadding(
                            WindowInsets.navigationBars.union(WindowInsets.ime).only(WindowInsetsSides.Bottom)
                        )
                ) {
                    Crossfade(
                        targetState = destination,
                        animationSpec = tween(durationMillis = 160),
                        label = "screen_crossfade"
                    ) { screen ->
                        when (screen) {
                            AppDestination.TERMINAL -> TerminalScreen(
                                sessions = sessions,
                                activeTabId = activeTabId,
                                currentInput = currentInput,
                                fontSizeSp = prefs.fontSizeSp,
                                cursorStyle = prefs.cursorStyle,
                                showExtraKeys = prefs.showExtraKeys,
                                ctrlArmed = ctrlArmed,
                                altArmed = altArmed,
                                isUiActive = isUiForeground && !drawerState.isOpen && !showQuickSettingsSheet,
                                isServiceRunning = serviceStatus.isRunning,
                                showOnboardingBanner = needsOnboarding,
                                onOpenDrawer = { scope.launch { drawerState.open() } },
                                onOpenSettingsSheet = { showQuickSettingsSheet = true },
                                onOpenOnboarding = { showOnboardingSheet = true },
                                onSelectTab = viewModel::selectTab,
                                onCreateTab = viewModel::createNewTab,
                                onRenameTab = viewModel::renameTab,
                                onCloseTab = viewModel::closeTab,
                                onInputChange = viewModel::updateInputText,
                                onSubmitInput = viewModel::submitCurrentInput,
                                onExtraKey = viewModel::onExtraKey,
                                onPasteText = viewModel::pasteText,
                                onFontSizeChange = viewModel::setFontSize
                            )

                            AppDestination.FILES -> FileBridgeScreen(
                                folders = prefs.bridgedFolders,
                                folderItemCounts = folderItemCounts,
                                onAttachFolderUri = viewModel::attachFolderUri,
                                onToggleFolder = viewModel::toggleFolderEnabled,
                                onRemoveFolder = viewModel::removeFolderBridge,
                                onBackClick = { viewModel.navigateTo(AppDestination.TERMINAL) }
                            )

                            AppDestination.BACKGROUND -> BackgroundStartupScreen(
                                serviceStatus = serviceStatus,
                                prootStatus = prootStatus,
                                activeSessionCount = sessions.size,
                                backgroundMode = prefs.backgroundMode,
                                batteryThreshold = prefs.batteryStopThreshold,
                                wakeLockEnabled = prefs.wakeLockEnabled,
                                runStartupOnLaunch = prefs.runStartupOnLaunch,
                                autoStartOnBoot = prefs.autoStartOnBoot,
                                lastBootTriggerMs = prefs.lastBootTriggerMs,
                                startupScript = prefs.startupScript,
                                onSelectMode = viewModel::setBackgroundMode,
                                onBatteryThresholdChange = viewModel::setBatteryStopThreshold,
                                onToggleWakeLock = viewModel::setWakeLockEnabled,
                                onToggleRunStartupOnLaunch = viewModel::setRunStartupOnLaunch,
                                onToggleAutoStart = viewModel::setAutoStartOnBoot,
                                onSaveStartupScript = viewModel::setStartupScript,
                                onStartServer = viewModel::startBackgroundServer,
                                onStopServer = viewModel::stopBackgroundServer,
                                onRestartService = viewModel::restartBackgroundService,
                                onTestNotification = viewModel::sendTestNotification,
                                onRunStartupInTerminal = {
                                    viewModel.navigateTo(AppDestination.TERMINAL)
                                    viewModel.executeCommand("./.startup.sh")
                                },
                                onBackClick = { viewModel.navigateTo(AppDestination.TERMINAL) }
                            )

                            AppDestination.SETTINGS -> SettingsScreen(
                                selectedThemeId = prefs.terminalThemeId,
                                fontSizeSp = prefs.fontSizeSp,
                                cursorStyle = prefs.cursorStyle,
                                showExtraKeys = prefs.showExtraKeys,
                                prootStatus = prootStatus,
                                rootfsMetadata = prefs.imageMetadata,
                                downloadProgress = downloadProgress,
                                storageSnapshot = storageSnapshot,
                                runStartupOnLaunch = prefs.runStartupOnLaunch,
                                onSelectTheme = viewModel::setTerminalTheme,
                                onFontSizeChange = viewModel::setFontSize,
                                onSelectCursorStyle = viewModel::setCursorStyle,
                                onToggleExtraKeys = viewModel::setShowExtraKeys,
                                onToggleRunStartupOnLaunch = viewModel::setRunStartupOnLaunch,
                                onStartDownload = viewModel::startImageDownload,
                                onImportArchive = viewModel::importRootfsArchive,
                                onSelectRootfsFolder = viewModel::selectExistingRootfsFolder,
                                onReextractRootfs = viewModel::reextractRootfs,
                                onRefreshDiagnostics = viewModel::refreshRootfsDiagnostics,
                                onPauseDownload = viewModel::pauseImageDownload,
                                onDeleteRootfs = viewModel::deleteImage,
                                onNavigate = viewModel::navigateTo,
                                onBackClick = { viewModel.navigateTo(AppDestination.TERMINAL) }
                            )
                        }
                    }
                }
            }
        }

        if (showQuickSettingsSheet) {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            ModalBottomSheet(
                onDismissRequest = { showQuickSettingsSheet = false },
                sheetState = sheetState,
                containerColor = SurfaceElevated1
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Text(
                                text = "Quick Display Settings",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimary
                            )
                            Text(
                                text = "Live theme, font & cursor controls",
                                style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                                color = TextMuted
                            )
                        }
                        Text(
                            text = "All Settings →",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 10.5.sp,
                                fontWeight = FontWeight.SemiBold
                            ),
                            color = termTheme.accent,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clickable {
                                    showQuickSettingsSheet = false
                                    viewModel.navigateTo(AppDestination.SETTINGS)
                                }
                                .padding(horizontal = 6.dp, vertical = 10.dp)
                        )
                    }

                    TerminalAppearanceControls(
                        selectedThemeId = prefs.terminalThemeId,
                        fontSizeSp = prefs.fontSizeSp,
                        cursorStyle = prefs.cursorStyle,
                        showExtraKeys = prefs.showExtraKeys,
                        onSelectTheme = viewModel::setTerminalTheme,
                        onFontSizeChange = viewModel::setFontSize,
                        onSelectCursorStyle = viewModel::setCursorStyle,
                        onToggleExtraKeys = viewModel::setShowExtraKeys
                    )
                }
            }
        }

        if (showOnboardingSheet) {
            val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
            ModalBottomSheet(
                onDismissRequest = { showOnboardingSheet = false },
                sheetState = sheetState,
                containerColor = SurfaceElevated1
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp)
                        .padding(bottom = 28.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text(
                        text = "Background & Battery Setup",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary
                    )
                    BatteryOnboardingChecklistCard(
                        onDismiss = {
                            viewModel.dismissOnboardingChecklist()
                            showOnboardingSheet = false
                        }
                    )
                }
            }
        }
        if (showExitConfirmDialog) {
            AlertDialog(
                onDismissRequest = viewModel::dismissExitDialog,
                containerColor = SurfaceElevated2,
                title = {
                    Text(
                        text = "Exit DebTerm?",
                        style = MaterialTheme.typography.titleMedium,
                        color = TextPrimary
                    )
                },
                text = {
                    Text(
                        text = "Stop all running Debian sessions, clear the notification, and exit DebTerm?",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary
                    )
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            viewModel.dismissExitDialog()
                            DebianBackgroundService.stop(context)
                            (context as? Activity)?.finish()
                        },
                        modifier = Modifier.testTag("confirm_exit_button")
                    ) {
                        Text("Exit", color = termTheme.ansiRed, fontSize = 12.sp)
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = viewModel::dismissExitDialog,
                        modifier = Modifier.testTag("cancel_exit_button")
                    ) {
                        Text("Cancel", color = TextMuted, fontSize = 12.sp)
                    }
                }
            )
        }
    }
}

@Composable
private fun DebTermDrawerSheet(
    activeDestination: AppDestination,
    isServiceRunning: Boolean,
    mountedFoldersCount: Int,
    onSelectDestination: (AppDestination) -> Unit,
    onOpenOnboarding: () -> Unit
) {
    val accent = LocalTerminalTheme.current.accent

    ModalDrawerSheet(
        modifier = Modifier.width(276.dp),
        drawerContainerColor = SurfaceElevated1
    ) {
        Column(
            modifier = Modifier
                .fillMaxHeight()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 14.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            // Compact brand header
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(30.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(ObsidianBg)
                        .border(1.dp, accent.copy(alpha = 0.55f), RoundedCornerShape(8.dp)),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = ">_",
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = accent
                    )
                }
                Column {
                    Text(
                        text = "DebTerm",
                        style = MaterialTheme.typography.titleMedium.copy(fontSize = 15.sp),
                        color = TextPrimary
                    )
                    Text(
                        text = "Debian 13 · arm64",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = TextMuted
                    )
                }
            }

            HairlineDivider()
            Spacer(Modifier.height(4.dp))

            DrawerNavItem(
                icon = Icons.Outlined.Terminal,
                label = "Terminal",
                selected = activeDestination == AppDestination.TERMINAL,
                badge = null,
                onClick = { onSelectDestination(AppDestination.TERMINAL) },
                testTag = "drawer_terminal"
            )
            DrawerNavItem(
                icon = Icons.Outlined.FolderOpen,
                label = "File Bridge",
                selected = activeDestination == AppDestination.FILES,
                badge = if (mountedFoldersCount > 0) "$mountedFoldersCount" else null,
                badgePositive = mountedFoldersCount > 0,
                onClick = { onSelectDestination(AppDestination.FILES) },
                testTag = "drawer_files"
            )
            DrawerNavItem(
                icon = Icons.Outlined.PowerSettingsNew,
                label = "Background & Startup",
                selected = activeDestination == AppDestination.BACKGROUND,
                badge = if (isServiceRunning) "ON" else null,
                badgePositive = isServiceRunning,
                onClick = { onSelectDestination(AppDestination.BACKGROUND) },
                testTag = "drawer_background"
            )
            DrawerNavItem(
                icon = Icons.Outlined.Settings,
                label = "Settings",
                selected = activeDestination == AppDestination.SETTINGS,
                badge = null,
                onClick = { onSelectDestination(AppDestination.SETTINGS) },
                testTag = "drawer_settings"
            )

            Spacer(Modifier.weight(1f))
            HairlineDivider()
            Spacer(Modifier.height(6.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .clip(RoundedCornerShape(8.dp))
                    .background(SurfaceElevated2)
                    .border(1.dp, HairlineBorder, RoundedCornerShape(8.dp))
                    .clickable(onClick = onOpenOnboarding)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(if (isServiceRunning) StatusSuccess else accent)
                    )
                    Text(
                        text = "Battery Checklist",
                        style = MaterialTheme.typography.labelMedium.copy(fontSize = 11.5.sp),
                        color = TextPrimary
                    )
                }
                Text(
                    text = "Open",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = accent
                )
            }
        }
    }
}

@Composable
private fun DrawerNavItem(
    icon: ImageVector,
    label: String,
    selected: Boolean,
    badge: String?,
    badgePositive: Boolean = false,
    onClick: () -> Unit,
    testTag: String
) {
    val accent = LocalTerminalTheme.current.accent

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) accent.copy(alpha = 0.12f) else SurfaceElevated1)
            .border(
                width = 1.dp,
                color = if (selected) accent.copy(alpha = 0.4f) else SurfaceElevated1,
                shape = RoundedCornerShape(8.dp)
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (selected) accent else TextSecondary,
            modifier = Modifier.size(18.dp)
        )
        Text(
            text = label,
            style = MaterialTheme.typography.titleSmall.copy(
                fontSize = 12.5.sp,
                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
            ),
            color = if (selected) TextPrimary else TextSecondary,
            modifier = Modifier.weight(1f)
        )
        if (badge != null) {
            StatusPill(
                text = badge,
                color = if (badgePositive) StatusSuccess else TextMuted,
                showDot = false
            )
        }
    }
}
