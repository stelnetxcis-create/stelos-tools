package dev.ii.tools.wear

/** Wire paths and strict action allowlist for Wear OS ↔ phone MessageClient. */
object WearProtocol {
    const val PATH_CMD = "/ii/wear/cmd"
    const val PATH_STATE = "/ii/wear/state"
    const val PATH_ACK = "/ii/wear/ack"
    const val PATH_ART = "/ii/wear/art"

    const val MAX_CMD_AGE_MS = 15_000L
    const val MAX_CMD_FUTURE_SKEW_MS = 5_000L
    const val UNLOCK_EXPIRY_MS = 30_000L
    const val MAX_SEEN_IDS = 128

    enum class Action(val wire: String) {
        STATE("state"),
        MEDIA_PREV("media_prev"),
        MEDIA_PLAY_PAUSE("media_play_pause"),
        MEDIA_NEXT("media_next"),
        LOCK("lock"),
        REQUEST_UNLOCK("request_unlock"),
        WAKE("wake"),
        VOLUME_DELTA("volume_delta"),
        VOLUME_SET("volume_set"),
        MUTE_TOGGLE("mute_toggle"),
        SELECT_PC("select_pc");

        companion object {
            fun fromWire(value: String): Action? = entries.firstOrNull { it.wire == value }
        }
    }
}

data class WearCommand(
    val reqId: String,
    val tsMs: Long,
    val pcId: String,
    val action: WearProtocol.Action,
    val arg: String? = null,
)

data class WearValidationContext(
    val nowMs: Long,
    val watchAuthorized: Boolean,
    val pcAuthorized: Boolean,
    val selectedPcId: String?,
    val linkOnline: Boolean,
    val locked: Boolean,
    val canLock: Boolean,
    val canUnlock: Boolean,
    val canWake: Boolean = false,
    val canMedia: Boolean,
    val canAudio: Boolean,
)

sealed interface WearValidationResult {
    data object Allowed : WearValidationResult
    data class Rejected(val code: String) : WearValidationResult
}

/**
 * Pure Kotlin validator for watch commands: checks allowlist, freshness, replay/duplicates,
 * per-watch and per-PC authorization, link readiness, and shell capabilities.
 */
class WearCommandValidator {
    private val seen = LinkedHashMap<String, Long>(64, 0.75f, false)

    @Synchronized
    fun validate(cmd: WearCommand, ctx: WearValidationContext): WearValidationResult {
        if (cmd.reqId.isBlank()) return WearValidationResult.Rejected("bad_req")
        if (cmd.tsMs <= 0L) return WearValidationResult.Rejected("expired")
        val age = ctx.nowMs - cmd.tsMs
        if (age > WearProtocol.MAX_CMD_AGE_MS || age < -WearProtocol.MAX_CMD_FUTURE_SKEW_MS) {
            return WearValidationResult.Rejected("expired")
        }
        if (seen.containsKey(cmd.reqId)) {
            return WearValidationResult.Rejected("duplicate")
        }
        remember(cmd.reqId, ctx.nowMs)

        if (!ctx.watchAuthorized) return WearValidationResult.Rejected("unauthorized")

        if (cmd.action == WearProtocol.Action.STATE) return WearValidationResult.Allowed
        if (cmd.action == WearProtocol.Action.SELECT_PC) {
            if (cmd.pcId.isBlank()) return WearValidationResult.Rejected("bad_pc")
            if (!ctx.pcAuthorized) return WearValidationResult.Rejected("pc_unauthorized")
            return WearValidationResult.Allowed
        }

        if (cmd.pcId.isBlank() || !ctx.pcAuthorized) {
            return WearValidationResult.Rejected("pc_unauthorized")
        }
        if (ctx.selectedPcId == null || cmd.pcId != ctx.selectedPcId) {
            return WearValidationResult.Rejected("pc_mismatch")
        }
        if (cmd.action == WearProtocol.Action.WAKE) {
            return when {
                ctx.linkOnline -> WearValidationResult.Rejected("already_online")
                !ctx.canWake -> WearValidationResult.Rejected("unsupported")
                else -> WearValidationResult.Allowed
            }
        }
        if (!ctx.linkOnline) {
            return WearValidationResult.Rejected("offline")
        }

        return when (cmd.action) {
            WearProtocol.Action.LOCK -> if (ctx.canLock) WearValidationResult.Allowed else WearValidationResult.Rejected("unsupported")
            WearProtocol.Action.REQUEST_UNLOCK -> when {
                !ctx.locked -> WearValidationResult.Rejected("not_locked")
                !ctx.canUnlock -> WearValidationResult.Rejected("unsupported")
                else -> WearValidationResult.Allowed
            }
            WearProtocol.Action.MEDIA_PREV,
            WearProtocol.Action.MEDIA_PLAY_PAUSE,
            WearProtocol.Action.MEDIA_NEXT,
            -> if (ctx.canMedia) WearValidationResult.Allowed else WearValidationResult.Rejected("unsupported")
            WearProtocol.Action.VOLUME_DELTA,
            WearProtocol.Action.VOLUME_SET,
            WearProtocol.Action.MUTE_TOGGLE,
            -> if (ctx.canAudio) WearValidationResult.Allowed else WearValidationResult.Rejected("unsupported")
            WearProtocol.Action.STATE,
            WearProtocol.Action.SELECT_PC,
            WearProtocol.Action.WAKE,
            -> WearValidationResult.Allowed
        }
    }

    private fun remember(reqId: String, nowMs: Long) {
        val it = seen.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value > WearProtocol.MAX_CMD_AGE_MS * 2) it.remove()
        }
        while (seen.size >= WearProtocol.MAX_SEEN_IDS) {
            val first = seen.keys.firstOrNull() ?: break
            seen.remove(first)
        }
        seen[reqId] = nowMs
    }
}
