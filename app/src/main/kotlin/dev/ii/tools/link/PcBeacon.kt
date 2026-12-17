package dev.ii.tools.link

import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetSocketAddress

/**
 * Hears a paired PC say it is up (`iilink!`, the helper's announce: at its start and after
 * a resume), so a phone in the background connects at once instead of when its backoff
 * runs out. That backoff only counts awake time, so asleep it can stretch for many minutes.
 *
 * One blocked thread per port while [LinkService] runs: it costs nothing until a packet
 * comes, and that packet is what wakes the phone.
 */
object PcBeacon {
    private const val MARK = "iilink!"
    private val sockets = mutableMapOf<Int, DatagramSocket>()

    @Synchronized
    fun start() {
        val ports = LinkHub.beaconPorts()
        (sockets.keys - ports).forEach { sockets.remove(it)?.close() }
        for (port in ports - sockets.keys) {
            val sock = runCatching {
                DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(port))
                }
            }.getOrNull() ?: continue
            sockets[port] = sock
            Thread({ listen(sock) }, "PcBeacon-$port").apply { isDaemon = true }.start()
        }
    }

    @Synchronized
    fun stop() {
        sockets.values.forEach { it.close() }
        sockets.clear()
    }

    private fun listen(sock: DatagramSocket) {
        val buf = ByteArray(512)
        while (!sock.isClosed) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                sock.receive(packet)
            } catch (_: Exception) {
                break
            }
            val text = String(packet.data, 0, packet.length)
            if (!text.startsWith(MARK)) continue
            val fp = runCatching { JSONObject(text.substring(MARK.length)).optString("fp") }.getOrNull()
            if (!fp.isNullOrEmpty()) runCatching { LinkHub.onPcUp(fp) }
        }
    }
}
