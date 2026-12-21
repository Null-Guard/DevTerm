package com.example.ui.files

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AudioFile
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.BridgedFolder
import com.example.ui.components.CompactActionButton
import com.example.ui.components.DebTermSectionCard
import com.example.ui.components.HairlineDivider
import com.example.ui.components.SectionEyebrow
import com.example.ui.components.StatusPill
import com.example.ui.components.SubScreenHeader
import com.example.ui.theme.HairlineBorder
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTerminalTheme
import com.example.ui.theme.ObsidianBg
import com.example.ui.theme.StatusSuccess
import com.example.ui.theme.StatusWarning
import com.example.ui.theme.SurfaceElevated2
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary
import com.example.ui.theme.TextSecondary

@Composable
fun FileBridgeScreen(
    folders: List<BridgedFolder>,
    folderItemCounts: Map<String, Int>,
    onAttachFolderUri: (folderName: String, treeUri: String, displayPath: String) -> Unit,
    onToggleFolder: (folderName: String, enabled: Boolean) -> Unit,
    onRemoveFolder: (folderName: String) -> Unit,
    onBackClick: () -> Unit
) {
    val context = LocalContext.current
    val accent = LocalTerminalTheme.current.accent
    var pendingFolderName by remember { mutableStateOf<String?>(null) }

    val openTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        val folderName = pendingFolderName
        pendingFolderName = null
        if (uri != null && folderName != null) {
            val takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, takeFlags)
            }
            val displayPath = extractReadablePath(uri, folderName)
            onAttachFolderUri(folderName, uri.toString(), displayPath)
        }
    }

    val connectedCount = folders.count { it.isEnabled && it.hasPersistedPermission }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
    ) {
        SubScreenHeader(
            title = "Android File Bridge",
            subtitle = "Safe Storage Access Framework mounts into /mnt/android/",
            onMenuClick = onBackClick,
            trailing = {
                StatusPill(
                    text = "$connectedCount / ${folders.size} MOUNTED",
                    color = if (connectedCount > 0) StatusSuccess else TextMuted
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
                // Mapping info strip
                DebTermSectionCard(
                    title = "Scoped Folder Mapping",
                    subtitle = "No root or broad storage permissions needed. Grant access once per folder via Android's document picker."
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(7.dp))
                            .background(SurfaceElevated2)
                            .border(1.dp, HairlineBorder, RoundedCornerShape(7.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Link,
                            contentDescription = null,
                            tint = accent,
                            modifier = Modifier.size(14.dp)
                        )
                        Text(
                            text = "~/<Folder>  ⇄  ~/android/<Folder>  ⇄  /mnt/android/<Folder>",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = 10.5.sp
                            ),
                            color = TextPrimary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                SectionEyebrow("Bridged Folders")

                folders.forEach { folder ->
                    FolderBridgeCard(
                        folder = folder,
                        itemCount = folderItemCounts[folder.folderName],
                        icon = folderIcon(folder.folderName),
                        onToggle = { enabled ->
                            if (enabled && !folder.hasPersistedPermission) {
                                pendingFolderName = folder.folderName
                                openTreeLauncher.launch(null)
                            } else {
                                onToggleFolder(folder.folderName, enabled)
                            }
                        },
                        onGrantAccess = {
                            pendingFolderName = folder.folderName
                            openTreeLauncher.launch(null)
                        },
                        onRemove = {
                            folder.treeUri?.let { raw ->
                                runCatching {
                                    val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                                    context.contentResolver.releasePersistableUriPermission(Uri.parse(raw), flags)
                                }
                            }
                            onRemoveFolder(folder.folderName)
                        }
                    )
                }

                Spacer(Modifier.size(6.dp))
                Text(
                    text = "Tip: Connected folders appear directly in `ls` inside `~` — run `cd Downloads` (or `cd ~/android/Downloads`).",
                    style = MaterialTheme.typography.bodySmall.copy(
                        fontFamily = JetBrainsMonoFamily,
                        fontSize = 10.sp
                    ),
                    color = TextMuted
                )
            }
        }
    }
}

@Composable
private fun FolderBridgeCard(
    folder: BridgedFolder,
    itemCount: Int?,
    icon: ImageVector,
    onToggle: (Boolean) -> Unit,
    onGrantAccess: () -> Unit,
    onRemove: () -> Unit
) {
    val accent = LocalTerminalTheme.current.accent
    val statusColor = when {
        folder.hasPersistedPermission && folder.isEnabled -> StatusSuccess
        folder.hasPersistedPermission -> StatusWarning
        else -> TextMuted
    }
    val statusLabel = when {
        folder.hasPersistedPermission && folder.isEnabled -> "R/W GRANTED"
        folder.hasPersistedPermission -> "PAUSED"
        else -> "NEEDS ACCESS"
    }

    DebTermSectionCard {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(RoundedCornerShape(8.dp))
                    .background(if (folder.isEnabled) accent.copy(alpha = 0.14f) else SurfaceElevated2)
                    .border(
                        1.dp,
                        if (folder.isEnabled) accent.copy(alpha = 0.4f) else HairlineBorder,
                        RoundedCornerShape(8.dp)
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = folder.folderName,
                    tint = if (folder.isEnabled) accent else TextSecondary,
                    modifier = Modifier.size(17.dp)
                )
            }

            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = folder.folderName,
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold
                        ),
                        color = TextPrimary
                    )
                    StatusPill(text = statusLabel, color = statusColor)
                }
                val detailSubtitle = if (folder.hasPersistedPermission && itemCount != null && itemCount >= 0) {
                    "${folder.androidDisplayPath} · $itemCount items"
                } else {
                    folder.androidDisplayPath
                }
                Text(
                    text = detailSubtitle,
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 10.5.sp),
                    color = TextMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Switch(
                checked = folder.isEnabled,
                onCheckedChange = onToggle,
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

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(7.dp))
                .background(SurfaceElevated2)
                .border(1.dp, HairlineBorder, RoundedCornerShape(7.dp))
                .padding(horizontal = 10.dp, vertical = 7.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = "mount:   ${folder.linuxPath}",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.sp
                ),
                color = TextSecondary
            )
            Text(
                text = "symlink: ${folder.symlinkPath}",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.sp
                ),
                color = accent.copy(alpha = 0.85f)
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CompactActionButton(
                label = if (folder.hasPersistedPermission) "Reconnect" else "Grant Access",
                icon = Icons.Outlined.FolderOpen,
                filled = !folder.hasPersistedPermission,
                onClick = onGrantAccess,
                testTag = "grant_folder_${folder.folderName.lowercase()}"
            )
            if (folder.hasPersistedPermission || folder.treeUri != null) {
                CompactActionButton(
                    label = "Remove",
                    icon = Icons.Outlined.DeleteOutline,
                    destructive = true,
                    onClick = onRemove,
                    testTag = "remove_folder_${folder.folderName.lowercase()}"
                )
            }
        }
    }
}

private fun folderIcon(name: String): ImageVector = when (name) {
    "Downloads" -> Icons.Outlined.Download
    "Documents" -> Icons.Outlined.Description
    "Pictures" -> Icons.Outlined.Image
    "Music" -> Icons.Outlined.AudioFile
    else -> Icons.Outlined.FolderOpen
}

private fun extractReadablePath(uri: Uri, fallbackName: String): String = runCatching {
    val docId = DocumentsContract.getTreeDocumentId(uri)
    val clean = docId.substringAfter(':', fallbackName).trim('/')
    if (clean.isBlank()) "Internal storage/$fallbackName" else "Internal storage/$clean"
}.getOrDefault("Internal storage/$fallbackName")
