package dev.ii.tools.link.relay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.provider.Settings
import dev.ii.tools.diag.AppLog
import dev.ii.tools.link.LinkPrefs
import dev.ii.tools.link.LinkService
import dev.ii.tools.link.Tailnet
import dev.ii.tools.link.Wake
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

enum class RelayRunState {
    OFF,
    PAUSED_NO_LAN,
    PAUSED_NOT_CHARGING,
    READY_IDLE,
    SERVING,
    ERROR,
}

data class RelayPairingWindow(
    val uri: String,
    val secret: String,
    val expiresAt: Long,
)

data class RelayServerState(
    val enabled: Boolean = false,
    val onlyCharging: Boolean = false,
    val runState: RelayRunState = RelayRunState.OFF,
    val port: Int = RelayPrefs.DEFAULT_PORT,
    val fingerprint: String = "",
    val lanAddresses: List<String> = emptyList(),
    val tailnetAddresses: List<String> = emptyList(),
    val allowedPcs: Set<String> = emptySet(),
    val peers: List<RelayClientPeer> = emptyList(),
    val connectedPeerIds: Set<String> = emptySet(),
    val pairing: RelayPairingWindow? = null,
    val lastWakeAt: Long = 0L,
    val error: String? = null,
)

/**
 * Optional restricted Wake-on-LAN relay server running inside ii tools on a home Android phone.
 *
 * Off by default: zero sockets, receivers, or threads are allocated while disabled.
 * Shares [LinkService] for its foreground lifecycle instead of running a second service.
 */
object RelayServer {
    private const val PAIRING_TTL_MS = 5 * 60 * 1000L
    private const val MAX_WAKE_TARGETS = 8
    private const val RATE_LIMIT_WINDOW_MS = 60_000L
    private const val RATE_LIMIT_MAX = 6
    private const val DEDUP_TTL_MS = 30_000L

    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val rng = SecureRandom()

    private val _state = MutableStateFlow(RelayServerState())
    val state: StateFlow<RelayServerState> = _state

    @Volatile private var identity: RelayIdentity? = null
    @Volatile private var wsServer: RelayWsServer? = null
    @Volatile private var udpSocket: DatagramSocket? = null
    @Volatile private var udpJob: Job? = null
    @Volatile private var pairingTimeoutJob: Job? = null
    @Volatile private var networkCallback: ConnectivityManager.NetworkCallback? = null
    @Volatile private var batteryReceiver: BroadcastReceiver? = null
    @Volatile private var isChargingNow = false

    private val activeConns = ConcurrentHashMap<String, MutableSet<RelayWsServer.WsConn>>()
    private val rateWindows = ConcurrentHashMap<String, ArrayDeque<Long>>()
    private val recentReqIds = ConcurrentHashMap<String, Pair<Long, String>>()

    fun init(ctx: Context) {
        if (::app.isInitialized) return
        app = ctx.applicationContext
        val enabled = RelayPrefs.isEnabled(app)
        val onlyCharging = RelayPrefs.onlyCharging(app)
        val port = RelayPrefs.port(app)
        val allowedPcs = RelayPrefs.allowedPcs(app)
        val peers = RelayPrefs.loadPeers(app)
        _state.value = RelayServerState(
            enabled = enabled,
            onlyCharging = onlyCharging,
            port = port,
            allowedPcs = allowedPcs,
            peers = peers,
        )
        if (enabled) {
            startWatchers()
            reconcile()
        }
    }

    /** True whenever the user enabled relay server mode (so [LinkService] keeps the process alive). */
    fun isWanted(): Boolean = ::app.isInitialized && _state.value.enabled

    fun setEnabled(ctx: Context, on: Boolean) {
        init(ctx)
        if (_state.value.enabled == on) return
        RelayPrefs.setEnabled(app, on)
        _state.value = _state.value.copy(enabled = on, error = null)
        if (on) {
            // Pre-populate allowed PCs with any paired PC that has WoL data on first enable.
            if (_state.value.allowedPcs.isEmpty()) {
                val withWol = LinkPrefs.load(app)
                    .filter { it.isPc && Wake.availableFor(app, it.fingerprint) }
                    .map { it.fingerprint }
                    .toSet()
                if (withWol.isNotEmpty()) {
                    RelayPrefs.setAllowedPcs(app, withWol)
                    _state.value = _state.value.copy(allowedPcs = withWol)
                }
            }
            startWatchers()
            reconcile()
        } else {
            closePairing()
            stopWatchers()
            stopListeners()
            _state.value = _state.value.copy(
                runState = RelayRunState.OFF,
                connectedPeerIds = emptySet(),
                error = null,
            )
        }
        LinkService.sync(app)
    }

    fun setOnlyCharging(ctx: Context, on: Boolean) {
        init(ctx)
        RelayPrefs.setOnlyCharging(app, on)
        _state.value = _state.value.copy(onlyCharging = on)
        if (_state.value.enabled) reconcile()
    }

    fun setAllowedPcs(ctx: Context, pcs: Set<String>) {
        init(ctx)
        RelayPrefs.setAllowedPcs(app, pcs)
        _state.value = _state.value.copy(allowedPcs = pcs)
    }

    fun setPeerAllowedPcs(ctx: Context, peerId: String, pcs: Set<String>) {
        init(ctx)
        val updated = _state.value.peers.map { if (it.id == peerId) it.copy(allowedPcs = pcs) else it }
        RelayPrefs.savePeers(app, updated)
        _state.value = _state.value.copy(peers = updated)
    }

    fun revokePeer(ctx: Context, peerId: String) {
        init(ctx)
        val conns = activeConns.remove(peerId)
        conns?.forEach { c ->
            scope.launch {
                runCatching { c.sendText(JSONObject().put("t", "unpaired").toString()) }
                c.close(1000)
            }
        }
        val updated = _state.value.peers.filterNot { it.id == peerId }
        RelayPrefs.savePeers(app, updated)
        rateWindows.remove(peerId)
        _state.value = _state.value.copy(
            peers = updated,
            connectedPeerIds = activeConns.keys.toSet(),
        )
        if (_state.value.enabled) reconcile()
    }

    /** Opens a 5-minute single-use pairing window and returns the QR URI, or null if identity failed. */
    fun openPairing(ctx: Context): RelayPairingWindow? {
        init(ctx)
        if (!_state.value.enabled) setEnabled(app, true)
        val id = ensureIdentity() ?: return null
        val secret = randomHex(16)
        val expiresAt = System.currentTimeMillis() + PAIRING_TTL_MS
        val (lan, tail) = discoverAddresses()
        val hosts = (lan + tail).distinct()
        val port = _state.value.port
        val name = deviceName()
        val uri = Uri.Builder()
            .scheme("iilink")
            .authority("pair")
            .appendQueryParameter("v", "1")
            .appendQueryParameter("h", hosts.joinToString(","))
            .appendQueryParameter("p", port.toString())
            .appendQueryParameter("fp", id.fingerprint)
            .appendQueryParameter("s", secret)
            .appendQueryParameter("n", name)
            .build()
            .toString()
        val window = RelayPairingWindow(uri, secret, expiresAt)
        pairingTimeoutJob?.cancel()
        _state.value = _state.value.copy(
            pairing = window,
            lanAddresses = lan,
            tailnetAddresses = tail,
            fingerprint = id.fingerprint,
        )
        pairingTimeoutJob = scope.launch {
            delay(PAIRING_TTL_MS)
            if (_state.value.pairing?.secret == secret) closePairing()
        }
        reconcile()
        return window
    }

    fun closePairing() {
        pairingTimeoutJob?.cancel()
        pairingTimeoutJob = null
        if (_state.value.pairing != null) {
            _state.value = _state.value.copy(pairing = null)
            if (_state.value.enabled) reconcile()
        }
    }

    // ── Lifecycle & environment watchers ──────────────────────────────────

    private fun startWatchers() {
        isChargingNow = readCharging()
        val cm = app.getSystemService(ConnectivityManager::class.java)
        if (cm != null && networkCallback == null) {
            val cb = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = onEnvChanged()
                override fun onLost(network: Network) = onEnvChanged()
                override fun onLinkPropertiesChanged(network: Network, linkProperties: android.net.LinkProperties) = onEnvChanged()
            }
            networkCallback = cb
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .build()
            runCatching { cm.registerNetworkCallback(req, cb) }
        }
        if (batteryReceiver == null) {
            val rx = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                    if (plugged != isChargingNow) {
                        isChargingNow = plugged
                        onEnvChanged()
                    }
                }
            }
            batteryReceiver = rx
            app.registerReceiver(rx, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }
    }

    private fun stopWatchers() {
        networkCallback?.let { cb ->
            runCatching { app.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb) }
        }
        networkCallback = null
        batteryReceiver?.let { rx ->
            runCatching { app.unregisterReceiver(rx) }
        }
        batteryReceiver = null
    }

    private fun onEnvChanged() {
        if (!_state.value.enabled) return
        scope.launch {
            delay(400)
            reconcile()
            broadcastRoutesIfChanged()
        }
    }

    private fun readCharging(): Boolean {
        val intent = app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        return (intent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
    }

    @Synchronized
    private fun reconcile() {
        val cur = _state.value
        if (!cur.enabled) {
            stopListeners()
            _state.value = cur.copy(runState = RelayRunState.OFF)
            return
        }
        val (lan, tail) = discoverAddresses()
        val hasLan = lan.isNotEmpty()
        if (!hasLan) {
            stopListeners()
            _state.value = cur.copy(
                runState = RelayRunState.PAUSED_NO_LAN,
                lanAddresses = lan,
                tailnetAddresses = tail,
                error = null,
            )
            LinkService.sync(app)
            return
        }
        if (cur.onlyCharging && !isChargingNow) {
            stopListeners()
            _state.value = cur.copy(
                runState = RelayRunState.PAUSED_NOT_CHARGING,
                lanAddresses = lan,
                tailnetAddresses = tail,
                error = null,
            )
            LinkService.sync(app)
            return
        }
        val needSockets = cur.peers.isNotEmpty() || cur.pairing != null
        if (!needSockets) {
            stopListeners()
            _state.value = cur.copy(
                runState = RelayRunState.READY_IDLE,
                lanAddresses = lan,
                tailnetAddresses = tail,
                error = null,
            )
            LinkService.sync(app)
            return
        }
        val id = ensureIdentity()
        if (id == null) {
            stopListeners()
            _state.value = cur.copy(
                runState = RelayRunState.ERROR,
                lanAddresses = lan,
                tailnetAddresses = tail,
                error = "identity",
            )
            return
        }
        if (wsServer == null) {
            val srv = RelayWsServer(id.createSslContext(), cur.port, scope, ::handleConnection)
            if (!srv.start()) {
                _state.value = cur.copy(
                    runState = RelayRunState.ERROR,
                    fingerprint = id.fingerprint,
                    lanAddresses = lan,
                    tailnetAddresses = tail,
                    error = "port",
                )
                return
            }
            wsServer = srv
            startUdpDiscovery(cur.port, id.fingerprint)
        }
        _state.value = _state.value.copy(
            runState = RelayRunState.SERVING,
            fingerprint = id.fingerprint,
            lanAddresses = lan,
            tailnetAddresses = tail,
            error = null,
        )
        LinkService.sync(app)
    }

    private fun stopListeners() {
        wsServer?.stop()
        wsServer = null
        udpJob?.cancel()
        udpJob = null
        runCatching { udpSocket?.close() }
        udpSocket = null
        activeConns.values.flatten().forEach { runCatching { it.close(1001) } }
        activeConns.clear()
        _state.value = _state.value.copy(connectedPeerIds = emptySet())
    }

    private fun ensureIdentity(): RelayIdentity? {
        identity?.let { return it }
        return runCatching { RelayIdentity.loadOrCreate(app) }
            .onSuccess { identity = it }
            .onFailure { AppLog.e("RelayServer", "Failed to load relay identity", it) }
            .getOrNull()
    }

    private fun startUdpDiscovery(port: Int, fingerprint: String) {
        udpJob?.cancel()
        runCatching { udpSocket?.close() }
        udpJob = scope.launch(Dispatchers.IO) {
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    bind(InetSocketAddress(port))
                }
                udpSocket = sock
                val buf = ByteArray(256)
                while (isActive && !sock.isClosed) {
                    val pkt = DatagramPacket(buf, buf.size)
                    try {
                        sock.receive(pkt)
                    } catch (_: Exception) {
                        if (sock.isClosed) break
                        continue
                    }
                    val text = String(pkt.data, 0, pkt.length, Charsets.UTF_8)
                    if (text.startsWith("iilink?")) {
                        val reply = JSONObject()
                            .put("iilink", 1)
                            .put("port", port)
                            .put("fp", fingerprint)
                            .put("name", deviceName())
                            .toString()
                            .toByteArray(Charsets.UTF_8)
                        runCatching { sock.send(DatagramPacket(reply, reply.size, pkt.address, pkt.port)) }
                    }
                }
            } catch (e: Exception) {
                AppLog.w("RelayServer", "UDP discovery bind failed on $port: ${e.message}")
            }
        }
    }

    // ── Client WebSocket session handling ─────────────────────────────────

    private suspend fun handleConnection(conn: RelayWsServer.WsConn) {
        val firstRaw = conn.readText() ?: return
        val first = runCatching { JSONObject(firstRaw) }.getOrNull() ?: return
        when (first.optString("t")) {
            "pair" -> handlePair(conn, first)
            "auth" -> handleAuth(conn, first)
            else -> {
                conn.sendText(JSONObject().put("t", "authErr").put("code", "expected_auth").toString())
                conn.close(1008)
            }
        }
    }

    private fun handlePair(conn: RelayWsServer.WsConn, msg: JSONObject) {
        val window = _state.value.pairing
        if (window == null || System.currentTimeMillis() > window.expiresAt) {
            conn.sendText(JSONObject().put("t", "authErr").put("code", "not_pairing").toString())
            conn.close(1008)
            return
        }
        val secret = msg.optString("secret")
        if (!MessageDigest.isEqual(secret.toByteArray(), window.secret.toByteArray())) {
            conn.sendText(JSONObject().put("t", "authErr").put("code", "bad_secret").toString())
            conn.close(1008)
            return
        }
        val peerId = randomHex(6) // 12 hex chars
        val token = randomHex(32) // 64 hex chars
        val tokenHash = RelayIdentity.sha256Hex(token.toByteArray(Charsets.UTF_8))
        val name = msg.optString("name").ifBlank { msg.optString("model").ifBlank { "Phone" } }.take(64)
        val model = msg.optString("model").take(64)
        val peer = RelayClientPeer(
            id = peerId,
            name = name,
            model = model,
            tokenHash = tokenHash,
            pairedAt = System.currentTimeMillis(),
            lastSeenAt = System.currentTimeMillis(),
            allowedPcs = _state.value.allowedPcs,
        )
        synchronized(this) {
            val updated = _state.value.peers + peer
            RelayPrefs.savePeers(app, updated)
            _state.value = _state.value.copy(peers = updated)
        }
        conn.sendText(
            JSONObject()
                .put("t", "paired")
                .put("id", peerId)
                .put("token", token)
                .put("name", deviceName())
                .put("role", "relay")
                .toString(),
        )
        closePairing()
        conn.close(1000)
    }

    private suspend fun handleAuth(conn: RelayWsServer.WsConn, msg: JSONObject) {
        val id = msg.optString("id")
        val token = msg.optString("token")
        val peer = _state.value.peers.firstOrNull { it.id == id }
        if (peer == null) {
            conn.sendText(JSONObject().put("t", "authErr").put("code", "unknown_device").toString())
            conn.close(1008)
            return
        }
        val hash = RelayIdentity.sha256Hex(token.toByteArray(Charsets.UTF_8))
        if (!MessageDigest.isEqual(hash.toByteArray(), peer.tokenHash.toByteArray())) {
            conn.sendText(JSONObject().put("t", "authErr").put("code", "bad_token").toString())
            conn.close(1008)
            return
        }
        conn.sendText(JSONObject().put("t", "authOk").put("name", deviceName()).toString())
        touchPeer(peer.id)
        val set = activeConns.computeIfAbsent(peer.id) { ConcurrentHashMap.newKeySet() }
        set.add(conn)
        _state.value = _state.value.copy(connectedPeerIds = activeConns.keys.toSet())
        try {
            conn.sendText(buildHello().toString())
            while (true) {
                val raw = conn.readText() ?: break
                val m = runCatching { JSONObject(raw) }.getOrNull() ?: continue
                when (m.optString("t")) {
                    "ping" -> conn.sendText(JSONObject().put("t", "pong").put("id", m.optInt("id")).toString())
                    "unpair" -> {
                        revokePeer(app, peer.id)
                        break
                    }
                    "wakeFor" -> handleWakeFor(conn, peer.id, m)
                }
            }
        } finally {
            set.remove(conn)
            if (set.isEmpty()) activeConns.remove(peer.id, set)
            _state.value = _state.value.copy(connectedPeerIds = activeConns.keys.toSet())
        }
    }

    private suspend fun handleWakeFor(conn: RelayWsServer.WsConn, peerId: String, msg: JSONObject) {
        touchPeer(peerId)
        val hasId = msg.has("id")
        val reqId = if (hasId) msg.optInt("id") else -1

        fun reply(status: String) {
            val out = JSONObject().put("t", "wakeResult").put("status", status)
            if (hasId) out.put("id", reqId)
            conn.sendText(out.toString())
        }

        // Deduplicate recent request IDs per peer.
        val now = System.currentTimeMillis()
        if (hasId) {
            val dedupKey = "$peerId:$reqId"
            recentReqIds.entries.removeIf { now - it.value.first > DEDUP_TTL_MS }
            recentReqIds[dedupKey]?.let { (_, prevStatus) ->
                reply(prevStatus)
                return
            }
        }

        // Per-peer rate limit.
        val window = rateWindows.computeIfAbsent(peerId) { ArrayDeque() }
        val limited = synchronized(window) {
            while (window.isNotEmpty() && now - window.first() > RATE_LIMIT_WINDOW_MS) window.removeFirst()
            if (window.size >= RATE_LIMIT_MAX) true else {
                window.addLast(now)
                false
            }
        }
        if (limited) {
            reply("rate_limited")
            return
        }

        // Validate targets: up to 8 valid MACs, deduplicated; ignore requester-supplied broadcast.
        val targets = msg.optJSONArray("targets")
        if (targets == null || targets.length() == 0 || targets.length() > MAX_WAKE_TARGETS) {
            reply("invalid")
            return
        }
        val requestedMacs = LinkedHashSet<String>()
        for (i in 0 until targets.length()) {
            val item = targets.optJSONObject(i) ?: continue
            val mac = Wake.normalizeMac(item.optString("mac")) ?: continue
            requestedMacs.add(mac)
        }
        if (requestedMacs.isEmpty()) {
            reply("invalid")
            return
        }

        // Authorize strictly against paired PCs allowed for this peer with known WoL MACs.
        val peer = _state.value.peers.firstOrNull { it.id == peerId }
        if (peer == null) {
            reply("denied")
            return
        }
        val allowedMacs = buildSet {
            val pairedPcs = LinkPrefs.load(app).filter { it.isPc && it.fingerprint in peer.allowedPcs }
            for (pc in pairedPcs) {
                addAll(Wake.macsOf(app, pc.fingerprint))
            }
        }
        val matched = requestedMacs.filter { it in allowedMacs }
        if (matched.isEmpty()) {
            recordResult(peerId, hasId, reqId, now, "denied")
            reply("denied")
            return
        }

        // Send WoL packet strictly on local Wi-Fi/Ethernet LAN (never re-relay).
        val ok = Wake.sendMacsOnLan(app, matched)
        val status = if (ok) "sent" else "failed"
        if (ok) {
            _state.value = _state.value.copy(lastWakeAt = now)
        } else {
            AppLog.w("RelayServer", "wakeFor failed for peer $peerId (${matched.size} MAC(s))")
        }
        recordResult(peerId, hasId, reqId, now, status)
        reply(status)
    }

    private fun recordResult(peerId: String, hasId: Boolean, reqId: Int, now: Long, status: String) {
        if (hasId) recentReqIds["$peerId:$reqId"] = now to status
    }

    private fun buildHello(): JSONObject {
        val (lan, tail) = discoverAddresses()
        val routes = JSONArray()
        for (addr in lan) routes.put(JSONObject().put("kind", "lan").put("addr", addr))
        for (addr in tail) routes.put(JSONObject().put("kind", "tailscale").put("addr", addr))
        return JSONObject()
            .put("t", "hello")
            .put("v", 1)
            .put("name", deviceName())
            .put("role", "relay")
            .put("caps", JSONArray().put("wakeRelay").put("wakeAck"))
            .put("actions", JSONArray())
            .put("routes", routes)
    }

    private fun broadcastRoutesIfChanged() {
        if (activeConns.isEmpty()) return
        val hello = buildHello().toString()
        activeConns.values.flatten().forEach { it.sendText(hello) }
    }

    private fun touchPeer(peerId: String) {
        val now = System.currentTimeMillis()
        val cur = _state.value.peers
        val idx = cur.indexOfFirst { it.id == peerId }
        if (idx < 0 || now - cur[idx].lastSeenAt < 10_000L) return
        val updated = cur.toMutableList()
        updated[idx] = cur[idx].copy(lastSeenAt = now)
        RelayPrefs.savePeers(app, updated)
        _state.value = _state.value.copy(peers = updated)
    }

    private fun discoverAddresses(): Pair<List<String>, List<String>> {
        val lan = mutableListOf<String>()
        val tail = mutableListOf<String>()
        val cm = app.getSystemService(ConnectivityManager::class.java) ?: return lan to tail
        @Suppress("DEPRECATION")
        for (n in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(n) ?: continue
            val lp = cm.getLinkProperties(n) ?: continue
            val isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)
            val isLan = !isVpn && (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            for (la in lp.linkAddresses) {
                val v4 = la.address as? Inet4Address ?: continue
                if (v4.isLoopbackAddress) continue
                val addr = v4.hostAddress ?: continue
                when {
                    isVpn && Tailnet.isTailnet(addr) -> tail += addr
                    isLan && !Tailnet.isTailnet(addr) -> lan += addr
                }
            }
        }
        return lan.distinct() to tail.distinct()
    }

    private fun deviceName(): String =
        Settings.Global.getString(app.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

    private fun randomHex(bytes: Int): String {
        val b = ByteArray(bytes)
        rng.nextBytes(b)
        return b.joinToString("") { "%02x".format(it) }
    }
}
