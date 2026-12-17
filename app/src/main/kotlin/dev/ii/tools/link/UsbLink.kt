package dev.ii.tools.link

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.provider.Settings

/**
 * The link over a USB cable, with no network at all. The PC's shell runs
 * `adb reverse tcp:<port> tcp:<port>` when the phone shows up with USB debugging allowed,
 * so [HOST]:<port> here is the PC's helper. TLS and the pinned fingerprint are the same as
 * on the LAN; loopback only changes the road.
 *
 * The cable's state comes from the system's sticky `USB_STATE` broadcast (no polling).
 * The shell confirms the reverse with a broadcast to [UsbNudge], so the phone connects at
 * once instead of on its next backoff.
 */
object UsbLink {
    const val HOST = "127.0.0.1"
    private const val USB_STATE = "android.hardware.usb.action.USB_STATE"

    /** Plugged into a host with USB debugging on: the only way an `adb reverse` exists. */
    @Volatile
    private var cable = false

    /** The PC said it set the reverse; holds until the cable comes out. */
    @Volatile
    private var nudged = false

    fun isUp(): Boolean = cable || nudged

    fun isUsb(host: String?): Boolean = host == HOST

    /** Follows the cable for the life of the process; [onChange] runs when it comes or goes. */
    fun watch(ctx: Context, onChange: () -> Unit) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                val was = isUp()
                read(c, intent)
                if (isUp() != was) onChange()
            }
        }
        val filter = IntentFilter(USB_STATE)
        val sticky = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) ctx.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
            else ctx.registerReceiver(receiver, filter)
        }.getOrNull()
        sticky?.let { read(ctx, it) }
    }

    private fun read(ctx: Context, intent: Intent) {
        val connected = intent.getBooleanExtra("connected", false)
        // Some ROMs leave the `adb` extra out: the global switch says the same.
        val adb = intent.getBooleanExtra("adb", false) ||
            runCatching { Settings.Global.getInt(ctx.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1 }.getOrDefault(false)
        cable = connected && adb
        if (!connected) nudged = false
    }

    internal fun onNudge() {
        nudged = true
    }
}

/**
 * `adb shell am broadcast -a dev.ii.tools.USB_LINK -n dev.ii.tools/.link.UsbNudge`, sent by
 * the shell once the reverse is set. Guarded by `DUMP`, which only the system and adb's
 * shell hold, so no app can poke the link.
 */
class UsbNudge : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        LinkHub.init(context)
        UsbLink.onNudge()
        LinkHub.onUsbUp()
    }
}
