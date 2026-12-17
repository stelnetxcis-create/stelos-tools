@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.ii.tools.ui

import android.content.ClipboardManager
import android.text.format.DateUtils
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ii.tools.R
import dev.ii.tools.link.LinkHub
import dev.ii.tools.link.LinkStatus
import dev.ii.tools.link.PairingUri
import dev.ii.tools.link.PcEntry
import dev.ii.tools.link.PeerRole
import dev.ii.tools.link.RelayEntry
import dev.ii.tools.link.relay.RelayRunState
import dev.ii.tools.link.relay.RelayServer
import dev.ii.tools.ui.theme.Expressive

/**
 * Settings → Connection → Relays: dedicated Wake-on-LAN relays, kept separate from the PC
 * switcher. Adding, migrating, editing associations, reverting or forgetting a relay never
 * replaces the selected PC with a relay.
 */
@Composable
fun RelaysScreen(onBack: () -> Unit, onOpen: (Dest) -> Unit) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val relays by LinkHub.relays.collectAsStateWithLifecycle()
    val machines by LinkHub.machines.collectAsStateWithLifecycle()
    val pairingStatus by LinkHub.relayPairing.collectAsStateWithLifecycle()
    val serverState by RelayServer.state.collectAsStateWithLifecycle()
    val scanner = rememberPairScanner(asRelay = true)
    val network = rememberNetworkPermission()

    var selectedRelayKey by remember { mutableStateOf<String?>(null) }
    var pickingPaired by remember { mutableStateOf(false) }
    var showPaste by remember { mutableStateOf(false) }
    var manualLink by remember { mutableStateOf("") }

    val selectedRelay = remember(relays, selectedRelayKey) {
        relays.firstOrNull { it.pc.fingerprint == selectedRelayKey }
    }
    val suggestedLegacy = remember(machines) { machines.filter { it.suggestRelay } }

    ToolScaffold(
        title = stringResource(R.string.relays_title),
        onBack = onBack,
        subtitle = if (relays.isEmpty()) stringResource(R.string.relays_subtitle_empty)
        else pluralStringResource(R.plurals.relays_count, relays.size, relays.size),
    ) {
        if (!network.granted) {
            item {
                ExpressiveCard(color = cs.tertiaryContainer, contentColor = cs.onTertiaryContainer, radius = 28.dp) {
                    Row(
                        Modifier.padding(start = 16.dp, end = 14.dp, top = 14.dp, bottom = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Icon(painterResource(R.drawable.rounded_devices), null, modifier = Modifier.size(26.dp))
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.perm_network), style = Expressive.title(16.sp))
                            Text(stringResource(R.string.perm_network_body), style = MaterialTheme.typography.bodyMedium)
                        }
                        FilledPill(stringResource(R.string.grant), onClick = network.request, height = 40.dp, container = cs.tertiary, content = cs.onTertiary)
                    }
                }
            }
        }

        if (pairingStatus != null) {
            item {
                ExpressiveCard(
                    color = if (pairingStatus is LinkStatus.Offline) cs.errorContainer else cs.primaryContainer,
                    contentColor = if (pairingStatus is LinkStatus.Offline) cs.onErrorContainer else cs.onPrimaryContainer,
                    radius = 28.dp,
                ) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            stringResource(
                                if (pairingStatus is LinkStatus.Pairing) R.string.relays_pairing else R.string.relays_pair_failed,
                            ),
                            style = Expressive.title(17.sp),
                        )
                        if (pairingStatus is LinkStatus.Pairing) {
                            LinearWavyProgressIndicator(Modifier.fillMaxWidth())
                        } else if (pairingStatus is LinkStatus.Offline) {
                            val off = pairingStatus as LinkStatus.Offline
                            Text(problemText(off.problem, off.failure), style = MaterialTheme.typography.bodyMedium)
                        }
                        DashedPill(
                            stringResource(R.string.cancel),
                            onClick = { LinkHub.cancelRelayPairing() },
                            height = 42.dp,
                        )
                    }
                }
            }
        }

        if (suggestedLegacy.isNotEmpty()) {
            item {
                ExpressiveCard(color = cs.secondaryContainer, contentColor = cs.onSecondaryContainer, radius = 28.dp) {
                    Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(R.string.relays_legacy_found_title), style = Expressive.title(17.sp))
                        Text(
                            stringResource(R.string.relays_legacy_found_body, suggestedLegacy.first().pc.name.ifEmpty { "PC" }),
                            style = MaterialTheme.typography.bodyMedium,
                        )
                        TonalPill(
                            stringResource(R.string.relays_use_paired),
                            onClick = { pickingPaired = true },
                            icon = R.drawable.rounded_swap_horiz,
                            height = 46.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            }
        }

        if (relays.isEmpty()) {
            item {
                ExpressiveCard(Layer.pane, cs.onSurface) {
                    Column(
                        Modifier.fillMaxWidth().padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ShapeBox(MaterialShapes.Cookie12Sided, 96.dp, cs.primaryContainer) {
                            Icon(
                                painterResource(R.drawable.rounded_settings_input_antenna),
                                null,
                                tint = cs.onPrimaryContainer,
                                modifier = Modifier.size(44.dp),
                            )
                        }
                        Text(stringResource(R.string.relays_empty_title), style = Expressive.wide(24.sp), textAlign = TextAlign.Center)
                        Text(
                            stringResource(R.string.relays_empty_body),
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                }
            }
        } else {
            item { GroupHeader(stringResource(R.string.relays_configured)) }
            item {
                CardGroup {
                    relays.forEach { entry ->
                        RelayRow(entry, machines) { selectedRelayKey = entry.pc.fingerprint }
                    }
                }
            }
        }

        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                FilledPill(
                    stringResource(R.string.relays_add),
                    onClick = scanner.scan,
                    icon = R.drawable.rounded_qr_code_scanner,
                    height = 56.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                TonalPill(
                    stringResource(R.string.pair_paste),
                    onClick = {
                        val clip = runCatching {
                            ctx.getSystemService(ClipboardManager::class.java)?.primaryClip
                                ?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim()
                        }.getOrNull().orEmpty()
                        if (PairingUri.parse(clip) != null) {
                            scanner.submitLink(clip)
                        } else {
                            if (clip.isNotEmpty() && manualLink.isEmpty()) manualLink = clip
                            showPaste = !showPaste
                        }
                    },
                    icon = R.drawable.rounded_content_paste,
                    height = 48.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                AnimatedVisibility(showPaste || scanner.unavailable) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        TextField(
                            value = manualLink,
                            onValueChange = { manualLink = it },
                            placeholder = { Text(stringResource(R.string.pair_paste_placeholder)) },
                            singleLine = true,
                            shape = RoundedCornerShape(20.dp),
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Layer.field,
                                unfocusedContainerColor = Layer.field,
                                focusedIndicatorColor = Color.Transparent,
                                unfocusedIndicatorColor = Color.Transparent,
                            ),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                            keyboardActions = KeyboardActions(onDone = {
                                if (scanner.submitLink(manualLink)) manualLink = ""
                            }),
                            modifier = Modifier.weight(1f),
                        )
                        FilledPill(
                            stringResource(R.string.pair_connect),
                            onClick = { if (scanner.submitLink(manualLink)) manualLink = "" },
                            enabled = manualLink.isNotBlank(),
                            height = 52.dp,
                        )
                    }
                }
                if (machines.isNotEmpty()) {
                    DashedPill(
                        stringResource(R.string.relays_use_paired),
                        onClick = { pickingPaired = true },
                        icon = R.drawable.rounded_swap_horiz,
                        height = 50.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                val err = when {
                    scanner.unavailable -> stringResource(R.string.pair_scanner_unavailable)
                    scanner.invalid -> stringResource(R.string.pair_invalid)
                    else -> null
                }
                if (err != null) {
                    Text(err, color = cs.error, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(horizontal = 4.dp))
                }
            }
        }

        item { GroupHeader(stringResource(R.string.relay_host_section)) }
        item {
            CardGroup {
                SwitchRow(
                    title = stringResource(R.string.relay_host_enable),
                    checked = serverState.enabled,
                    onCheckedChange = { RelayServer.setEnabled(ctx, it) },
                    icon = R.drawable.rounded_smartphone,
                    summary = stringResource(
                        when (serverState.runState) {
                            RelayRunState.SERVING -> R.string.relay_host_serving_short
                            RelayRunState.PAUSED_NO_LAN -> R.string.relay_host_paused_lan
                            RelayRunState.PAUSED_NOT_CHARGING -> R.string.relay_host_paused_charging
                            RelayRunState.READY_IDLE -> R.string.relay_host_ready_idle
                            RelayRunState.ERROR -> R.string.relay_host_error
                            RelayRunState.OFF -> R.string.relay_host_off_short
                        },
                    ),
                )
                ToolRow(
                    title = stringResource(R.string.relay_host_configure),
                    summary = stringResource(R.string.relay_host_configure_body),
                    icon = R.drawable.rounded_qr_code_scanner,
                    tint = if (serverState.enabled) Tint.PRIMARY else Tint.SECONDARY,
                    onClick = { onOpen(Dest.RELAY_SERVER) },
                    trailing = { Icon(painterResource(R.drawable.rounded_chevron_right), null) },
                )
            }
        }

        item { Hint(stringResource(R.string.relays_hint), Modifier.fillMaxWidth()) }
    }

    if (selectedRelay != null) {
        RelayDetailSheet(
            entry = selectedRelay,
            machines = machines,
            onDismiss = { selectedRelayKey = null },
        )
    }
    if (pickingPaired) {
        MovePairedToRelaySheet(
            machines = machines,
            onDismiss = { pickingPaired = false },
        )
    }
}

@Composable
private fun RelayRow(entry: RelayEntry, machines: List<PcEntry>, onClick: () -> Unit) {
    val online = entry.status is LinkStatus.Online
    val pc = entry.pc
    val targetText = when {
        pc.relayAllPcs -> stringResource(R.string.relays_all_pcs)
        pc.relayTargets.isEmpty() -> stringResource(R.string.relays_disabled_targets)
        else -> {
            val validCount = pc.relayTargets.count { fp -> machines.any { it.pc.fingerprint == fp } }.takeIf { it > 0 } ?: pc.relayTargets.size
            pluralStringResource(R.plurals.relays_target_count, validCount, validCount)
        }
    }
    val stateText = when (val st = entry.status) {
        is LinkStatus.Online -> onlineLabel(st.host, withHost = false)
        is LinkStatus.Offline -> statusLabel(st)
        else -> statusLabel(st)
    }
    val activity = if (pc.lastSeenAt > 0L) {
        DateUtils.getRelativeTimeSpanString(pc.lastSeenAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
    } else {
        stringResource(R.string.relays_never_seen)
    }
    ToolRow(
        title = pc.name.ifEmpty { stringResource(R.string.relay_title) },
        summary = "$stateText · $targetText · $activity",
        icon = R.drawable.rounded_settings_input_antenna,
        tint = when (entry.status) {
            is LinkStatus.Online -> Tint.PRIMARY
            is LinkStatus.Offline -> Tint.ERROR
            else -> Tint.SECONDARY
        },
        onClick = onClick,
        trailing = {
            if (entry.status is LinkStatus.Connecting) {
                LoadingIndicator(Modifier.size(28.dp))
            } else {
                Icon(painterResource(R.drawable.rounded_chevron_right), null)
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RelayDetailSheet(
    entry: RelayEntry,
    machines: List<PcEntry>,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val state = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
    val pc = entry.pc
    var confirmForget by remember { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = cs.surfaceContainerHigh) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(pc.name.ifEmpty { stringResource(R.string.relay_title) }, style = Expressive.wide(26.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(
                when (val st = entry.status) {
                    is LinkStatus.Online -> onlineLabel(st.host)
                    is LinkStatus.Offline -> problemText(st.problem, st.failure)
                    else -> statusLabel(st)
                },
                style = Expressive.live(14.sp),
                color = cs.onSurfaceVariant,
            )
            val addrs = (pc.hosts + pc.tailnet).joinToString(" · ") { "$it:${pc.port}" }
            if (addrs.isNotEmpty()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(painterResource(R.drawable.rounded_lan), null, Modifier.size(18.dp), tint = cs.onSurfaceVariant)
                    Text(addrs, style = Expressive.digitsSoft(15.sp), color = cs.onSurfaceVariant)
                }
            }

            GroupHeader(stringResource(R.string.relays_targets_header))
            CardGroup {
                SwitchRow(
                    title = stringResource(R.string.relays_all_pcs),
                    checked = pc.relayAllPcs,
                    onCheckedChange = { all ->
                        LinkHub.setRelayTargets(pc.fingerprint, all, pc.relayTargets)
                    },
                    icon = R.drawable.rounded_devices,
                    summary = stringResource(R.string.relays_all_pcs_body),
                )
                if (!pc.relayAllPcs) {
                    if (machines.isEmpty()) {
                        ToolRow(
                            title = stringResource(R.string.relays_no_pcs),
                            summary = stringResource(R.string.relays_no_pcs_body),
                            icon = R.drawable.rounded_desktop_access_disabled,
                        )
                    } else {
                        machines.forEach { m ->
                            val fp = m.pc.fingerprint
                            val checked = fp in pc.relayTargets
                            SwitchRow(
                                title = m.pc.name.ifEmpty { "PC" },
                                checked = checked,
                                onCheckedChange = { on ->
                                    val next = if (on) pc.relayTargets + fp else pc.relayTargets - fp
                                    LinkHub.setRelayTargets(pc.fingerprint, false, next)
                                },
                                icon = R.drawable.rounded_desktop_windows,
                            )
                        }
                    }
                }
            }
            if (!pc.relayAllPcs && pc.relayTargets.isEmpty()) {
                Hint(stringResource(R.string.relays_empty_targets_hint), Modifier.fillMaxWidth())
            }

            TonalPill(
                stringResource(R.string.relays_move_to_pcs),
                onClick = {
                    LinkHub.setPeerRole(pc.fingerprint, PeerRole.PC)
                    onDismiss()
                },
                icon = R.drawable.rounded_desktop_windows,
                height = 50.dp,
                modifier = Modifier.fillMaxWidth(),
            )

            if (!confirmForget) {
                FilledPill(
                    stringResource(R.string.relays_forget),
                    onClick = { confirmForget = true },
                    icon = R.drawable.rounded_link_off,
                    container = cs.errorContainer,
                    content = cs.onErrorContainer,
                    height = 50.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                ExpressiveCard(cs.errorContainer, cs.onErrorContainer, radius = 24.dp) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(R.string.relays_forget_confirm), style = MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledPill(
                                stringResource(R.string.forget_action),
                                onClick = {
                                    LinkHub.forget(pc.fingerprint)
                                    onDismiss()
                                },
                                container = cs.error,
                                content = cs.onError,
                                height = 44.dp,
                                modifier = Modifier.weight(1f),
                            )
                            DashedPill(
                                stringResource(R.string.cancel),
                                onClick = { confirmForget = false },
                                height = 44.dp,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MovePairedToRelaySheet(
    machines: List<PcEntry>,
    onDismiss: () -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val state = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
    var pending by remember { mutableStateOf<PcEntry?>(null) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = cs.surfaceContainerHigh) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            val target = pending
            if (target == null) {
                Text(stringResource(R.string.relays_use_paired), style = Expressive.wide(24.sp))
                Text(stringResource(R.string.relays_use_paired_body), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                CardGroup {
                    machines.forEach { entry ->
                        val note = if (entry.suggestRelay) {
                            stringResource(R.string.relays_legacy_badge)
                        } else {
                            statusLabel(entry.status)
                        }
                        ToolRow(
                            title = entry.pc.name.ifEmpty { "PC" },
                            summary = note,
                            icon = R.drawable.rounded_desktop_windows,
                            tint = if (entry.suggestRelay) Tint.PRIMARY else Tint.SECONDARY,
                            onClick = { pending = entry },
                        )
                    }
                }
            } else {
                Text(stringResource(R.string.relays_move_confirm_title, target.pc.name.ifEmpty { "PC" }), style = Expressive.wide(24.sp))
                Text(stringResource(R.string.relays_move_confirm_body), style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
                FilledPill(
                    stringResource(R.string.relays_move_to_relays),
                    onClick = {
                        LinkHub.setPeerRole(target.pc.fingerprint, PeerRole.RELAY)
                        onDismiss()
                    },
                    icon = R.drawable.rounded_settings_input_antenna,
                    height = 52.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                DashedPill(
                    stringResource(R.string.cancel),
                    onClick = { pending = null },
                    height = 48.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}
