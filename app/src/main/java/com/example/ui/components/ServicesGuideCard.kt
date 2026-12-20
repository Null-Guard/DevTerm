package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.backend.ProotRuntimeStatus
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTerminalTheme
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.SurfaceElevated2
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary

@Composable
fun ServicesAndDaemonsCard(
    prootStatus: ProotRuntimeStatus,
    runStartupOnLaunch: Boolean,
    onToggleRunStartupOnLaunch: (Boolean) -> Unit
) {
    val accent = LocalTerminalTheme.current.accent

    DebTermSectionCard(
        title = "Services & Daemons (PRoot)",
        subtitle = prootStatus.detailText,
        trailing = {
            StatusPill(
                text = if (prootStatus.isActive) "PROOT" else "NO PROOT",
                color = if (prootStatus.isActive) StatusSuccess else StatusWarning
            )
        }
    ) {
        MetricMiniTile(
            label = "Runtime Status",
            value = prootStatus.badgeLabel,
            valueColor = if (prootStatus.isActive) StatusSuccess else accent,
            modifier = Modifier.fillMaxWidth()
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Run ~/.startup.sh on launch",
                    style = MaterialTheme.typography.titleSmall.copy(fontSize = 12.sp),
                    color = TextPrimary
                )
                Text(
                    text = "Auto-start pm2, OpenClaw gateway, or custom daemons",
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp),
                    color = TextMuted
                )
            }
            Switch(
                checked = runStartupOnLaunch,
                onCheckedChange = onToggleRunStartupOnLaunch,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = ObsidianBg,
                    checkedTrackColor = accent,
                    uncheckedThumbColor = TextMuted,
                    uncheckedTrackColor = SurfaceElevated2,
                    uncheckedBorderColor = HairlineBorder
                ),
                modifier = Modifier
                    .scale(0.82f)
                    .testTag("run_startup_on_launch_switch")
            )
        }

        HairlineDivider()

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CapabilityBadgeRow(
                label = "sudo (-0 via PRoot)",
                status = if (prootStatus.isProotBinaryPresent) "Supported" else "Requires libproot.so",
                color = if (prootStatus.isProotBinaryPresent) StatusSuccess else StatusWarning
            )
            CapabilityBadgeRow(
                label = "apt / Node / Python / OpenClaw",
                status = "Supported",
                color = StatusSuccess
            )
            CapabilityBadgeRow(
                label = "systemctl",
                status = "Use pm2 / systemctl-replacement",
                color = StatusWarning
            )
            CapabilityBadgeRow(
                label = "Docker daemon",
                status = "Not supported in PRoot",
                color = StatusError
            )
        }
    }
}

@Composable
private fun CapabilityBadgeRow(
    label: String,
    status: String,
    color: Color
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall.copy(
                fontFamily = JetBrainsMonoFamily,
                fontSize = 10.sp
            ),
            color = TextPrimary,
            modifier = Modifier.weight(1f)
        )
        StatusPill(
            text = status,
            color = color,
            showDot = false
        )
    }
}
