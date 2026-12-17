package dev.ii.tools.screen

import android.content.Context
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.WindowManager
import dev.ii.tools.diag.AppLog
import dev.ii.tools.link.LinkHub
import dev.ii.tools.link.LinkStatus
import dev.ii.tools.link.MirrorRadio
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONObject

/**
 * How the PC sends the screen. [res] scales the phone's own pixels for the extended
 * output, [scale] is that output's in Hyprland, [side] where it goes beside the focused
 * screen; [fps] and [bitrate] (Mbps) are the stream's. Mirror uses only the bitrate.
 * [transport] is "auto", "usb", or "wifi"; [adaptive] lowers bitrate when Wi-Fi stalls.
 */
data class ScreenPrefs(
    val res: Float = 1f,
    val fps: Int = 60,
    val scale: Float = 1.5f,
    val side: String = "right",
    val bitrate: Int = 16,
    /** The PC screen to mirror by its output name, "" for whichever has focus. */
    val mirror: String = "",
    val transport: String = "auto",
    val adaptive: Boolean = true,
    /** Last session input mode: "touch" or "pad". */
    val input: String = "touch",
    /** The stream's codec: "hevc" (the default where the phone decodes it) or "h264". */
    val codec: String = "hevc",
    /** Extended output orientation: "landscape" or "portrait". */
    val orient: String = "landscape",
    /** Docked toolbar edge ("LEFT", "RIGHT", "TOP", "BOTTOM") and handle fraction 0–1. */
    val barEdge: String = "RIGHT",
    val barAt: Float = 0.3f,
    /**
     * Frame pacing: false shows each frame the moment it is decoded (the least latency),
     * true a steady delay after its capture, so Wi-Fi's jitter doesn't show as uneven motion.
     */
    val smooth: Boolean = false,
    /** Whether the first-session Mirror gesture tip has been dismissed. */
    val mirrorTipSeen: Boolean = false,
)

/** Live stream telemetry while a Wi-Fi second-screen session is active. */
data class ScreenStats(
    val bitrateMbps: Float = 0f,
    val maxMbps: Int = 0,
    val kbps: Int = 0,
    val fps: Int = 0,
    val dropped: Int = 0,
    val rttMs: Int? = null,
    val transport: String = "wifi",
    /** PC capture → decoded here, p50 ms (the screen is about a refresh after). */
    val latencyMs: Int? = null,
    /** Its parts, ms: the PC's capture → send, the network, and received → decoded here. */
    val pcMs: Int? = null,
    val networkMs: Int? = null,
    val phoneMs: Int? = null,
    /** Frames decoded here in the last second. */
    val shownFps: Int? = null,
)

/** One of the PC's screens, for mirror's choice. */
data class PcMonitor(val name: String, val label: String, val width: Int, val height: Int, val focused: Boolean)

/** One workspace on the mirrored output. */
data class ScreenWorkspace(val id: Int, val name: String, val active: Boolean, val windows: Int)

/** One open window reported by the shell for quick switching in the keyboard toolbar. */
data class ScreenWindow(val addr: String, val cls: String, val icon: String, val title: String, val active: Boolean, val ws: Int) {
    fun shortLabel(): String {
        val raw = cls.ifBlank { title }.substringAfterLast('.')
        return raw.replaceFirstChar { it.uppercase() }.take(14)
    }
}

/** Where the phone as a monitor is (PROTOCOL.md, "Second screen"). */
sealed interface ScreenState {
    data object Idle : ScreenState
    data class Starting(val mode: String) : ScreenState
    /** The PC is serving the output: connect via [transport] ("usb" on 127.0.0.1:[port], or "wifi" on `/iilink/1/screen`) with [token]. */
    data class Ready(
        val mode: String,
        val port: Int,
        val token: String,
        val width: Int,
        val height: Int,
        /** The PC screen shown (its output name), and how many mirror could switch between. */
        val output: String = "",
        val screens: Int = 1,
        val transport: String = "usb",
        val orient: String = "landscape",
    ) : ScreenState
    /** [code]: disabled, adb, usb, unauthorized, wireless, busy, encoder, timeout, output, bind, encoder_exit, stream. */
    data class Failed(val code: String) : ScreenState
}

/**
 * The phone as a monitor for the PC, over USB or Wi-Fi: extend (a new output the phone's
 * size) or mirror (the focused screen). The phone asks over the link; the PC makes the
 * output and serves it over `adb reverse` ([ScreenStream]) or `/iilink/1/screen` ([ScreenSocket]).
 */
object SecondScreen {
    private val _state = MutableStateFlow<ScreenState>(ScreenState.Idle)
    val state: StateFlow<ScreenState> = _state.asStateFlow()

    private val _stats = MutableStateFlow<ScreenStats?>(null)
    val stats: StateFlow<ScreenStats?> = _stats.asStateFlow()

    /** Set by the home card's buttons, so the screen starts in that mode as it opens. */
    @Volatile var pendingMode: String? = null

    @Volatile private var appCtx: Context? = null
    @Volatile private var activeSession: ScreenSession? = null
    @Volatile private var lastRequestedTransport: String = "auto"

    private val _monitors = MutableStateFlow<List<PcMonitor>>(emptyList())
    val monitors: StateFlow<List<PcMonitor>> = _monitors.asStateFlow()

    private val _workspaces = MutableStateFlow<List<ScreenWorkspace>>(emptyList())
    val workspaces: StateFlow<List<ScreenWorkspace>> = _workspaces.asStateFlow()

    private val _windows = MutableStateFlow<List<ScreenWindow>>(emptyList())
    val windows: StateFlow<List<ScreenWindow>> = _windows.asStateFlow()

    private val _family = MutableStateFlow("ii")
    val family: StateFlow<String> = _family.asStateFlow()

    /** True once the shell has reported its real panel family in this session. */
    private val _familyKnown = MutableStateFlow(false)
    val familyKnown: StateFlow<Boolean> = _familyKnown.asStateFlow()

    /** Original family remembered by the shell while a temporary session override is active. */
    private val _savedFamily = MutableStateFlow("")
    val savedFamily: StateFlow<String> = _savedFamily.asStateFlow()

    /** First confirmed family in this session (fallback for older shells without savedFamily). */
    private val _initialFamily = MutableStateFlow<String?>(null)
    val initialFamily: StateFlow<String?> = _initialFamily.asStateFlow()

    /** True once the decoder has produced the first usable video frame in this session. */
    private val _firstFrameReady = MutableStateFlow(false)
    val firstFrameReady: StateFlow<Boolean> = _firstFrameReady.asStateFlow()

    /** Per-PC mirror tablet choice ("ask", "tablet", "keep"), keyed by PairedPc.id. */
    private val _mirrorTabletPrefs = MutableStateFlow<Map<String, String>>(emptyMap())
    val mirrorTabletPrefs: StateFlow<Map<String, String>> = _mirrorTabletPrefs.asStateFlow()

    private val _audio = MutableStateFlow(false)
    val audio: StateFlow<Boolean> = _audio.asStateFlow()

    /** Whether temporary floating windows on the mirrored output are active. */
    private val _floatWindows = MutableStateFlow(false)
    val floatWindows: StateFlow<Boolean> = _floatWindows.asStateFlow()

    /** Increments when a 4-finger drag targets a tiled window (triggers a brief hint). */
    private val _tiledDragHint = MutableStateFlow(0L)
    val tiledDragHint: StateFlow<Long> = _tiledDragHint.asStateFlow()

    /** Asks the PC for its screens (answered with `monitors`). */
    fun requestMonitors() {
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "monitors"))
    }

    /** Mirror the PC's next screen, without stopping. */
    fun switchNext() {
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "switch").put("output", "next"))
    }

    /** Warp the PC cursor to the centre of the session's output. */
    fun pointer() {
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "pointer"))
    }

    /** Focus workspace [id] on the session's output. */
    fun workspace(id: Int) {
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "workspace").put("to", id))
    }

    /** Step workspaces ("next" or "prev") on the session's output. */
    fun workspaceStep(to: String) {
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "workspace").put("to", to))
    }

    /** Switch the shell's panel family ("tablet", "ii", "waffle", or "restore"). */
    fun setFamily(to: String, floatWindows: Boolean = false) {
        val msg = JSONObject().put("t", "screen").put("a", "family").put("to", to)
        if (floatWindows) msg.put("float", true)
        LinkHub.sendJson(msg)
    }

    /** Toggle temporary floating & centered windows on the mirrored display. */
    fun setFloatWindows(on: Boolean) {
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "floatWindows").put("on", on))
    }

    /** State-aware vertical 3-finger swipe ("up" or "down") for App Drawer & Dashboard. */
    fun swipe(dir: String) {
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "swipe").put("dir", dir))
    }

    /** 4-finger floating-window drag ("start", "move", "end") with normalized delta. */
    fun winDrag(phase: String, seq: Int, dx: Float = 0f, dy: Float = 0f) {
        val msg = JSONObject().put("t", "screen").put("a", "winDrag").put("phase", phase).put("seq", seq)
        if (phase == "move") {
            msg.put("dx", dx.toDouble()).put("dy", dy.toDouble())
        }
        LinkHub.sendJson(msg)
    }

    /** Undo a temporary Tablet switch without ending the stream. */
    fun restoreFamily() {
        val target = when {
            _savedFamily.value.isNotEmpty() -> "restore"
            _initialFamily.value != null && _initialFamily.value != _family.value -> _initialFamily.value!!
            else -> "ii"
        }
        setFamily(target)
    }

    private const val MIRROR_TABLET_PREFIX = "mirror_tablet_"

    fun mirrorTabletPref(ctx: Context, pcId: String): String {
        prefs(ctx)
        return _mirrorTabletPrefs.value[pcId] ?: "ask"
    }

    fun setMirrorTabletPref(ctx: Context, pcId: String, choice: String) {
        val clean = if (choice == "tablet" || choice == "keep") choice else "ask"
        appCtx = ctx.applicationContext
        _mirrorTabletPrefs.value = _mirrorTabletPrefs.value + (pcId to clean)
        val ed = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
        if (clean == "ask") ed.remove(MIRROR_TABLET_PREFIX + pcId) else ed.putString(MIRROR_TABLET_PREFIX + pcId, clean)
        ed.apply()
    }

    /** Focus an open window on the PC by its Hyprland address. */
    fun focusWindow(addr: String) {
        if (addr.isNotEmpty()) {
            LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "focusWindow").put("addr", addr))
        }
    }

    /** Open the launcher on the session's output. */
    fun launcher() {
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "launcher"))
    }

    /**
     * Request routing PC audio to the phone (or back) during a Wi-Fi session. The switch
     * moves at once; the PC's answer (on its first sound packet, or a refusal) confirms it.
     */
    fun setAudio(on: Boolean) {
        _audio.value = on
        if (!on) (activeSession as? ScreenSocket)?.audioOff()
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "audio").put("on", on))
    }

    /** Switch the extended output's orientation ("landscape" or "portrait") during a live session. */
    fun setOrient(to: String) {
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "orient").put("to", to))
    }

    private const val PREFS = "second_screen"
    private val _prefs = MutableStateFlow<ScreenPrefs?>(null)

    /** The stream rates the PC takes (PhoneScreenService), highest first. */
    private val FPS_STEPS = listOf(120, 90, 60, 30)

    /** The rates this phone's display can show, highest first: the first is the default. */
    fun fpsChoices(ctx: Context): List<Int> {
        val modes = ctx.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)?.supportedModes.orEmpty()
        val max = modes.maxOfOrNull { it.refreshRate } ?: 60f
        // 119.9 Hz panels count as 120.
        return FPS_STEPS.filter { it <= max + 1f }.ifEmpty { listOf(FPS_STEPS.last()) }
    }

    fun prefs(ctx: Context): StateFlow<ScreenPrefs?> {
        appCtx = ctx.applicationContext
        if (_prefs.value == null) {
            val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val transport = p.getString("transport", "auto").let {
                if (it == "usb" || it == "wifi" || it == "auto") it else "auto"
            }
            val input = p.getString("input", "touch").let {
                if (it == "pad" || it == "touch") it else "touch"
            }
            val orient = p.getString("orient", "landscape").let {
                if (it == "portrait" || it == "landscape") it else "landscape"
            }
            val barEdge = p.getString("barEdge", "RIGHT").let {
                if (it == "LEFT" || it == "RIGHT" || it == "TOP" || it == "BOTTOM") it else "RIGHT"
            }
            val barAt = p.getFloat("barAt", 0.3f).coerceIn(0f, 1f)
            _prefs.value = ScreenPrefs(
                res = p.getFloat("res", 1f),
                // The display's highest rate unless one was picked: saving any setting wrote
                // `fps` too, so a stored value alone is not a choice.
                fps = fpsChoices(ctx).let { choices ->
                    p.getInt("fps", 0).takeIf { p.getBoolean("fpsChosen", false) && it in choices } ?: choices.first()
                },
                scale = p.getFloat("scale", 1.5f),
                side = p.getString("side", "right") ?: "right",
                bitrate = p.getInt("bitrate", 16),
                mirror = p.getString("mirror", "") ?: "",
                transport = transport,
                adaptive = p.getBoolean("adaptive", true),
                input = input,
                orient = orient,
                codec = p.getString("codec", null).takeIf { it == "hevc" || it == "h264" }
                    ?: if (hevcSupported()) "hevc" else "h264",
                barEdge = barEdge,
                barAt = barAt,
                smooth = p.getBoolean("smooth", false),
                mirrorTipSeen = p.getBoolean("mirrorTipSeen", false),
            )
            val tabletMap = HashMap<String, String>()
            for ((k, v) in p.all) {
                if (k.startsWith(MIRROR_TABLET_PREFIX) && v is String && (v == "tablet" || v == "keep")) {
                    tabletMap[k.removePrefix(MIRROR_TABLET_PREFIX)] = v
                }
            }
            _mirrorTabletPrefs.value = tabletMap
        }
        return _prefs.asStateFlow()
    }

    fun setPrefs(ctx: Context, v: ScreenPrefs) {
        appCtx = ctx.applicationContext
        val fpsChanged = _prefs.value?.let { it.fps != v.fps } ?: false
        _prefs.value = v
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .apply { if (fpsChanged) putBoolean("fpsChosen", true) }
            .putFloat("res", v.res).putInt("fps", v.fps).putFloat("scale", v.scale)
            .putString("side", v.side).putInt("bitrate", v.bitrate).putString("mirror", v.mirror)
            .putString("transport", v.transport).putBoolean("adaptive", v.adaptive)
            .putString("input", v.input).putString("orient", v.orient).putString("codec", v.codec)
            .putString("barEdge", v.barEdge).putFloat("barAt", v.barAt).putBoolean("smooth", v.smooth)
            .putBoolean("mirrorTipSeen", v.mirrorTipSeen).apply()
    }

    /** Frame pacing ([ScreenPrefs.smooth]), read by the decoder on every frame. */
    val smooth: Boolean get() = _prefs.value?.smooth ?: false

    /** Updates live bitrate/adaptive over the side socket (when on Wi-Fi) and persists prefs. */
    fun setQuality(bitrateMbps: Int, adaptive: Boolean) {
        val clamped = bitrateMbps.coerceIn(1, 80)
        appCtx?.let { ctx ->
            val cur = prefs(ctx).value ?: ScreenPrefs()
            setPrefs(ctx, cur.copy(bitrate = clamped, adaptive = adaptive))
        }
        (activeSession as? ScreenSocket)?.sendQuality(clamped * 1_000_000L, adaptive)
    }

    internal fun attachSession(session: ScreenSession) {
        _firstFrameReady.value = false
        activeSession = session
    }

    internal fun markFirstFrame() {
        _firstFrameReady.value = true
    }

    internal fun detachSession(session: ScreenSession) {
        if (activeSession === session) activeSession = null
    }

    internal fun updateStats(stats: ScreenStats?) {
        _stats.value = stats
    }

    /** Live draw on the phone's screen, toggled by the shell. */
    fun draw() {
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "draw"))
    }

    fun start(ctx: Context, mode: String, forceTransport: String? = null) {
        appCtx = ctx.applicationContext
        // The whole display, cutout included, held sideways: the extended output's size.
        val wm = ctx.getSystemService(WindowManager::class.java)
        val b = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
            wm.maximumWindowMetrics.bounds
        } else {
            val dm = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            android.graphics.Rect(0, 0, dm.widthPixels, dm.heightPixels)
        }
        val p = prefs(ctx).value ?: ScreenPrefs()
        val hasWifi = LinkHub.shell.value?.caps?.contains("screenWifi") == true
        val transport = forceTransport ?: if (hasWifi) p.transport else "usb"
        lastRequestedTransport = transport
        AppLog.i("SecondScreen", "start mode=$mode transport=$transport")
        _firstFrameReady.value = false
        _familyKnown.value = false
        _savedFamily.value = ""
        _initialFamily.value = null
        _floatWindows.value = false
        _tiledDragHint.value = 0L
        _state.value = ScreenState.Starting(mode)
        LinkHub.sendJson(
            JSONObject().put("t", "screen").put("a", "start").put("mode", mode)
                .put("w", maxOf(b.width(), b.height())).put("h", minOf(b.width(), b.height()))
                .put("res", p.res.toDouble()).put("fps", p.fps).put("scale", p.scale.toDouble())
                .put("side", p.side).put("bitrate", p.bitrate).put("output", p.mirror)
                .put("transport", transport).put("adaptive", p.adaptive)
                // HEVC needs a decoder for it; the PC falls back to H.264 without an encoder.
                .put("codec", if (p.codec == "hevc" && hevcSupported()) "hevc" else "h264")
                .apply { if (mode == "extend") put("orient", p.orient) },
        )
    }

    fun stop(onlyToken: String? = null) {
        if (onlyToken != null && (_state.value as? ScreenState.Ready)?.token != onlyToken) return
        MirrorRadio.release("screen")
        _stats.value = null
        _audio.value = false
        _workspaces.value = emptyList()
        _windows.value = emptyList()
        _family.value = "ii"
        _familyKnown.value = false
        _savedFamily.value = ""
        _initialFamily.value = null
        _firstFrameReady.value = false
        _floatWindows.value = false
        _tiledDragHint.value = 0L
        activeSession = null
        if (_state.value is ScreenState.Idle) return
        LinkHub.sendJson(JSONObject().put("t", "screen").put("a", "stop"))
        _state.value = ScreenState.Idle
    }

    /** The stream broke on this side (the socket, the decoder). */
    fun failed(code: String) {
        AppLog.w("SecondScreen", "failed: $code")
        stop()
        _state.value = ScreenState.Failed(code)
    }

    /** USB TCP couldn't connect at all: in auto mode, fall back to Wi-Fi rather than failing. */
    fun usbConnectFailed(mode: String) {
        val ctx = appCtx
        val hasWifi = LinkHub.shell.value?.caps?.contains("screenWifi") == true
        if (lastRequestedTransport == "auto" && hasWifi && ctx != null) {
            AppLog.w("SecondScreen", "usb connect failed in auto mode; retrying over wifi")
            stop()
            start(ctx, mode, forceTransport = "wifi")
            return
        }
        failed("stream")
    }

    fun onMessage(m: JSONObject) {
        m.optString("err").ifEmpty { null }?.let {
            AppLog.w("SecondScreen", "pc err: $it")
            MirrorRadio.release("screen")
            _stats.value = null
            _audio.value = false
            _workspaces.value = emptyList()
            _windows.value = emptyList()
            _family.value = "ii"
            _familyKnown.value = false
            _savedFamily.value = ""
            _initialFamily.value = null
            _firstFrameReady.value = false
            _floatWindows.value = false
            _tiledDragHint.value = 0L
            _state.value = ScreenState.Failed(it)
            return
        }
        m.optJSONArray("monitors")?.let { a ->
            _monitors.value = List(a.length()) { i ->
                val o = a.getJSONObject(i)
                PcMonitor(o.optString("name"), o.optString("label"), o.optInt("w"), o.optInt("h"), o.optBoolean("focused"))
            }
            return
        }
        m.optJSONArray("workspaces")?.let { a ->
            _workspaces.value = List(a.length()) { i ->
                val o = a.getJSONObject(i)
                ScreenWorkspace(o.optInt("id"), o.optString("name"), o.optBoolean("active"), o.optInt("windows"))
            }
        }
        m.optJSONArray("windows")?.let { a ->
            _windows.value = List(a.length()) { i ->
                val o = a.getJSONObject(i)
                ScreenWindow(
                    addr = o.optString("addr"),
                    cls = o.optString("cls"),
                    icon = o.optString("icon"),
                    title = o.optString("title"),
                    active = o.optBoolean("active"),
                    ws = o.optInt("ws"),
                )
            }.filter { it.addr.isNotEmpty() }
        }
        m.optString("family").ifEmpty { null }?.let { fam ->
            _family.value = fam
            if (!_familyKnown.value) {
                _familyKnown.value = true
                _initialFamily.value = fam
            }
        }
        if (m.has("savedFamily")) {
            _savedFamily.value = m.optString("savedFamily")
        }
        if (m.has("floatWindows")) {
            _floatWindows.value = m.optBoolean("floatWindows", false)
        }
        if (m.optString("winDragErr") == "tiled") {
            _tiledDragHint.value = System.currentTimeMillis()
        }
        if (m.has("audio")) {
            _audio.value = m.optBoolean("audio", false)
            if (!_audio.value) (activeSession as? ScreenSocket)?.audioOff()
        }
        val cur = _state.value
        when (m.optString("state")) {
            "starting" -> if (cur !is ScreenState.Ready) _state.value = ScreenState.Starting(m.optString("mode", "extend"))
            "ready" -> {
                val transport = m.optString("transport", "usb").ifEmpty { "usb" }
                val w = m.optInt("w", 1920)
                val h = m.optInt("h", 1080)
                val orient = m.optString("orient", "").ifEmpty { if (h > w) "portrait" else "landscape" }
                AppLog.i("SecondScreen", "ready mode=${m.optString("mode", "extend")} transport=$transport ${w}x$h")
                _state.value = ScreenState.Ready(
                    mode = m.optString("mode", "extend"),
                    port = m.optInt("port", 0),
                    token = m.optString("token"),
                    width = w,
                    height = h,
                    output = m.optString("output"),
                    screens = m.optInt("screens", 1),
                    transport = transport,
                    orient = orient,
                )
                if (transport == "wifi") {
                    appCtx?.let {
                        MirrorRadio.hold(
                            it,
                            "screen",
                            (LinkHub.status.value as? LinkStatus.Online)?.host,
                            LinkHub.pc.value?.port ?: 0,
                        )
                    }
                }
            }
            // Another mode from the Displays page, or another screen mirrored: the picture's shape follows.
            "size" -> if (cur is ScreenState.Ready) _state.value = cur.copy(
                width = m.optInt("w", cur.width),
                height = m.optInt("h", cur.height),
                output = m.optString("output", cur.output),
                orient = m.optString("orient", "").ifEmpty { cur.orient },
            )
            "stopped" -> {
                MirrorRadio.release("screen")
                _stats.value = null
                _audio.value = false
                _workspaces.value = emptyList()
                _windows.value = emptyList()
                _family.value = "ii"
                _familyKnown.value = false
                _savedFamily.value = ""
                _initialFamily.value = null
                _firstFrameReady.value = false
                _floatWindows.value = false
                _tiledDragHint.value = 0L
                if (cur !is ScreenState.Failed) _state.value = ScreenState.Idle
            }
        }
    }
}
