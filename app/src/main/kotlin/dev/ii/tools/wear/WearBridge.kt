package dev.ii.tools.wear

import android.content.Context
import android.graphics.Bitmap
import com.google.android.gms.wearable.MessageEvent
import com.google.android.gms.wearable.Wearable
import com.google.android.gms.wearable.WearableListenerService
import dev.ii.tools.diag.AppLog
import dev.ii.tools.link.LinkHub
import dev.ii.tools.link.LinkStatus
import dev.ii.tools.link.Wake
import dev.ii.tools.media.PcMedia
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Phone-side Wear OS Data Layer bridge.
 *
 * Uses Play Services MessageClient opportunistically: if Play Services is absent on the phone,
 * every call fails cleanly without affecting the rest of the app. Never starts extra periodic
 * PC connections and never executes delayed commands after a reconnect.
 */
object WearBridge {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val validator = WearCommandValidator()
    private val lastArtKey = ConcurrentHashMap<String, String>()

    suspend fun refreshConnectedWatches(ctx: Context): Boolean = runCatching {
        val nodes = Wearable.getNodeClient(ctx).connectedNodes.await()
        WearPrefs.mergeConnectedNodes(ctx, nodes.map { it.id to it.displayName })
        true
    }.getOrDefault(false)

    fun buildStateJson(ctx: Context, nodeId: String): JSONObject {
        val watchAuth = WearPrefs.isWatchAuthorized(ctx, nodeId)
        val status = LinkHub.status.value
        val online = status is LinkStatus.Online && LinkHub.shell.value != null
        val pc = LinkHub.pc.value
        val shell = LinkHub.shell.value
        val active = LinkHub.active.value
        val locked = online && "lock" in active
        val pcAllowed = pc != null && WearPrefs.isPcAllowed(ctx, nodeId, pc.fingerprint)
        val caps = shell?.caps.orEmpty()
        val media = PcMedia.player.value
        val audio = LinkHub.audio.value?.output
        val canWake = pcAllowed && !online && pc != null && Wake.targetsOf(ctx, pc.fingerprint).length() > 0
        val viaRelay = pc != null && LinkHub.hasWakeRelay(pc.fingerprint)

        val pcsArr = JSONArray()
        for (entry in LinkHub.machines.value) {
            if (!WearPrefs.isPcAllowed(ctx, nodeId, entry.pc.fingerprint)) continue
            pcsArr.put(
                JSONObject()
                    .put("id", entry.pc.fingerprint)
                    .put("name", entry.pc.name)
                    .put("online", entry.status is LinkStatus.Online)
                    .put("selected", entry.selected),
            )
        }

        return JSONObject()
            .put("ts", System.currentTimeMillis())
            .put("authorized", watchAuth)
            .put("pcId", if (pcAllowed) pc?.fingerprint.orEmpty() else "")
            .put("pcName", if (pcAllowed) pc?.name.orEmpty() else "")
            .put("online", online && pcAllowed)
            .put("locked", locked && pcAllowed)
            .put("canLock", pcAllowed && online && shell?.actions?.any { it.id == "lock" } == true)
            .put("canUnlock", pcAllowed && online && "unlock" in caps)
            .put("canWake", canWake)
            .put("viaRelay", viaRelay)
            .put("canMedia", pcAllowed && online && "pcMedia" in caps)
            .put("canAudio", pcAllowed && online && "audio" in caps && audio != null)
            .put("mediaTitle", if (pcAllowed && online && media != null) media.title else "")
            .put("mediaArtist", if (pcAllowed && online && media != null) media.artist else "")
            .put("playing", pcAllowed && online && media?.playing == true)
            .put("volume", if (pcAllowed && online && audio != null) audio.vol.toDouble() else -1.0)
            .put("muted", pcAllowed && online && audio?.mute == true)
            .put("pcs", pcsArr)
    }

    fun pushState(ctx: Context, nodeId: String) {
        scope.launch {
            runCatching {
                val payload = buildStateJson(ctx, nodeId).toString().toByteArray()
                Wearable.getMessageClient(ctx).sendMessage(nodeId, WearProtocol.PATH_STATE, payload).await()
                pushArtIfChanged(ctx, nodeId)
            }
        }
    }

    private suspend fun pushArtIfChanged(ctx: Context, nodeId: String) {
        val status = LinkHub.status.value
        val online = status is LinkStatus.Online && LinkHub.shell.value != null
        val pc = LinkHub.pc.value
        val allowed = pc != null && WearPrefs.isPcAllowed(ctx, nodeId, pc.fingerprint)
        val media = if (online && allowed) PcMedia.player.value else null
        val art = media?.art
        val key = if (art != null) "${media.title}|${media.artist}|${art.generationId}" else ""
        if (lastArtKey[nodeId] == key) return
        lastArtKey[nodeId] = key

        val bytes = if (art != null) {
            runCatching {
                val scaled = Bitmap.createScaledBitmap(art, 160, 160, true)
                val out = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 72, out)
                if (scaled !== art) scaled.recycle()
                out.toByteArray()
            }.getOrDefault(ByteArray(0))
        } else {
            ByteArray(0)
        }
        runCatching {
            Wearable.getMessageClient(ctx).sendMessage(nodeId, WearProtocol.PATH_ART, bytes).await()
        }
    }

    fun sendAck(ctx: Context, nodeId: String, reqId: String, ok: Boolean, code: String? = null) {
        scope.launch {
            runCatching {
                val msg = JSONObject().put("reqId", reqId).put("ok", ok)
                if (!code.isNullOrEmpty()) msg.put("code", code)
                Wearable.getMessageClient(ctx).sendMessage(nodeId, WearProtocol.PATH_ACK, msg.toString().toByteArray()).await()
            }
        }
    }

    internal fun handleIncoming(ctx: Context, sourceNodeId: String, rawBytes: ByteArray) {
        WearPrefs.recordSeen(ctx, sourceNodeId)
        val json = runCatching { JSONObject(String(rawBytes)) }.getOrNull() ?: return
        val reqId = json.optString("reqId")
        val action = WearProtocol.Action.fromWire(json.optString("action"))
        if (action == null) {
            sendAck(ctx, sourceNodeId, reqId, false, "invalid_action")
            return
        }
        val pcId = json.optString("pcId")
        val cmd = WearCommand(
            reqId = reqId,
            tsMs = json.optLong("ts", 0L),
            pcId = pcId,
            action = action,
            arg = if (json.has("arg")) json.optString("arg") else null,
        )

        val status = LinkHub.status.value
        val online = status is LinkStatus.Online && LinkHub.shell.value != null
        val pc = LinkHub.pc.value
        val shell = LinkHub.shell.value
        val locked = online && "lock" in LinkHub.active.value
        val caps = shell?.caps.orEmpty()
        val audio = LinkHub.audio.value?.output

        val vCtx = WearValidationContext(
            nowMs = System.currentTimeMillis(),
            watchAuthorized = WearPrefs.isWatchAuthorized(ctx, sourceNodeId),
            pcAuthorized = pcId.isNotEmpty() && WearPrefs.isPcAllowed(ctx, sourceNodeId, pcId),
            selectedPcId = pc?.fingerprint,
            linkOnline = online,
            locked = locked,
            canLock = shell?.actions?.any { it.id == "lock" } == true,
            canUnlock = "unlock" in caps,
            canWake = pc != null && Wake.targetsOf(ctx, pc.fingerprint).length() > 0,
            canMedia = "pcMedia" in caps,
            canAudio = "audio" in caps && audio != null,
        )

        when (val res = validator.validate(cmd, vCtx)) {
            is WearValidationResult.Rejected -> {
                AppLog.w("WearBridge", "rejected ${action.wire} from $sourceNodeId: ${res.code}")
                sendAck(ctx, sourceNodeId, reqId, false, res.code)
                pushState(ctx, sourceNodeId)
                return
            }
            WearValidationResult.Allowed -> Unit
        }

        scope.launch {
            when (action) {
                WearProtocol.Action.STATE -> {
                    sendAck(ctx, sourceNodeId, reqId, true)
                    pushState(ctx, sourceNodeId)
                }
                WearProtocol.Action.SELECT_PC -> {
                    LinkHub.select(pcId)
                    sendAck(ctx, sourceNodeId, reqId, true)
                    pushState(ctx, sourceNodeId)
                }
                WearProtocol.Action.MEDIA_PREV -> {
                    PcMedia.command("previous")
                    sendAck(ctx, sourceNodeId, reqId, true)
                    pushState(ctx, sourceNodeId)
                }
                WearProtocol.Action.MEDIA_PLAY_PAUSE -> {
                    val playing = PcMedia.player.value?.playing == true
                    PcMedia.command(if (playing) "pause" else "play")
                    sendAck(ctx, sourceNodeId, reqId, true)
                    pushState(ctx, sourceNodeId)
                }
                WearProtocol.Action.MEDIA_NEXT -> {
                    PcMedia.command("next")
                    sendAck(ctx, sourceNodeId, reqId, true)
                    pushState(ctx, sourceNodeId)
                }
                WearProtocol.Action.LOCK -> {
                    val err = LinkHub.run("lock")
                    sendAck(ctx, sourceNodeId, reqId, err == null, err)
                    pushState(ctx, sourceNodeId)
                }
                WearProtocol.Action.REQUEST_UNLOCK -> {
                    val watchName = WearPrefs.watchName(ctx, sourceNodeId)
                    val pcName = pc?.name?.ifBlank { "PC" } ?: "PC"
                    val err = WearUnlockRequests.request(ctx, reqId, sourceNodeId, watchName, pcId, pcName)
                    sendAck(ctx, sourceNodeId, reqId, err == null, err ?: "pending_approval")
                }
                WearProtocol.Action.WAKE -> {
                    val viaRelay = pc != null && LinkHub.hasWakeRelay(pc.fingerprint)
                    val sent = LinkHub.wake()
                    val code = when {
                        !sent -> "wake_failed"
                        viaRelay -> "wake_relay_sent"
                        else -> "wake_sent"
                    }
                    sendAck(ctx, sourceNodeId, reqId, sent, code)
                    pushState(ctx, sourceNodeId)
                }
                WearProtocol.Action.VOLUME_DELTA -> {
                    val node = LinkHub.audio.value?.output
                    val delta = cmd.arg?.toFloatOrNull()?.coerceIn(-0.2f, 0.2f) ?: 0f
                    if (node != null && delta != 0f) {
                        val next = (node.vol + delta).coerceIn(0f, 1.5f)
                        LinkHub.send("volume", JSONObject().put("id", node.id).put("vol", next.toDouble()))
                        sendAck(ctx, sourceNodeId, reqId, true)
                    } else {
                        sendAck(ctx, sourceNodeId, reqId, false, "unsupported")
                    }
                    pushState(ctx, sourceNodeId)
                }
                WearProtocol.Action.VOLUME_SET -> {
                    val node = LinkHub.audio.value?.output
                    val target = cmd.arg?.toFloatOrNull()?.coerceIn(0f, 1.5f)
                    if (node != null && target != null) {
                        LinkHub.send("volume", JSONObject().put("id", node.id).put("vol", target.toDouble()))
                        sendAck(ctx, sourceNodeId, reqId, true)
                    } else {
                        sendAck(ctx, sourceNodeId, reqId, false, "unsupported")
                    }
                    pushState(ctx, sourceNodeId)
                }
                WearProtocol.Action.MUTE_TOGGLE -> {
                    val node = LinkHub.audio.value?.output
                    if (node != null) {
                        LinkHub.send("mute", JSONObject().put("id", node.id).put("mute", !node.mute))
                        sendAck(ctx, sourceNodeId, reqId, true)
                    } else {
                        sendAck(ctx, sourceNodeId, reqId, false, "unsupported")
                    }
                    pushState(ctx, sourceNodeId)
                }
            }
        }
    }
}

class WearListenerService : WearableListenerService() {
    override fun onMessageReceived(event: MessageEvent) {
        if (event.path == WearProtocol.PATH_CMD) {
            WearBridge.handleIncoming(applicationContext, event.sourceNodeId, event.data)
        }
    }
}
