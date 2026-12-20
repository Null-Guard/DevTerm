package com.example.ui.settings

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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import android.net.Uri
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.PowerSettingsNew
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.backend.ImageDownloadProgress
import com.example.backend.ProotRuntimeStatus
import com.example.backend.StorageSnapshot
import com.example.data.CursorStyle
import com.example.data.DebianImageMetadata
import com.example.ui.AppDestination
import com.example.ui.background.BatteryOnboardingChecklistCard
import com.example.ui.components.DebTermSectionCard
import com.example.ui.components.HairlineDivider
import com.example.ui.components.SectionEyebrow
import com.example.ui.components.ServicesAndDaemonsCard
import com.example.ui.components.SubScreenHeader
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTerminalTheme
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.SurfaceElevated2
import com.example.ui.theme.TerminalColorTheme
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    selectedThemeId: String,
    fontSizeSp: Float,
    cursorStyle: CursorStyle,
    showExtraKeys: Boolean,
    prootStatus: ProotRuntimeStatus,
    rootfsMetadata: DebianImageMetadata,
    downloadProgress: ImageDownloadProgress,
    storageSnapshot: StorageSnapshot,
    runStartupOnLaunch: Boolean,
    onSelectTheme: (String) -> Unit,
    onFontSizeChange: (Float) -> Unit,
    onSelectCursorStyle: (CursorStyle) -> Unit,
    onToggleExtraKeys: (Boolean) -> Unit,
    onToggleRunStartupOnLaunch: (Boolean) -> Unit,
    onStartDownload: (url: String, sha256: String) -> Unit,
    onImportArchive: (uri: Uri, displayName: String, sha256: String) -> Unit,
    onSelectRootfsFolder: (treeUri: Uri) -> Unit,
    onReextractRootfs: () -> Unit,
    onRefreshDiagnostics: () -> Unit,
    onPauseDownload: () -> Unit,
    onDeleteRootfs: () -> Unit,
    onNavigate: (AppDestination) -> Unit,
    onBackClick: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
    ) {
        SubScreenHeader(
            title = "Settings",
            subtitle = "Terminal appearance, fonts, cursor & environment modules",
            onMenuClick = onBackClick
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
                TerminalAppearanceControls(
                    selectedThemeId = selectedThemeId,
                    fontSizeSp = fontSizeSp,
                    cursorStyle = cursorStyle,
                    showExtraKeys = showExtraKeys,
                    onSelectTheme = onSelectTheme,
                    onFontSizeChange = onFontSizeChange,
                    onSelectCursorStyle = onSelectCursorStyle,
                    onToggleExtraKeys = onToggleExtraKeys
                )

                SectionEyebrow("Debian 13 Rootfs")
                DebianRootfsCard(
                    metadata = rootfsMetadata,
                    progress = downloadProgress,
                    storageSnapshot = storageSnapshot,
                    prootStatus = prootStatus,
                    onStartDownload = onStartDownload,
                    onImportArchive = onImportArchive,
                    onSelectRootfsFolder = onSelectRootfsFolder,
                    onReextractRootfs = onReextractRootfs,
                    onRefreshDiagnostics = onRefreshDiagnostics,
                    onPauseDownload = onPauseDownload,
                    onDeleteRootfs = onDeleteRootfs
                )

                SectionEyebrow("Services & Daemons")
                ServicesAndDaemonsCard(
                    prootStatus = prootStatus,
                    runStartupOnLaunch = runStartupOnLaunch,
                    onToggleRunStartupOnLaunch = onToggleRunStartupOnLaunch
                )

                SectionEyebrow("Environment Modules")
                DebTermSectionCard {
                    SettingsNavRow(
                        icon = Icons.Outlined.FolderOpen,
                        title = "Android File Bridge",
                        subtitle = "Mount Downloads, Documents, Pictures & Music via SAF",
                        onClick = { onNavigate(AppDestination.FILES) }
                    )
                    HairlineDivider()
                    SettingsNavRow(
                        icon = Icons.Outlined.PowerSettingsNew,
                        title = "Always-On Background & Startup",
                        subtitle = "Keep Alive / Eco Mode, WakeLock, boot trigger & ~/.startup.sh",
                        onClick = { onNavigate(AppDestination.BACKGROUND) }
                    )
                }

                SectionEyebrow("Battery Optimization Checklist")
                BatteryOnboardingChecklistCard(onDismiss = null)
            }
        }
    }
}

@Composable
fun TerminalAppearanceControls(
    selectedThemeId: String,
    fontSizeSp: Float,
    cursorStyle: CursorStyle,
    showExtraKeys: Boolean,
    onSelectTheme: (String) -> Unit,
    onFontSizeChange: (Float) -> Unit,
    onSelectCursorStyle: (CursorStyle) -> Unit,
    onToggleExtraKeys: (Boolean) -> Unit
) {
    val activeTheme = LocalTerminalTheme.current
    val accent = activeTheme.accent

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        SectionEyebrow("Color Theme")
        DebTermSectionCard {
            // Live miniature terminal preview
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .background(activeTheme.background)
                    .border(1.dp, activeTheme.border, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = "debian@debian:~$ uname -a",
                    style = TextStyle(
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = fontSizeSp.sp,
                        color = activeTheme.ansiGreen
                    )
                )
                Text(
                    text = "Linux debian-arm64 6.1.119 aarch64",
                    style = TextStyle(
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = fontSizeSp.sp,
                        color = activeTheme.foreground
                    )
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                TerminalColorTheme.entries.chunked(2).forEach { rowItems ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        rowItems.forEach { theme ->
                            val selected = theme.id == selectedThemeId
                            Row(
                                modifier = Modifier
                                    .weight(1f)
                                    .minimumInteractiveComponentSize()
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (selected) accent.copy(alpha = 0.1f) else SurfaceElevated2)
                                    .border(
                                        1.dp,
                                        if (selected) accent.copy(alpha = 0.65f) else HairlineBorder,
                                        RoundedCornerShape(8.dp)
                                    )
                                    .clickable { onSelectTheme(theme.id) }
                                    .padding(horizontal = 10.dp, vertical = 8.dp)
                                    .testTag("theme_option_${theme.id}"),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(theme.background)
                                        .border(1.5.dp, theme.accent, CircleShape)
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = theme.displayName,
                                        style = MaterialTheme.typography.titleSmall.copy(
                                            fontSize = 11.5.sp,
                                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium
                                        ),
                                        color = if (selected) accent else TextPrimary,
                                        maxLines = 1
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        SectionEyebrow("Typography & Cursor")
        DebTermSectionCard {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Font size (JetBrains Mono)",
                    style = MaterialTheme.typography.titleSmall.copy(fontSize = 12.sp),
                    color = TextPrimary
                )
                Text(
                    text = "${fontSizeSp.roundToInt()} sp",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = accent
                )
            }
            Slider(
                value = fontSizeSp,
                onValueChange = onFontSizeChange,
                valueRange = 9f..22f,
                colors = SliderDefaults.colors(
                    thumbColor = accent,
                    activeTrackColor = accent,
                    inactiveTrackColor = SurfaceElevated2
                ),
                modifier = Modifier.testTag("font_size_slider")
            )

            Spacer(Modifier.height(2.dp))
            Text(
                text = "Cursor style",
                style = MaterialTheme.typography.titleSmall.copy(fontSize = 12.sp),
                color = TextPrimary
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CursorStyle.entries.forEach { style ->
                    val selected = style == cursorStyle
                    Box(
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (selected) accent.copy(alpha = 0.14f) else SurfaceElevated2)
                            .border(
                                1.dp,
                                if (selected) accent.copy(alpha = 0.65f) else HairlineBorder,
                                RoundedCornerShape(8.dp)
                            )
                            .clickable { onSelectCursorStyle(style) }
                            .padding(vertical = 8.dp)
                            .testTag("cursor_style_${style.id}"),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = style.label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 11.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                            ),
                            color = if (selected) accent else TextSecondary
                        )
                    }
                }
            }

            HairlineDivider()
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Sticky Extra-Keys Toolbar",
                        style = MaterialTheme.typography.titleSmall.copy(fontSize = 12.sp),
                        color = TextPrimary
                    )
                    Text(
                        text = "Esc, Ctrl, Alt, Tab, arrows, symbols, Copy & Paste",
                        style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp),
                        color = TextMuted
                    )
                }
                Switch(
                    checked = showExtraKeys,
                    onCheckedChange = onToggleExtraKeys,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = ObsidianBg,
                        checkedTrackColor = accent,
                        uncheckedThumbColor = TextMuted,
                        uncheckedTrackColor = SurfaceElevated2,
                        uncheckedBorderColor = HairlineBorder
                    ),
                    modifier = Modifier.scale(0.82f)
                )
            }
        }
    }
}

@Composable
private fun SettingsNavRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = TextSecondary,
            modifier = Modifier.size(18.dp)
        )
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall.copy(fontSize = 12.sp),
                color = TextPrimary
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp),
                color = TextMuted
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = TextMuted,
            modifier = Modifier.size(18.dp)
        )
    }
}
