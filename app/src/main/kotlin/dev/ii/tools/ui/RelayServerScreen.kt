@file:OptIn(androidx.compose.material3.ExperimentalMaterial3ExpressiveApi::class)

package dev.ii.tools.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.text.format.DateUtils
import android.widget.Toast
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ii.tools.R
import dev.ii.tools.link.LinkHub
import dev.ii.tools.link.PcEntry
import dev.ii.tools.link.Wake
import dev.ii.tools.link.relay.QrEncoder
import dev.ii.tools.link.relay.RelayClientPeer
import dev.ii.tools.link.relay.RelayPairingWindow
import dev.ii.tools.link.relay.RelayRunState
import dev.ii.tools.link.relay.RelayServer
import dev.ii.tools.ui.theme.Expressive

/**
 * Tools → Relay (and Settings → Connection → Use this device as a relay):
 * turns this Android phone into a restricted Wake-on-LAN relay server for another phone.
 * Off by default; zero background work until enabled.
 */
@Composable
fun RelayServerScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val state by RelayServer.state.collectAsStateWithLifecycle()
    val machines by LinkHub.machines.collectAsStateWithLifecycle()
    val network = rememberNetworkPermission()
    var editingPeerId by remember { mutableStateOf<String?>(null) }

    val editingPeer = remember(state.peers, editingPeerId) {
        state.peers.firstOrNull { it.id == editingPeerId }
    }

    val statusText = when (state.runState) {
        RelayRunState.SERVING -> if (state.connectedPeerIds.isNotEmpty()) {
            pluralStringResource(R.plurals.relay_host_connected_count, state.connectedPeerIds.size, state.connectedPeerIds.size)
        } else {
            stringResource(R.string.relay_host_serving_short)
        }
        RelayRunState.PAUSED_NO_LAN -> stringResource(R.string.relay_host_paused_lan)
        RelayRunState.PAUSED_NOT_CHARGING -> stringResource(R.string.relay_host_paused_charging)
        RelayRunState.READY_IDLE -> stringResource(R.string.relay_host_ready_idle)
        RelayRunState.ERROR -> stringResource(R.string.relay_host_error)
        RelayRunState.OFF -> stringResource(R.string.relay_host_off_short)
    }

    ToolScaffold(
        title = stringResource(R.string.relay_title),
        onBack = onBack,
        subtitle = statusText,
    ) {
        item {
            val active = state.runState == RelayRunState.SERVING
            val (bg, fg) = if (active) cs.primaryContainer to cs.onPrimaryContainer else Layer.pane to cs.onSurface
            ExpressiveCard(bg, fg) {
                Ornament(MaterialShapes.Cookie12Sided, 280.dp, fg, Alignment.TopEnd, x = 110.dp, y = (-100).dp, alpha = 0.1f)
                Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        StateShape(
                            active = active,
                            size = 56.dp,
                            color = if (active) cs.onPrimaryContainer else Layer.field,
                            on = MaterialShapes.Cookie12Sided,
                        ) {
                            Icon(
                                painterResource(R.drawable.rounded_settings_input_antenna),
                                null,
                                tint = if (active) cs.primaryContainer else cs.onSurfaceVariant,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.relay_host_title), style = Expressive.wide(22.sp), maxLines = 2)
                            Text(statusText, style = Expressive.live(14.sp))
                        }
                        Switch(
                            checked = state.enabled,
                            onCheckedChange = { RelayServer.setEnabled(ctx, it) },
                        )
                    }
                    val routes = (state.lanAddresses + state.tailnetAddresses).joinToString(" · ") { "$it:${state.port}" }
                    if (state.enabled && routes.isNotEmpty()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(painterResource(R.drawable.rounded_lan), null, Modifier.size(18.dp))
                            Text(routes, style = Expressive.digitsSoft(15.sp), maxLines = 3)
                        }
                    }
                    if (state.enabled) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledPill(
                                stringResource(R.string.relay_host_pair_phone),
                                onClick = {
                                    if (RelayServer.openPairing(ctx) == null) {
                                        Toast.makeText(ctx, R.string.relay_host_error, Toast.LENGTH_SHORT).show()
                                    }
                                },
                                icon = R.drawable.rounded_qr_code_scanner,
                                height = 52.dp,
                                modifier = Modifier.weight(1.3f),
                            )
                            DashedPill(
                                stringResource(R.string.relay_service_stop),
                                onClick = { RelayServer.setEnabled(ctx, false) },
                                icon = R.drawable.rounded_stop,
                                height = 52.dp,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }

        if (!network.granted) {
            item {
                CardGroup {
                    PermissionRow(
                        stringResource(R.string.perm_network),
                        stringResource(R.string.perm_network_body),
                        R.drawable.rounded_devices,
                        network.granted,
                        network.request,
                    )
                }
            }
        }

        item { GroupHeader(stringResource(R.string.relay_host_mode_header)) }
        item {
            CardGroup {
                SwitchRow(
                    title = stringResource(R.string.relay_host_enable),
                    checked = state.enabled,
                    onCheckedChange = { RelayServer.setEnabled(ctx, it) },
                    icon = R.drawable.rounded_settings_input_antenna,
                    summary = stringResource(R.string.relay_host_enable_body),
                )
                SwitchRow(
                    title = stringResource(R.string.relay_host_only_charging),
                    checked = state.onlyCharging,
                    onCheckedChange = { RelayServer.setOnlyCharging(ctx, it) },
                    icon = R.drawable.rounded_battery_charging_full,
                    summary = stringResource(R.string.relay_host_only_charging_body),
                    enabled = state.enabled,
                )
            }
        }

        item { GroupHeader(stringResource(R.string.relay_host_pcs_header)) }
        item {
            CardGroup {
                if (machines.isEmpty()) {
                    ToolRow(
                        title = stringResource(R.string.relays_no_pcs),
                        summary = stringResource(R.string.relay_host_no_pcs_body),
                        icon = R.drawable.rounded_desktop_access_disabled,
                    )
                } else {
                    machines.forEach { m ->
                        val fp = m.pc.fingerprint
                        val hasWol = Wake.availableFor(ctx, fp)
                        val allowed = fp in state.allowedPcs
                        SwitchRow(
                            title = m.pc.name.ifEmpty { "PC" },
                            checked = allowed && hasWol,
                            onCheckedChange = { on ->
                                val next = if (on) state.allowedPcs + fp else state.allowedPcs - fp
                                RelayServer.setAllowedPcs(ctx, next)
                            },
                            icon = R.drawable.rounded_desktop_windows,
                            enabled = hasWol,
                            summary = stringResource(
                                if (hasWol) R.string.relay_host_pc_ready else R.string.relay_host_pc_no_wol,
                            ),
                        )
                    }
                }
            }
        }

        item { GroupHeader(stringResource(R.string.relay_host_peers_header)) }
        item {
            CardGroup {
                if (state.peers.isEmpty()) {
                    ToolRow(
                        title = stringResource(R.string.relay_host_no_peers),
                        summary = stringResource(R.string.relay_host_no_peers_body),
                        icon = R.drawable.rounded_phone_android,
                    )
                } else {
                    state.peers.forEach { peer ->
                        val connected = peer.id in state.connectedPeerIds
                        val count = peer.allowedPcs.count { fp -> machines.any { it.pc.fingerprint == fp } }
                        val lastSeen = if (peer.lastSeenAt > 0L) {
                            DateUtils.getRelativeTimeSpanString(peer.lastSeenAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
                        } else {
                            stringResource(R.string.relays_never_seen)
                        }
                        val status = if (connected) stringResource(R.string.status_online) else lastSeen
                        val pcsText = pluralStringResource(R.plurals.relays_target_count, count, count)
                        ToolRow(
                            title = peer.name.ifEmpty { peer.model.ifEmpty { "Phone" } },
                            summary = "$status · $pcsText",
                            icon = R.drawable.rounded_phone_android,
                            tint = if (connected) Tint.PRIMARY else Tint.SECONDARY,
                            onClick = { editingPeerId = peer.id },
                            trailing = { Icon(painterResource(R.drawable.rounded_chevron_right), null) },
                        )
                    }
                }
            }
        }

        item { Hint(stringResource(R.string.relay_host_hint), Modifier.fillMaxWidth()) }
    }

    val pairing = state.pairing
    if (pairing != null) {
        RelayPairingQrSheet(
            window = pairing,
            onDismiss = { RelayServer.closePairing() },
        )
    }

    if (editingPeer != null) {
        RelayPeerSheet(
            peer = editingPeer,
            machines = machines,
            onDismiss = { editingPeerId = null },
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RelayPairingQrSheet(
    window: RelayPairingWindow,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
    val now by rememberClockState(enabled = true, periodMs = 1_000L, read = System::currentTimeMillis)
    val remainingSec = ((window.expiresAt - now) / 1000L).coerceAtLeast(0L)
    val qrBitmap = remember(window.uri) {
        runCatching { QrEncoder.encode(window.uri).toBitmap(modulePx = 10, quietModules = 3).asImageBitmap() }.getOrNull()
    }

    DisposableEffect(Unit) {
        onDispose { RelayServer.closePairing() }
    }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = cs.surfaceContainerHigh) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(stringResource(R.string.relay_host_pair_title), style = Expressive.wide(24.sp), textAlign = TextAlign.Center)
            Text(
                stringResource(R.string.relay_host_pair_body),
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
            if (qrBitmap != null) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(24.dp))
                        .background(Color.White)
                        .padding(14.dp),
                ) {
                    Image(
                        bitmap = qrBitmap,
                        contentDescription = stringResource(R.string.relay_host_pair_title),
                        modifier = Modifier.size(240.dp),
                    )
                }
            }
            Text(
                stringResource(R.string.relay_host_pair_expires, clockText(remainingSec)),
                style = Expressive.live(14.sp),
                color = cs.onSurfaceVariant,
            )
            TonalPill(
                stringResource(R.string.relay_host_copy_link),
                onClick = {
                    val cm = ctx.getSystemService(ClipboardManager::class.java)
                    cm?.setPrimaryClip(ClipData.newPlainText("ii-relay", window.uri))
                    Toast.makeText(ctx, R.string.relay_host_link_copied, Toast.LENGTH_SHORT).show()
                },
                icon = R.drawable.rounded_content_copy,
                height = 48.dp,
                modifier = Modifier.fillMaxWidth(),
            )
            DashedPill(
                stringResource(R.string.cancel),
                onClick = onDismiss,
                height = 46.dp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RelayPeerSheet(
    peer: RelayClientPeer,
    machines: List<PcEntry>,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
    var confirmRevoke by remember { mutableStateOf(false) }

    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = cs.surfaceContainerHigh) {
        Column(
            Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Text(peer.name.ifEmpty { peer.model.ifEmpty { "Phone" } }, style = Expressive.wide(24.sp), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (peer.model.isNotEmpty() && peer.model != peer.name) {
                Text(peer.model, style = MaterialTheme.typography.bodyMedium, color = cs.onSurfaceVariant)
            }
            GroupHeader(stringResource(R.string.relay_host_pcs_header))
            CardGroup {
                if (machines.isEmpty()) {
                    ToolRow(
                        title = stringResource(R.string.relays_no_pcs),
                        icon = R.drawable.rounded_desktop_access_disabled,
                    )
                } else {
                    machines.forEach { m ->
                        val fp = m.pc.fingerprint
                        val hasWol = Wake.availableFor(ctx, fp)
                        val checked = fp in peer.allowedPcs
                        SwitchRow(
                            title = m.pc.name.ifEmpty { "PC" },
                            checked = checked && hasWol,
                            onCheckedChange = { on ->
                                val next = if (on) peer.allowedPcs + fp else peer.allowedPcs - fp
                                RelayServer.setPeerAllowedPcs(ctx, peer.id, next)
                            },
                            icon = R.drawable.rounded_desktop_windows,
                            enabled = hasWol,
                            summary = if (hasWol) null else stringResource(R.string.relay_host_pc_no_wol),
                        )
                    }
                }
            }
            if (!confirmRevoke) {
                FilledPill(
                    stringResource(R.string.relay_host_revoke),
                    onClick = { confirmRevoke = true },
                    icon = R.drawable.rounded_link_off,
                    container = cs.errorContainer,
                    content = cs.onErrorContainer,
                    height = 50.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                ExpressiveCard(cs.errorContainer, cs.onErrorContainer, radius = 24.dp) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(stringResource(R.string.relay_host_revoke_confirm), style = MaterialTheme.typography.bodyMedium)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            FilledPill(
                                stringResource(R.string.relay_host_revoke),
                                onClick = {
                                    RelayServer.revokePeer(ctx, peer.id)
                                    onDismiss()
                                },
                                container = cs.error,
                                content = cs.onError,
                                height = 44.dp,
                                modifier = Modifier.weight(1f),
                            )
                            DashedPill(
                                stringResource(R.string.cancel),
                                onClick = { confirmRevoke = false },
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
