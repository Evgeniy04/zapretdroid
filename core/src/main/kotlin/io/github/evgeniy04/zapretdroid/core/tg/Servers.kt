package io.github.evgeniy04.zapretdroid.core.tg

import io.github.evgeniy04.zapretdroid.core.Log
import io.github.evgeniy04.zapretdroid.core.net.closeQuietly
import io.github.evgeniy04.zapretdroid.core.net.readFully
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.SecureRandom
import java.util.concurrent.ExecutorService
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Loopback TCP server running each client on its own thread. */
abstract class LoopbackServer(private val name: String, port: Int) {
    private val server = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 128)
    }
    val port: Int get() = server.localPort
    private val n = AtomicInteger()
    // Bounded: a misbehaving local client must not be able to spawn threads without limit.
    private val exec: ExecutorService = ThreadPoolExecutor(
        0, MAX_CLIENTS, 60, TimeUnit.SECONDS, SynchronousQueue(),
        { r -> Thread(r, "$name-${n.incrementAndGet()}").apply { isDaemon = true } },
    )
    @Volatile private var running = true

    /** Optional check of the connecting peer (e.g. "is it our own process?"). */
    @Volatile var acceptFilter: ((Socket) -> Boolean)? = null

    fun start(): LoopbackServer {
        Thread({
            while (running) {
                val s = try { server.accept() } catch (e: Exception) {
                    if (running) Log.w(name, "accept failed")
                    break
                }
                if (acceptFilter?.let { f -> runCatching { f(s) }.getOrDefault(true) } == false) {
                    closeQuietly(s)
                    continue
                }
                try {
                    s.tcpNoDelay = true
                    exec.execute {
                        try { handle(s) } catch (e: Throwable) {
                            Log.d(name, "client error ${e.javaClass.simpleName}")
                        } finally { closeQuietly(s) }
                    }
                } catch (e: Throwable) {
                    // pool is full or shutting down, the socket is already dead, or no thread could be created
                    closeQuietly(s)
                }
            }
        }, "$name-accept").apply { isDaemon = true; start() }
        return this
    }

    protected abstract fun handle(s: Socket)

    fun stop() {
        running = false
        closeQuietly(server)
        exec.shutdownNow()
    }

    private companion object {
        const val MAX_CLIENTS = 512
    }
}

/**
 * Minimal SOCKS5 (no auth, CONNECT only) used by byedpi's `--connect-to` for
 * Telegram address ranges. Listens on 127.0.0.1 only.
 */
class TgSocksServer(private val bridge: TgBridge, port: Int = 0) : LoopbackServer("tg-socks", port) {
    override fun handle(s: Socket) {
        s.soTimeout = 10_000
        val i = s.getInputStream()
        val o = s.getOutputStream()
        val h = ByteArray(2); i.readFully(h)
        if (h[0].toInt() != 5) return
        val methods = ByteArray(h[1].toInt() and 0xFF); i.readFully(methods)
        o.write(byteArrayOf(5, 0)); o.flush()
        val req = ByteArray(4); i.readFully(req)
        if (req[0].toInt() != 5 || req[1].toInt() != 1) {
            o.write(byteArrayOf(5, 7, 0, 1, 0, 0, 0, 0, 0, 0)); return
        }
        val ip: ByteArray = when (req[3].toInt()) {
            1 -> ByteArray(4).also { i.readFully(it) }
            4 -> ByteArray(16).also { i.readFully(it) }
            // Domain names are never sent here by byedpi; refusing them also means this port
            // cannot be used to make the app resolve arbitrary names.
            else -> { o.write(byteArrayOf(5, 8, 0, 1, 0, 0, 0, 0, 0, 0)); return }
        }
        val pb = ByteArray(2); i.readFully(pb)
        val port = ((pb[0].toInt() and 0xFF) shl 8) or (pb[1].toInt() and 0xFF)
        // byedpi sends only Telegram's address ranges here; nothing else is ever connected to,
        // so this port cannot serve as a general-purpose proxy.
        if (!TelegramNet.rangeSet.contains(ip)) {
            o.write(byteArrayOf(5, 2, 0, 1, 0, 0, 0, 0, 0, 0)); return
        }
        o.write(byteArrayOf(5, 0, 0, 1, 127, 0, 0, 1, 0, 0)); o.flush()
        // MTProto ports are bridged; anything else (e.g. call signalling) goes straight through.
        if (port == 443 || port == 80 || port == 5222 || port == 8443) {
            bridge.handleTransparent(s, ip, port)
        } else {
            bridge.passthrough(s, i, o, ip, port, ByteArray(0))
        }
    }
}

/** Local MTProto proxy with a dd-secret, like tg-ws-proxy's 127.0.0.1:1443 listener. */
class MtProtoProxyServer(private val bridge: TgBridge, port: Int, private val secret: ByteArray) :
    LoopbackServer("mtproto", port) {
    override fun handle(s: Socket) = bridge.handleProxy(s, secret)

    fun link(): String = linkFor(port, secret)

    companion object {
        fun linkFor(port: Int, secret: ByteArray) =
            "tg://proxy?server=127.0.0.1&port=$port&secret=dd" + secret.joinToString("") { "%02x".format(it) }

        fun newSecret(): String = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }

        fun parseSecret(hex: String): ByteArray? {
            var h = hex.trim().lowercase()
            // "dd" + 32 hex digits is the padded-secret form; a bare 32-digit secret may itself start with "dd".
            if (h.length == 34 && h.startsWith("dd")) h = h.substring(2)
            if (h.length != 32 || !h.all { it in '0'..'9' || it in 'a'..'f' }) return null
            return ByteArray(16) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}
