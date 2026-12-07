package io.github.evgeniy04.zapretdroid.core.tg

import io.github.evgeniy04.zapretdroid.core.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Cloudflare-proxied fallback domains, as used by tg-ws-proxy. The list is stored
 * obfuscated upstream; [decode] reproduces tg-ws-proxy's `_dd` transformation.
 */
object CfProxy {
    const val DOMAINS_URL = "https://raw.githubusercontent.com/Flowseal/tg-ws-proxy/main/.github/cfproxy-domains.txt"

    private val ENCODED = listOf(
        "virkgj.com", "vmmzovy.com", "mkuosckvso.com", "zaewayzmplad.com", "twdmbzcm.com",
        "awzwsldi.com", "clngqrflngqin.com", "tjacxbqtj.com", "bxaxtxmrw.com", "dmohrsgmohcrwb.com",
        "vwbmtmoi.com", "khgrre.com", "ulihssf.com", "tmhqsdqmfpmk.com", "xwuwoqbm.com",
        "orgcnunpj.com", "zhkuldz.com", "zypoljnslxa.com", "efabnxaowuzs.com", "zaftuzsftqdq.com",
    )

    fun decode(s: String): String {
        if (!s.endsWith(".com")) return s
        val p = s.dropLast(4)
        val n = p.count { it.isLetter() }
        val sb = StringBuilder()
        for (c in p) {
            if (c.isLetter()) {
                val base = if (c > '`') 'a'.code else 'A'.code
                sb.append((Math.floorMod(c.code - base - n, 26) + base).toChar())
            } else sb.append(c)
        }
        return sb.toString() + ".co.uk"
    }

    val DEFAULT_DOMAINS: List<String> by lazy { ENCODED.map { decode(it) } }

    fun isValidDomain(d: String): Boolean {
        if (d.isEmpty() || d.length > 253 || d.startsWith('.') || d.endsWith('.')) return false
        val labels = d.split('.')
        if (labels.size < 2) return false
        for (l in labels) {
            if (l.isEmpty() || l.length > 63 || l.first() == '-' || l.last() == '-') return false
            if (!l.all { it.isLetterOrDigit() || it == '-' }) return false
        }
        val tld = labels.last()
        return tld.length >= 2 && tld.any { it.isLetter() }
    }

    /** Parses a downloaded (encoded) list. Returns null if it looks broken. */
    fun parseDownloaded(text: String): List<String>? {
        val list = text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
            .map { decode(it).lowercase() }.filter { isValidDomain(it) }.distinct().toList()
        return if (list.size >= 3) list else null
    }

    // ---- balancer ----
    @Volatile private var domains: List<String> = DEFAULT_DOMAINS
    private val dcToDomain = ConcurrentHashMap<Int, String>()

    fun setDomains(list: List<String>) {
        if (list.isEmpty() || list.toSet() == domains.toSet()) return
        domains = list.toList()
        dcToDomain.clear()
    }

    fun domainsForDc(dc: Int): List<String> {
        val cur = dcToDomain[dc]
        val rest = domains.shuffled().filter { it != cur }
        return if (cur != null) listOf(cur) + rest else rest
    }

    /** Tries a few CF domains; returns a connected WebSocket or null. */
    fun connect(dc: Int, noTls: Boolean): RawWebSocket? {
        val candidates = domainsForDc(dc).take(4)
        for (base in candidates) {
            val host = "kws$dc.$base"
            val modes = if (noTls) listOf(false) else listOf(true, false)
            for (secure in modes) {
                try {
                    val ws = RawWebSocket.connect(host, host, secure = secure, timeoutMs = 5_000)
                    dcToDomain[dc] = base
                    return ws
                } catch (e: Exception) {
                    Log.d(TAG, "cf connect failed (${e.javaClass.simpleName})")
                }
            }
        }
        return null
    }

    private const val TAG = "CfProxy"
}
