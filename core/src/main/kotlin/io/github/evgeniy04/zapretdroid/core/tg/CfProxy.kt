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
    /** One way to reach a fallback domain: over TLS (443) or as a plain WebSocket (80). */
    data class Choice(val domain: String, val tls: Boolean)

    class Conn(val ws: RawWebSocket, val choice: Choice)

    @Volatile private var domains: List<String> = DEFAULT_DOMAINS
    private val sticky = ConcurrentHashMap<Int, Choice>()
    /** Choice -> monotonic time (ms) until which it is skipped after a failure. */
    private val cooldown = ConcurrentHashMap<Choice, Long>()
    private val okTls = java.util.concurrent.atomic.AtomicInteger()
    private val okPlain = java.util.concurrent.atomic.AtomicInteger()

    private fun nowMs() = System.nanoTime() / 1_000_000

    fun setDomains(list: List<String>) {
        if (list.isEmpty() || list.toSet() == domains.toSet()) return
        domains = list.toList()
        sticky.clear(); cooldown.clear()
    }

    /** Forgets what worked and what did not (the network changed). */
    fun reset() {
        sticky.clear(); cooldown.clear(); okTls.set(0); okPlain.set(0)
    }

    /** Which way worked last for [dc], for the status screen; null if none yet. */
    fun lastChoice(dc: Int): Choice? = sticky[dc]

    /**
     * Candidates in the order tg-ws-proxy tries them: what worked last time first, then domains
     * in random order, alternating TLS and plain so that a network that blocks one of the two
     * is detected after a single timeout.
     */
    internal fun candidates(dc: Int, allowPlain: Boolean, plainOnly: Boolean): List<Choice> {
        val modes = when {
            plainOnly -> listOf(false)
            !allowPlain -> listOf(true)
            okPlain.get() > okTls.get() -> listOf(false, true)
            else -> listOf(true, false)
        }
        val out = LinkedHashSet<Choice>()
        sticky[dc]?.let { if (it.tls in modes && it.domain in domains) out += it }
        val doms = domains.shuffled()
        for (round in modes.indices) doms.forEachIndexed { i, d -> out += Choice(d, modes[(i + round) % modes.size]) }
        return out.toList()
    }

    /**
     * Tries fallback domains until one answers or [budgetMs] is spent; returns null if none did.
     *
     * [allowPlain] also permits the port-80 variant (as tg-ws-proxy does): on many mobile networks
     * it is the only one that still works. What travels inside is the same obfuscated MTProto
     * stream a Telegram client sends over plain TCP anyway, so message contents stay encrypted
     * end to end; only the outer TLS wrapper is missing.
     */
    fun connect(dc: Int, allowPlain: Boolean, plainOnly: Boolean = false, budgetMs: Long = 9_000): Conn? {
        val deadline = nowMs() + budgetMs
        var attempt = 0
        for (c in candidates(dc, allowPlain, plainOnly)) {
            val now = nowMs()
            if ((cooldown[c] ?: 0L) > now) continue
            val left = deadline - now
            if (left < 800 || attempt >= MAX_ATTEMPTS) break
            val timeout = minOf(TIMEOUTS_MS[minOf(attempt, TIMEOUTS_MS.size - 1)], left).toInt()
            attempt++
            val host = "kws$dc.${c.domain}"
            try {
                val ws = RawWebSocket.connect(host, host, secure = c.tls, timeoutMs = timeout)
                sticky[dc] = c
                (if (c.tls) okTls else okPlain).incrementAndGet()
                return Conn(ws, c)
            } catch (e: Exception) {
                cooldown[c] = nowMs() + COOLDOWN_MS
                if (sticky[dc] == c) sticky.remove(dc)
                Log.d(TAG, "cf connect failed tls=${c.tls} (${e.javaClass.simpleName})")
            }
        }
        return null
    }

    /** A session over [c] connected but Telegram never answered through it: avoid it for a while. */
    fun reportDead(dc: Int, c: Choice) {
        cooldown[c] = nowMs() + DEAD_COOLDOWN_MS
        if (sticky[dc] == c) sticky.remove(dc)
        val counter = if (c.tls) okTls else okPlain
        if (counter.get() > 0) counter.decrementAndGet()
    }

    private const val TAG = "CfProxy"
    private val TIMEOUTS_MS = longArrayOf(3_000, 3_000, 5_000)
    private const val MAX_ATTEMPTS = 4
    private const val COOLDOWN_MS = 30_000L
    private const val DEAD_COOLDOWN_MS = 120_000L
}
