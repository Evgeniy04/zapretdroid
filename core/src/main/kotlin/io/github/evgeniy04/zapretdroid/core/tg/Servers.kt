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
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Loopback TCP server running each client on its own thread. */
abstract class LoopbackServer(private val name: String, port: Int) {
    private val server = ServerSocket().apply {
        reuseAddress = true
        bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 128)
    }
    val port: Int get() = server.localPort
    private val n = AtomicInteger()
    private val exec: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "$name-${n.incrementAndGet()}").apply { isDaemon = true }
    }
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
                s.tcpNoDelay = true
                exec.execute {
                    try { handle(s) } catch (e: Exception) {
                        Log.d(name, "client error ${e.javaClass.simpleName}")
                    } finally { closeQuietly(s) }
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
            3 -> {
                val l = i.read()
                val name = ByteArray(l); i.readFully(name)
                runCatching { InetAddress.getByName(String(name, Charsets.US_ASCII)).address }.getOrNull()
                    ?: run { o.write(byteArrayOf(5, 4, 0, 1, 0, 0, 0, 0, 0, 0)); return }
            }
            else -> { o.write(byteArrayOf(5, 8, 0, 1, 0, 0, 0, 0, 0, 0)); return }
        }
        val pb = ByteArray(2); i.readFully(pb)
        val port = ((pb[0].toInt() and 0xFF) shl 8) or (pb[1].toInt() and 0xFF)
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
            val h = hex.trim().lowercase().removePrefix("dd")
            if (h.length != 32 || !h.all { it in '0'..'9' || it in 'a'..'f' }) return null
            return ByteArray(16) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        }
    }
}
