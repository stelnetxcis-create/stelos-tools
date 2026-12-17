package dev.ii.tools.link.relay

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** A remote phone authorized to send Wake-on-LAN requests through this Android relay. */
data class RelayClientPeer(
    val id: String,
    val name: String,
    val model: String,
    /** Lowercase hex SHA-256 of the peer's bearer token (plaintext is never stored). */
    val tokenHash: String,
    val pairedAt: Long,
    val lastSeenAt: Long = 0L,
    /** Fingerprints of paired PCs this specific client phone is allowed to wake. */
    val allowedPcs: Set<String> = emptySet(),
)

/**
 * Preferences and paired-client store for "Use this Android as a relay".
 * Everything stays off by default so enabling nothing costs zero resources.
 */
object RelayPrefs {
    private const val FILE = "relay_server"
    private const val KEY_ENABLED = "enabled"
    private const val KEY_CHARGING = "only_charging"
    private const val KEY_PORT = "port"
    private const val KEY_ALLOWED_PCS = "allowed_pcs"
    private const val KEY_PEERS = "peers"

    const val DEFAULT_PORT = 47210

    private fun sp(ctx: Context) = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    fun isEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_ENABLED, false)

    fun setEnabled(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_ENABLED, on).apply()
    }

    fun onlyCharging(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_CHARGING, false)

    fun setOnlyCharging(ctx: Context, on: Boolean) {
        sp(ctx).edit().putBoolean(KEY_CHARGING, on).apply()
    }

    fun port(ctx: Context): Int = sp(ctx).getInt(KEY_PORT, DEFAULT_PORT).takeIf { it in 1024..65535 } ?: DEFAULT_PORT

    fun setPort(ctx: Context, port: Int) {
        if (port !in 1024..65535) return
        sp(ctx).edit().putInt(KEY_PORT, port).apply()
    }

    fun allowedPcs(ctx: Context): Set<String> =
        sp(ctx).getStringSet(KEY_ALLOWED_PCS, emptySet()).orEmpty().toSet()

    fun setAllowedPcs(ctx: Context, pcs: Set<String>) {
        sp(ctx).edit().putStringSet(KEY_ALLOWED_PCS, pcs.toSet()).apply()
    }

    fun loadPeers(ctx: Context): List<RelayClientPeer> {
        val raw = sp(ctx).getString(KEY_PEERS, "[]") ?: "[]"
        val arr = runCatching { JSONArray(raw) }.getOrDefault(JSONArray())
        return buildList {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = o.optString("id").ifEmpty { null } ?: continue
                val hash = o.optString("tokenHash").ifEmpty { null } ?: continue
                val pcsArr = o.optJSONArray("allowedPcs")
                val pcs = buildSet {
                    if (pcsArr != null) {
                        for (j in 0 until pcsArr.length()) {
                            pcsArr.optString(j).takeIf { it.isNotEmpty() }?.let(::add)
                        }
                    }
                }
                add(
                    RelayClientPeer(
                        id = id,
                        name = o.optString("name"),
                        model = o.optString("model"),
                        tokenHash = hash,
                        pairedAt = o.optLong("pairedAt", 0L),
                        lastSeenAt = o.optLong("lastSeenAt", 0L),
                        allowedPcs = pcs,
                    ),
                )
            }
        }.distinctBy { it.id }
    }

    fun savePeers(ctx: Context, peers: List<RelayClientPeer>) {
        val arr = JSONArray()
        for (p in peers) {
            arr.put(
                JSONObject()
                    .put("id", p.id)
                    .put("name", p.name)
                    .put("model", p.model)
                    .put("tokenHash", p.tokenHash)
                    .put("pairedAt", p.pairedAt)
                    .put("lastSeenAt", p.lastSeenAt)
                    .put("allowedPcs", JSONArray(p.allowedPcs.toList())),
            )
        }
        sp(ctx).edit().putString(KEY_PEERS, arr.toString()).apply()
    }
}
