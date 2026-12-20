package com.example.ui.settings

import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BugReport
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Pause
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Unarchive
import androidx.compose.material.icons.outlined.UploadFile
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.backend.ImageDownloadProgress
import com.example.backend.ImageStage
import com.example.backend.ProotRuntimeStatus
import com.example.backend.StorageSnapshot
import com.example.data.DebianImageMetadata
import com.example.data.DebTermPreferencesRepository
import com.example.ui.components.CompactActionButton
import com.example.ui.components.DebTermSectionCard
import com.example.ui.components.HairlineDivider
import com.example.ui.components.MetricMiniTile
import com.example.ui.components.StatusPill
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTerminalTheme
import com.example.ui.theme.StatusError
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.SurfaceElevated2
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary
import java.util.Locale

@Composable
fun DebianRootfsCard(
    metadata: DebianImageMetadata,
    progress: ImageDownloadProgress,
    storageSnapshot: StorageSnapshot,
    prootStatus: ProotRuntimeStatus,
    onStartDownload: (url: String, sha256: String) -> Unit,
    onImportArchive: (uri: Uri, displayName: String, sha256: String) -> Unit,
    onSelectRootfsFolder: (treeUri: Uri) -> Unit,
    onReextractRootfs: () -> Unit,
    onRefreshDiagnostics: () -> Unit,
    onPauseDownload: () -> Unit,
    onDeleteRootfs: () -> Unit
) {
    val accent = LocalTerminalTheme.current.accent
    val context = LocalContext.current
    var urlInput by remember(metadata.url) {
        mutableStateOf(metadata.url.ifBlank { DebTermPreferencesRepository.DEFAULT_TRIXIE_URL })
    }
    var shaInput by remember(metadata.expectedSha256) { mutableStateOf(metadata.expectedSha256) }
    var showDiagnostics by remember { mutableStateOf(false) }

    val archivePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            val displayName = queryDisplayName(context, uri)
            onImportArchive(uri, displayName, shaInput)
        }
    }

    val folderPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            runCatching {
                context.contentResolver.takePersistableUriPermission(
                    treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                )
            }
            onSelectRootfsFolder(treeUri)
        }
    }

    val hasCustomFolder = metadata.customRootfsPath.isNotBlank()
    val effectiveStage = progress.stage
    val (statusLabel, statusColor) = when {
        effectiveStage == ImageStage.DOWNLOADING -> "DOWNLOADING" to accent
        effectiveStage == ImageStage.VERIFYING_SHA256 -> "VERIFYING" to StatusWarning
        effectiveStage == ImageStage.PAUSED -> "PAUSED" to StatusWarning
        effectiveStage == ImageStage.ERROR -> "FAILED" to StatusError
        effectiveStage == ImageStage.READY || hasCustomFolder -> "READY" to StatusSuccess
        else -> "NOT SET" to TextMuted
    }

    DebTermSectionCard(
        title = "Debian 13 Rootfs",
        subtitle = "Download or import a trixie arm64 rootfs.tar.xz (SHA-256 verified), or pick an extracted folder.",
        trailing = { StatusPill(text = statusLabel, color = statusColor) }
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MetricMiniTile(
                label = "Target",
                value = metadata.version.substringBefore(" ("),
                modifier = Modifier.weight(1f)
            )
            MetricMiniTile(
                label = if (metadata.compressedSizeBytes > 0L) "Archive Size" else "Free Space",
                value = when {
                    metadata.compressedSizeBytes > 0L -> formatBytes(metadata.compressedSizeBytes)
                    storageSnapshot.freeBytes > 0L -> formatBytes(storageSnapshot.freeBytes)
                    else -> "—"
                },
                valueColor = if (metadata.compressedSizeBytes > 0L) accent else TextPrimary,
                modifier = Modifier.weight(1f)
            )
        }

        val activePath = metadata.customRootfsPath.ifBlank { metadata.storagePath }
        if (activePath.isNotBlank()) {
            MetricMiniTile(
                label = if (hasCustomFolder) "Extracted Rootfs Folder" else "Verified Archive",
                value = activePath,
                valueColor = StatusSuccess,
                modifier = Modifier.fillMaxWidth()
            )
        }
        if (metadata.verifiedSha256.isNotBlank()) {
            MetricMiniTile(
                label = "SHA-256",
                value = metadata.verifiedSha256.take(32) + "…",
                valueColor = StatusSuccess,
                modifier = Modifier.fillMaxWidth()
            )
        }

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
                val leftText = when {
                    effectiveStage == ImageStage.VERIFYING_SHA256 -> "Verifying SHA-256 & extracting…"
                    progress.speedBytesPerSec > 0L -> "${(progress.progress * 100).toInt()}% · ${formatBytes(progress.speedBytesPerSec)}/s"
                    else -> "${(progress.progress * 100).toInt()}%"
                }
                Text(leftText, style = MaterialTheme.typography.labelSmall, color = TextSecondary)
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

        HairlineDivider()

        OutlinedTextField(
            value = urlInput,
            onValueChange = { urlInput = it },
            label = { Text("Debian 13 arm64 rootfs URL", fontSize = 11.sp) },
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
                .testTag("rootfs_url_input")
        )

        OutlinedTextField(
            value = shaInput,
            onValueChange = { shaInput = it },
            label = { Text("Optional SHA-256 checksum", fontSize = 11.sp) },
            placeholder = { Text("Auto-verified via SHA256SUMS when blank", fontSize = 10.sp, color = TextMuted) },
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
                .testTag("rootfs_sha_input")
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
                        onClick = onDeleteRootfs,
                        testTag = "cancel_download_button"
                    )
                }
                ImageStage.PAUSED, ImageStage.ERROR -> {
                    CompactActionButton(
                        label = if (effectiveStage == ImageStage.PAUSED) "Resume" else "Retry",
                        icon = Icons.Outlined.Refresh,
                        filled = true,
                        onClick = { onStartDownload(urlInput, shaInput) },
                        testTag = "retry_download_button"
                    )
                    CompactActionButton(
                        label = "Import .tar.xz",
                        icon = Icons.Outlined.UploadFile,
                        onClick = { archivePickerLauncher.launch(arrayOf("*/*")) },
                        testTag = "import_rootfs_button"
                    )
                    CompactActionButton(
                        label = "Select Folder",
                        icon = Icons.Outlined.FolderOpen,
                        onClick = { folderPickerLauncher.launch(null) },
                        testTag = "select_rootfs_folder_button"
                    )
                }
                else -> {
                    CompactActionButton(
                        label = if (effectiveStage == ImageStage.READY) "Re-download" else "Download",
                        icon = Icons.Outlined.Download,
                        filled = effectiveStage != ImageStage.READY && !hasCustomFolder,
                        onClick = { onStartDownload(urlInput, shaInput) },
                        testTag = "start_download_button"
                    )
                    CompactActionButton(
                        label = "Import .tar.xz",
                        icon = Icons.Outlined.UploadFile,
                        onClick = { archivePickerLauncher.launch(arrayOf("*/*")) },
                        testTag = "import_rootfs_button"
                    )
                    CompactActionButton(
                        label = "Select Folder",
                        icon = Icons.Outlined.FolderOpen,
                        onClick = { folderPickerLauncher.launch(null) },
                        testTag = "select_rootfs_folder_button"
                    )
                    if (effectiveStage == ImageStage.READY || hasCustomFolder) {
                        if (metadata.storagePath.isNotBlank()) {
                            CompactActionButton(
                                label = "Re-extract",
                                icon = Icons.Outlined.Unarchive,
                                filled = !prootStatus.isFullRootfsPresent,
                                onClick = onReextractRootfs,
                                testTag = "reextract_rootfs_button"
                            )
                        }
                        CompactActionButton(
                            label = "Check Rootfs",
                            icon = Icons.Outlined.BugReport,
                            onClick = {
                                onRefreshDiagnostics()
                                showDiagnostics = true
                            },
                            testTag = "check_rootfs_button"
                        )
                        CompactActionButton(
                            label = "Remove",
                            icon = Icons.Outlined.DeleteOutline,
                            destructive = true,
                            onClick = onDeleteRootfs,
                            testTag = "delete_rootfs_button"
                        )
                    }
                }
            }
        }

        if (showDiagnostics || (effectiveStage == ImageStage.READY && !prootStatus.isFullRootfsPresent)) {
            Text(
                text = prootStatus.diagnosticReport,
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.sp
                ),
                color = if (prootStatus.isFullRootfsPresent) TextSecondary else StatusWarning,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(7.dp))
                    .background(SurfaceElevated2)
                    .border(1.dp, HairlineBorder, RoundedCornerShape(7.dp))
                    .padding(10.dp)
                    .testTag("rootfs_diagnostics_text")
            )
        }
    }
}

private fun queryDisplayName(context: android.content.Context, uri: Uri): String {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else null
        }
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: uri.lastPathSegment ?: "debian-trixie-arm64-rootfs.tar.xz"
}

private fun formatBytes(bytes: Long): String = when {
    bytes >= 1_073_741_824 -> String.format(Locale.US, "%.2f GB", bytes / 1_073_741_824.0)
    bytes >= 1_048_576 -> String.format(Locale.US, "%.1f MB", bytes / 1_048_576.0)
    bytes >= 1024 -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
    else -> "$bytes B"
}
