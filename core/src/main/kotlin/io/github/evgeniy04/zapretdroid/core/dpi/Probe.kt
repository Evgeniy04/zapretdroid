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
    /**
     * Subset of zapret-discord-youtube utils/targets.txt relevant on a phone. The app itself
     * takes its test names from [TestSites], a different one every time.
     */
    val DEFAULT_TARGETS = listOf(
        "discord.com", "gateway.discord.gg", "cdn.discordapp.com",
        "www.youtube.com", "i.ytimg.com", "redirector.googlevideo.com",
    )

    /** Sites blocked in Russia that are not in the zapret lists: shows how far "any site" mode reaches. */
    val EXTRA_TARGETS = listOf("www.instagram.com", "x.com", "rutracker.org")

    /**
     * [stage]: where a failed check stopped ("DNS", "proxy", "TLS", "HTTP"); empty when it passed.
     * [code]: the proxy's SOCKS5 answer when it refused the connection (4 = the address did not
     * answer, 5 = refused, 1 = the proxy itself gave up), 0 otherwise.
     */
    data class Result(val host: String, val ok: Boolean, val ms: Long, val stage: String = "", val code: Int = 0)

    /**
     * Opens host:443 through SOCKS5 at 127.0.0.1:[socksPort]. The name is resolved by [resolve]
     * (the app's encrypted DNS) when given, because the network's own DNS may simply not know
     * blocked names; without it the proxy resolves the name itself.
     */
    fun check(socksPort: Int, host: String, timeoutMs: Int = 7000, resolve: ((String) -> java.net.InetAddress?)? = null): Result {
        val start = System.nanoTime()
        var raw: Socket? = null
        var tls: Socket? = null
        var stage = "DNS"
        try {
            val ip4 = resolve?.let { r -> runCatching { r(host) }.getOrNull()?.address?.takeIf { it.size == 4 } }
            if (resolve != null && ip4 == null) return Result(host, false, (System.nanoTime() - start) / 1_000_000, stage)
            stage = "proxy"
            raw = Socket()
            raw.connect(InetSocketAddress("127.0.0.1", socksPort), timeoutMs)
            raw.soTimeout = timeoutMs
            val o = raw.getOutputStream(); val i = raw.getInputStream()
            o.write(byteArrayOf(5, 1, 0)); o.flush()
            val g = ByteArray(2); i.readFully(g)
            if (g[0].toInt() != 5 || g[1].toInt() != 0) return Result(host, false, (System.nanoTime() - start) / 1_000_000, stage, -1)
            if (ip4 != null) {
                o.write(byteArrayOf(5, 1, 0, 1) + ip4 + byteArrayOf(1, 0xBB.toByte()))
            } else {
                val hb = host.toByteArray(Charsets.US_ASCII)
                o.write(byteArrayOf(5, 1, 0, 3, hb.size.toByte()) + hb + byteArrayOf(1, 0xBB.toByte()))
            }
            o.flush()
            val r = ByteArray(4); i.readFully(r)
            if (r[1].toInt() != 0) return Result(host, false, (System.nanoTime() - start) / 1_000_000, stage, r[1].toInt() and 0xff)
            val skip = when (r[3].toInt()) { 1 -> 6; 4 -> 18; 3 -> i.read() + 2; else -> 6 }
            i.readFully(ByteArray(skip))
            stage = "TLS"
            tls = Net.tls(raw, host, 443, verifyHost = true, timeoutMs = timeoutMs)
            stage = "HTTP"
            val req = "HEAD / HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n"
            tls.getOutputStream().apply { write(req.toByteArray()); flush() }
            val buf = ByteArray(16)
            var n = 0
            val ti = tls.getInputStream()
            while (n < 5) { val k = ti.read(buf, n, buf.size - n); if (k < 0) break; n += k }
            val ok = n >= 5 && String(buf, 0, 5, Charsets.US_ASCII) == "HTTP/"
            return Result(host, ok, (System.nanoTime() - start) / 1_000_000, if (ok) "" else stage)
        } catch (e: Exception) {
            return Result(host, false, (System.nanoTime() - start) / 1_000_000, stage)
        } finally {
            closeQuietly(tls, raw)
        }
    }

    fun checkAll(
        socksPort: Int, hosts: List<String> = DEFAULT_TARGETS, timeoutMs: Int = 7000,
        resolve: ((String) -> java.net.InetAddress?)? = null,
    ): List<Result> {
        val ex = Executors.newFixedThreadPool(hosts.size.coerceIn(1, 10))
        try {
            val fs = ex.invokeAll(hosts.map { h -> Callable { check(socksPort, h, timeoutMs, resolve) } }, timeoutMs * 3L, TimeUnit.MILLISECONDS)
            return fs.mapIndexed { idx, f -> runCatching { f.get() }.getOrElse { Result(hosts[idx], false, 0, "time") } }
        } finally { ex.shutdownNow() }
    }
}
