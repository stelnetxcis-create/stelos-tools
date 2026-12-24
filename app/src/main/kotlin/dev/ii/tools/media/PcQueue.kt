package dev.ii.tools.media

import android.content.Context
import android.graphics.ImageDecoder
import android.os.Handler
import android.os.Looper
import android.util.LruCache
import androidx.compose.runtime.Immutable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import dev.ii.tools.link.LinkHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** A row of the PC's queue; [id] names the row, not the song (a song may be queued twice). */
@Immutable
data class QueueTrack(val id: String, val title: String, val artist: String, val length: Long, val art: String)

/** The rows around the current one: [index] and [start] count from the first row of the whole queue. */
@Immutable
data class PcQueueData(val index: Int, val total: Int, val start: Int, val more: Boolean, val items: List<QueueTrack>) {
    val current: QueueTrack? get() = items.getOrNull(index - start)
    val next: QueueTrack? get() = items.getOrNull(index - start + 1)

    /** Rows of the queue that come after the last one here. */
    val beyond: Int get() = (total - start - items.size).coerceAtLeast(0)

    /** The same queue with row [id] playing; null when it is not one of the rows here. */
    fun playing(id: String): PcQueueData? =
        items.indexOfFirst { it.id == id }.takeIf { it >= 0 }?.let { copy(index = start + it) }

    companion object {
        fun parse(m: JSONObject): PcQueueData? {
            if (!m.optBoolean("on")) return null
            val rows = m.optJSONArray("items") ?: return null
            val items = List(rows.length()) { rows.getJSONObject(it) }.map {
                QueueTrack(it.optString("id"), it.optString("title"), it.optString("artist"), it.optLong("length"), it.optString("art"))
            }
            // The rows are keyed by id on screen, where a repeated key is a crash.
            if (items.any { it.id.isEmpty() } || items.distinctBy { it.id }.size != items.size) return null
            return PcQueueData(m.optInt("index", -1), m.optInt("total"), m.optInt("start"), m.optBoolean("more"), items)
        }
    }
}

/**
 * The play queue of the PC's player (PROTOCOL.md, "The PC's queue"), for players that share
 * one (ii Music). The shell sends it only while something here shows it ([watch]), and each
 * cover only when its row is on screen ([cover]).
 */
object PcQueue {
    private const val COVERS_KEEP = 300
    private const val ASK_DELAY_MS = 60L

    /** Going from the home to Media Mode pauses one and then resumes the other. */
    private const val UNWATCH_DELAY_MS = 1_500L

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** Who shows the queue, and how many rows after the current one each wants. Main thread. */
    private val watchers = HashMap<Any, Int>()
    private var asked = -1

    /** The controlled PC is sending the queue. */
    internal val isWatching: Boolean get() = asked >= 0

    /** What the PC last said, to go back to when it refuses a choice shown before its answer. */
    private var confirmed: PcQueueData? = null
    private val _queue = MutableStateFlow<PcQueueData?>(null)
    val queue: StateFlow<PcQueueData?> = _queue.asStateFlow()

    fun watch(owner: Any, after: Int) {
        watchers[owner] = after
        sync()
    }

    fun unwatch(owner: Any) {
        watchers.remove(owner)
        main.removeCallbacks(syncLater)
        main.postDelayed(syncLater, UNWATCH_DELAY_MS)
    }

    private val syncLater = Runnable { sync() }

    private fun sync() {
        val after = watchers.values.maxOrNull() ?: -1
        if (after == asked || !LinkHub.supportsPcQueue()) return
        asked = after
        LinkHub.send("pcQueue", JSONObject().put("a", "watch").put("on", after >= 0).put("after", after.coerceAtLeast(0)))
    }

    /** The `pcQueue` topic, from the socket thread. */
    fun update(m: JSONObject) {
        val data = runCatching { PcQueueData.parse(m) }.getOrNull()
        main.post {
            confirmed = data
            _queue.value = data
            if (askAgain && data != null) {
                askAgain = false
                toAsk += waiting.keys
                main.post(askCovers)
            }
        }
    }

    /** Plays [id] on the PC. Shown at once; the shell's push confirms it. */
    fun select(id: String) {
        _queue.value = _queue.value?.playing(id) ?: return
        scope.launch {
            val refused = LinkHub.run("pcQueue", JSONObject().put("a", "select").put("id", id)) != null
            if (refused) _queue.value = confirmed
        }
    }

    /** The controlled PC (re)connected, or another one was picked. */
    internal fun onShellHello() {
        main.post {
            asked = -1
            askAgain = true
            sync()
        }
    }

    internal fun onLinkLost() {
        main.post {
            asked = -1
            confirmed = null
            _queue.value = null
        }
    }

    // ── Covers ────────────────────────────────────────────────────────────
    private val memory = LruCache<String, ImageBitmap>(64)
    private val arrived = MutableSharedFlow<String>(extraBufferCapacity = 256)

    /** Covers with a row on screen waiting for them, and by how many. Main thread. */
    private val waiting = HashMap<String, Int>()
    private val toAsk = LinkedHashSet<String>()
    private var askAgain = false

    fun coverNow(name: String): ImageBitmap? = if (name.isEmpty()) null else memory.get(name)

    /** The cover [name], waiting for the PC to send it when it is not kept here. Main thread. */
    suspend fun cover(c: Context, name: String): ImageBitmap? {
        if (name.isEmpty()) return null
        val app = c.applicationContext
        load(app, name)?.let { return it }
        waiting[name] = (waiting[name] ?: 0) + 1
        try {
            arrived.onSubscription { ask(name) }.first { it == name }
        } finally {
            val left = (waiting[name] ?: 1) - 1
            if (left > 0) waiting[name] = left else waiting.remove(name)
        }
        return load(app, name)
    }

    /** A fling over many rows makes one request. */
    private fun ask(name: String) {
        toAsk += name
        main.removeCallbacks(askCovers)
        main.postDelayed(askCovers, ASK_DELAY_MS)
    }

    private val askCovers = Runnable {
        val names = toAsk.filter { it in waiting }
        toAsk.clear()
        names.chunked(64).forEach { LinkHub.send("pcQueue", JSONObject().put("a", "art").put("keys", JSONArray(it))) }
    }

    /** A cover the shell sent (purpose `pcQueueArt`, named by its hash). */
    fun coverReceived(c: Context, file: File, name: String): Boolean {
        val dir = dir(c)
        val safe = name.filter { it.isLetterOrDigit() }.ifEmpty { return false }
        val target = File(dir, safe)
        if (!file.renameTo(target) && runCatching { file.copyTo(target, overwrite = true) }.isFailure) return false
        dir.listFiles()?.takeIf { it.size > COVERS_KEEP + 50 }
            ?.sortedByDescending { it.lastModified() }?.drop(COVERS_KEEP)?.forEach { it.delete() }
        arrived.tryEmit(safe)
        return true
    }

    private suspend fun load(app: Context, name: String): ImageBitmap? = memory.get(name) ?: withContext(Dispatchers.IO) {
        val f = File(dir(app), name)
        if (!f.isFile) return@withContext null
        runCatching { ImageDecoder.decodeBitmap(ImageDecoder.createSource(f)).asImageBitmap() }
            .getOrNull()?.also { memory.put(name, it) }
    }

    private fun dir(c: Context) = File(c.cacheDir, "pcqueue").apply { mkdirs() }
}
