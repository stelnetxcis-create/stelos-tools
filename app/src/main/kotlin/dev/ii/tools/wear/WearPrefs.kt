package dev.ii.tools.wear

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** One Wear OS watch seen via Data Layer (auto-authorized on detection; revocable in Wear OS screen). */
data class WearWatch(
    val nodeId: String,
    val name: String,
    val authorized: Boolean = true,
    /** Paired PC fingerprints explicitly revoked for this watch (empty = all paired PCs allowed). */
    val revokedPcs: Set<String> = emptySet(),
    val connected: Boolean = false,
)

/** Per-watch and per-PC authorization store; detected watches auto-connect and can be revoked anytime. */
object WearPrefs {
    private const val PREFS = "wear_os"
    private const val KEY_WATCHES = "watches"

    private val _watches = MutableStateFlow<List<WearWatch>>(emptyList())
    private var loaded = false

    fun watches(ctx: Context): StateFlow<List<WearWatch>> {
        ensureLoaded(ctx)
        return _watches.asStateFlow()
    }

    fun isWatchAuthorized(ctx: Context, nodeId: String): Boolean {
        ensureLoaded(ctx)
        val existing = _watches.value.firstOrNull { it.nodeId == nodeId }
        return existing?.authorized ?: true
    }

    fun isPcAllowed(ctx: Context, nodeId: String, pcFingerprint: String): Boolean {
        ensureLoaded(ctx)
        val w = _watches.value.firstOrNull { it.nodeId == nodeId } ?: return true
        return w.authorized && pcFingerprint !in w.revokedPcs
    }

    fun watchName(ctx: Context, nodeId: String): String {
        ensureLoaded(ctx)
        return _watches.value.firstOrNull { it.nodeId == nodeId }?.name?.ifBlank { "Wear OS" } ?: "Wear OS"
    }

    fun mergeConnectedNodes(ctx: Context, nodes: List<Pair<String, String>>) {
        ensureLoaded(ctx)
        val byId = _watches.value.associateBy { it.nodeId }.toMutableMap()
        val connectedIds = nodes.map { it.first }.toSet()
        for ((id, name) in nodes) {
            val prev = byId[id]
            byId[id] = prev?.copy(name = name.ifBlank { prev.name }, connected = true)
                ?: WearWatch(nodeId = id, name = name.ifBlank { "Wear OS" }, authorized = true, revokedPcs = emptySet(), connected = true)
        }
        val merged = byId.values.map { it.copy(connected = it.nodeId in connectedIds) }
            .sortedWith(compareByDescending<WearWatch> { it.connected }.thenBy { it.name })
        save(ctx, merged)
    }

    fun recordSeen(ctx: Context, nodeId: String, name: String? = null) {
        ensureLoaded(ctx)
        if (_watches.value.any { it.nodeId == nodeId }) return
        val next = _watches.value + WearWatch(
            nodeId = nodeId,
            name = name?.ifBlank { null } ?: "Wear OS",
            authorized = true,
            revokedPcs = emptySet(),
            connected = true,
        )
        save(ctx, next)
    }

    fun setWatchAuthorized(ctx: Context, nodeId: String, authorized: Boolean, defaultPcId: String? = null) {
        ensureLoaded(ctx)
        val next = _watches.value.map { w ->
            if (w.nodeId != nodeId) w else w.copy(authorized = authorized)
        }
        save(ctx, next)
    }

    fun setPcAllowed(ctx: Context, nodeId: String, pcFingerprint: String, allowed: Boolean) {
        ensureLoaded(ctx)
        val next = _watches.value.map { w ->
            if (w.nodeId != nodeId) w
            else w.copy(revokedPcs = if (allowed) w.revokedPcs - pcFingerprint else w.revokedPcs + pcFingerprint)
        }
        save(ctx, next)
    }

    fun forgetWatch(ctx: Context, nodeId: String) {
        ensureLoaded(ctx)
        save(ctx, _watches.value.filterNot { it.nodeId == nodeId })
    }

    private fun ensureLoaded(ctx: Context) {
        if (loaded) return
        loaded = true
        val raw = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_WATCHES, null) ?: return
        _watches.value = runCatching {
            val arr = JSONArray(raw)
            List(arr.length()) { i ->
                val o = arr.getJSONObject(i)
                val revoked = o.optJSONArray("revoked")?.let { a -> List(a.length()) { j -> a.optString(j) }.filter { it.isNotEmpty() }.toSet() }.orEmpty()
                WearWatch(
                    nodeId = o.optString("id"),
                    name = o.optString("name", "Wear OS"),
                    authorized = o.optBoolean("auth", true),
                    revokedPcs = revoked,
                    connected = false,
                )
            }.filter { it.nodeId.isNotEmpty() }
        }.getOrDefault(emptyList())
    }

    private fun save(ctx: Context, list: List<WearWatch>) {
        _watches.value = list
        val arr = JSONArray()
        for (w in list) {
            arr.put(
                JSONObject()
                    .put("id", w.nodeId)
                    .put("name", w.name)
                    .put("auth", w.authorized)
                    .put("revoked", JSONArray(w.revokedPcs.toList())),
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_WATCHES, arr.toString()).apply()
    }
}
