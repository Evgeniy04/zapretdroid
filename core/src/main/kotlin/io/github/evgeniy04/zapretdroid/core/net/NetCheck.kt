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

    /** True if a TLS handshake with [host]:443 completes (the certificate is not the point here). */
    fun tlsReachable(host: String, timeoutMs: Int): Boolean = try {
        val addr = Cidr.parseLiteral(host)?.let { InetAddress.getByAddress(it) } ?: InetAddress.getByName(host)
        val raw = Net.connect(InetSocketAddress(addr, 443), timeoutMs)
        try {
            Net.tls(raw, host, 443, verifyHost = false, timeoutMs = timeoutMs).close()
            true
        } finally { closeQuietly(raw) }
    } catch (e: Exception) { false }

    class Report(val kind: Kind, val domesticOk: Int, val foreignOk: Int)

    fun classify(timeoutMs: Int = 4000): Report {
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
