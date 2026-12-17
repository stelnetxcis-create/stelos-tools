package dev.ii.tools.wear

import android.graphics.Bitmap
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.rotary.onRotaryScrollEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.wear.compose.foundation.lazy.ScalingLazyColumn
import androidx.wear.compose.foundation.lazy.rememberScalingLazyListState
import androidx.wear.compose.material.Button
import androidx.wear.compose.material.ButtonDefaults
import androidx.wear.compose.material.Chip
import androidx.wear.compose.material.ChipDefaults
import androidx.wear.compose.material.HorizontalPageIndicator
import androidx.wear.compose.material.Icon
import androidx.wear.compose.material.InlineSlider
import androidx.wear.compose.material.MaterialTheme
import androidx.wear.compose.material.PageIndicatorState
import androidx.wear.compose.material.PositionIndicator
import androidx.wear.compose.material.Scaffold
import androidx.wear.compose.material.Text
import androidx.wear.compose.material.TimeText
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Wear OS companion app:
 * - Page 0: Native-style media & quick controls hero over scrimmed album art (zero scrolling).
 * - Page 1: PC volume slider (+ rotary crown), mute, lock/unlock, and PC switcher.
 */
class WearMainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                WearRoot()
            }
        }
    }
}

@Composable
private fun WearRoot() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by WatchClient.state.collectAsStateWithLifecycle()
    val art by WatchClient.art.collectAsStateWithLifecycle()
    val ack by WatchClient.ack.collectAsStateWithLifecycle()
    val pagerState = rememberPagerState(pageCount = { 2 })
    val focusRequester = remember { FocusRequester() }
    var crownVolToast by remember { mutableStateOf<Int?>(null) }

    LaunchedEffect(Unit) {
        WatchClient.requestState(ctx)
        focusRequester.requestFocus()
    }
    LaunchedEffect(crownVolToast) {
        if (crownVolToast != null) {
            delay(1400)
            crownVolToast = null
        }
    }

    val pageIndicatorState = remember(pagerState) {
        object : PageIndicatorState {
            override val pageOffset: Float get() = pagerState.currentPageOffsetFraction
            override val selectedPage: Int get() = pagerState.currentPage
            override val pageCount: Int get() = pagerState.pageCount
        }
    }

    Scaffold(
        timeText = { TimeText() },
        pageIndicator = {
            HorizontalPageIndicator(
                pageIndicatorState = pageIndicatorState,
                modifier = Modifier.padding(bottom = 4.dp),
            )
        },
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onRotaryScrollEvent { ev ->
                if (state.online && state.canAudio) {
                    val delta = if (ev.verticalScrollPixels > 0f) 0.05f else -0.05f
                    val cur = if (state.volume >= 0f) state.volume else 0.5f
                    crownVolToast = ((cur + delta).coerceIn(0f, 1.5f) * 100f).roundToInt()
                    scope.launch { WatchClient.sendCommand(ctx, "volume_delta", state.pcId, delta.toString()) }
                    true
                } else {
                    false
                }
            }
            .focusRequester(focusRequester)
            .focusable(),
    ) {
        HorizontalPager(state = pagerState, modifier = Modifier.fillMaxSize()) { page ->
            when (page) {
                0 -> MediaHeroPage(
                    state = state,
                    art = art,
                    ack = ack,
                    crownVolToast = crownVolToast,
                    onCommand = { action, arg ->
                        scope.launch { WatchClient.sendCommand(ctx, action, state.pcId, arg) }
                    },
                    onOpenControls = {
                        scope.launch { pagerState.animateScrollToPage(1) }
                    },
                )
                else -> ControlsPage(
                    state = state,
                    onCommand = { action, pcId, arg ->
                        scope.launch { WatchClient.sendCommand(ctx, action, pcId, arg) }
                    },
                    onRefresh = {
                        scope.launch { WatchClient.requestState(ctx) }
                    },
                )
            }
        }
    }
}

@Composable
private fun MediaHeroPage(
    state: WatchState,
    art: Bitmap?,
    ack: WatchAck?,
    crownVolToast: Int?,
    onCommand: (action: String, arg: String?) -> Unit,
    onOpenControls: () -> Unit,
) {
    val surfaceButton = Color(0xCC2A2B30)
    val playRadius by animateDpAsState(if (state.playing) 18.dp else 31.dp, label = "playShape")

    val headline = when {
        !state.phoneConnected -> stringResource(R.string.status_phone_disconnected)
        !state.authorized -> stringResource(R.string.status_unauthorized)
        !state.online -> stringResource(R.string.status_pc_offline)
        state.locked -> stringResource(R.string.status_locked)
        state.mediaTitle.isBlank() -> stringResource(R.string.status_no_media)
        else -> state.mediaTitle
    }
    val subtitle = when {
        crownVolToast != null -> "${stringResource(R.string.section_volume)} · $crownVolToast%"
        ack != null && System.currentTimeMillis() - ack.atMs < 7_000L && ack.code.isNotEmpty() -> when (ack.code) {
            "pending_approval" -> stringResource(R.string.ack_pending_approval)
            "open_app" -> stringResource(R.string.ack_open_app)
            "wake_sent" -> stringResource(R.string.ack_wake_sent)
            "wake_relay_sent" -> stringResource(R.string.ack_wake_relay_sent)
            "wake_failed" -> stringResource(R.string.ack_wake_failed)
            "offline" -> stringResource(R.string.ack_offline)
            "unauthorized", "pc_unauthorized" -> stringResource(R.string.ack_unauthorized)
            else -> if (!ack.ok) stringResource(R.string.ack_failed) else state.mediaArtist
        }
        !state.online && state.canWake -> stringResource(if (state.viaRelay) R.string.wake_via_relay else R.string.wake_lan)
        state.online && !state.locked && state.mediaArtist.isNotBlank() -> state.mediaArtist
        state.pcName.isNotBlank() -> state.pcName
        else -> ""
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        // Full-bleed album art backdrop with dark radial scrim for crisp readability.
        if (art != null && state.online && !state.locked) {
            Image(
                bitmap = art.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            0f to Color.Black.copy(alpha = 0.72f),
                            0.45f to Color.Black.copy(alpha = 0.50f),
                            1f to Color.Black.copy(alpha = 0.88f),
                        ),
                    ),
            )
        }

        Column(
            Modifier
                .fillMaxSize()
                .padding(top = 26.dp, bottom = 14.dp, start = 12.dp, end = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Top: track title + artist/PC subtitle.
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    text = headline,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Medium,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    textAlign = TextAlign.Center,
                )
                if (subtitle.isNotBlank()) {
                    Text(
                        text = subtitle,
                        fontSize = 11.sp,
                        color = if (crownVolToast != null) MaterialTheme.colors.primary else Color(0xFFBDC4CC),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                }
            }

            // Center: Wake PC hero when offline & wakeable, else Prev · Play/Pause · Next.
            if (!state.online && state.canWake) {
                Button(
                    onClick = { onCommand("wake", null) },
                    shape = CircleShape,
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = MaterialTheme.colors.primary,
                        contentColor = MaterialTheme.colors.onPrimary,
                    ),
                    modifier = Modifier.size(68.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.rounded_power_settings_new),
                        contentDescription = stringResource(R.string.action_wake),
                        modifier = Modifier.size(32.dp),
                    )
                }
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    val mediaEnabled = state.online && state.canMedia && !state.locked
                    Button(
                        onClick = { onCommand("media_prev", null) },
                        enabled = mediaEnabled,
                        colors = ButtonDefaults.buttonColors(backgroundColor = surfaceButton, contentColor = Color.White),
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.rounded_skip_previous_fill1),
                            contentDescription = null,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                    Button(
                        onClick = { onCommand("media_play_pause", null) },
                        enabled = mediaEnabled,
                        shape = RoundedCornerShape(playRadius),
                        colors = ButtonDefaults.buttonColors(
                            backgroundColor = if (state.playing) MaterialTheme.colors.primary else surfaceButton,
                            contentColor = if (state.playing) MaterialTheme.colors.onPrimary else Color.White,
                        ),
                        modifier = Modifier.size(62.dp),
                    ) {
                        Icon(
                            painterResource(if (state.playing) R.drawable.rounded_pause_fill1 else R.drawable.rounded_play_arrow_fill1),
                            contentDescription = null,
                            modifier = Modifier.size(30.dp),
                        )
                    }
                    Button(
                        onClick = { onCommand("media_next", null) },
                        enabled = mediaEnabled,
                        colors = ButtonDefaults.buttonColors(backgroundColor = surfaceButton, contentColor = Color.White),
                        modifier = Modifier.size(44.dp),
                    ) {
                        Icon(
                            painterResource(R.drawable.rounded_skip_next_fill1),
                            contentDescription = null,
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }
            }

            // Bottom curved row: Volume/Mute · Lock/Unlock · More controls.
            Row(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Button(
                    onClick = {
                        if (state.online && state.canAudio && !state.locked) onCommand("mute_toggle", null)
                        else onOpenControls()
                    },
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (state.muted) MaterialTheme.colors.error else surfaceButton,
                        contentColor = Color.White,
                    ),
                    shape = CircleShape,
                    modifier = Modifier.width(44.dp).height(32.dp),
                ) {
                    Icon(
                        painterResource(if (state.muted) R.drawable.rounded_volume_off else R.drawable.rounded_volume_up),
                        contentDescription = stringResource(R.string.action_mute),
                        modifier = Modifier.size(18.dp),
                    )
                }

                val lockAction = if (state.locked) "request_unlock" else "lock"
                val lockEnabled = state.online && ((state.locked && state.canUnlock) || (!state.locked && state.canLock))
                Button(
                    onClick = { onCommand(lockAction, null) },
                    enabled = lockEnabled,
                    colors = ButtonDefaults.buttonColors(
                        backgroundColor = if (state.locked) MaterialTheme.colors.primary else surfaceButton,
                        contentColor = if (state.locked) MaterialTheme.colors.onPrimary else Color.White,
                    ),
                    shape = CircleShape,
                    modifier = Modifier.padding(top = 6.dp).width(48.dp).height(34.dp),
                ) {
                    Icon(
                        painterResource(if (state.locked) R.drawable.rounded_lock_open_right else R.drawable.rounded_lock),
                        contentDescription = stringResource(if (state.locked) R.string.action_request_unlock else R.string.action_lock),
                        modifier = Modifier.size(18.dp),
                    )
                }

                Button(
                    onClick = onOpenControls,
                    colors = ButtonDefaults.buttonColors(backgroundColor = surfaceButton, contentColor = Color.White),
                    shape = CircleShape,
                    modifier = Modifier.width(44.dp).height(32.dp),
                ) {
                    Icon(
                        painterResource(R.drawable.rounded_more_vert),
                        contentDescription = null,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }
        }
    }
}

@Composable
private fun ControlsPage(
    state: WatchState,
    onCommand: (action: String, pcId: String, arg: String?) -> Unit,
    onRefresh: () -> Unit,
) {
    val listState = rememberScalingLazyListState()
    var sliderVol by remember(state.volume) { mutableFloatStateOf(state.volume.coerceIn(0f, 1f)) }

    Scaffold(
        positionIndicator = { PositionIndicator(scalingLazyListState = listState) },
    ) {
        ScalingLazyColumn(
            state = listState,
            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.fillMaxSize().background(Color.Black),
        ) {
            if (state.online && state.canAudio && !state.locked) {
                item {
                    val pct = "${(sliderVol * 100f).roundToInt()}%"
                    Text(
                        "${stringResource(R.string.section_volume)} · $pct",
                        style = MaterialTheme.typography.caption2,
                        color = MaterialTheme.colors.onSurfaceVariant,
                    )
                }
                item {
                    InlineSlider(
                        value = sliderVol,
                        onValueChange = { v ->
                            sliderVol = v
                            onCommand("volume_set", state.pcId, v.toString())
                        },
                        valueRange = 0f..1f,
                        steps = 19,
                        increaseIcon = { Icon(painterResource(R.drawable.rounded_add), null, Modifier.size(18.dp)) },
                        decreaseIcon = { Icon(painterResource(R.drawable.rounded_remove), null, Modifier.size(18.dp)) },
                        modifier = Modifier.fillMaxWidth().height(42.dp),
                    )
                }
                item {
                    Chip(
                        onClick = { onCommand("mute_toggle", state.pcId, null) },
                        icon = {
                            Icon(
                                painterResource(if (state.muted) R.drawable.rounded_volume_off else R.drawable.rounded_volume_up),
                                null,
                                Modifier.size(20.dp),
                            )
                        },
                        label = { Text(stringResource(if (state.muted) R.string.action_unmute else R.string.action_mute)) },
                        colors = if (state.muted) ChipDefaults.primaryChipColors() else ChipDefaults.secondaryChipColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (!state.online && state.canWake) {
                item {
                    Chip(
                        onClick = { onCommand("wake", state.pcId, null) },
                        icon = { Icon(painterResource(R.drawable.rounded_power_settings_new), null, Modifier.size(20.dp)) },
                        label = { Text(stringResource(R.string.action_wake), maxLines = 1) },
                        secondaryLabel = {
                            Text(stringResource(if (state.viaRelay) R.string.wake_via_relay else R.string.wake_lan))
                        },
                        colors = ChipDefaults.primaryChipColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (state.online && ((state.locked && state.canUnlock) || (!state.locked && state.canLock))) {
                item {
                    Chip(
                        onClick = { onCommand(if (state.locked) "request_unlock" else "lock", state.pcId, null) },
                        icon = {
                            Icon(
                                painterResource(if (state.locked) R.drawable.rounded_lock_open_right else R.drawable.rounded_lock),
                                null,
                                Modifier.size(20.dp),
                            )
                        },
                        label = {
                            Text(
                                stringResource(if (state.locked) R.string.action_request_unlock else R.string.action_lock),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        },
                        colors = if (state.locked) ChipDefaults.primaryChipColors() else ChipDefaults.secondaryChipColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            if (state.pcs.size > 1) {
                item {
                    Text(
                        stringResource(R.string.section_pcs),
                        style = MaterialTheme.typography.caption2,
                        color = MaterialTheme.colors.onSurfaceVariant,
                    )
                }
                items(state.pcs.size) { i ->
                    val entry = state.pcs[i]
                    Chip(
                        onClick = { onCommand("select_pc", entry.id, null) },
                        icon = { Icon(painterResource(R.drawable.rounded_desktop_windows), null, Modifier.size(18.dp)) },
                        label = { Text(entry.name.ifBlank { entry.id.take(8) }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        secondaryLabel = {
                            Text(stringResource(if (entry.online) R.string.status_online else R.string.status_pc_offline))
                        },
                        colors = if (entry.selected) ChipDefaults.primaryChipColors() else ChipDefaults.secondaryChipColors(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            item {
                Chip(
                    onClick = onRefresh,
                    icon = { Icon(painterResource(R.drawable.rounded_refresh), null, Modifier.size(18.dp)) },
                    label = { Text(stringResource(R.string.action_refresh)) },
                    colors = ChipDefaults.secondaryChipColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            item { Spacer(Modifier.height(8.dp)) }
        }
    }
}
