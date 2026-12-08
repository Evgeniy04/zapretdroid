package io.github.evgeniy04.zapretdroid.core.tg

import io.github.evgeniy04.zapretdroid.core.Log
import io.github.evgeniy04.zapretdroid.core.net.Net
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

    class Conn(val ws: RawWebSocket, val choice: Choice, val epoch: Int)

    @Volatile private var domains: List<String> = DEFAULT_DOMAINS
    /** DC -> the way that last carried data from Telegram. */
    private val proven = ConcurrentHashMap<Int, Choice>()
    /** DC -> the way that last connected (weaker evidence: tried right after [proven]). */
    private val connected = ConcurrentHashMap<Int, Choice>()
    /** Choice -> monotonic time (ms) until which it is skipped after a failure. */
    private val cooldown = ConcurrentHashMap<Choice, Long>()
    // Sessions that carried data minus sessions that connected and stayed silent, per mode.
    private val scoreTls = java.util.concurrent.atomic.AtomicInteger()
    private val scorePlain = java.util.concurrent.atomic.AtomicInteger()

    /** Bumped whenever the memory below is wiped: verdicts about the previous network are ignored. */
    private val epoch = java.util.concurrent.atomic.AtomicInteger()

    private fun nowMs() = Net.now()

    fun epoch(): Int = epoch.get()

    fun setDomains(list: List<String>) {
        if (list.isEmpty() || list.toSet() == domains.toSet()) return
        domains = list.toList()
        epoch.incrementAndGet()
        proven.clear(); connected.clear(); cooldown.clear()
    }

    /** Forgets what worked and what did not (the network changed). */
    fun reset() {
        epoch.incrementAndGet()
        proven.clear(); connected.clear(); cooldown.clear(); scoreTls.set(0); scorePlain.set(0)
    }

    /** The way that last carried data for [dc]; null if none has yet. */
    fun lastChoice(dc: Int): Choice? = proven[dc]

    /**
     * Candidates in the order tg-ws-proxy tries them: what worked last time first, then domains
     * in random order, alternating TLS and plain so that a network that blocks one of the two
     * is detected after a single timeout.
     */
    internal fun candidates(dc: Int, allowPlain: Boolean, plainOnly: Boolean): List<Choice> {
        val modes = when {
            plainOnly -> listOf(false)
            !allowPlain -> listOf(true)
            scorePlain.get() > scoreTls.get() -> listOf(false, true)
            else -> listOf(true, false)
        }
        val out = LinkedHashSet<Choice>()
        for (known in listOf(proven[dc], connected[dc])) {
            if (known != null && known.tls in modes && known.domain in domains) out += known
        }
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
     *
     * [record] = false leaves the balancer's memory untouched (diagnostics).
     */
    fun connect(dc: Int, allowPlain: Boolean, plainOnly: Boolean = false, budgetMs: Long = 9_000, record: Boolean = true): Conn? {
        val deadline = nowMs() + budgetMs
        val ep = epoch.get()
        var attempt = 0
        for (c in candidates(dc, allowPlain, plainOnly)) {
            val now = nowMs()
            if (record && (cooldown[c] ?: Long.MIN_VALUE) > now) continue
            val left = deadline - now
            if (left < MIN_TRY_MS || attempt >= MAX_ATTEMPTS) break
            val timeout = minOf(TIMEOUTS_MS[minOf(attempt, TIMEOUTS_MS.size - 1)], left)
            attempt++
            val host = "kws$dc.${c.domain}"
            // The name is looked up first and on its own: a slow or failed lookup says nothing
            // about this way of connecting and must not put it on the cool-down list.
            val ip = try { Net.resolve(host).hostAddress } catch (e: Exception) {
                Log.d(TAG, "cf name lookup failed (${e.javaClass.simpleName})")
                continue
            }
            val rest = timeout - (nowMs() - now)
            if (rest < MIN_TRY_MS) continue
            try {
                val ws = RawWebSocket.connect(ip, host, secure = c.tls, timeoutMs = rest.toInt())
                if (record && ep == epoch.get()) connected[dc] = c
                return Conn(ws, c, ep)
            } catch (e: Exception) {
                if (record && ep == epoch.get()) {
                    cooldown[c] = nowMs() + COOLDOWN_MS
                    connected.remove(dc, c)
                    proven.remove(dc, c)
                }
                Log.d(TAG, "cf connect failed tls=${c.tls} (${e.javaClass.simpleName})")
            }
        }
        return null
    }

    /** One fresh connection over exactly [c]; null if it cannot be made. Leaves the memory untouched. */
    fun open(dc: Int, c: Choice, timeoutMs: Int = 5_000): RawWebSocket? {
        val host = "kws$dc.${c.domain}"
        return try { RawWebSocket.connect(host, host, secure = c.tls, timeoutMs = timeoutMs) } catch (e: Exception) { null }
    }

    /** A session over [c] carried data from Telegram: this is the way to use from now on. */
    fun reportAlive(dc: Int, c: Choice, ep: Int = epoch.get()) {
        if (ep != epoch.get()) return
        proven[dc] = c
        cooldown.remove(c)
        val score = if (c.tls) scoreTls else scorePlain
        if (score.get() < SCORE_LIMIT) score.incrementAndGet()
    }

    /**
     * A session over [c] connected but Telegram never answered through it: avoid it for a while
     * and make the other mode (TLS / port 80) the first to try.
     */
    fun reportDead(dc: Int, c: Choice, ep: Int = epoch.get()) {
        if (ep != epoch.get()) return
        cooldown[c] = nowMs() + DEAD_COOLDOWN_MS
        proven.remove(dc, c)
        connected.remove(dc, c)
        val score = if (c.tls) scoreTls else scorePlain
        if (score.get() > -SCORE_LIMIT) score.decrementAndGet()
    }

    private const val TAG = "CfProxy"
    private val TIMEOUTS_MS = longArrayOf(3_000, 3_000, 5_000)
    private const val MAX_ATTEMPTS = 4
    private const val MIN_TRY_MS = 800L
    private const val COOLDOWN_MS = 30_000L
    private const val DEAD_COOLDOWN_MS = 120_000L
    private const val SCORE_LIMIT = 8
}
