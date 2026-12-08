package io.github.evgeniy04.zapretdroid.core.net

import io.github.evgeniy04.zapretdroid.core.Log
import java.io.ByteArrayOutputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import javax.net.ssl.HttpsURLConnection

/**
 * Loopback DNS stub: takes plain DNS datagrams (delivered here by byedpi from the
 * tunnel's virtual DNS address) and resolves them over DNS-over-HTTPS (RFC 8484).
 *
 * Endpoints are addressed by IP (e.g. https://8.8.8.8/dns-query), so no bootstrap
 * lookup and no SNI are needed; the certificate is validated against the IP as usual.
 * Queries are never logged. If every DoH endpoint fails, the query is sent as plain
 * DNS to [fallbackServers] (when not empty) so the device does not lose name resolution.
 */
class DohServer(
    private val endpoints: List<String>,
    private val fallbackServers: List<String>,
) {
    private val socket = DatagramSocket(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0))
    val port: Int get() = socket.localPort
    // core == max: with a bounded queue a ThreadPoolExecutor only grows past its core size when
    // the queue is full, so a smaller core would serialise queries behind slow ones.
    private val exec: ExecutorService = ThreadPoolExecutor(
        WORKERS, WORKERS, 30, TimeUnit.SECONDS, LinkedBlockingQueue(256),
        { r -> Thread(r, "doh").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardOldestPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }
    /** Endpoint index -> time until which it is skipped after a failure. */
    private val badUntil = AtomicLongArray(maxOf(endpoints.size, 1))
    /** Consecutive failed attempts per endpoint; 0 = healthy. */
    private val backoff = java.util.concurrent.atomic.AtomicIntegerArray(maxOf(endpoints.size, 1))
    private val probing = java.util.concurrent.atomic.AtomicIntegerArray(maxOf(endpoints.size, 1))
    @Volatile private var running = true
    @Volatile private var preferred = 0
    val viaDoh = AtomicLong()
    val viaPlain = AtomicLong()
    val failed = AtomicLong()
    @Volatile private var lastWarn = 0L

    fun start(): DohServer {
        Thread({
            val buf = ByteArray(4096)
            var errors = 0
            while (running) {
                val p = DatagramPacket(buf, buf.size)
                try { socket.receive(p); errors = 0 } catch (e: Exception) {
                    // closed socket on stop(); anything else must not spin
                    if (!running || ++errors > 50) break
                    continue
                }
                if (p.length < 12 || !p.address.isLoopbackAddress) continue
                val q = buf.copyOf(p.length)
                val from = p.socketAddress
                try {
                    exec.execute {
                        // nothing may escape a pool thread: an uncaught exception kills the app on Android
                        try {
                            val ans = resolve(q)
                            if (ans != null) socket.send(DatagramPacket(ans, ans.size, from))
                        } catch (_: Throwable) {}
                    }
                } catch (_: Throwable) {}
            }
        }, "doh-recv").apply { isDaemon = true; start() }
        return this
    }

    private fun nowMs() = System.nanoTime() / 1_000_000

    fun resolve(query: ByteArray): ByteArray? {
        val n = endpoints.size
        val canFallBack = fallbackServers.isNotEmpty()
        // A query must be answered before the client's own timeout (about 5 s on Android).
        val deadline = nowMs() + if (canFallBack) BUDGET_MS else BUDGET_NO_FALLBACK_MS
        var tried = 0
        // Some endpoint accepted our request: encrypted DNS works, only this answer is missing.
        var alive = false
        for (i in 0 until n) {
            val idx = (preferred + i) % n
            val now = nowMs()
            if (tried > 0 && now >= deadline) break
            var probe = false
            if (canFallBack && backoff.get(idx) > 0) {
                // This endpoint was unreachable. Skip it while it cools down; afterwards only one
                // query at a time checks whether it is back, the others do not wait for that.
                if (badUntil.get(idx) > now) continue
                if (!probing.compareAndSet(idx, 0, 1)) continue
                probe = true
            }
            tried++
            val left = (deadline - now).coerceAtLeast(MIN_ATTEMPT_MS)
            val r = try { doh(endpoints[idx], query, left) } finally { if (probe) probing.set(idx, 0) }
            if (r.reached) {
                alive = true
                if (r.answer != null || r.httpError) {
                    // An HTTP error also counts: the server is there, it just did not like this query.
                    backoff.set(idx, 0)
                    badUntil.set(idx, 0)
                } else {
                    // The request went out but no answer came in time. That says nothing about the
                    // endpoint (some names are simply slow, and any app can ask for such names),
                    // so it is not penalised here; a fixed control question decides.
                    verifyLater(idx)
                }
            } else penalise(idx)
            if (r.answer != null) {
                preferred = idx
                viaDoh.incrementAndGet()
                lastDohAt = System.currentTimeMillis()
                return r.answer
            }
        }
        // Plain DNS is only for a network where encrypted DNS cannot be reached at all. A query
        // that merely got no answer is never repeated in clear text: otherwise any app or web
        // page could make names leak by asking for slow ones.
        if (alive) { failed.incrementAndGet(); return null }
        for (s in fallbackServers) {
            val ans = plain(s, query)
            if (ans != null) {
                viaPlain.incrementAndGet()
                lastPlainAt = System.currentTimeMillis()
                val t = System.currentTimeMillis()
                if (t - lastWarn > 600_000) {
                    lastWarn = t
                    Log.w(TAG, "DoH недоступен, используется обычный DNS")
                }
                return ans
            }
        }
        failed.incrementAndGet()
        return null
    }

    private fun penalise(idx: Int) {
        val k = backoff.incrementAndGet(idx).coerceAtMost(8)
        badUntil.set(idx, nowMs() + minOf(COOLDOWN_MS shl (k - 1), COOLDOWN_MAX_MS))
    }

    /**
     * Asks endpoint [idx] a fixed, always-cached question in the background (one check at a
     * time per endpoint). Only if that fails too is the endpoint treated as unreachable.
     */
    private fun verifyLater(idx: Int) {
        if (!running || !probing.compareAndSet(idx, 0, 1)) return
        try {
            Thread({
                try {
                    val q = buildQuery(WARMUP_NAME)
                    if (q != null && doh(endpoints[idx], q, WARMUP_TIMEOUT_MS).answer == null) penalise(idx)
                } catch (_: Throwable) {
                } finally { probing.set(idx, 0) }
            }, "doh-verify").apply { isDaemon = true; start() }
        } catch (_: Throwable) { probing.set(idx, 0) }
    }

    /** When the last answer came over DoH / over plain DNS (wall clock, 0 = never): for the status screen. */
    @Volatile var lastDohAt = 0L; private set
    @Volatile var lastPlainAt = 0L; private set

    /** Forgets which endpoints were unreachable (call when the network changes). */
    fun resetCooldown() {
        for (i in 0 until badUntil.length()) { badUntil.set(i, 0); backoff.set(i, 0) }
    }

    /**
     * Asks every endpoint at once (in the background) and starts with the one that answers first,
     * so that the first real queries do not wait for blocked servers one after another.
     * The test question is a fixed public name, never anything the user asked for.
     */
    fun warmUp() {
        if (endpoints.size < 2 || !warming.compareAndSet(false, true)) return
        val q = buildQuery(WARMUP_NAME) ?: run { warming.set(false); return }
        val first = java.util.concurrent.atomic.AtomicBoolean(false)
        val left = java.util.concurrent.atomic.AtomicInteger(endpoints.size)
        endpoints.forEachIndexed { idx, ep ->
            Thread({
                try {
                    val r = doh(ep, q, WARMUP_TIMEOUT_MS)
                    if (r.answer != null) {
                        backoff.set(idx, 0); badUntil.set(idx, 0)
                        if (first.compareAndSet(false, true)) preferred = idx
                    } else if (!r.httpError) penalise(idx)
                } catch (_: Throwable) {
                } finally {
                    if (left.decrementAndGet() == 0) {
                        warming.set(false)
                        anyReachable = first.get()
                    }
                }
            }, "doh-warm").apply { isDaemon = true; start() }
        }
    }

    private val warming = java.util.concurrent.atomic.AtomicBoolean(false)
    /** Result of the last [warmUp]: did any encrypted endpoint answer; null = not known yet. */
    @Volatile var anyReachable: Boolean? = null; private set

    /**
     * Resolves [host] to IPv4 addresses through this resolver (used for the app's own
     * connections, so that their names do not go to the network's DNS in clear text).
     */
    fun lookup(host: String): List<InetAddress> {
        val q = buildQuery(host) ?: return emptyList()
        val ans = resolve(q) ?: return emptyList()
        return parseA(ans)
    }

    /**
     * [reached]: a connection was made and the request went out. [httpError]: the server
     * answered, but not with a usable DNS message.
     */
    private class DohResult(val answer: ByteArray?, val reached: Boolean, val httpError: Boolean = false)

    private fun doh(endpoint: String, query: ByteArray, budgetMs: Long): DohResult {
        var reached = false
        return try {
            val c = URL(endpoint).openConnection() as HttpsURLConnection
            c.connectTimeout = minOf(CONNECT_TIMEOUT_MS.toLong(), budgetMs).toInt()
            c.readTimeout = minOf(READ_TIMEOUT_MS.toLong(), budgetMs).toInt()
            c.requestMethod = "POST"
            c.doOutput = true
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.setRequestProperty("Content-Type", "application/dns-message")
            c.setRequestProperty("Accept", "application/dns-message")
            c.setFixedLengthStreamingMode(query.size)
            c.outputStream.use { it.write(query) }
            // Connected, TLS done, request sent: from here on a failure is about this query.
            reached = true
            val code = c.responseCode
            if (code != 200) {
                runCatching { c.errorStream?.close() }
                return DohResult(null, true, httpError = true)
            }
            val out = ByteArrayOutputStream()
            c.inputStream.use { i ->
                val b = ByteArray(2048)
                while (true) {
                    val k = i.read(b)
                    if (k < 0) break
                    out.write(b, 0, k)
                    if (out.size() > 65535) return DohResult(null, true, httpError = true)
                }
            }
            val ans = out.toByteArray()
            if (ans.size < 12) return DohResult(null, true, httpError = true)
            // keep the client's transaction id
            ans[0] = query[0]; ans[1] = query[1]
            DohResult(ans, true)
        } catch (e: Exception) {
            DohResult(null, reached)
        }
        // no disconnect(): lets the platform keep the HTTPS connection alive between queries
    }

    private fun plain(server: String, query: ByteArray): ByteArray? {
        val ip = Cidr.parseLiteral(server) ?: return null
        return try {
            DatagramSocket().use { s ->
                s.soTimeout = 2500
                // connected: answers from any other address or port are dropped by the system
                s.connect(InetAddress.getByAddress(ip), 53)
                s.send(DatagramPacket(query, query.size))
                val buf = ByteArray(4096)
                val p = DatagramPacket(buf, buf.size)
                s.receive(p)
                if (p.length < 12 || buf[0] != query[0] || buf[1] != query[1]) null else buf.copyOf(p.length)
            }
        } catch (e: Exception) {
            null
        }
    }

    fun stop() {
        running = false
        runCatching { socket.close() }
        exec.shutdownNow()
    }

    companion object {
        private const val TAG = "DoH"
        private const val WORKERS = 32
        private const val CONNECT_TIMEOUT_MS = 1500
        private const val READ_TIMEOUT_MS = 2000
        /** Time a query may spend on DoH when plain DNS is allowed as a fallback (two attempts fit). */
        private const val BUDGET_MS = 4000L
        private const val BUDGET_NO_FALLBACK_MS = 8000L
        private const val MIN_ATTEMPT_MS = 400L
        /** First cooldown of an unreachable endpoint; doubles with every further failure. */
        private const val COOLDOWN_MS = 5_000L
        private const val COOLDOWN_MAX_MS = 300_000L
        /** Inside 198.18.0.0/15 (benchmarking range, never a real LAN or internet address). */
        const val VIRTUAL_DNS = "198.18.0.53"
        /** Google, Cloudflare and Quad9, by address. Several providers: operators block them one by one. */
        val DEFAULT_ENDPOINTS = listOf(
            "https://8.8.8.8/dns-query", "https://1.1.1.1/dns-query", "https://9.9.9.9/dns-query",
            "https://8.8.4.4/dns-query", "https://1.0.0.1/dns-query", "https://149.112.112.112/dns-query",
        )
        /** Defaults of earlier versions; a stored copy of them is replaced by the current defaults. */
        val LEGACY_DEFAULTS = listOf("https://8.8.8.8/dns-query, https://8.8.4.4/dns-query, https://1.1.1.1/dns-query")
        private const val WARMUP_NAME = "example.com"
        private const val WARMUP_TIMEOUT_MS = 3000L

        /** Accepts only https://<IP literal>/path endpoints. */
        fun parseEndpoints(s: String): List<String> =
            s.split(',', ' ', ';', '\n').map { it.trim() }.filter { e ->
                e.startsWith("https://") && runCatching {
                    val u = URL(e)
                    Cidr.parseLiteral(u.host.removePrefix("[").removeSuffix("]")) != null
                }.getOrDefault(false)
            }.distinct()

        private val rnd = java.security.SecureRandom()

        /** DNS query for the A records of [host]; null if the name is not a valid host name. */
        fun buildQuery(host: String): ByteArray? {
            val out = ByteArrayOutputStream()
            val id = rnd.nextInt(65536)
            out.write(id ushr 8); out.write(id and 0xFF)
            out.write(0x01); out.write(0x00) // recursion desired
            out.write(0); out.write(1) // one question
            repeat(6) { out.write(0) }
            for (label in host.trimEnd('.').split('.')) {
                val b = label.toByteArray(Charsets.US_ASCII)
                if (b.isEmpty() || b.size > 63 || !label.all { it.isLetterOrDigit() || it == '-' || it == '_' }) return null
                out.write(b.size); out.write(b)
            }
            out.write(0)
            out.write(0); out.write(1) // type A
            out.write(0); out.write(1) // class IN
            return if (out.size() > 12 + 255 + 4) null else out.toByteArray()
        }

        /** IPv4 addresses from the answer section of a DNS response (empty on any parse problem). */
        fun parseA(msg: ByteArray): List<InetAddress> {
            val res = ArrayList<InetAddress>()
            try {
                if (msg.size < 12 || (msg[3].toInt() and 0x0F) != 0) return res
                fun u16(i: Int) = ((msg[i].toInt() and 0xFF) shl 8) or (msg[i + 1].toInt() and 0xFF)
                fun skipName(start: Int): Int {
                    var p = start
                    while (true) {
                        val l = msg[p].toInt() and 0xFF
                        if (l == 0) return p + 1
                        if (l and 0xC0 == 0xC0) return p + 2
                        p += 1 + l
                    }
                }
                var p = 12
                repeat(u16(4)) { p = skipName(p) + 4 }
                repeat(u16(6)) {
                    p = skipName(p)
                    val type = u16(p); val cls = u16(p + 2); val len = u16(p + 8)
                    p += 10
                    if (type == 1 && cls == 1 && len == 4) res += InetAddress.getByAddress(msg.copyOfRange(p, p + 4))
                    p += len
                }
            } catch (e: RuntimeException) {
                // truncated or malformed message: use what was parsed so far
            }
            return res
        }
    }
}