package dev.ii.tools.link

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import dev.ii.tools.diag.AppLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Wake-on-LAN for a paired PC. The shell lists its adapters' MACs and subnet
 * broadcasts in every `hello`; they are kept with the pairing (per PC, by fingerprint),
 * since they are needed exactly when the PC is off and cannot say them.
 */
object Wake {
    private const val PREFS = "link"
    private const val KEY = "wake"

    fun remember(ctx: Context, pc: String, targets: JSONArray?) {
        if (targets == null || pc.isEmpty()) return
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("$KEY:$pc", targets.toString()).apply()
    }

    fun forget(ctx: Context, pc: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove("$KEY:$pc").apply()
    }

    /** The PC the home controls can be woken. */
    fun available(ctx: Context): Boolean = availableFor(ctx, LinkHub.selectedKey())

    /** Whether [pc] (fingerprint) has saved Wake-on-LAN targets. */
    fun availableFor(ctx: Context, pc: String?): Boolean = targets(ctx, pc).length() > 0

    /** [pc]'s adapters, for another PC on its LAN to wake it (`wakeFor`). */
    fun targetsOf(ctx: Context, pc: String?): JSONArray = targets(ctx, pc)

    /** Normalized lowercase colon-separated MACs known for [pc]. */
    fun macsOf(ctx: Context, pc: String?): Set<String> {
        val arr = targets(ctx, pc)
        return buildSet {
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                normalizeMac(t.optString("mac"))?.let(::add)
            }
        }
    }

    /** Validates and normalizes a MAC address to lowercase `xx:xx:xx:xx:xx:xx`, or null. */
    fun normalizeMac(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.trim().split(':', '-')
        if (parts.size != 6) return null
        val bytes = parts.map { p ->
            if (p.length !in 1..2) return null
            p.toIntOrNull(16) ?: return null
        }
        return bytes.joinToString(":") { "%02x".format(it) }
    }

    private fun macToBytes(mac: String): ByteArray? {
        val parts = mac.split(':', '-')
        if (parts.size != 6) return null
        val out = ByteArray(6)
        for (i in 0..5) {
            val v = parts[i].toIntOrNull(16) ?: return null
            out[i] = v.toByte()
        }
        return out
    }

    private fun targets(ctx: Context, pc: String?): JSONArray =
        runCatching { JSONArray(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("$KEY:$pc", "[]")) }.getOrDefault(JSONArray())

    /** Active Wi-Fi or Ethernet LAN network and its subnet IPv4 broadcasts (never a VPN). */
    data class LanNetwork(val network: Network, val broadcasts: List<String>)

    fun findLanNetwork(ctx: Context): LanNetwork? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) && !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) continue
            val lp = cm.getLinkProperties(n) ?: continue
            val bcasts = lp.linkAddresses.mapNotNull { la ->
                val v4 = la.address as? Inet4Address ?: return@mapNotNull null
                if (v4.isLoopbackAddress || Tailnet.isTailnet(v4.hostAddress)) return@mapNotNull null
                subnetBroadcast(v4, la.prefixLength)
            }.distinct()
            if (bcasts.isNotEmpty()) return LanNetwork(n, bcasts)
        }
        return null
    }

    private fun subnetBroadcast(addr: Inet4Address, prefix: Int): String? {
        if (prefix !in 1..32) return null
        val mask = if (prefix == 32) -1 else (-1 shl (32 - prefix))
        val ip = addr.address.fold(0) { acc, b -> (acc shl 8) or (b.toInt() and 0xff) }
        val bcast = ip or mask.inv()
        return "${(bcast ushr 24) and 0xff}.${(bcast ushr 16) and 0xff}.${(bcast ushr 8) and 0xff}.${bcast and 0xff}"
    }

    /** The magic packet (6 × FF, then the MAC 16 times) to each adapter, on ports 9 and 7. */
    suspend fun send(ctx: Context, pc: String?): Boolean = withContext(Dispatchers.IO) {
        val targets = targets(ctx, pc)
        val lan = findLanNetwork(ctx)
        var sent = false
        runCatching {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                if (lan != null) runCatching { lan.network.bindSocket(sock) }
                for (i in 0 until targets.length()) {
                    val t = targets.optJSONObject(i) ?: continue
                    val mac = macToBytes(t.optString("mac")) ?: continue
                    val packet = magicPacket(mac)
                    val addresses = (
                        listOfNotNull(t.optString("broadcast").ifEmpty { null }) +
                            lan?.broadcasts.orEmpty() +
                            "255.255.255.255"
                        ).distinct()
                    for (addr in addresses) for (port in intArrayOf(9, 7)) {
                        runCatching {
                            sock.send(DatagramPacket(packet, packet.size, InetAddress.getByName(addr), port))
                            sent = true
                        }
                    }
                }
            }
        }
        sent
    }

    /**
     * Sends magic packets for [macs] directly on the active local Wi-Fi/Ethernet network,
     * computing broadcasts from the local interface (never trusting requester-supplied addresses).
     */
    suspend fun sendMacsOnLan(ctx: Context, macs: Collection<String>): Boolean = withContext(Dispatchers.IO) {
        val lan = findLanNetwork(ctx)
        if (lan == null) {
            AppLog.w("Wake", "sendMacsOnLan: no active Wi-Fi/Ethernet LAN network")
            return@withContext false
        }
        val valid = macs.mapNotNull(::normalizeMac).distinct().mapNotNull(::macToBytes)
        if (valid.isEmpty()) return@withContext false
        var sent = false
        runCatching {
            DatagramSocket().use { sock ->
                sock.broadcast = true
                // VPNs like Tailscale on the relay device can reject binding to the physical
                // Wi-Fi network (EPERM); fall back to an unbound socket like send() does.
                runCatching { lan.network.bindSocket(sock) }
                    .onFailure { AppLog.w("Wake", "sendMacsOnLan: bindSocket failed (${it.message}), falling back") }
                val addresses = (lan.broadcasts + "255.255.255.255").distinct()
                for (mac in valid) {
                    val packet = magicPacket(mac)
                    for (addr in addresses) for (port in intArrayOf(9, 7)) {
                        runCatching {
                            sock.send(DatagramPacket(packet, packet.size, InetAddress.getByName(addr), port))
                            sent = true
                        }
                    }
                }
            }
        }.onFailure { AppLog.w("Wake", "sendMacsOnLan failed: ${it.message}") }
        sent
    }

    private fun magicPacket(mac: ByteArray): ByteArray {
        val packet = ByteArray(6 + 16 * 6)
        for (i in 0 until 6) packet[i] = 0xFF.toByte()
        for (i in 0 until 16) System.arraycopy(mac, 0, packet, 6 + i * 6, 6)
        return packet
    }
}

/**
 * Pure state transition for a relay's `wakeResult` reply. Returns the updated [WakeAttempt],
 * or null if the reply should be ignored (e.g. PC already online, or another relay is still pending).
 */
internal fun resolveWakeResult(
    cur: WakeAttempt,
    status: String,
    relayName: String,
    hasOtherPending: Boolean,
): WakeAttempt? {
    if (cur.status == WakeStatus.ONLINE) return null
    return when (status) {
        "sent" -> cur.copy(status = WakeStatus.PACKET_SENT, relayName = relayName)
        "denied" -> if (cur.status != WakeStatus.PACKET_SENT) {
            cur.copy(status = WakeStatus.DENIED, relayName = relayName)
        } else null
        "invalid", "rate_limited", "failed" ->
            if (!hasOtherPending && (cur.status == WakeStatus.SENDING || cur.status == WakeStatus.REQUEST_SENT)) {
                cur.copy(status = WakeStatus.FAILED, relayName = relayName)
            } else null
        else -> null
    }
}
