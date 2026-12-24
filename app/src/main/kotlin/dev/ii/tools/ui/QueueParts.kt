package dev.ii.tools.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialShapes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.ii.tools.R
import dev.ii.tools.media.PcMedia
import dev.ii.tools.media.PcQueue
import dev.ii.tools.media.PcQueueData
import dev.ii.tools.media.QueueTrack
import dev.ii.tools.ui.theme.Expressive

private const val QUEUE_PAGE = 50

/** The shell sends at most 400 rows; the played ones before the current take a few. */
private const val QUEUE_MAX = 350

/** The colours of a queue's rows: the scheme's in the sheet, the cover's in Media Mode. */
data class QueueColors(val row: Color, val onRow: Color, val current: Color, val onCurrent: Color)

/** Keeps the PC's queue coming, [after] rows past the current one, while this is on screen. */
@Composable
fun WatchPcQueue(after: Int) {
    val owner = remember { Any() }
    LifecycleResumeEffect(after) {
        PcQueue.watch(owner, after)
        onPauseOrDispose { PcQueue.unwatch(owner) }
    }
}

/** What plays next, at the foot of the home's media card; opens the whole queue. */
@Composable
fun QueueNextRow(contentColor: Color, onOpen: () -> Unit, modifier: Modifier = Modifier) {
    WatchPcQueue(after = 3)
    val queue by PcQueue.queue.collectAsStateWithLifecycle()
    val haptics = LocalHapticFeedback.current
    val next = queue?.next
    // The room is kept while the first answer is on its way: the card does not grow under a finger.
    Row(
        modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clip(CircleShape)
            .background(contentColor.copy(alpha = 0.12f))
            .clickable(onClickLabel = stringResource(R.string.pcqueue_open)) {
                haptics.performHapticFeedback(HapticFeedbackType.VirtualKey)
                onOpen()
            }
            .padding(start = 6.dp, end = 14.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        QueueCover(next?.art.orEmpty(), current = false, playing = false, size = 36, tint = contentColor)
        Column(Modifier.weight(1f)) {
            Caption(stringResource(R.string.pcqueue_next), color = contentColor.copy(alpha = 0.8f))
            Text(
                when {
                    next != null -> listOf(next.title, next.artist).filter { it.isNotEmpty() }.joinToString(" · ")
                    queue != null -> stringResource(R.string.pcqueue_end)
                    else -> ""
                },
                style = Expressive.title(13.sp),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(painterResource(R.drawable.rounded_queue_music), null, Modifier.size(20.dp))
    }
}

/** The PC's queue over the home. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun QueueSheet(playing: Boolean, onDismiss: () -> Unit) {
    val cs = MaterialTheme.colorScheme
    val queue by PcQueue.queue.collectAsStateWithLifecycle()
    val state = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded))
    ModalBottomSheet(onDismissRequest = onDismiss, sheetState = state, containerColor = cs.surfaceContainerHigh) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(0.86f).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Row(Modifier.padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.pcqueue_title), style = Expressive.wide(26.sp), modifier = Modifier.weight(1f))
                queue?.let { QueuePosition(it, cs.onSurfaceVariant) }
            }
            QueueList(
                playing = playing,
                colors = QueueColors(Layer.field, cs.onSurface, cs.secondaryContainer, cs.onSecondaryContainer),
                modifier = Modifier.weight(1f).clip(RoundedCornerShape(topStart = Radius.row, topEnd = Radius.row)),
                contentPadding = PaddingValues(bottom = 32.dp),
            )
        }
    }
}

/** "12 of 87", without the total while the player still adds songs by itself. */
@Composable
fun QueuePosition(queue: PcQueueData, color: Color) {
    if (queue.index < 0) return
    Text(
        if (queue.more) "${queue.index + 1}" else stringResource(R.string.pcqueue_position, queue.index + 1, queue.total),
        style = Expressive.digitsSoft(16.sp),
        color = color,
    )
}

/** The rows of the queue; a tap plays that one on the PC. Asks for more as the end nears. */
@Composable
fun QueueList(playing: Boolean, colors: QueueColors, modifier: Modifier = Modifier, contentPadding: PaddingValues = PaddingValues(0.dp)) {
    val data by PcQueue.queue.collectAsStateWithLifecycle()
    var after by remember { mutableIntStateOf(QUEUE_PAGE) }
    WatchPcQueue(after)

    val queue = data
    if (queue == null || queue.items.isEmpty()) {
        Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            // Null is the answer still on its way: saying "nothing" would only flash.
            if (queue != null) Text(stringResource(R.string.pcqueue_empty), style = MaterialTheme.typography.bodyMedium, color = colors.onRow.copy(alpha = 0.7f))
        }
        return
    }

    val haptics = LocalHapticFeedback.current
    val currentId = queue.current?.id
    // Opens on what plays, one played row above it for context.
    val list = rememberLazyListState(initialFirstVisibleItemIndex = (queue.index - queue.start - 1).coerceAtLeast(0))
    var followed by remember { mutableStateOf(currentId) }
    LaunchedEffect(currentId) {
        val before = followed
        followed = currentId
        if (before == currentId || currentId == null) return@LaunchedEffect
        val visible: List<Any?> = list.layoutInfo.visibleItemsInfo.map { it.key }
        // The next track brings the list along only when the last one was in view and the new
        // one is not: whoever is browsing further down, or just tapped a row, stays there.
        val at = queue.index - queue.start
        if (before in visible && currentId !in visible) list.animateScrollToItem((at - 1).coerceAtLeast(0))
    }
    LaunchedEffect(queue.items.size, queue.beyond) {
        if (queue.beyond == 0) return@LaunchedEffect
        snapshotFlow { list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0 }.collect { last ->
            val loaded = queue.items.size - (queue.index - queue.start) - 1
            if (last >= queue.items.size - 12) after = (loaded + QUEUE_PAGE).coerceIn(after, QUEUE_MAX)
        }
    }

    LazyColumn(modifier.fillMaxSize(), state = list, contentPadding = contentPadding, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        itemsIndexed(queue.items, key = { _, it -> it.id }, contentType = { _, _ -> "track" }) { i, track ->
            val current = track.id == currentId
            QueueRow(
                track = track,
                current = current,
                playing = current && playing,
                played = i < queue.index - queue.start,
                colors = colors,
                onClick = {
                    haptics.performHapticFeedback(HapticFeedbackType.SegmentTick)
                    if (current) PcMedia.command(if (playing) "pause" else "play") else PcQueue.select(track.id)
                },
                modifier = Modifier.animateItem(),
            )
        }
        if (queue.beyond > 0 && after >= QUEUE_MAX) item(contentType = "more") {
            Text(
                stringResource(R.string.pcqueue_beyond, queue.beyond),
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onRow.copy(alpha = 0.7f),
                modifier = Modifier.padding(16.dp),
            )
        }
    }
}

@Composable
private fun QueueRow(track: QueueTrack, current: Boolean, playing: Boolean, played: Boolean, colors: QueueColors, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val corner by animateDpAsState(if (current) Radius.row else Radius.join, MaterialTheme.motionScheme.defaultSpatialSpec(), label = "queue_corner")
    val fill by animateColorAsState(if (current) colors.current else colors.row, MaterialTheme.motionScheme.defaultEffectsSpec(), label = "queue_fill")
    val ink = if (current) colors.onCurrent else colors.onRow
    val action = stringResource(
        when {
            !current -> R.string.pcqueue_play
            playing -> R.string.pcmedia_pause
            else -> R.string.pcmedia_play
        },
    )
    Row(
        modifier
            .fillMaxWidth()
            // The spring overshoots, and a negative corner is an exception.
            .clip(RoundedCornerShape(corner.coerceAtLeast(0.dp)))
            .background(fill)
            .clickable(onClickLabel = action, onClick = onClick)
            .semantics { selected = current }
            .padding(start = 10.dp, end = 16.dp, top = 9.dp, bottom = 9.dp)
            .alpha(if (played) 0.6f else 1f),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        QueueCover(track.art, current, playing, size = 46, tint = ink)
        Column(Modifier.weight(1f)) {
            Text(track.title, style = Expressive.title(16.sp), color = ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (track.artist.isNotEmpty()) {
                Text(track.artist, style = MaterialTheme.typography.bodyMedium, color = ink.copy(alpha = 0.75f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (track.length > 0) Text(clockText(track.length / 1000), style = Expressive.digitsSoft(13.sp), color = ink.copy(alpha = 0.75f))
    }
}

/** A row's cover: square, scalloped with the player's state over it when it is the current one. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun QueueCover(art: String, current: Boolean, playing: Boolean, size: Int, tint: Color) {
    val ctx = LocalContext.current
    val cover by produceState(PcQueue.coverNow(art), art) {
        value = PcQueue.coverNow(art)
        if (value == null) value = PcQueue.cover(ctx, art)
    }
    StateShape(
        active = current,
        size = size.dp,
        color = tint.copy(alpha = 0.14f),
        on = MaterialShapes.Cookie9Sided,
        off = if (size < 40) MaterialShapes.Circle else MaterialShapes.Square,
    ) {
        cover?.let { Image(it, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()) }
        if (current) {
            // The veil is black under white on any cover, light or dark.
            if (cover != null) Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)))
            Icon(
                painterResource(if (playing) R.drawable.rounded_graphic_eq else R.drawable.rounded_play_arrow_fill1),
                null,
                tint = if (cover != null) Color.White else tint,
                modifier = Modifier.size(24.dp),
            )
        } else if (cover == null) {
            Icon(painterResource(R.drawable.rounded_music_note), null, tint = tint.copy(alpha = 0.6f), modifier = Modifier.size((size / 2).dp))
        }
    }
}
