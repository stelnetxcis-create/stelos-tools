package dev.ii.tools.link.relay

import dev.ii.tools.diag.AppLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.Base64
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * Minimal, restricted TLS + RFC 6455 WebSocket server for the Android relay.
 *
 * Accepts ONLY `GET /iilink/1` (never screen, camera, mic, or file lanes), enforces a 64 KiB
 * frame cap and 200 s read timeout, and sends a WebSocket ping every 60 s so sleeping clients
 * stay connected.
 */
internal class RelayWsServer(
    private val sslContext: SSLContext,
    private val port: Int,
    private val scope: CoroutineScope,
    private val onConnection: suspend (WsConn) -> Unit,
) {
    @Volatile private var serverSocket: SSLServerSocket? = null
    @Volatile private var acceptJob: Job? = null

    fun start(): Boolean {
        return try {
            val ssf = sslContext.serverSocketFactory
            val srv = (ssf.createServerSocket() as SSLServerSocket).apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            serverSocket = srv
            acceptJob = scope.launch(Dispatchers.IO) {
                while (isActive && !srv.isClosed) {
                    val sock = try {
                        srv.accept() as SSLSocket
                    } catch (_: Exception) {
                        if (srv.isClosed) break
                        continue
                    }
                    launch(Dispatchers.IO) { handleSocket(sock) }
                }
            }
            true
        } catch (e: Exception) {
            AppLog.w("RelayWs", "Failed to bind port $port: ${e.message}")
            stop()
            false
        }
    }

    fun stop() {
        acceptJob?.cancel()
        acceptJob = null
        runCatching { serverSocket?.close() }
        serverSocket = null
    }

    private suspend fun handleSocket(sock: SSLSocket) {
        try {
            sock.tcpNoDelay = true
            sock.soTimeout = HANDSHAKE_TIMEOUT_MS
            sock.startHandshake()
            val input = BufferedInputStream(sock.inputStream, 4096)
            val output = sock.outputStream
            if (!performHandshake(input, output)) {
                sock.close()
                return
            }
            sock.soTimeout = SILENCE_TIMEOUT_MS
            val conn = WsConn(sock, input, output)
            val pingJob = scope.launch(Dispatchers.IO) {
                while (isActive && !conn.isClosed) {
                    delay(PING_INTERVAL_MS)
                    if (!conn.sendPing()) break
                }
            }
            try {
                onConnection(conn)
            } finally {
                pingJob.cancel()
                conn.close()
            }
        } catch (_: Exception) {
            runCatching { sock.close() }
        }
    }

    private fun performHandshake(input: InputStream, output: OutputStream): Boolean {
        val requestLine = readAsciiLine(input) ?: return false
        val parts = requestLine.split(' ')
        if (parts.size < 2 || parts[0] != "GET" || parts[1] != PATH) {
            writeHttpError(output, "404 Not Found")
            return false
        }
        var wsKey: String? = null
        var upgradeOk = false
        var headerCount = 0
        while (true) {
            val line = readAsciiLine(input) ?: return false
            if (line.isEmpty()) break
            if (++headerCount > 48) return false
            val colon = line.indexOf(':')
            if (colon <= 0) continue
            val name = line.substring(0, colon).trim().lowercase()
            val value = line.substring(colon + 1).trim()
            when (name) {
                "sec-websocket-key" -> wsKey = value
                "upgrade" -> if (value.equals("websocket", ignoreCase = true)) upgradeOk = true
            }
        }
        if (!upgradeOk || wsKey.isNullOrEmpty()) {
            writeHttpError(output, "400 Bad Request")
            return false
        }
        val accept = Base64.getEncoder().encodeToString(
            MessageDigest.getInstance("SHA-1").digest((wsKey + WS_GUID).toByteArray(Charsets.US_ASCII)),
        )
        val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: $accept\r\n\r\n"
        output.write(resp.toByteArray(Charsets.US_ASCII))
        output.flush()
        return true
    }

    private fun writeHttpError(output: OutputStream, status: String) {
        runCatching {
            output.write("HTTP/1.1 $status\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray(Charsets.US_ASCII))
            output.flush()
        }
    }

    private fun readAsciiLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream(128)
        while (buf.size() < 2048) {
            val b = input.read()
            if (b == -1) return null
            if (b == '\n'.code) {
                val arr = buf.toByteArray()
                val end = if (arr.isNotEmpty() && arr[arr.size - 1] == '\r'.code.toByte()) arr.size - 1 else arr.size
                return String(arr, 0, end, Charsets.US_ASCII)
            }
            buf.write(b)
        }
        return null
    }

    internal class WsConn(
        private val sock: SSLSocket,
        private val input: InputStream,
        private val output: OutputStream,
    ) {
        private val writeLock = Any()
        @Volatile var isClosed = false
            private set

        val remoteAddress: String get() = sock.inetAddress?.hostAddress.orEmpty()

        /** Reads the next complete UTF-8 text message, handling ping/pong/close automatically. Null on EOF/close. */
        fun readText(): String? {
            val msgBuf = ByteArrayOutputStream()
            var inText = false
            while (!isClosed) {
                val b0 = input.read()
                if (b0 == -1) return null
                val b1 = input.read()
                if (b1 == -1) return null
                val fin = (b0 and 0x80) != 0
                val opcode = b0 and 0x0f
                val masked = (b1 and 0x80) != 0
                if (!masked) {
                    // RFC 6455 §5.1: client-to-server frames MUST be masked.
                    close(1002)
                    return null
                }
                var len = (b1 and 0x7f).toLong()
                if (len == 126L) {
                    val h = input.read()
                    val l = input.read()
                    if (h == -1 || l == -1) return null
                    len = ((h shl 8) or l).toLong()
                } else if (len == 127L) {
                    len = 0
                    for (i in 0 until 8) {
                        val b = input.read()
                        if (b == -1) return null
                        len = (len shl 8) or b.toLong()
                    }
                }
                if (len < 0 || len > MAX_FRAME_BYTES || msgBuf.size() + len > MAX_FRAME_BYTES) {
                    close(1009)
                    return null
                }
                val mask = ByteArray(4)
                if (!readFully(mask)) return null
                val payload = ByteArray(len.toInt())
                if (!readFully(payload)) return null
                for (i in payload.indices) {
                    payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
                when (opcode) {
                    0x8 -> { // Close
                        close(1000)
                        return null
                    }
                    0x9 -> { // Ping -> Pong
                        sendFrame(0xA, payload)
                    }
                    0xA -> { // Pong -> ignore (keeps soTimeout alive)
                    }
                    0x1 -> { // Text
                        msgBuf.reset()
                        msgBuf.write(payload)
                        if (fin) return msgBuf.toString("UTF-8")
                        inText = true
                    }
                    0x0 -> { // Continuation
                        if (!inText) {
                            close(1002)
                            return null
                        }
                        msgBuf.write(payload)
                        if (fin) return msgBuf.toString("UTF-8")
                    }
                    else -> {
                        close(1003)
                        return null
                    }
                }
            }
            return null
        }

        fun sendText(text: String): Boolean = sendFrame(0x1, text.toByteArray(Charsets.UTF_8))

        fun sendPing(): Boolean = sendFrame(0x9, ByteArray(0))

        private fun sendFrame(opcode: Int, payload: ByteArray): Boolean {
            if (isClosed) return false
            return synchronized(writeLock) {
                if (isClosed) return@synchronized false
                try {
                    output.write(0x80 or (opcode and 0x0f))
                    val len = payload.size
                    when {
                        len <= 125 -> output.write(len)
                        len <= 65535 -> {
                            output.write(126)
                            output.write((len ushr 8) and 0xff)
                            output.write(len and 0xff)
                        }
                        else -> {
                            output.write(127)
                            for (i in 7 downTo 0) output.write(((len.toLong() ushr (i * 8)) and 0xffL).toInt())
                        }
                    }
                    if (payload.isNotEmpty()) output.write(payload)
                    output.flush()
                    true
                } catch (_: Exception) {
                    isClosed = true
                    false
                }
            }
        }

        fun close(code: Int = 1000) {
            if (isClosed) return
            runCatching {
                val payload = byteArrayOf(((code ushr 8) and 0xff).toByte(), (code and 0xff).toByte())
                sendFrame(0x8, payload)
            }
            isClosed = true
            runCatching { sock.close() }
        }

        private fun readFully(buf: ByteArray): Boolean {
            var off = 0
            while (off < buf.size) {
                val n = input.read(buf, off, buf.size - off)
                if (n < 0) return false
                off += n
            }
            return true
        }
    }

    companion object {
        private const val PATH = "/iilink/1"
        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val SILENCE_TIMEOUT_MS = 200_000
        private const val PING_INTERVAL_MS = 60_000L
        private const val MAX_FRAME_BYTES = 64 * 1024
    }
}
