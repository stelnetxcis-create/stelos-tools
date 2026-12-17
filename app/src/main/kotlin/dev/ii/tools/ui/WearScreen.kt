package dev.ii.tools.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ii.tools.R
import dev.ii.tools.link.LinkHub
import dev.ii.tools.ui.theme.Expressive
import dev.ii.tools.wear.WearBridge
import dev.ii.tools.wear.WearPrefs
import kotlinx.coroutines.launch

/**
 * Wear OS companion controls: discovers paired Wear OS watches via Google Play Services
 * Data Layer and lets the user explicitly authorize each watch and each PC (off by default).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun WearScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val watches by WearPrefs.watches(ctx).collectAsStateWithLifecycle()
    val machines by LinkHub.machines.collectAsStateWithLifecycle()
    val selectedPc by LinkHub.pc.collectAsStateWithLifecycle()
    var gmsAvailable by remember { mutableStateOf(true) }

    LaunchedEffect(Unit) {
        gmsAvailable = WearBridge.refreshConnectedWatches(ctx)
    }

    ToolScaffold(title = stringResource(R.string.wear_title), onBack = onBack) {
        item {
            ExpressiveCard(cs.secondaryContainer, cs.onSecondaryContainer, Modifier.height(176.dp)) {
                Ornament(MaterialShapes.Clover4Leaf, 280.dp, cs.secondary, Alignment.TopEnd, x = 100.dp, y = (-80).dp, alpha = 0.16f)
                Column(
                    Modifier.align(Alignment.CenterStart).padding(horizontal = 24.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(painterResource(R.drawable.rounded_watch), null, Modifier.size(36.dp))
                    Text(stringResource(R.string.wear_headline), style = Expressive.wide(22.sp))
                }
            }
        }
        item {
            Hint(
                if (!gmsAvailable) stringResource(R.string.wear_no_gms)
                else stringResource(R.string.wear_body),
            )
        }
        if (gmsAvailable) {
            item {
                FilledPill(
                    stringResource(R.string.wear_refresh),
                    onClick = {
                        scope.launch {
                            gmsAvailable = WearBridge.refreshConnectedWatches(ctx)
                        }
                    },
                    icon = R.drawable.rounded_watch,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        if (watches.isEmpty()) {
            item {
                CardGroup {
                    ToolBlock {
                        Text(stringResource(R.string.wear_empty_title), style = Expressive.title(15.sp))
                        Text(
                            stringResource(R.string.wear_empty_body),
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant,
                        )
                    }
                }
            }
        } else {
            watches.forEach { watch ->
                item(key = "hdr_${watch.nodeId}") {
                    GroupHeader(
                        if (watch.connected) "${watch.name} · ${stringResource(R.string.wear_connected)}"
                        else watch.name,
                    )
                }
                item(key = "watch_${watch.nodeId}") {
                    CardGroup {
                        SwitchRow(
                            title = stringResource(R.string.wear_allow_watch),
                            checked = watch.authorized,
                            onCheckedChange = { on ->
                                WearPrefs.setWatchAuthorized(ctx, watch.nodeId, on, selectedPc?.fingerprint)
                                WearBridge.pushState(ctx, watch.nodeId)
                            },
                            icon = R.drawable.rounded_watch,
                            summary = stringResource(R.string.wear_allow_watch_body),
                        )
                        if (watch.authorized) {
                            machines.forEach { entry ->
                                val fp = entry.pc.fingerprint
                                SwitchRow(
                                    title = entry.pc.name.ifBlank { fp.take(8) },
                                    checked = fp !in watch.revokedPcs,
                                    onCheckedChange = { on ->
                                        WearPrefs.setPcAllowed(ctx, watch.nodeId, fp, on)
                                        WearBridge.pushState(ctx, watch.nodeId)
                                    },
                                    icon = R.drawable.rounded_desktop_windows,
                                    summary = stringResource(R.string.wear_allow_pc_body),
                                )
                            }
                        }
                    }
                }
            }
        }

        item { Hint(stringResource(R.string.wear_security_hint)) }
    }
}
