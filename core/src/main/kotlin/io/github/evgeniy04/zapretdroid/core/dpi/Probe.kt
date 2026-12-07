package io.github.evgeniy04.zapretdroid.core.dpi

import io.github.evgeniy04.zapretdroid.core.net.Net
import io.github.evgeniy04.zapretdroid.core.net.closeQuietly
import io.github.evgeniy04.zapretdroid.core.net.readFully
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Checks reachability of HTTPS targets through a local byedpi SOCKS5 port, like
 * zapret-discord-youtube's "Run Tests" (utils/targets.txt). Only a TLS handshake
 * plus a HEAD request is made to the service itself; nothing is sent elsewhere.
 */
object Probe {
    /** Subset of zapret-discord-youtube utils/targets.txt relevant on a phone. */
    val DEFAULT_TARGETS = listOf(
        "discord.com", "gateway.discord.gg", "cdn.discordapp.com",
        "www.youtube.com", "i.ytimg.com", "redirector.googlevideo.com",
    )

    data class Result(val host: String, val ok: Boolean, val ms: Long)

    /** Opens host:443 through SOCKS5 at 127.0.0.1:[socksPort] (domain resolved by the proxy). */
    fun check(socksPort: Int, host: String, timeoutMs: Int = 7000): Result {
        val start = System.nanoTime()
        var raw: Socket? = null
        var tls: Socket? = null
        try {
            raw = Socket()
            raw.connect(InetSocketAddress("127.0.0.1", socksPort), timeoutMs)
            raw.soTimeout = timeoutMs
            val o = raw.getOutputStream(); val i = raw.getInputStream()
            o.write(byteArrayOf(5, 1, 0)); o.flush()
            val g = ByteArray(2); i.readFully(g)
            if (g[0].toInt() != 5 || g[1].toInt() != 0) return Result(host, false, 0)
            val hb = host.toByteArray(Charsets.US_ASCII)
            o.write(byteArrayOf(5, 1, 0, 3, hb.size.toByte()) + hb + byteArrayOf(1, 0xBB.toByte())); o.flush()
            val r = ByteArray(4); i.readFully(r)
            if (r[1].toInt() != 0) return Result(host, false, 0)
            val skip = when (r[3].toInt()) { 1 -> 6; 4 -> 18; 3 -> i.read() + 2; else -> 6 }
            i.readFully(ByteArray(skip))
            tls = Net.tls(raw, host, 443, verifyHost = true, timeoutMs = timeoutMs)
            val req = "HEAD / HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n"
            tls.getOutputStream().apply { write(req.toByteArray()); flush() }
            val buf = ByteArray(16)
            var n = 0
            val ti = tls.getInputStream()
            while (n < 5) { val k = ti.read(buf, n, buf.size - n); if (k < 0) break; n += k }
            val ok = n >= 5 && String(buf, 0, 5, Charsets.US_ASCII) == "HTTP/"
            return Result(host, ok, (System.nanoTime() - start) / 1_000_000)
        } catch (e: Exception) {
            return Result(host, false, (System.nanoTime() - start) / 1_000_000)
        } finally {
            closeQuietly(tls, raw)
        }
    }

    fun checkAll(socksPort: Int, hosts: List<String> = DEFAULT_TARGETS, timeoutMs: Int = 7000): List<Result> {
        val ex = Executors.newFixedThreadPool(hosts.size.coerceIn(1, 8))
        try {
            val fs = ex.invokeAll(hosts.map { h -> Callable { check(socksPort, h, timeoutMs) } }, timeoutMs * 3L, TimeUnit.MILLISECONDS)
            return fs.mapIndexed { idx, f -> runCatching { f.get() }.getOrElse { Result(hosts[idx], false, 0) } }
        } finally { ex.shutdownNow() }
    }
}
