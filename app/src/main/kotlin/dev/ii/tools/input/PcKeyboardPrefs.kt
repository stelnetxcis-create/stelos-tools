package dev.ii.tools.input

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/** Unified keyboard output sink shared by Mirror, Extend, and Touchpad. */
interface PcKeySink {
    fun sendText(text: String)
    fun sendKey(key: String, mods: Collection<String> = emptyList())
}

/** One user-pinned shortcut for a specific PC (max 4 per PC). */
data class PcShortcut(
    val id: String,
    val label: String,
    val key: String,
    val mods: List<String>,
) {
    fun displayLabel(): String = label.ifBlank { formatCombo(key, mods) }

    companion object {
        private val MOD_ORDER = listOf("ctrl", "alt", "shift", "super")
        private val MOD_LABELS = mapOf(
            "ctrl" to "Ctrl",
            "alt" to "Alt",
            "shift" to "Shift",
            "super" to "Super",
        )

        fun formatCombo(key: String, mods: Collection<String>): String {
            val ordered = MOD_ORDER.filter { it in mods }.mapNotNull { MOD_LABELS[it] }
            val keyLabel = when (key) {
                "Escape" -> "Esc"
                "BackSpace" -> "Bksp"
                "Return" -> "Enter"
                "space" -> "Space"
                "Page_Up" -> "PgUp"
                "Page_Down" -> "PgDn"
                "Delete" -> "Del"
                "Insert" -> "Ins"
                else -> if (key.length == 1) key.uppercase() else key
            }
            return (ordered + keyLabel).joinToString("+")
        }
    }
}

/**
 * Pure Kotlin state machine for PC keyboard modifiers (one-shot armed + physical hold).
 *
 * - Tapping a modifier arms it for the next key press, then clears it.
 * - Holding a modifier while tapping one or more keys sends the combination repeatedly
 *   without disarming the held modifier; releasing it afterwards leaves it inactive.
 * - [clearAll] drops every armed and held modifier on PC/focus/mode/connection change.
 */
class PcModifierState {
    private val _armed = LinkedHashSet<String>()
    private val _held = LinkedHashSet<String>()
    private val _usedWhileHeld = HashSet<String>()

    val armed: Set<String> get() = _armed.toSet()
    val held: Set<String> get() = _held.toSet()
    val effective: Set<String> get() = (_armed + _held)

    fun onModifierDown(mod: String) {
        _held.add(mod)
        _usedWhileHeld.remove(mod)
    }

    fun onModifierUp(mod: String) {
        val wasHeld = _held.remove(mod)
        val used = _usedWhileHeld.remove(mod)
        if (wasHeld && !used) {
            // Pure tap: toggle one-shot armed state.
            if (!_armed.add(mod)) _armed.remove(mod)
        }
    }

    /** Tap helper for non-pointer triggers (accessibility / tests). */
    fun toggleArmed(mod: String) {
        if (!_armed.add(mod)) _armed.remove(mod)
    }

    /**
     * Resolves the modifiers to send with a key press, clears one-shot [armed] modifiers,
     * and marks any currently [held] modifiers as used so lifting them won't re-arm them.
     */
    fun consumeForKey(): List<String> {
        val result = effective.toList()
        _armed.clear()
        _usedWhileHeld.addAll(_held)
        return result
    }

    fun clearAll() {
        _armed.clear()
        _held.clear()
        _usedWhileHeld.clear()
    }
}

/** Persisted PC keyboard mode ("pc" or "text") and up to 4 pinned shortcuts per PC. */
object PcKeyboardPrefs {
    const val MODE_PC = "pc"
    const val MODE_TEXT = "text"
    const val MAX_SHORTCUTS = 4

    private const val PREFS = "pc_keyboard"
    private const val KEY_MODE = "mode"
    private const val SHORTCUT_PREFIX = "shortcuts_"

    private val _mode = MutableStateFlow<String?>(null)
    private val _shortcuts = MutableStateFlow<Map<String, List<PcShortcut>>>(emptyMap())

    fun mode(ctx: Context): StateFlow<String?> {
        ensureLoaded(ctx)
        return _mode.asStateFlow()
    }

    fun shortcuts(ctx: Context): StateFlow<Map<String, List<PcShortcut>>> {
        ensureLoaded(ctx)
        return _shortcuts.asStateFlow()
    }

    fun setMode(ctx: Context, mode: String) {
        val clean = if (mode == MODE_TEXT) MODE_TEXT else MODE_PC
        ensureLoaded(ctx)
        _mode.value = clean
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_MODE, clean).apply()
    }

    fun addShortcut(ctx: Context, pcId: String, shortcut: PcShortcut) {
        ensureLoaded(ctx)
        val cur = _shortcuts.value[pcId].orEmpty()
        if (cur.size >= MAX_SHORTCUTS) return
        val next = cur + shortcut
        saveShortcuts(ctx, pcId, next)
    }

    fun removeShortcut(ctx: Context, pcId: String, shortcutId: String) {
        ensureLoaded(ctx)
        val cur = _shortcuts.value[pcId].orEmpty()
        val next = cur.filterNot { it.id == shortcutId }
        saveShortcuts(ctx, pcId, next)
    }

    private fun saveShortcuts(ctx: Context, pcId: String, list: List<PcShortcut>) {
        _shortcuts.value = _shortcuts.value + (pcId to list)
        val arr = JSONArray()
        for (s in list) {
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("label", s.label)
                    .put("key", s.key)
                    .put("mods", JSONArray(s.mods)),
            )
        }
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(SHORTCUT_PREFIX + pcId, arr.toString())
            .apply()
    }

    private fun ensureLoaded(ctx: Context) {
        if (_mode.value != null) return
        val p = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val m = p.getString(KEY_MODE, MODE_PC)
        _mode.value = if (m == MODE_TEXT) MODE_TEXT else MODE_PC
        val map = HashMap<String, List<PcShortcut>>()
        for ((k, v) in p.all) {
            if (!k.startsWith(SHORTCUT_PREFIX) || v !is String) continue
            val pcId = k.removePrefix(SHORTCUT_PREFIX)
            val parsed = parseShortcuts(v)
            if (parsed.isNotEmpty()) map[pcId] = parsed
        }
        _shortcuts.value = map
    }

    internal fun parseShortcuts(raw: String): List<PcShortcut> = runCatching {
        val arr = JSONArray(raw)
        List(arr.length().coerceAtMost(MAX_SHORTCUTS)) { i ->
            val o = arr.getJSONObject(i)
            val modsArr = o.optJSONArray("mods")
            val mods = if (modsArr != null) List(modsArr.length()) { j -> modsArr.optString(j) }.filter { it.isNotEmpty() } else emptyList()
            PcShortcut(
                id = o.optString("id").ifEmpty { "s$i" },
                label = o.optString("label"),
                key = o.optString("key"),
                mods = mods,
            )
        }.filter { it.key.isNotEmpty() }
    }.getOrDefault(emptyList())
}
