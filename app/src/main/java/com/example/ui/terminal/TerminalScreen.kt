package com.example.ui.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.Menu
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.KeyboardArrowLeft
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.CursorStyle
import com.example.ui.TerminalSessionUi
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalTerminalTheme
import com.example.ui.theme.SurfaceElevated2
import com.example.ui.theme.TextMuted
import com.example.ui.theme.TextPrimary

private val EXTRA_KEYS = listOf(
    "Esc", "Ctrl", "Alt", "Tab",
    "↑", "↓", "←", "→",
    "Home", "End",
    "|", "/", "-", "~",
    "Copy", "Paste"
)

@Composable
fun TerminalScreen(
    sessions: List<TerminalSessionUi>,
    activeTabId: String,
    currentInput: TextFieldValue,
    fontSizeSp: Float,
    cursorStyle: CursorStyle,
    showExtraKeys: Boolean,
    ctrlArmed: Boolean,
    altArmed: Boolean,
    isUiActive: Boolean,
    isServiceRunning: Boolean,
    showOnboardingBanner: Boolean,
    onOpenDrawer: () -> Unit,
    onOpenSettingsSheet: () -> Unit,
    onOpenOnboarding: () -> Unit,
    onSelectTab: (String) -> Unit,
    onCreateTab: () -> Unit,
    onRenameTab: (String, String) -> Unit,
    onCloseTab: (String) -> Unit,
    onInputChange: (TextFieldValue) -> Unit,
    onSubmitInput: () -> Unit,
    onExtraKey: (String) -> Unit,
    onPasteText: (String) -> Unit,
    onFontSizeChange: (Float) -> Unit
) {
    val termTheme = LocalTerminalTheme.current
    val context = LocalContext.current
    val keyboardController = LocalSoftwareKeyboardController.current
    val activeSession = sessions.firstOrNull { it.id == activeTabId } ?: sessions.firstOrNull()
    val isRunningJob = activeSession?.hasRunningJob == true
    val isRoot = activeSession?.isRoot == true
    val scrollState = rememberScrollState()
    val focusRequester = remember { FocusRequester() }
    var renameTarget by remember { mutableStateOf<TerminalSessionUi?>(null) }
    var wasRunningJob by remember { mutableStateOf(false) }

    val activateTerminalInput: () -> Unit = {
        runCatching { focusRequester.requestFocus() }
        keyboardController?.show()
    }

    val snapshot = activeSession?.screenSnapshot ?: remember { TerminalScreenSnapshot() }
    LaunchedEffect(snapshot.version, activeTabId, isUiActive, isRunningJob) {
        if (isUiActive) {
            scrollState.scrollTo(scrollState.maxValue)
        }
    }

    // Restore focus cleanly after a running command finishes or is interrupted
    LaunchedEffect(isRunningJob) {
        if (wasRunningJob && !isRunningJob && isUiActive) {
            runCatching { focusRequester.requestFocus() }
        }
        wasRunningJob = isRunningJob
    }

    val parsedOutput = remember(snapshot, termTheme, isUiActive) {
        AnsiTextParser.renderSnapshot(snapshot, termTheme)
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(termTheme.background)
    ) {
        // Minimal multi-tab session bar at the top
        TerminalTopTabBar(
            sessions = sessions,
            activeTabId = activeTabId,
            isServiceRunning = isServiceRunning,
            onOpenDrawer = onOpenDrawer,
            onOpenSettingsSheet = onOpenSettingsSheet,
            onSelectTab = onSelectTab,
            onCreateTab = onCreateTab,
            onRequestRename = { renameTarget = it },
            onCloseTab = onCloseTab
        )

        // Subtle onboarding reminder strip if checklist hasn't been completed/dismissed
        AnimatedVisibility(visible = showOnboardingBanner) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(termTheme.surfaceBar)
                    .border(width = 0.5.dp, color = termTheme.border)
                    .clickable(onClick = onOpenOnboarding)
                    .padding(horizontal = 12.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(termTheme.accent)
                    )
                    Text(
                        text = "Enable background & battery setup",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.5.sp),
                        color = termTheme.foreground.copy(alpha = 0.85f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Spacer(Modifier.width(8.dp))
                Text(
                    text = "Setup →",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = termTheme.accent
                )
            }
        }

        // Full-screen terminal viewport with pinch-to-zoom font scaling
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .pointerInput(fontSizeSp) {
                    detectTransformGestures { _, _, zoom, _ ->
                        if (kotlin.math.abs(zoom - 1f) > 0.02f) {
                            onFontSizeChange((fontSizeSp * zoom).coerceIn(9f, 22f))
                        }
                    }
                }
                .clickable(
                    interactionSource = null,
                    indication = null,
                    onClick = activateTerminalInput
                )
        ) {
            val inlinePromptActive = isRunningJob && !snapshot.endsWithNewline && parsedOutput.isNotEmpty()
            val lastNewlineIdx = if (inlinePromptActive) parsedOutput.text.lastIndexOf('\n') else -1
            val tailLen = if (inlinePromptActive) parsedOutput.length - (lastNewlineIdx + 1) else 0
            val showTailInline = inlinePromptActive && tailLen in 1..80

            val historyText = when {
                !showTailInline -> parsedOutput
                lastNewlineIdx > 0 -> parsedOutput.subSequence(0, lastNewlineIdx)
                else -> null
            }
            val inlineTailText = when {
                !showTailInline -> null
                lastNewlineIdx >= 0 -> parsedOutput.subSequence(lastNewlineIdx + 1, parsedOutput.length)
                else -> parsedOutput
            }

            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .verticalScroll(scrollState)
                    .clickable(
                        interactionSource = null,
                        indication = null,
                        onClick = activateTerminalInput
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                if (historyText != null && historyText.isNotEmpty()) {
                    Text(
                        text = historyText,
                        style = TextStyle(
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = fontSizeSp.sp,
                            lineHeight = (fontSizeSp * 1.42f).sp,
                            color = termTheme.foreground
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("terminal_output_text")
                    )
                }

                // Keep interactive input & blinking cursor active both when idle and while commands run;
                // hide ONLY the debian@local:~$ prompt prefix during running commands (Termux style).
                val lineHeightSp = (fontSizeSp * 1.42f).sp
                var textLayoutResult by remember { mutableStateOf<TextLayoutResult?>(null) }
                val cursorAlpha = if (isUiActive) {
                    val transition = rememberInfiniteTransition(label = "cursor_blink")
                    val a by transition.animateFloat(
                        initialValue = 1f,
                        targetValue = 0.12f,
                        animationSpec = infiniteRepeatable(
                            animation = tween(durationMillis = 560),
                            repeatMode = RepeatMode.Reverse
                        ),
                        label = "cursor_alpha"
                    )
                    a
                } else {
                    0f
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = if (showTailInline) 0.dp else 2.dp, bottom = 12.dp),
                    verticalAlignment = Alignment.Top
                ) {
                    if (!isRunningJob) {
                        Text(
                            text = if (isRoot) "root@local" else "debian@local",
                            style = TextStyle(
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = fontSizeSp.sp,
                                lineHeight = lineHeightSp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isRoot) termTheme.ansiRed else termTheme.ansiGreen
                            )
                        )
                        Text(
                            text = ":",
                            style = TextStyle(
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = fontSizeSp.sp,
                                lineHeight = lineHeightSp,
                                color = termTheme.muted
                            )
                        )
                        Text(
                            text = activeSession?.cwd ?: "~",
                            style = TextStyle(
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = fontSizeSp.sp,
                                lineHeight = lineHeightSp,
                                color = termTheme.ansiBlue
                            )
                        )
                        Text(
                            text = if (isRoot) "# " else "$ ",
                            style = TextStyle(
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = fontSizeSp.sp,
                                lineHeight = lineHeightSp,
                                color = termTheme.foreground
                            )
                        )
                    } else if (inlineTailText != null && inlineTailText.isNotEmpty()) {
                        Text(
                            text = inlineTailText,
                            style = TextStyle(
                                fontFamily = JetBrainsMonoFamily,
                                fontSize = fontSizeSp.sp,
                                lineHeight = lineHeightSp,
                                color = termTheme.foreground
                            )
                        )
                    }

                    if (ctrlArmed || altArmed) {
                        Row(
                            modifier = Modifier
                                .padding(end = 5.dp, top = 1.dp)
                                .clip(RoundedCornerShape(4.dp))
                                .background(termTheme.accent.copy(alpha = 0.2f))
                                .border(1.dp, termTheme.accent.copy(alpha = 0.6f), RoundedCornerShape(4.dp))
                                .padding(horizontal = 4.dp, vertical = 1.dp),
                            horizontalArrangement = Arrangement.spacedBy(3.dp)
                        ) {
                            if (ctrlArmed) {
                                Text(
                                    text = "^C",
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 9.5.sp,
                                    color = termTheme.accent
                                )
                            }
                            if (altArmed) {
                                Text(
                                    text = "M",
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 9.5.sp,
                                    color = termTheme.accent
                                )
                            }
                        }
                    }

                    BasicTextField(
                        value = currentInput,
                        onValueChange = { newValue ->
                            if (newValue.text.contains('\n')) {
                                onInputChange(newValue.copy(text = newValue.text.replace("\n", "")))
                                onSubmitInput()
                            } else {
                                onInputChange(newValue)
                            }
                        },
                        onTextLayout = { textLayoutResult = it },
                        singleLine = false,
                        maxLines = 4,
                        textStyle = TextStyle(
                            fontFamily = JetBrainsMonoFamily,
                            fontSize = fontSizeSp.sp,
                            lineHeight = lineHeightSp,
                            color = termTheme.foreground
                        ),
                        cursorBrush = SolidColor(Color.Transparent),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.None,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Ascii,
                            imeAction = ImeAction.Send
                        ),
                        keyboardActions = KeyboardActions(
                            onSend = { onSubmitInput() },
                            onDone = { onSubmitInput() }
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .focusRequester(focusRequester)
                            .onPreviewKeyEvent { event ->
                                if (event.type == KeyEventType.KeyDown) {
                                    when (event.key) {
                                        Key.DirectionUp -> {
                                            onExtraKey("↑")
                                            true
                                        }
                                        Key.DirectionDown -> {
                                            onExtraKey("↓")
                                            true
                                        }
                                        else -> false
                                    }
                                } else {
                                    false
                                }
                            }
                            .testTag("terminal_input_field"),
                        decorationBox = { innerTextField ->
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .drawWithContent {
                                        drawContent()
                                        if (isUiActive && cursorAlpha > 0.01f) {
                                            val offset = currentInput.selection.end
                                                .coerceIn(0, currentInput.text.length)
                                            val layout = textLayoutResult
                                            val fallbackH = (fontSizeSp * 1.25f).sp.toPx()
                                            val rect = if (layout != null && currentInput.text.isNotEmpty() && layout.layoutInput.text.isNotEmpty()) {
                                                val safeOffset = offset.coerceIn(0, layout.layoutInput.text.length)
                                                layout.getCursorRect(safeOffset)
                                            } else {
                                                val h = layout?.size?.height?.toFloat()
                                                    ?.takeIf { it > 0f } ?: fallbackH
                                                Rect(0f, 0f, 0f, h)
                                            }
                                            val charW = (fontSizeSp * 0.60f).sp.toPx()
                                            val drawH = (rect.bottom - rect.top).coerceAtLeast((fontSizeSp * 1.15f).sp.toPx())
                                            val topY = rect.top + ((rect.bottom - rect.top - drawH) / 2f).coerceAtLeast(0f)
                                            when (cursorStyle) {
                                                CursorStyle.BLOCK -> drawRect(
                                                    color = termTheme.cursor.copy(alpha = cursorAlpha * 0.85f),
                                                    topLeft = Offset(rect.left, topY),
                                                    size = Size(charW, drawH)
                                                )
                                                CursorStyle.UNDERLINE -> drawRect(
                                                    color = termTheme.cursor.copy(alpha = cursorAlpha),
                                                    topLeft = Offset(rect.left, rect.bottom - 2.dp.toPx()),
                                                    size = Size(charW, 2.dp.toPx())
                                                )
                                                CursorStyle.BAR -> drawRect(
                                                    color = termTheme.cursor.copy(alpha = cursorAlpha),
                                                    topLeft = Offset(rect.left, topY),
                                                    size = Size(2.dp.toPx(), drawH)
                                                )
                                            }
                                        }
                                    },
                                contentAlignment = Alignment.TopStart
                            ) {
                                innerTextField()
                            }
                        }
                    )
                }
            }
        }

        // Sticky Extra-Keys Toolbar pinned above the software keyboard
        if (showExtraKeys) {
            ExtraKeysToolbar(
                ctrlArmed = ctrlArmed,
                altArmed = altArmed,
                onKeyPress = { key ->
                    when (key) {
                        "Copy" -> {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("DebTerm output", snapshot.toPlainText()))
                        }
                        "Paste" -> {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            val pasted = cm.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
                            if (pasted.isNotEmpty()) onPasteText(pasted)
                        }
                        else -> onExtraKey(key)
                    }
                }
            )
        }
    }

    renameTarget?.let { session ->
        RenameTabDialog(
            initialName = session.title,
            onDismiss = { renameTarget = null },
            onConfirm = { newName ->
                onRenameTab(session.id, newName)
                renameTarget = null
            }
        )
    }
}

@Composable
private fun TerminalTopTabBar(
    sessions: List<TerminalSessionUi>,
    activeTabId: String,
    isServiceRunning: Boolean,
    onOpenDrawer: () -> Unit,
    onOpenSettingsSheet: () -> Unit,
    onSelectTab: (String) -> Unit,
    onCreateTab: () -> Unit,
    onRequestRename: (TerminalSessionUi) -> Unit,
    onCloseTab: (String) -> Unit
) {
    val termTheme = LocalTerminalTheme.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(termTheme.surfaceBar)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .padding(horizontal = 2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onOpenDrawer,
                modifier = Modifier.testTag("terminal_drawer_button")
            ) {
                Box(contentAlignment = Alignment.TopEnd) {
                    Icon(
                        imageVector = Icons.Outlined.Menu,
                        contentDescription = "Open navigation menu",
                        tint = termTheme.foreground.copy(alpha = 0.85f),
                        modifier = Modifier.size(19.dp)
                    )
                    if (isServiceRunning) {
                        Box(
                            modifier = Modifier
                                .size(6.dp)
                                .clip(CircleShape)
                                .background(termTheme.accent)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                sessions.forEach { session ->
                    key(session.id) {
                        TerminalTabChip(
                            session = session,
                            isActive = session.id == activeTabId,
                            canClose = sessions.size > 1,
                            onSelect = { onSelectTab(session.id) },
                            onRename = { onRequestRename(session) },
                            onClose = { onCloseTab(session.id) }
                        )
                    }
                }

                IconButton(
                    onClick = onCreateTab,
                    modifier = Modifier.testTag("new_tab_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Add,
                        contentDescription = "New terminal tab",
                        tint = termTheme.muted,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            IconButton(
                onClick = onOpenSettingsSheet,
                modifier = Modifier.testTag("terminal_quick_settings_button")
            ) {
                Icon(
                    imageVector = Icons.Outlined.Tune,
                    contentDescription = "Quick terminal settings",
                    tint = termTheme.foreground.copy(alpha = 0.8f),
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(termTheme.border)
        )
    }
}

@Composable
private fun TerminalTabChip(
    session: TerminalSessionUi,
    isActive: Boolean,
    canClose: Boolean,
    onSelect: () -> Unit,
    onRename: () -> Unit,
    onClose: () -> Unit
) {
    val termTheme = LocalTerminalTheme.current
    var menuExpanded by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clickable {
                if (isActive) menuExpanded = true else onSelect()
            }
            .testTag("tab_chip_${session.id}"),
        contentAlignment = Alignment.Center
    ) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(7.dp))
                .background(if (isActive) termTheme.background else Color.Transparent)
                .border(
                    width = 1.dp,
                    color = if (isActive) termTheme.border else Color.Transparent,
                    shape = RoundedCornerShape(7.dp)
                )
                .padding(horizontal = 9.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            if (session.hasRunningJob) {
                Box(
                    modifier = Modifier
                        .size(5.dp)
                        .clip(CircleShape)
                        .background(termTheme.accent)
                )
            }
            Text(
                text = session.title,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = JetBrainsMonoFamily,
                    fontSize = 10.5.sp,
                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal
                ),
                color = if (isActive) termTheme.foreground else termTheme.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            if (isActive) {
                Box(
                    modifier = Modifier
                        .width(4.dp)
                        .height(4.dp)
                        .clip(CircleShape)
                        .background(termTheme.accent.copy(alpha = 0.7f))
                )
            }
        }

        DropdownMenu(
            expanded = menuExpanded,
            onDismissRequest = { menuExpanded = false },
            containerColor = SurfaceElevated2
        ) {
            DropdownMenuItem(
                text = { Text("Rename tab", fontSize = 12.sp, color = TextPrimary) },
                leadingIcon = {
                    Icon(Icons.Outlined.Edit, contentDescription = null, modifier = Modifier.size(16.dp), tint = TextPrimary)
                },
                onClick = {
                    menuExpanded = false
                    onRename()
                }
            )
            if (canClose) {
                DropdownMenuItem(
                    text = { Text("Close tab", fontSize = 12.sp, color = Color(0xFFF87171)) },
                    leadingIcon = {
                        Icon(Icons.Outlined.Close, contentDescription = null, modifier = Modifier.size(16.dp), tint = Color(0xFFF87171))
                    },
                    onClick = {
                        menuExpanded = false
                        onClose()
                    }
                )
            }
        }
    }
}

@Composable
private fun ExtraKeysToolbar(
    ctrlArmed: Boolean,
    altArmed: Boolean,
    onKeyPress: (String) -> Unit
) {
    val termTheme = LocalTerminalTheme.current

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(termTheme.surfaceBar)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(1.dp)
                .background(termTheme.border)
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 2.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            EXTRA_KEYS.forEach { key ->
                val isStickyActive = (key == "Ctrl" && ctrlArmed) || (key == "Alt" && altArmed)
                val bg = if (isStickyActive) termTheme.accent.copy(alpha = 0.22f) else termTheme.background
                val border = if (isStickyActive) termTheme.accent else termTheme.border
                val fg = if (isStickyActive) termTheme.accent else termTheme.foreground.copy(alpha = 0.9f)

                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clickable { onKeyPress(key) }
                        .testTag("extra_key_${key.lowercase()}"),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        shape = RoundedCornerShape(6.dp),
                        color = bg,
                        border = BorderStroke(1.dp, border)
                    ) {
                        val arrowIcon = when (key) {
                            "↑" -> Icons.Rounded.KeyboardArrowUp
                            "↓" -> Icons.Rounded.KeyboardArrowDown
                            "←" -> Icons.Rounded.KeyboardArrowLeft
                            "→" -> Icons.Rounded.KeyboardArrowRight
                            else -> null
                        }
                        if (arrowIcon != null) {
                            Box(
                                modifier = Modifier.padding(PaddingValues(horizontal = 8.dp, vertical = 5.dp)),
                                contentAlignment = Alignment.Center
                            ) {
                                Icon(
                                    imageVector = arrowIcon,
                                    contentDescription = when (key) {
                                        "↑" -> "History up"
                                        "↓" -> "History down"
                                        "←" -> "Cursor left"
                                        else -> "Cursor right"
                                    },
                                    tint = fg,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        } else {
                            Text(
                                text = key,
                                style = TextStyle(
                                    fontFamily = JetBrainsMonoFamily,
                                    fontSize = 10.5.sp,
                                    fontWeight = if (isStickyActive) FontWeight.SemiBold else FontWeight.Normal,
                                    color = fg
                                ),
                                maxLines = 1,
                                modifier = Modifier.padding(PaddingValues(horizontal = 9.dp, vertical = 6.dp))
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RenameTabDialog(
    initialName: String,
    onDismiss: () -> Unit,
    onConfirm: (String) -> Unit
) {
    var text by remember { mutableStateOf(initialName) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = SurfaceElevated2,
        title = {
            Text(
                "Rename session",
                style = MaterialTheme.typography.titleMedium,
                color = TextPrimary
            )
        },
        text = {
            OutlinedTextField(
                value = text,
                onValueChange = { text = it.take(20) },
                singleLine = true,
                label = { Text("Tab name", fontSize = 11.sp) },
                textStyle = TextStyle(fontFamily = JetBrainsMonoFamily, fontSize = 13.sp, color = TextPrimary),
                modifier = Modifier.fillMaxWidth()
            )
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(text) }) {
                Text("Save", color = LocalTerminalTheme.current.accent, fontSize = 12.sp)
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel", color = TextMuted, fontSize = 12.sp)
            }
        }
    )
}
