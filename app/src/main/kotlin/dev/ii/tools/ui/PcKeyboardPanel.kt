package dev.ii.tools.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ii.tools.R
import dev.ii.tools.input.PcKeySink
import dev.ii.tools.input.PcKeyboardPrefs
import dev.ii.tools.input.PcModifierState
import dev.ii.tools.input.PcShortcut
import dev.ii.tools.screen.ScreenWindow
import dev.ii.tools.ui.theme.Expressive
import java.util.UUID

/**
 * Shared bottom keyboard panel for Mirror, Extend, and Touchpad.
 *
 * Switches visibly between **Text** (the phone's IME, accents, and dictation) and **PC**
 * (a dedicated Compose layout with one-shot & held modifiers, Esc/Tab/arrows/F1–F12, and
 * up to four user-pinned shortcuts per PC).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class, ExperimentalFoundationApi::class)
@Composable
internal fun PcKeyboardPanel(
    sink: PcKeySink,
    pcId: String?,
    /** Any change in this key (connection, output, lock, focus) clears active modifiers. */
    clearKey: Any?,
    onClose: () -> Unit,
    onActivity: () -> Unit = {},
    windows: List<ScreenWindow> = emptyList(),
    onFocusWindow: (String) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val focusManager = LocalFocusManager.current
    val ime = LocalSoftwareKeyboardController.current
    val focus = remember { FocusRequester() }

    val savedMode by PcKeyboardPrefs.mode(ctx).collectAsStateWithLifecycle()
    val allShortcuts by PcKeyboardPrefs.shortcuts(ctx).collectAsStateWithLifecycle()
    val mode = savedMode ?: PcKeyboardPrefs.MODE_PC
    val shortcuts = if (pcId != null) allShortcuts[pcId].orEmpty() else emptyList()

    val modState = remember { PcModifierState() }
    var modVersion by remember { mutableIntStateOf(0) }
    var fnActive by remember { mutableStateOf(false) }
    var showAddShortcut by remember { mutableStateOf(false) }

    fun syncMods() {
        modVersion += 1
    }

    fun clearMods() {
        modState.clearAll()
        syncMods()
    }

    // Clear modifiers on PC change, mode change, disconnect, output change, or close.
    LaunchedEffect(pcId, mode, clearKey) {
        clearMods()
    }
    DisposableEffect(Unit) {
        onDispose {
            modState.clearAll()
            ime?.hide()
        }
    }

    // Show native IME only in Text mode; dismiss it immediately in PC mode.
    LaunchedEffect(mode) {
        if (mode == PcKeyboardPrefs.MODE_TEXT) {
            focus.requestFocus()
            ime?.show()
        } else {
            ime?.hide()
            focusManager.clearFocus()
        }
    }

    fun fireKey(key: String) {
        onActivity()
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        val mods = modState.consumeForKey()
        syncMods()
        sink.sendKey(key, mods)
    }

    fun fireShortcut(s: PcShortcut) {
        onActivity()
        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
        clearMods()
        sink.sendKey(s.key, s.mods)
    }

    // Read modVersion so Compose recomposes keys when modifier sets change.
    @Suppress("UNUSED_VARIABLE")
    val tick = modVersion
    val armedMods = modState.armed
    val heldMods = modState.held
    val effectiveMods = modState.effective

    Surface(
        color = cs.surfaceContainerHigh,
        contentColor = cs.onSurface,
        modifier = modifier
            .fillMaxWidth()
            .then(if (mode == PcKeyboardPrefs.MODE_TEXT) Modifier.imePadding() else Modifier.navigationBarsPadding()),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // ── Header: Text | PC switch, pinned shortcuts, close ──────────
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
                    ToggleButton(
                        checked = mode == PcKeyboardPrefs.MODE_TEXT,
                        onCheckedChange = {
                            haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                            PcKeyboardPrefs.setMode(ctx, PcKeyboardPrefs.MODE_TEXT)
                        },
                        shapes = ButtonGroupDefaults.connectedLeadingButtonShapes(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(32.dp).semantics { role = Role.RadioButton },
                    ) { Text(stringResource(R.string.kbd_mode_text), style = Expressive.title(12.sp), maxLines = 1) }
                    ToggleButton(
                        checked = mode == PcKeyboardPrefs.MODE_PC,
                        onCheckedChange = {
                            haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                            PcKeyboardPrefs.setMode(ctx, PcKeyboardPrefs.MODE_PC)
                        },
                        shapes = ButtonGroupDefaults.connectedTrailingButtonShapes(),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        modifier = Modifier.height(32.dp).semantics { role = Role.RadioButton },
                    ) { Text(stringResource(R.string.kbd_mode_pc), style = Expressive.title(12.sp), maxLines = 1) }
                }

                // Scrollable toolbar: basic presets, pinned shortcuts, and open PC apps.
                Row(
                    Modifier
                        .weight(1f)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Built-in basic command presets (Copy, Paste, Undo, Redo, Select All).
                    QuickPresetIcon(R.drawable.rounded_content_copy, stringResource(R.string.kbd_preset_copy)) {
                        fireShortcut(PcShortcut("copy", "", "c", listOf("ctrl")))
                    }
                    QuickPresetIcon(R.drawable.rounded_content_paste, stringResource(R.string.kbd_preset_paste)) {
                        fireShortcut(PcShortcut("paste", "", "v", listOf("ctrl")))
                    }
                    QuickPresetIcon(R.drawable.rounded_undo, stringResource(R.string.kbd_preset_undo)) {
                        fireShortcut(PcShortcut("undo", "", "z", listOf("ctrl")))
                    }
                    QuickPresetIcon(R.drawable.rounded_redo, stringResource(R.string.kbd_preset_redo)) {
                        fireShortcut(PcShortcut("redo", "", "z", listOf("ctrl", "shift")))
                    }
                    Surface(
                        onClick = { fireShortcut(PcShortcut("all", "", "a", listOf("ctrl"))) },
                        shape = CircleShape,
                        color = cs.surfaceContainerHighest,
                        contentColor = cs.onSurface,
                        modifier = Modifier.height(30.dp),
                    ) {
                        Box(Modifier.padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
                            Text(stringResource(R.string.kbd_preset_all), style = Expressive.title(11.sp), maxLines = 1)
                        }
                    }

                    // Open PC programs: icon-only chips; one tap switches focus to that window.
                    if (windows.isNotEmpty()) {
                        windows.forEach { win ->
                            val iconName = win.icon.ifBlank { win.cls.lowercase() }
                            val bmp = appIconBitmap(iconName)
                            Surface(
                                onClick = {
                                    haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                    onFocusWindow(win.addr)
                                },
                                shape = CircleShape,
                                color = if (win.active) cs.primaryContainer else cs.surfaceContainer,
                                contentColor = if (win.active) cs.onPrimaryContainer else cs.onSurface,
                                modifier = Modifier.size(30.dp),
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    if (bmp != null) {
                                        Image(
                                            bitmap = bmp,
                                            contentDescription = win.shortLabel(),
                                            modifier = Modifier.size(20.dp),
                                        )
                                    } else {
                                        Text(
                                            win.shortLabel().take(1),
                                            style = Expressive.title(12.sp),
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Pinned per-PC custom shortcuts (up to 4).
                    shortcuts.forEach { s ->
                        Surface(
                            shape = CircleShape,
                            color = cs.secondaryContainer,
                            contentColor = cs.onSecondaryContainer,
                            modifier = Modifier
                                .height(30.dp)
                                .clip(CircleShape)
                                .combinedClickable(
                                    onClick = { fireShortcut(s) },
                                    onLongClick = {
                                        if (pcId != null) {
                                            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
                                            PcKeyboardPrefs.removeShortcut(ctx, pcId, s.id)
                                        }
                                    },
                                ),
                        ) {
                            Box(Modifier.padding(horizontal = 10.dp), contentAlignment = Alignment.Center) {
                                Text(s.displayLabel(), style = Expressive.title(11.sp), maxLines = 1)
                            }
                        }
                    }
                    if (pcId != null && shortcuts.size < PcKeyboardPrefs.MAX_SHORTCUTS) {
                        Surface(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                showAddShortcut = true
                            },
                            shape = CircleShape,
                            color = cs.surfaceContainerHighest,
                            contentColor = cs.onSurfaceVariant,
                            modifier = Modifier.height(30.dp),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Icon(painterResource(R.drawable.rounded_add), stringResource(R.string.kbd_shortcut_add), Modifier.size(16.dp))
                                if (shortcuts.isEmpty() && windows.isEmpty()) {
                                    Text(stringResource(R.string.kbd_shortcut_add), style = Expressive.title(11.sp), maxLines = 1)
                                }
                            }
                        }
                    }
                }

                IconButton(
                    onClick = {
                        haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                        clearMods()
                        onClose()
                    },
                    modifier = Modifier.size(34.dp),
                ) {
                    Icon(painterResource(R.drawable.rounded_close), stringResource(R.string.second_keys_close), Modifier.size(18.dp))
                }
            }

            if (mode == PcKeyboardPrefs.MODE_TEXT) {
                // Native IME path: keeps accents, swipe typing, and dictation.
                Box(Modifier.fillMaxWidth()) {
                    KeysRow(
                        mods = effectiveMods.toList(),
                        onKey = ::fireKey,
                        onMod = { m ->
                            haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                            modState.toggleArmed(m)
                            syncMods()
                        },
                        compact = true,
                    )
                    PcTyping(
                        focus = focus,
                        modsHeld = { modState.effective.isNotEmpty() },
                        text = { t -> onActivity(); sink.sendText(t) },
                        key = { k ->
                            onActivity()
                            val mods = modState.consumeForKey()
                            syncMods()
                            sink.sendKey(k, mods)
                        },
                    )
                }
            } else {
                // Dedicated PC keyboard layout, responsive to landscape vs portrait.
                BoxWithConstraints(Modifier.fillMaxWidth()) {
                    val landscape = maxWidth >= 540.dp
                    val keyHeight = if (landscape) 34.dp else 40.dp
                    if (landscape) {
                        PcLandscapeLayout(
                            keyHeight = keyHeight,
                            fnActive = fnActive,
                            armed = armedMods,
                            held = heldMods,
                            onToggleFn = {
                                haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                                fnActive = !fnActive
                            },
                            onKey = ::fireKey,
                            onModDown = { m ->
                                haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                                modState.onModifierDown(m)
                                syncMods()
                            },
                            onModUp = { m ->
                                modState.onModifierUp(m)
                                syncMods()
                            },
                        )
                    } else {
                        PcPortraitLayout(
                            keyHeight = keyHeight,
                            fnActive = fnActive,
                            armed = armedMods,
                            held = heldMods,
                            onToggleFn = {
                                haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                                fnActive = !fnActive
                            },
                            onKey = ::fireKey,
                            onModDown = { m ->
                                haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                                modState.onModifierDown(m)
                                syncMods()
                            },
                            onModUp = { m ->
                                modState.onModifierUp(m)
                                syncMods()
                            },
                        )
                    }
                }
            }
        }
    }

    if (showAddShortcut && pcId != null) {
        AddShortcutDialog(
            onDismiss = { showAddShortcut = false },
            onSave = { shortcut ->
                PcKeyboardPrefs.addShortcut(ctx, pcId, shortcut)
                showAddShortcut = false
            },
        )
    }
}

@Composable
private fun QuickPresetIcon(
    icon: Int,
    label: String,
    onClick: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = cs.surfaceContainerHighest,
        contentColor = cs.onSurface,
        modifier = Modifier.size(30.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), label, Modifier.size(16.dp))
        }
    }
}

@Composable
private fun PcLandscapeLayout(
    keyHeight: Dp,
    fnActive: Boolean,
    armed: Set<String>,
    held: Set<String>,
    onToggleFn: () -> Unit,
    onKey: (String) -> Unit,
    onModDown: (String) -> Unit,
    onModUp: (String) -> Unit,
) {
    val shiftOn = "shift" in armed || "shift" in held
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        // Row 1: Esc + numbers (or F1–F12) + Backspace/Del
        KeyRow(keyHeight) {
            KeyCap("Esc", "Escape", 1.15f, tonal = true, onKey = onKey)
            if (fnActive) {
                (1..12).forEach { n -> KeyCap("F$n", "F$n", 1f, tonal = true, onKey = onKey) }
                KeyCap("Del", "Delete", 1.4f, tonal = true, onKey = onKey)
            } else {
                listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0", "-", "=").forEach { k ->
                    KeyCap(k, k, 1f, onKey = onKey)
                }
                KeyCap("⌫", "BackSpace", 1.4f, tonal = true, onKey = onKey)
            }
        }
        // Row 2: Tab + QWERTY + [ ]
        KeyRow(keyHeight) {
            KeyCap("Tab", "Tab", 1.35f, tonal = true, onKey = onKey)
            listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p").forEach { k ->
                KeyCap(if (shiftOn) k.uppercase() else k, k, 1f, onKey = onKey)
            }
            KeyCap("[", "[", 0.95f, onKey = onKey)
            KeyCap("]", "]", 0.95f, onKey = onKey)
            KeyCap("\\", "\\", 0.95f, onKey = onKey)
        }
        // Row 3: ASDF + ; ' + Enter
        KeyRow(keyHeight) {
            KeyCap("`", "`", 0.95f, onKey = onKey)
            listOf("a", "s", "d", "f", "g", "h", "j", "k", "l").forEach { k ->
                KeyCap(if (shiftOn) k.uppercase() else k, k, 1f, onKey = onKey)
            }
            KeyCap(";", ";", 0.95f, onKey = onKey)
            KeyCap("'", "'", 0.95f, onKey = onKey)
            KeyCap("↵", "Return", 1.7f, accent = true, onKey = onKey)
        }
        // Row 4: Shift + ZXCV + , . / + Up (or PgUp)
        KeyRow(keyHeight) {
            ModKeyCap("Shift", "shift", 1.6f, armed, held, onModDown, onModUp)
            listOf("z", "x", "c", "v", "b", "n", "m").forEach { k ->
                KeyCap(if (shiftOn) k.uppercase() else k, k, 1f, onKey = onKey)
            }
            KeyCap(",", ",", 0.95f, onKey = onKey)
            KeyCap(".", ".", 0.95f, onKey = onKey)
            KeyCap("/", "/", 0.95f, onKey = onKey)
            KeyCap(if (fnActive) "PgUp" else "↑", if (fnActive) "Page_Up" else "Up", 1.15f, tonal = true, onKey = onKey)
        }
        // Row 5: Fn, Ctrl, Super, Alt, Space, Left/Down/Right (or Home/PgDn/End)
        KeyRow(keyHeight) {
            FnKeyCap(fnActive, 1.1f, onToggleFn)
            ModKeyCap("Ctrl", "ctrl", 1.3f, armed, held, onModDown, onModUp)
            ModKeyCap("Super", "super", 1.25f, armed, held, onModDown, onModUp)
            ModKeyCap("Alt", "alt", 1.2f, armed, held, onModDown, onModUp)
            KeyCap("Space", "space", 4.3f, onKey = onKey)
            KeyCap(if (fnActive) "Home" else "←", if (fnActive) "Home" else "Left", 1.15f, tonal = true, onKey = onKey)
            KeyCap(if (fnActive) "PgDn" else "↓", if (fnActive) "Page_Down" else "Down", 1.15f, tonal = true, onKey = onKey)
            KeyCap(if (fnActive) "End" else "→", if (fnActive) "End" else "Right", 1.15f, tonal = true, onKey = onKey)
        }
    }
}

@Composable
private fun PcPortraitLayout(
    keyHeight: Dp,
    fnActive: Boolean,
    armed: Set<String>,
    held: Set<String>,
    onToggleFn: () -> Unit,
    onKey: (String) -> Unit,
    onModDown: (String) -> Unit,
    onModUp: (String) -> Unit,
) {
    val shiftOn = "shift" in armed || "shift" in held
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (fnActive) {
            KeyRow(keyHeight) {
                (1..6).forEach { n -> KeyCap("F$n", "F$n", 1f, tonal = true, onKey = onKey) }
            }
            KeyRow(keyHeight) {
                (7..12).forEach { n -> KeyCap("F$n", "F$n", 1f, tonal = true, onKey = onKey) }
            }
            KeyRow(keyHeight) {
                listOf("Home" to "Home", "PgUp" to "Page_Up", "PgDn" to "Page_Down", "End" to "End", "Ins" to "Insert", "Del" to "Delete")
                    .forEach { (label, key) -> KeyCap(label, key, 1f, tonal = true, onKey = onKey) }
            }
            KeyRow(keyHeight) {
                listOf("-", "=", "[", "]", ";", "'", "\\", "/", "`").forEach { k ->
                    KeyCap(k, k, 1f, onKey = onKey)
                }
            }
        } else {
            KeyRow(keyHeight) {
                listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "0").forEach { k ->
                    KeyCap(k, k, 1f, onKey = onKey)
                }
            }
            KeyRow(keyHeight) {
                listOf("q", "w", "e", "r", "t", "y", "u", "i", "o", "p").forEach { k ->
                    KeyCap(if (shiftOn) k.uppercase() else k, k, 1f, onKey = onKey)
                }
            }
            KeyRow(keyHeight, horizontalInset = 12.dp) {
                listOf("a", "s", "d", "f", "g", "h", "j", "k", "l").forEach { k ->
                    KeyCap(if (shiftOn) k.uppercase() else k, k, 1f, onKey = onKey)
                }
            }
            KeyRow(keyHeight) {
                ModKeyCap("Shift", "shift", 1.45f, armed, held, onModDown, onModUp)
                listOf("z", "x", "c", "v", "b", "n", "m").forEach { k ->
                    KeyCap(if (shiftOn) k.uppercase() else k, k, 1f, onKey = onKey)
                }
                KeyCap("⌫", "BackSpace", 1.45f, tonal = true, onKey = onKey)
            }
        }
        // Modifiers + Esc/Tab + Arrows always reachable in portrait.
        KeyRow(keyHeight) {
            KeyCap("Esc", "Escape", 1.15f, tonal = true, onKey = onKey)
            KeyCap("Tab", "Tab", 1.15f, tonal = true, onKey = onKey)
            ModKeyCap("Ctrl", "ctrl", 1.2f, armed, held, onModDown, onModUp)
            ModKeyCap("Super", "super", 1.25f, armed, held, onModDown, onModUp)
            ModKeyCap("Alt", "alt", 1.1f, armed, held, onModDown, onModUp)
            KeyCap("←", "Left", 0.95f, tonal = true, onKey = onKey)
            KeyCap("↑", "Up", 0.95f, tonal = true, onKey = onKey)
            KeyCap("↓", "Down", 0.95f, tonal = true, onKey = onKey)
            KeyCap("→", "Right", 0.95f, tonal = true, onKey = onKey)
        }
        // Bottom row: Fn, punctuation, Space, Enter.
        KeyRow(keyHeight) {
            FnKeyCap(fnActive, 1.2f, onToggleFn)
            KeyCap(",", ",", 0.9f, onKey = onKey)
            KeyCap("Space", "space", 4.0f, onKey = onKey)
            KeyCap(".", ".", 0.9f, onKey = onKey)
            KeyCap("↵", "Return", 1.6f, accent = true, onKey = onKey)
        }
    }
}

@Composable
private fun KeyRow(
    height: Dp,
    horizontalInset: Dp = 0.dp,
    content: @Composable RowScope.() -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(height)
            .padding(horizontal = horizontalInset),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
private fun RowScope.KeyCap(
    label: String,
    key: String,
    weight: Float,
    tonal: Boolean = false,
    accent: Boolean = false,
    onKey: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    var pressed by remember { mutableStateOf(false) }
    val bg = when {
        pressed -> cs.primary
        accent -> cs.primaryContainer
        tonal -> cs.surfaceContainerHighest
        else -> cs.surfaceContainer
    }
    val fg = when {
        pressed -> cs.onPrimary
        accent -> cs.onPrimaryContainer
        else -> cs.onSurface
    }
    Box(
        Modifier
            .weight(weight)
            .fillMaxHeight()
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .pointerInput(key) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    pressed = true
                    onKey(key)
                    do {
                        val ev = awaitPointerEvent()
                        ev.changes.forEach { it.consume() }
                    } while (ev.changes.any { it.pressed })
                    pressed = false
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = fg,
            style = Expressive.title(if (label.length > 2) 11.sp else 13.sp),
            maxLines = 1,
            overflow = TextOverflow.Clip,
        )
    }
}

@Composable
private fun RowScope.ModKeyCap(
    label: String,
    mod: String,
    weight: Float,
    armed: Set<String>,
    held: Set<String>,
    onDown: (String) -> Unit,
    onUp: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val isHeld = mod in held
    val isArmed = mod in armed
    val bg = when {
        isHeld -> cs.primary
        isArmed -> cs.primaryContainer
        else -> cs.surfaceContainerHighest
    }
    val fg = when {
        isHeld -> cs.onPrimary
        isArmed -> cs.onPrimaryContainer
        else -> cs.onSurface
    }
    Box(
        Modifier
            .weight(weight)
            .fillMaxHeight()
            .clip(RoundedCornerShape(8.dp))
            .background(bg)
            .pointerInput(mod) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    onDown(mod)
                    try {
                        do {
                            val ev = awaitPointerEvent()
                            ev.changes.forEach { it.consume() }
                        } while (ev.changes.any { it.pressed })
                    } finally {
                        onUp(mod)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = fg, style = Expressive.title(11.sp), maxLines = 1)
    }
}

@Composable
private fun RowScope.FnKeyCap(
    active: Boolean,
    weight: Float,
    onToggle: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    Box(
        Modifier
            .weight(weight)
            .fillMaxHeight()
            .clip(RoundedCornerShape(8.dp))
            .background(if (active) cs.tertiaryContainer else cs.surfaceContainerHighest)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    down.consume()
                    onToggle()
                    do {
                        val ev = awaitPointerEvent()
                        ev.changes.forEach { it.consume() }
                    } while (ev.changes.any { it.pressed })
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            "Fn",
            color = if (active) cs.onTertiaryContainer else cs.onSurface,
            style = Expressive.title(11.sp),
            maxLines = 1,
        )
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun AddShortcutDialog(
    onDismiss: () -> Unit,
    onSave: (PcShortcut) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val haptics = LocalHapticFeedback.current
    val mods = remember { mutableStateListOf<String>() }
    var keyText by remember { mutableStateOf("") }
    var labelText by remember { mutableStateOf("") }

    val quickKeys = listOf(
        "Tab" to "Tab",
        "Escape" to "Esc",
        "Return" to "Enter",
        "space" to "Space",
        "Delete" to "Del",
        "F5" to "F5",
        "F11" to "F11",
        "Left" to "←",
        "Right" to "→",
    )

    val trimmedKey = keyText.trim()
    val validKey = trimmedKey.isNotEmpty() && (trimmedKey.length == 1 && trimmedKey[0].code in 33..126 || quickKeys.any { it.first == trimmedKey } || trimmedKey.matches(Regex("F([1-9]|1[0-2])")))

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.kbd_shortcut_dialog_title), style = Expressive.wide(18.sp)) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    listOf("ctrl" to "Ctrl", "alt" to "Alt", "shift" to "Shift", "super" to "Super").forEach { (id, title) ->
                        ToggleButton(
                            checked = id in mods,
                            onCheckedChange = {
                                haptics.performHapticFeedback(HapticFeedbackType.ToggleOn)
                                if (id in mods) mods.remove(id) else mods.add(id)
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                            modifier = Modifier.weight(1f).height(34.dp),
                        ) { Text(title, style = Expressive.title(12.sp), maxLines = 1) }
                    }
                }
                OutlinedTextField(
                    value = keyText,
                    onValueChange = { if (it.length <= 12) keyText = it },
                    label = { Text(stringResource(R.string.kbd_shortcut_key_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    quickKeys.forEach { (k, label) ->
                        Surface(
                            onClick = {
                                haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                                keyText = k
                            },
                            shape = CircleShape,
                            color = if (keyText == k) cs.primaryContainer else cs.surfaceContainerHighest,
                            contentColor = if (keyText == k) cs.onPrimaryContainer else cs.onSurface,
                        ) {
                            Text(label, style = Expressive.title(12.sp), modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp))
                        }
                    }
                }
                OutlinedTextField(
                    value = labelText,
                    onValueChange = { if (it.length <= 20) labelText = it },
                    label = { Text(stringResource(R.string.kbd_shortcut_label_hint)) },
                    placeholder = {
                        if (validKey) Text(PcShortcut.formatCombo(trimmedKey, mods))
                    },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = validKey,
                onClick = {
                    onSave(
                        PcShortcut(
                            id = UUID.randomUUID().toString(),
                            label = labelText.trim(),
                            key = trimmedKey,
                            mods = mods.toList(),
                        ),
                    )
                },
            ) { Text(stringResource(R.string.kbd_shortcut_save)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.cancel)) }
        },
    )
}
