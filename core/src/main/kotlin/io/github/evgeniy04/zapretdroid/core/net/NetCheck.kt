package io.github.evgeniy04.zapretdroid.core.net

import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Tells an ordinary network from a "white list" one, where a mobile operator lets through
 * only approved (domestic) sites: there the TCP handshake to a foreign address may even
 * succeed, but the TLS handshake never completes. No DPI trick helps in that mode, so the
 * app must say so instead of pretending to work.
 *
 * Only handshakes are made (to well-known public hosts); nothing is sent or stored.
 */
object NetCheck {
    enum class Kind { OK, WHITELIST, NO_INTERNET }

    /** Hosts that stay reachable in whitelist mode. Resolved by the network's own DNS on purpose. */
    val DOMESTIC = listOf("ya.ru", "vk.com", "gosuslugi.ru")

    /**
     * Foreign hosts that are not blocked as such. Two address literals (no DNS involved) and
     * ordinary sites of different companies, so that one blocked provider cannot fake the verdict.
     */
    val FOREIGN = listOf("8.8.8.8", "9.9.9.9", "www.google.com", "www.wikipedia.org", "www.apple.com", "github.com")

    /**
     * True if [host]:443 answers a TLS handshake. An answer with a certificate this phone does
     * not trust still counts: the question is whether the network lets the server speak at all.
     */
    fun tlsReachable(host: String, timeoutMs: Int): Boolean = try {
        val addr = Cidr.parseLiteral(host)?.let { InetAddress.getByAddress(it) } ?: InetAddress.getByName(host)
        val raw = Net.connect(InetSocketAddress(addr, 443), timeoutMs)
        try {
            Net.tls(raw, host, 443, verifyHost = false, timeoutMs = timeoutMs).close()
            true
        } catch (e: javax.net.ssl.SSLHandshakeException) {
            generateSequence<Throwable>(e) { it.cause }.take(6).any { it is java.security.cert.CertificateException }
        } finally { closeQuietly(raw) }
    } catch (e: Exception) { false }

    class Report(val kind: Kind, val domesticOk: Int, val foreignOk: Int)

    /**
     * A "white list" verdict is double-checked after a pause: one bad moment on a slow link
     * must not be reported to the user as a restriction nothing can be done about.
     */
    fun classify(timeoutMs: Int = 4000): Report {
        val first = once(timeoutMs)
        if (first.kind != Kind.WHITELIST) return first
        try { Thread.sleep(1500) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); return first }
        return once(timeoutMs)
    }

    private fun once(timeoutMs: Int): Report {
        val hosts = DOMESTIC + FOREIGN
        val ex = Executors.newFixedThreadPool(hosts.size)
        try {
            val fs = ex.invokeAll(hosts.map { h -> Callable { tlsReachable(h, timeoutMs) } }, timeoutMs * 3L, TimeUnit.MILLISECONDS)
            val ok = fs.map { f -> runCatching { f.get() }.getOrDefault(false) }
            val dom = ok.take(DOMESTIC.size).count { it }
            val foreign = ok.drop(DOMESTIC.size).count { it }
            val kind = when {
                foreign > 0 -> Kind.OK
                dom > 0 -> Kind.WHITELIST
                else -> Kind.NO_INTERNET
            }
            return Report(kind, dom, foreign)
        } finally { ex.shutdownNow() }
    }
}
