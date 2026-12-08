package io.github.evgeniy04.zapretdroid.core.tg

import io.github.evgeniy04.zapretdroid.core.net.Net
import io.github.evgeniy04.zapretdroid.core.net.closeQuietly
import io.github.evgeniy04.zapretdroid.core.net.readFully
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.util.Base64

class WsHandshakeException(val status: Int, msg: String) : IOException(msg)

/** Minimal blocking WebSocket client (binary frames only). Port of tg-ws-proxy RawWebSocket. */
class RawWebSocket private constructor(private val sock: Socket) {
    private val input = BufferedInputStream(sock.getInputStream(), 64 * 1024)
    private val output = BufferedOutputStream(sock.getOutputStream(), 64 * 1024)
    private val writeLock = java.util.concurrent.locks.ReentrantLock()
    @Volatile var closed = false
        private set
    private val createdAt = Net.now()

    fun ageMs() = Net.now() - createdAt

    fun send(data: ByteArray) = sendBatch(listOf(data))

    fun sendBatch(parts: List<ByteArray>) {
        if (closed) throw IOException("ws closed")
        writeLock.lock()
        try {
            for (p in parts) writeFrame(OP_BINARY, p)
            output.flush()
        } finally { writeLock.unlock() }
    }

    private fun writeFrame(op: Int, data: ByteArray) {
        val len = data.size
        output.write(0x80 or op)
        when {
            len < 126 -> output.write(0x80 or len)
            len < 65536 -> { output.write(0x80 or 126); output.write(len ushr 8); output.write(len and 0xFF) }
            else -> {
                output.write(0x80 or 127)
                for (i in 7 downTo 0) output.write(((len.toLong() ushr (8 * i)) and 0xFF).toInt())
            }
        }
        val mask = ByteArray(4).also { rnd.nextBytes(it) }
        output.write(mask)
        val masked = ByteArray(len)
        for (i in 0 until len) masked[i] = (data[i].toInt() xor mask[i and 3].toInt()).toByte()
        output.write(masked)
    }

    private fun control(op: Int, payload: ByteArray) {
        writeLock.lock()
        try { runCatching { writeFrame(op, payload); output.flush() } } finally { writeLock.unlock() }
    }

    /** Returns next binary message or null on close. */
    fun recv(): ByteArray? {
        var frag: java.io.ByteArrayOutputStream? = null
        while (!closed) {
            val h = ByteArray(2)
            input.readFully(h)
            val fin = (h[0].toInt() and 0x80) != 0
            val op = h[0].toInt() and 0x0F
            var len = (h[1].toLong() and 0x7F)
            if (len == 126L) {
                val b = ByteArray(2); input.readFully(b)
                len = (((b[0].toInt() and 0xFF) shl 8) or (b[1].toInt() and 0xFF)).toLong()
            } else if (len == 127L) {
                val b = ByteArray(8); input.readFully(b)
                len = 0
                for (x in b) len = (len shl 8) or (x.toLong() and 0xFF)
            }
            // 64-bit lengths with the top bit set come out negative.
            if (len < 0 || len > MAX_MESSAGE) throw IOException("ws frame too large")
            val masked = (h[1].toInt() and 0x80) != 0
            val mask = if (masked) ByteArray(4).also { input.readFully(it) } else null
            val payload = ByteArray(len.toInt())
            input.readFully(payload)
            if (mask != null) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
            when (op) {
                OP_CLOSE -> {
                    closed = true
                    control(OP_CLOSE, payload.copyOf(minOf(2, payload.size)))
                    return null
                }
                OP_PING -> { control(OP_PONG, payload); continue }
                OP_PONG -> continue
                OP_CONT, OP_TEXT, OP_BINARY -> {
                    if (fin && frag == null) return payload
                    if (frag == null) frag = java.io.ByteArrayOutputStream()
                    frag.write(payload)
                    if (frag.size() > MAX_MESSAGE) throw IOException("ws message too large")
                    if (!fin) continue
                    return frag.toByteArray()
                }
                else -> continue
            }
        }
        return null
    }

    fun setReadTimeout(ms: Int) { sock.soTimeout = ms }

    fun close() {
        if (!closed) {
            closed = true
            // Say goodbye only if nobody is in the middle of a write: a writer stuck on a dead
            // connection holds the lock, and closing the socket is what gets it unstuck.
            if (writeLock.tryLock()) {
                try { runCatching { writeFrame(OP_CLOSE, ByteArray(0)); output.flush() } } finally { writeLock.unlock() }
            }
        }
        closeQuietly(sock)
    }

    /**
     * Closes without the goodbye frame, so it never waits for a peer that has stopped reading
     * (for callers that must not block, such as timers).
     */
    fun abort() {
        closed = true
        closeQuietly(sock)
    }

    companion object {
        private const val OP_CONT = 0
        private const val OP_TEXT = 1
        private const val OP_BINARY = 2
        private const val OP_CLOSE = 8
        private const val OP_PING = 9
        private const val OP_PONG = 10
        /** Far above any real MTProto packet; bounds what a peer can make us buffer. */
        private const val MAX_MESSAGE = 8L * 1024 * 1024
        private val rnd = SecureRandom()

        /**
         * Connects to [host] (IP or name), sends a WS upgrade for [domain][path].
         * [sni] overrides the TLS SNI (domain fronting; certificate host check is then skipped).
         */
        fun connect(
            host: String, domain: String, path: String = TelegramNet.WS_PATH,
            sni: String? = null, secure: Boolean = true, timeoutMs: Int = 10_000,
        ): RawWebSocket {
            val port = if (secure) 443 else 80
            // One deadline for everything: name lookup, TCP, TLS and the HTTP upgrade.
            val deadline = System.nanoTime() / 1_000_000 + timeoutMs
            fun left(): Int {
                val l = deadline - System.nanoTime() / 1_000_000
                if (l <= 0) throw java.net.SocketTimeoutException("ws connect deadline")
                return l.toInt()
            }
            val addr = InetSocketAddress(Net.resolve(host), port)
            val raw = Net.connect(addr, minOf(left(), 10_000))
            var sock: Socket = raw
            try {
                raw.soTimeout = left()
                runCatching { raw.receiveBufferSize = 256 * 1024; raw.sendBufferSize = 256 * 1024 }
                if (secure) sock = Net.tls(raw, sni ?: domain, port, verifyHost = sni == null, timeoutMs = left())
                val key = Base64.getEncoder().encodeToString(ByteArray(16).also { rnd.nextBytes(it) })
                val req = "GET $path HTTP/1.1\r\n" +
                    "Host: $domain\r\n" +
                    "Upgrade: websocket\r\n" +
                    "Connection: Upgrade\r\n" +
                    "Sec-WebSocket-Key: $key\r\n" +
                    "Sec-WebSocket-Version: 13\r\n" +
                    "Sec-WebSocket-Protocol: binary\r\n\r\n"
                val out = sock.getOutputStream()
                out.write(req.toByteArray(Charsets.US_ASCII)); out.flush()
                val inp = sock.getInputStream()
                val sb = StringBuilder()
                // read header byte by byte so no frame bytes are consumed
                while (sb.length < 16384) {
                    sock.soTimeout = left()
                    val c = inp.read()
                    if (c < 0) break
                    sb.append(c.toChar())
                    if (sb.endsWith("\r\n\r\n")) break
                }
                val first = sb.lineSequence().firstOrNull()?.trim() ?: ""
                val status = first.split(' ').getOrNull(1)?.toIntOrNull() ?: 0
                if (status != 101) throw WsHandshakeException(status, "ws upgrade failed: HTTP $status")
                sock.soTimeout = 0
                return RawWebSocket(sock)
            } catch (e: Exception) {
                closeQuietly(sock, raw)
                throw e
            }
        }
    }
}
