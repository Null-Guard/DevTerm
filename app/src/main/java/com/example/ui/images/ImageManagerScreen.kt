package com.example.ui.images

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Terminal
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.backend.ImageDownloadProgress
import com.example.backend.ImageStage
import com.example.backend.StorageSnapshot
import com.example.data.DebianImageMetadata
import com.example.ui.components.CompactActionButton
import com.example.ui.components.DebTermSectionCard
import com.example.ui.components.HairlineDivider
import com.example.ui.components.MetricMiniTile
import com.example.ui.components.SectionEyebrow
import com.example.ui.components.StatusPill
import com.example.ui.components.SubScreenHeader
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
import com.example.ui.theme.TextSecondary
import java.util.Locale

private data class ImagePreset(val label: String, val version: String, val url: String, val sizeLabel: String)

private val PRESETS = listOf(
    ImagePreset(
        label = "Bookworm Minimal",
        version = "Debian 12 arm64",
        url = "https://images.linuxcontainers.org/images/debian/bookworm/arm64/default/",
        sizeLabel = "~82 MB"
    ),
    ImagePreset(
        label = "Trixie Minimal",
        version = "Debian 13 arm64",
        url = "https://images.linuxcontainers.org/images/debian/trixie/arm64/default/",
        sizeLabel = "~94 MB"
    )
)

@Composable
fun ImageManagerScreen(
    metadata: DebianImageMetadata,
    progress: ImageDownloadProgress,
    storageSnapshot: StorageSnapshot,
    isFirstRunSetup: Boolean,
    onStartDownload: (url: String, sha256: String) -> Unit,
    onPauseDownload: () -> Unit,
    onDeleteImage: () -> Unit,
    onOpenTerminal: () -> Unit,
    onBackClick: () -> Unit
) {
    val accent = LocalTerminalTheme.current.accent
    var urlInput by remember(metadata.url) { mutableStateOf(metadata.url) }
    var shaInput by remember(metadata.expectedSha256) { mutableStateOf(metadata.expectedSha256) }

    val effectiveStage = progress.stage
    val (statusLabel, statusColor) = when (effectiveStage) {
        ImageStage.READY -> "VERIFIED" to StatusSuccess
        ImageStage.DOWNLOADING -> "DOWNLOADING" to accent
        ImageStage.VERIFYING_SHA256 -> "VERIFYING" to StatusWarning
        ImageStage.PAUSED -> "PAUSED" to StatusWarning
        ImageStage.ERROR -> "FAILED" to StatusError
        ImageStage.NOT_INSTALLED -> "REQUIRED" to StatusWarning
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
    ) {
        SubScreenHeader(
            title = if (isFirstRunSetup) "Download Debian Image" else "Debian Image Manager",
            subtitle = if (isFirstRunSetup) {
                "First-run setup · download & verify an official arm64 rootfs"
            } else {
                "Manage your verified arm64 rootfs stored inside app storage"
            },
            onMenuClick = if (isFirstRunSetup) null else onBackClick,
            trailing = { StatusPill(text = statusLabel, color = statusColor) }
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
                if (isFirstRunSetup) {
                    DebTermSectionCard(
                        title = "Welcome to DebTerm",
                        subtitle = "Before opening the terminal, download a verified minimal Debian arm64 rootfs archive from Linux Containers (or enter your own tarball URL).",
                        trailing = {
                            Icon(
                                imageVector = Icons.Outlined.CloudDownload,
                                contentDescription = null,
                                tint = accent,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            MetricMiniTile(
                                label = "Free Space",
                                value = if (storageSnapshot.freeBytes > 0L) formatBytes(storageSnapshot.freeBytes) else "—",
                                valueColor = accent,
                                modifier = Modifier.weight(1f)
                            )
                            MetricMiniTile(
                                label = "Integrity",
                                value = "Auto SHA-256",
                                valueColor = StatusSuccess,
                                modifier = Modifier.weight(1f)
                            )
                        }
                    }
                }

                // Step-by-step progress card
                SectionEyebrow("Pipeline Status")
                DebTermSectionCard(
                    title = "Verification Pipeline",
                    subtitle = "Downloading → Verifying SHA-256 → Ready"
                ) {
                    StepPipelineRow(stage = effectiveStage)

                    if (effectiveStage == ImageStage.DOWNLOADING || effectiveStage == ImageStage.VERIFYING_SHA256) {
                        Spacer(Modifier.height(2.dp))
                        LinearProgressIndicator(
                            progress = { if (effectiveStage == ImageStage.VERIFYING_SHA256) 1f else progress.progress },
                            color = if (effectiveStage == ImageStage.VERIFYING_SHA256) StatusWarning else accent,
                            trackColor = SurfaceElevated2,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(5.dp)
                                .clip(RoundedCornerShape(3.dp))
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            val leftLabel = when {
                                effectiveStage == ImageStage.VERIFYING_SHA256 -> "Verifying archive & SHA-256…"
                                progress.speedBytesPerSec > 0L -> "${(progress.progress * 100).toInt()}% · ${formatBytes(progress.speedBytesPerSec)}/s"
                                else -> "${(progress.progress * 100).toInt()}%"
                            }
                            Text(
                                text = leftLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = TextSecondary
                            )
                            Text(
                                text = if (progress.totalBytes > 0L) {
                                    "${formatBytes(progress.downloadedBytes)} / ${formatBytes(progress.totalBytes)}"
                                } else {
                                    formatBytes(progress.downloadedBytes)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = TextMuted
                            )
                        }
                    }

                    if (!progress.errorMessage.isNullOrBlank() && effectiveStage == ImageStage.ERROR) {
                        Text(
                            text = progress.errorMessage,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 10.5.sp
                            ),
                            color = StatusError,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(7.dp))
                                .background(StatusError.copy(alpha = 0.08f))
                                .border(1.dp, StatusError.copy(alpha = 0.25f), RoundedCornerShape(7.dp))
                                .padding(10.dp)
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MetricMiniTile(
                            label = "Version",
                            value = metadata.version.substringBefore(" ("),
                            modifier = Modifier.weight(1f)
                        )
                        MetricMiniTile(
                            label = "Archive Size",
                            value = if (metadata.compressedSizeBytes > 0L) formatBytes(metadata.compressedSizeBytes) else "—",
                            modifier = Modifier.weight(1f)
                        )
                    }
                    MetricMiniTile(
                        label = "App-Internal Path",
                        value = metadata.storagePath.ifBlank { "Pending download into files/debian_images/" },
                        valueColor = if (metadata.storagePath.isNotBlank()) accent else TextMuted,
                        modifier = Modifier.fillMaxWidth()
                    )
                    if (metadata.verifiedSha256.isNotBlank()) {
                        MetricMiniTile(
                            label = "Verified SHA-256",
                            value = metadata.verifiedSha256.take(32) + "…",
                            valueColor = StatusSuccess,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }
                    if (effectiveStage == ImageStage.READY) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CompactActionButton(
                                label = "Open Terminal",
                                icon = Icons.Outlined.Terminal,
                                filled = true,
                                onClick = onOpenTerminal,
                                testTag = "open_terminal_from_images_button"
                            )
                        }
                    }
                }

                // External Image URL & Checksum Configuration
                SectionEyebrow("Official & Custom Sources")
                DebTermSectionCard(
                    title = "Debian arm64 Tarball URL",
                    subtitle = "Leave SHA-256 blank to auto-verify against official Linux Containers SHA256SUMS.",
                    trailing = {
                        Icon(
                            imageVector = Icons.Outlined.VerifiedUser,
                            contentDescription = null,
                            tint = TextMuted,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        PRESETS.forEach { preset ->
                            val selected = urlInput == preset.url
                            Box(
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .clickable { urlInput = preset.url },
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = "${preset.label} · ${preset.sizeLabel}",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 10.sp,
                                        fontFamily = JetBrainsMonoFamily
                                    ),
                                    color = if (selected) accent else TextSecondary,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(if (selected) accent.copy(alpha = 0.12f) else SurfaceElevated2)
                                        .border(
                                            1.dp,
                                            if (selected) accent.copy(alpha = 0.5f) else HairlineBorder,
                                            RoundedCornerShape(6.dp)
                                        )
                                        .padding(horizontal = 9.dp, vertical = 5.dp)
                                )
                            }
                        }
                    }

                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        label = { Text("Debian arm64 image URL", fontSize = 11.sp) },
                        singleLine = true,
                        textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 11.5.sp, color = TextPrimary),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = accent,
                            unfocusedBorderColor = HairlineBorder,
                            focusedLabelColor = accent,
                            unfocusedLabelColor = TextMuted
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("image_url_input")
                    )

                    OutlinedTextField(
                        value = shaInput,
                        onValueChange = { shaInput = it },
                        label = { Text("Optional manual SHA-256 override", fontSize = 11.sp) },
                        placeholder = { Text("Auto-checked via SHA256SUMS when empty", fontSize = 10.5.sp, color = TextMuted) },
                        singleLine = true,
                        textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 11.sp, color = TextPrimary),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = accent,
                            unfocusedBorderColor = HairlineBorder,
                            focusedLabelColor = accent,
                            unfocusedLabelColor = TextMuted
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("image_sha_input")
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        when (effectiveStage) {
                            ImageStage.DOWNLOADING -> {
                                CompactActionButton(
                                    label = "Pause",
                                    icon = Icons.Outlined.Pause,
                                    onClick = onPauseDownload,
                                    testTag = "pause_download_button"
                                )
                                CompactActionButton(
                                    label = "Cancel",
                                    icon = Icons.Outlined.DeleteOutline,
                                    destructive = true,
                                    onClick = onDeleteImage,
                                    testTag = "cancel_download_button"
                                )
                            }
                            ImageStage.PAUSED, ImageStage.ERROR -> {
                                CompactActionButton(
                                    label = if (effectiveStage == ImageStage.PAUSED) "Resume Download" else "Retry Download",
                                    icon = Icons.Outlined.Refresh,
                                    filled = true,
                                    onClick = { onStartDownload(urlInput, shaInput) },
                                    testTag = "retry_download_button"
                                )
                                CompactActionButton(
                                    label = "Reset",
                                    icon = Icons.Outlined.DeleteOutline,
                                    destructive = true,
                                    onClick = onDeleteImage,
                                    testTag = "delete_image_button"
                                )
                            }
                            else -> {
                                CompactActionButton(
                                    label = if (effectiveStage == ImageStage.READY) "Re-download" else "Download & Verify",
                                    icon = Icons.Outlined.Download,
                                    filled = effectiveStage != ImageStage.READY,
                                    onClick = { onStartDownload(urlInput, shaInput) },
                                    testTag = "start_download_button"
                                )
                                if (effectiveStage == ImageStage.READY) {
                                    CompactActionButton(
                                        label = "Delete Image",
                                        icon = Icons.Outlined.DeleteOutline,
                                        destructive = true,
                                        onClick = onDeleteImage,
                                        testTag = "delete_image_button"
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StepPipelineRow(stage: ImageStage) {
    val accent = LocalTerminalTheme.current.accent
    val dlDone = stage == ImageStage.VERIFYING_SHA256 || stage == ImageStage.READY
    val dlActive = stage == ImageStage.DOWNLOADING || stage == ImageStage.PAUSED
    val verifyDone = stage == ImageStage.READY
    val verifyActive = stage == ImageStage.VERIFYING_SHA256
    val readyDone = stage == ImageStage.READY

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        PipelineStepChip("1. Download", dlActive, dlDone, accent, Modifier.weight(1f))
        Text("›", color = TextMuted, fontSize = 12.sp)
        PipelineStepChip("2. SHA-256", verifyActive, verifyDone, StatusWarning, Modifier.weight(1f))
        Text("›", color = TextMuted, fontSize = 12.sp)
        PipelineStepChip("3. Ready", false, readyDone, StatusSuccess, Modifier.weight(1f))
    }
}

@Composable
private fun PipelineStepChip(
    label: String,
    active: Boolean,
    done: Boolean,
    activeColor: Color,
    modifier: Modifier = Modifier
) {
    val bg = when {
        done -> StatusSuccess.copy(alpha = 0.14f)
        active -> activeColor.copy(alpha = 0.14f)
        else -> SurfaceElevated2
    }
    val border = when {
        done -> StatusSuccess.copy(alpha = 0.4f)
        active -> activeColor.copy(alpha = 0.45f)
        else -> HairlineBorder
    }
    val fg = when {
        done -> StatusSuccess
        active -> activeColor
        else -> TextMuted
    }
    Row(
        modifier = modifier
            .clip(RoundedCornerShape(7.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(7.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Box(
            modifier = Modifier
                .size(5.dp)
                .clip(CircleShape)
                .background(fg)
        )
        Spacer(Modifier.size(5.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 9.5.sp,
                fontWeight = if (active || done) FontWeight.SemiBold else FontWeight.Normal,
                fontFamily = JetBrainsMonoFamily
            ),
            color = fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_073_741_824 -> String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576 -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
