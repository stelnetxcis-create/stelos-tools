package dev.ii.tools.wear

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import dev.ii.tools.R
import dev.ii.tools.link.LinkHub
import dev.ii.tools.link.LinkStatus
import dev.ii.tools.link.UnlockVault
import kotlinx.coroutines.launch

/** Short-lived (30 s) pending unlock request initiated by a Wear OS watch. */
data class PendingWearUnlock(
    val reqId: String,
    val watchNodeId: String,
    val watchName: String,
    val pcId: String,
    val pcName: String,
    val expiresAtMs: Long,
) {
    fun isValid(nowMs: Long): Boolean = nowMs < expiresAtMs
}

object WearUnlockRequests {
    private const val CHANNEL = "wear_unlock"
    private const val NOTIF_ID = 49101
    internal const val EXTRA_REQ_ID = "req_id"

    @Volatile private var pending: PendingWearUnlock? = null

    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL,
                    ctx.getString(R.string.wear_unlock_channel),
                    NotificationManager.IMPORTANCE_HIGH,
                ).apply {
                    description = ctx.getString(R.string.wear_unlock_channel_desc)
                },
            )
        }
    }

    fun canNotify(ctx: Context): Boolean {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                return false
            }
        }
        return true
    }

    /** Creates a 30 s pending unlock request and posts the phone approval notification. */
    fun request(
        ctx: Context,
        reqId: String,
        watchNodeId: String,
        watchName: String,
        pcId: String,
        pcName: String,
        nowMs: Long = System.currentTimeMillis(),
    ): String? {
        if (!UnlockVault.canUseBiometric(ctx)) return "no_biometric"
        if (!canNotify(ctx)) return "open_app"
        ensureChannel(ctx)

        val item = PendingWearUnlock(
            reqId = reqId,
            watchNodeId = watchNodeId,
            watchName = watchName,
            pcId = pcId,
            pcName = pcName,
            expiresAtMs = nowMs + WearProtocol.UNLOCK_EXPIRY_MS,
        )
        pending = item

        val intent = Intent(ctx, WearUnlockActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(EXTRA_REQ_ID, reqId)
        }
        val pi = PendingIntent.getActivity(
            ctx,
            NOTIF_ID,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = Notification.Builder(ctx, CHANNEL)
            .setSmallIcon(R.drawable.rounded_lock)
            .setContentTitle(ctx.getString(R.string.wear_unlock_notif_title, pcName))
            .setContentText(ctx.getString(R.string.wear_unlock_notif_body, watchName))
            .setAutoCancel(true)
            .setTimeoutAfter(WearProtocol.UNLOCK_EXPIRY_MS)
            .setContentIntent(pi)
            .build()
        ctx.getSystemService(NotificationManager::class.java)?.notify(NOTIF_ID, notif)
        return null
    }

    fun takeValid(reqId: String?, nowMs: Long = System.currentTimeMillis()): PendingWearUnlock? {
        val cur = pending ?: return null
        if (reqId != null && cur.reqId != reqId) return null
        if (!cur.isValid(nowMs)) {
            pending = null
            return null
        }
        return cur
    }

    fun invalidate(ctx: Context? = null) {
        pending = null
        ctx?.getSystemService(NotificationManager::class.java)?.cancel(NOTIF_ID)
    }
}

/**
 * Transparent approval activity launched from the Wear OS unlock notification.
 * Runs the phone's biometric prompt, then re-validates expiry, target PC, and online state
 * before delegating to [LinkHub.unlockBiometric].
 */
class WearUnlockActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val reqId = intent?.getStringExtra(WearUnlockRequests.EXTRA_REQ_ID)
        val req = WearUnlockRequests.takeValid(reqId)
        if (req == null || !isTargetValid(req)) {
            WearUnlockRequests.invalidate(this)
            finish()
            return
        }

        UnlockVault.authenticate(
            ctx = this,
            onSuccess = {
                // Re-validate expiry, target PC, and online status after biometric confirmation.
                val stillValid = WearUnlockRequests.takeValid(req.reqId)
                WearUnlockRequests.invalidate(this)
                if (stillValid != null && isTargetValid(stillValid)) {
                    lifecycleScope.launch {
                        val err = LinkHub.unlockBiometric()
                        WearBridge.sendAck(applicationContext, req.watchNodeId, req.reqId, err == null, err)
                        WearBridge.pushState(applicationContext, req.watchNodeId)
                        finish()
                    }
                } else {
                    WearBridge.sendAck(applicationContext, req.watchNodeId, req.reqId, false, "expired")
                    finish()
                }
            },
            onCancel = {
                WearUnlockRequests.invalidate(this)
                WearBridge.sendAck(applicationContext, req.watchNodeId, req.reqId, false, "cancelled")
                finish()
            },
            onError = { code ->
                WearUnlockRequests.invalidate(this)
                WearBridge.sendAck(applicationContext, req.watchNodeId, req.reqId, false, code)
                finish()
            },
        )
    }

    private fun isTargetValid(req: PendingWearUnlock): Boolean {
        val online = LinkHub.status.value is LinkStatus.Online
        val pc = LinkHub.pc.value
        val locked = "lock" in LinkHub.active.value
        return online && pc != null && pc.fingerprint == req.pcId && locked
    }
}
