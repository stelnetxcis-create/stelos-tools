package dev.ii.tools.wear

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.wear.tiles.TileService
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import java.util.UUID

data class WatchPcEntry(
    val id: String,
    val name: String,
    val online: Boolean,
    val selected: Boolean,
)

data class WatchState(
    val receivedAtMs: Long = 0L,
    val phoneConnected: Boolean = false,
    val authorized: Boolean = false,
    val pcId: String = "",
    val pcName: String = "",
    val online: Boolean = false,
    val locked: Boolean = false,
    val canLock: Boolean = false,
    val canUnlock: Boolean = false,
    val canWake: Boolean = false,
    val viaRelay: Boolean = false,
    val canMedia: Boolean = false,
    val canAudio: Boolean = false,
    val mediaTitle: String = "",
    val mediaArtist: String = "",
    val playing: Boolean = false,
    val volume: Float = -1f,
    val muted: Boolean = false,
    val pcs: List<WatchPcEntry> = emptyList(),
) {
    fun isExpired(nowMs: Long = System.currentTimeMillis()): Boolean =
        receivedAtMs == 0L || nowMs - receivedAtMs > 60_000L
}

data class WatchAck(val reqId: String, val ok: Boolean, val code: String, val atMs: Long)

object WatchClient {
    const val PATH_CMD = "/ii/wear/cmd"
    const val PATH_STATE = "/ii/wear/state"
    const val PATH_ACK = "/ii/wear/ack"
    const val PATH_ART = "/ii/wear/art"

    private val _state = MutableStateFlow(WatchState())
    val state: StateFlow<WatchState> = _state.asStateFlow()

    private val _art = MutableStateFlow<Bitmap?>(null)
    val art: StateFlow<Bitmap?> = _art.asStateFlow()

    private val _ack = MutableStateFlow<WatchAck?>(null)
    val ack: StateFlow<WatchAck?> = _ack.asStateFlow()

    suspend fun requestState(ctx: Context): Boolean = sendCommand(ctx, "state", _state.value.pcId)

    /** Sends one enumerated action to the connected phone. Never auto-retries on timeout. */
    suspend fun sendCommand(ctx: Context, action: String, pcId: String, arg: String? = null): Boolean {
        return runCatching {
            val nodes = Wearable.getNodeClient(ctx).connectedNodes.await()
            val phone = nodes.firstOrNull()
            if (phone == null) {
                _state.value = _state.value.copy(phoneConnected = false)
                return false
            }
            val payload = JSONObject()
                .put("reqId", UUID.randomUUID().toString())
                .put("ts", System.currentTimeMillis())
                .put("pcId", pcId)
                .put("action", action)
                .apply { if (arg != null) put("arg", arg) }
                .toString()
                .toByteArray()
            Wearable.getMessageClient(ctx).sendMessage(phone.id, PATH_CMD, payload).await()
            true
        }.getOrElse {
            _state.value = _state.value.copy(phoneConnected = false)
            false
        }
    }

    internal fun onStateMessage(ctx: Context, raw: ByteArray) {
        val o = runCatching { JSONObject(String(raw)) }.getOrNull() ?: return
        val pcsArr = o.optJSONArray("pcs")
        val pcs = if (pcsArr != null) {
            List(pcsArr.length()) { i ->
                val p = pcsArr.getJSONObject(i)
                WatchPcEntry(
                    id = p.optString("id"),
                    name = p.optString("name"),
                    online = p.optBoolean("online"),
                    selected = p.optBoolean("selected"),
                )
            }
        } else {
            emptyList()
        }
        _state.value = WatchState(
            receivedAtMs = System.currentTimeMillis(),
            phoneConnected = true,
            authorized = o.optBoolean("authorized", false),
            pcId = o.optString("pcId"),
            pcName = o.optString("pcName"),
            online = o.optBoolean("online", false),
            locked = o.optBoolean("locked", false),
            canLock = o.optBoolean("canLock", false),
            canUnlock = o.optBoolean("canUnlock", false),
            canWake = o.optBoolean("canWake", false),
            viaRelay = o.optBoolean("viaRelay", false),
            canMedia = o.optBoolean("canMedia", false),
            canAudio = o.optBoolean("canAudio", false),
            mediaTitle = o.optString("mediaTitle"),
            mediaArtist = o.optString("mediaArtist"),
            playing = o.optBoolean("playing", false),
            volume = o.optDouble("volume", -1.0).toFloat(),
            muted = o.optBoolean("muted", false),
            pcs = pcs,
        )
        runCatching {
            TileService.getUpdater(ctx).requestUpdate(PcControlTileService::class.java)
        }
    }

    internal fun onArtMessage(raw: ByteArray) {
        _art.value = if (raw.isEmpty()) null else runCatching {
            BitmapFactory.decodeByteArray(raw, 0, raw.size)
        }.getOrNull()
    }

    internal fun onAckMessage(raw: ByteArray) {
        val o = runCatching { JSONObject(String(raw)) }.getOrNull() ?: return
        _ack.value = WatchAck(
            reqId = o.optString("reqId"),
            ok = o.optBoolean("ok", false),
            code = o.optString("code"),
            atMs = System.currentTimeMillis(),
        )
    }
}

class WatchMessageListenerService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        when (event.path) {
            WatchClient.PATH_STATE -> WatchClient.onStateMessage(applicationContext, event.data)
            WatchClient.PATH_ART -> WatchClient.onArtMessage(event.data)
            WatchClient.PATH_ACK -> WatchClient.onAckMessage(event.data)
        }
    }
}
