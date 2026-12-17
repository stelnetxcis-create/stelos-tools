package dev.ii.tools.wear

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WearCommandValidatorTest {
    private val now = 1_700_000_000_000L

    private fun baseCtx(
        watchAuthorized: Boolean = true,
        pcAuthorized: Boolean = true,
        selectedPcId: String? = "pc-a",
        linkOnline: Boolean = true,
        locked: Boolean = false,
        canLock: Boolean = true,
        canUnlock: Boolean = true,
        canMedia: Boolean = true,
        canAudio: Boolean = true,
    ) = WearValidationContext(
        nowMs = now,
        watchAuthorized = watchAuthorized,
        pcAuthorized = pcAuthorized,
        selectedPcId = selectedPcId,
        linkOnline = linkOnline,
        locked = locked,
        canLock = canLock,
        canUnlock = canUnlock,
        canMedia = canMedia,
        canAudio = canAudio,
    )

    @Test
    fun rejectsUnauthorizedWatchAndUnauthorizedPc() {
        val v = WearCommandValidator()
        val cmd = WearCommand("r1", now, "pc-a", WearProtocol.Action.LOCK)
        assertEquals(
            WearValidationResult.Rejected("unauthorized"),
            v.validate(cmd, baseCtx(watchAuthorized = false)),
        )
        val cmd2 = WearCommand("r2", now, "pc-a", WearProtocol.Action.LOCK)
        assertEquals(
            WearValidationResult.Rejected("pc_unauthorized"),
            v.validate(cmd2, baseCtx(pcAuthorized = false)),
        )
    }

    @Test
    fun rejectsExpiredAndDuplicateCommands() {
        val v = WearCommandValidator()
        val stale = WearCommand("r-old", now - 20_000L, "pc-a", WearProtocol.Action.LOCK)
        assertEquals(WearValidationResult.Rejected("expired"), v.validate(stale, baseCtx()))

        val fresh = WearCommand("r-dup", now - 1_000L, "pc-a", WearProtocol.Action.LOCK)
        assertEquals(WearValidationResult.Allowed, v.validate(fresh, baseCtx()))
        assertEquals(WearValidationResult.Rejected("duplicate"), v.validate(fresh, baseCtx()))
    }

    @Test
    fun rejectsOfflineAndPcMismatchWithoutDelayingExecution() {
        val v = WearCommandValidator()
        val off = WearCommand("r-off", now, "pc-a", WearProtocol.Action.MEDIA_PLAY_PAUSE)
        assertEquals(WearValidationResult.Rejected("offline"), v.validate(off, baseCtx(linkOnline = false)))

        val mismatch = WearCommand("r-mis", now, "pc-b", WearProtocol.Action.MEDIA_PLAY_PAUSE)
        assertEquals(
            WearValidationResult.Rejected("pc_mismatch"),
            v.validate(mismatch, baseCtx(selectedPcId = "pc-a")),
        )
    }

    @Test
    fun unlockRequestRequiresLockedPcAndCapabilityAndExpiresAfter30s() {
        val v = WearCommandValidator()
        val notLocked = WearCommand("r-u1", now, "pc-a", WearProtocol.Action.REQUEST_UNLOCK)
        assertEquals(WearValidationResult.Rejected("not_locked"), v.validate(notLocked, baseCtx(locked = false)))

        val okUnlock = WearCommand("r-u2", now, "pc-a", WearProtocol.Action.REQUEST_UNLOCK)
        assertEquals(WearValidationResult.Allowed, v.validate(okUnlock, baseCtx(locked = true)))

        val pending = PendingWearUnlock("r-u2", "node-1", "Galaxy Watch", "pc-a", "fedora", now + 30_000L)
        assertTrue(pending.isValid(now + 29_999L))
        assertFalse(pending.isValid(now + 30_000L))
    }

    @Test
    fun allowsOnlyEnumeratedActions() {
        assertEquals(null, WearProtocol.Action.fromWire("shell_exec"))
        assertEquals(null, WearProtocol.Action.fromWire("deck"))
        assertEquals(WearProtocol.Action.LOCK, WearProtocol.Action.fromWire("lock"))
        assertEquals(WearProtocol.Action.WAKE, WearProtocol.Action.fromWire("wake"))
    }

    @Test
    fun wakeRequiresOfflinePcAndSavedTargets() {
        val v = WearCommandValidator()
        val wake1 = WearCommand("w1", now, "pc-a", WearProtocol.Action.WAKE)
        assertEquals(
            WearValidationResult.Allowed,
            v.validate(wake1, baseCtx(linkOnline = false).copy(canWake = true)),
        )
        val wake2 = WearCommand("w2", now, "pc-a", WearProtocol.Action.WAKE)
        assertEquals(
            WearValidationResult.Rejected("already_online"),
            v.validate(wake2, baseCtx(linkOnline = true).copy(canWake = true)),
        )
        val wake3 = WearCommand("w3", now, "pc-a", WearProtocol.Action.WAKE)
        assertEquals(
            WearValidationResult.Rejected("unsupported"),
            v.validate(wake3, baseCtx(linkOnline = false).copy(canWake = false)),
        )
    }
}
