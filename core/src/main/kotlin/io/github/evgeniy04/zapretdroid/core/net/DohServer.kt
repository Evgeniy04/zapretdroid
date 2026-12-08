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

    private fun nowMs() = Net.now()

    /**
     * Answers [query]. Never returns silence for a well-formed query: when no answer can be had,
     * the client gets SERVFAIL at once instead of waiting for its own timeout and asking again.
     */
    fun resolve(query: ByteArray): ByteArray? {
        val qKey = questionKey(query)
        val name = if (qKey != null) nameOf(query) else null
        if (qKey == null || name == null) return ask(query, null, null)
        val zone = zoneOf(name)
        val started = nowMs()
        if (!guard.enter(qKey, name, zone, started)) {
            failed.incrementAndGet()
            return servfail(query)
        }
        try { return ask(query, qKey, name) } finally { guard.leave(zone, started) }
    }

    private fun ask(query: ByteArray, qKey: String?, name: String?): ByteArray? {
        val n = endpoints.size
        val canFallBack = fallbackServers.isNotEmpty()
        // A query must be answered before the client's own timeout (about 5 s on Android).
        val deadline = nowMs() + if (canFallBack) BUDGET_MS else BUDGET_NO_FALLBACK_MS
        // Endpoints found unreachable are not tried by real queries at all: when their cool-down
        // is over, a fixed control question asked in the background decides whether they are
        // back. Only when nothing else is left (and plain DNS is not allowed) are they tried anyway.
        val healthy = ArrayList<Int>(n)
        val resting = ArrayList<Int>(n)
        val start = preferred
        for (i in 0 until n) {
            val idx = (start + i) % n
            if (backoff.get(idx) == 0) healthy += idx else {
                resting += idx
                if (badUntil.get(idx) <= nowMs()) verifyLater(idx)
            }
        }
        val order = if (healthy.isNotEmpty() || canFallBack) healthy else resting
        // Endpoints are asked one after another, but without waiting for a slow one: if the
        // endpoint asked first has not answered within HEDGE_MS, the next one is asked as well,
        // and the first answer wins. On networks where a new connection to some of the servers
        // takes seconds (seen on mobile networks), this keeps name resolution quick.
        val results = java.util.concurrent.LinkedBlockingQueue<Attempt>()
        val pending = HashSet<Int>()
        var next = 0
        var lastLaunch = 0L
        // Endpoints that took the request and gave no usable answer.
        var reached = 0
        // An endpoint took our request and then stayed silent: encrypted DNS is there, only this
        // answer is missing.
        var silent = false
        fun canLaunch() = next < order.size && reached < MAX_ATTEMPTS && pending.size < HEDGE_MAX &&
            deadline - nowMs() >= MIN_ATTEMPT_MS
        fun launch() {
            val idx = order[next++]
            val left = deadline - nowMs()
            pending += idx
            lastLaunch = nowMs()
            val task = Runnable {
                val r = try { doh(endpoints[idx], query, left) } catch (t: Throwable) { DohResult(null, false) }
                results.offer(Attempt(idx, r, left >= CONNECT_TIMEOUT_MS))
            }
            try { attempts.execute(task) } catch (e: java.util.concurrent.RejectedExecutionException) { task.run() }
        }
        while (pending.isNotEmpty() || canLaunch()) {
            val now = nowMs()
            if (now >= deadline) break
            if (pending.isEmpty()) { launch(); continue }
            val hedgeIn = if (canLaunch()) lastLaunch + HEDGE_MS - now else Long.MAX_VALUE
            if (hedgeIn <= 0) { launch(); continue }
            val a = try {
                results.poll(minOf(hedgeIn, deadline - now), TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) { Thread.currentThread().interrupt(); break } ?: continue
            pending -= a.idx
            val r = a.r
            if (r.answer != null) {
                backoff.set(a.idx, 0); badUntil.set(a.idx, 0)
                preferred = a.idx
                viaDoh.incrementAndGet()
                lastDohAt = System.currentTimeMillis()
                return r.answer
            }
            when {
                // The server refused this request (or sent rubbish). Whether that is about the
                // query or about the server, the control question tells; the next endpoint is
                // tried, and this does not count as "encrypted DNS works".
                r.httpError -> { reached++; verifyLater(a.idx) }
                // The request went out but no answer came in time. That says nothing about the
                // endpoint (some names are simply slow, and any app can ask for such names),
                // so it is not penalised here either.
                r.reached -> { reached++; silent = true; verifyLater(a.idx) }
                // Could not connect at all. Only an attempt that had the whole connect time-out
                // proves anything.
                a.fullConnect -> penalise(a.idx)
                else -> verifyLater(a.idx)
            }
        }
        // What is still in flight is not known to be unreachable: the control question decides.
        for (idx in pending) verifyLater(idx)
        // Not every usable endpoint has given its verdict (time or attempts ran out).
        val untried = next < order.size || pending.isNotEmpty()
        // Plain DNS is only for a network where encrypted DNS cannot be used at all: every
        // endpoint that is not known to be unreachable has just been tried, and none of them
        // took the request. A query that merely got no answer, or that ran out of time before
        // all endpoints had their turn, is never repeated in clear text - otherwise an app, a
        // web page or two blocked servers at the head of the list could make names leak.
        if (!silent && !untried) {
            for (s in fallbackServers) {
                val ans = plain(s, query)
                if (ans != null) {
                    viaPlain.incrementAndGet()
                    lastPlainAt = System.currentTimeMillis()
                    val t = System.currentTimeMillis()
                    // An instance without encrypted endpoints is a plain resolver by design
                    // (the diagnostics use one): nothing to warn about.
                    if (endpoints.isNotEmpty() && t - lastWarn > 600_000) {
                        lastWarn = t
                        Log.w(TAG, "DoH недоступен, используется обычный DNS")
                    }
                    return ans
                }
            }
        } else if (silent && qKey != null && name != null) {
            guard.slow(qKey, name, zoneOf(name), nowMs())
        }
        failed.incrementAndGet()
        return servfail(query)
    }

    /**
     * Keeps one app from taking name resolution away from the others. A question that gets no
     * answer holds a worker until it times out, so an app could use all workers up by asking for
     * names that never resolve. Three limits, all short-lived and kept in memory only:
     *  - the same question again within a few seconds is answered with SERVFAIL at once;
     *  - so is a name after several unanswered questions about it (whatever the record type),
     *    and a zone after several different unanswered names in it;
     *  - a zone that already has several questions waiting for a long time gets no more
     *    workers until those are done (quick answers never count, however many at once).
     */
    private class Guard {
        private class Count(var since: Long, var count: Int, var blockedUntil: Long, val seen: HashSet<String>? = null)
        private val questions = HashMap<String, Long>()
        private val names = HashMap<String, Count>()
        private val zones = HashMap<String, Count>()
        /** Zone -> start times of the questions being worked on. */
        private val inFlight = HashMap<String, ArrayList<Long>>()

        @Synchronized fun enter(qKey: String, name: String, zone: String, now: Long): Boolean {
            if ((questions[qKey] ?: Long.MIN_VALUE) > now) return false
            if ((names[name]?.blockedUntil ?: Long.MIN_VALUE) > now) return false
            if ((zones[zone]?.blockedUntil ?: Long.MIN_VALUE) > now) return false
            val f = inFlight.getOrPut(zone) { ArrayList(4) }
            if (f.count { now - it >= WAITING_MS } >= ZONE_WAITING_MAX) return false
            f.add(now)
            return true
        }

        @Synchronized fun leave(zone: String, started: Long) {
            val f = inFlight[zone] ?: return
            f.remove(started)
            if (f.isEmpty()) inFlight.remove(zone)
        }

        @Synchronized fun slow(qKey: String, name: String, zone: String, now: Long) {
            purge(now)
            questions[qKey] = now + SLOW_NAME_MS
            val nc = names.getOrPut(name) { Count(now, 0, Long.MIN_VALUE) }
            if (now - nc.since > SLOW_WINDOW_MS) { nc.since = now; nc.count = 0 }
            if (++nc.count >= SLOW_NAME_LIMIT) { nc.blockedUntil = now + SLOW_BLOCK_MS; nc.since = now; nc.count = 0 }
            val zc = zones.getOrPut(zone) { Count(now, 0, Long.MIN_VALUE, HashSet()) }
            if (now - zc.since > SLOW_WINDOW_MS) { zc.since = now; zc.seen!!.clear() }
            zc.seen!!.add(name) // different names, not different questions about one name
            if (zc.seen.size >= SLOW_ZONE_LIMIT) { zc.blockedUntil = now + SLOW_BLOCK_MS; zc.since = now; zc.seen.clear() }
        }

        /** Nothing here outlives its purpose: names are dropped as soon as their time is over. */
        private fun purge(now: Long) {
            questions.values.removeAll { it <= now }
            val dead: (Count) -> Boolean = { it.blockedUntil <= now && now - it.since > SLOW_WINDOW_MS }
            names.values.removeAll(dead)
            zones.values.removeAll(dead)
            if (questions.size > GUARD_MAX) questions.clear()
            if (names.size > GUARD_MAX) names.clear()
            if (zones.size > GUARD_MAX) zones.clear()
        }

        @Synchronized fun clear() { questions.clear(); names.clear(); zones.clear() }
    }

    private val guard = Guard()

    private fun penalise(idx: Int) {
        val k = backoff.incrementAndGet(idx).coerceAtMost(8)
        badUntil.set(idx, nowMs() + minOf(COOLDOWN_MS shl (k - 1), COOLDOWN_MAX_MS))
    }

    /**
     * Asks endpoint [idx] a fixed, always-cached question in the background (one check at a
     * time per endpoint). The answer decides: the endpoint is healthy again, or it is put
     * (back) on the cool-down list.
     */
    private fun verifyLater(idx: Int) {
        if (!running || !probing.compareAndSet(idx, 0, 1)) return
        try {
            Thread({
                try {
                    val q = buildQuery(WARMUP_NAME)
                    if (q != null) {
                        if (doh(endpoints[idx], q, WARMUP_TIMEOUT_MS).answer != null) {
                            backoff.set(idx, 0); badUntil.set(idx, 0)
                        } else penalise(idx)
                    }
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
        guard.clear()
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
                    } else penalise(idx)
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
    private class Attempt(val idx: Int, val r: DohResult, val fullConnect: Boolean)

    /** Runs the requests of [ask]; bounded, so a flood of questions cannot create threads without limit. */
    private val attempts = ThreadPoolExecutor(
        0, 128, 20, TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue(),
        { r -> Thread(r, "doh-try").apply { isDaemon = true } },
    )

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
        guard.clear()
        runCatching { socket.close() }
        exec.shutdownNow()
        attempts.shutdownNow()
    }

    companion object {
        private const val TAG = "DoH"
        private const val WORKERS = 64
        // Generous: on some mobile networks a new connection to a foreign server takes 2-3 s.
        // A slow endpoint does not hold a query up, because the next one is asked meanwhile.
        private const val CONNECT_TIMEOUT_MS = 3000
        private const val READ_TIMEOUT_MS = 3000
        /** After this long without an answer the next endpoint is asked as well. */
        private const val HEDGE_MS = 500L
        /** Endpoints asked at the same time, at most. */
        private const val HEDGE_MAX = 3
        /** Time a query may spend on DoH when plain DNS is allowed as a fallback. */
        private const val BUDGET_MS = 4000L
        private const val BUDGET_NO_FALLBACK_MS = 4500L
        private const val MIN_ATTEMPT_MS = 400L
        /** Endpoints one query may try: bounds how long a single question can hold a worker. */
        private const val MAX_ATTEMPTS = 2
        private const val SLOW_NAME_MS = 5_000L
        private const val SLOW_WINDOW_MS = 10_000L
        private const val SLOW_NAME_LIMIT = 3
        private const val SLOW_ZONE_LIMIT = 6
        private const val SLOW_BLOCK_MS = 15_000L
        /** A question in flight for this long counts as waiting ... */
        private const val WAITING_MS = 800L
        /** ... and a zone may have this many of them at a time. */
        private const val ZONE_WAITING_MAX = 8
        private const val GUARD_MAX = 512
        /** First cooldown of an unreachable endpoint; doubles with every further failure. */
        private const val COOLDOWN_MS = 5_000L
        private const val COOLDOWN_MAX_MS = 60_000L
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
        private const val WARMUP_TIMEOUT_MS = 5000L

        /** Accepts only https://<IP literal>/path endpoints. */
        fun parseEndpoints(s: String): List<String> =
            s.split(',', ' ', ';', '\n').map { it.trim() }.filter { e ->
                e.startsWith("https://") && runCatching {
                    val u = URL(e)
                    Cidr.parseLiteral(u.host.removePrefix("[").removeSuffix("]")) != null
                }.getOrDefault(false)
            }.distinct()

        private val rnd = java.security.SecureRandom()

        /** End of the question section of [q], or -1 if it is not one plain, well-formed question. */
        private fun questionEnd(q: ByteArray): Int {
            if (q.size < 17 || (q[2].toInt() and 0x80) != 0) return -1
            if (q[4].toInt() != 0 || q[5].toInt() != 1) return -1
            var p = 12
            while (true) {
                if (p >= q.size) return -1
                val l = q[p].toInt() and 0xFF
                if (l == 0) { p++; break }
                if (l > 63) return -1 // no compression in a question
                p += 1 + l
                if (p - 12 > 255) return -1
            }
            return if (p + 4 <= q.size) p + 4 else -1
        }

        /** Identifies the question of [q] (name without regard to case, type, class); null if malformed. */
        internal fun questionKey(q: ByteArray): String? {
            val end = questionEnd(q)
            if (end < 0) return null
            return String(q, 12, end - 12, Charsets.ISO_8859_1).lowercase()
        }

        /** Lower-cased dotted name of the question in [q]; null if malformed. */
        internal fun nameOf(q: ByteArray): String? {
            if (questionEnd(q) < 0) return null
            val sb = StringBuilder()
            var p = 12
            while (true) {
                val l = q[p].toInt() and 0xFF
                if (l == 0) break
                if (sb.isNotEmpty()) sb.append('.')
                sb.append(String(q, p + 1, l, Charsets.ISO_8859_1).lowercase())
                p += 1 + l
            }
            return sb.toString()
        }

        /** Second-level labels under country domains that are registries themselves ("co.uk", "com.tr"). */
        private val GENERIC_SLD = setOf("co", "com", "org", "net", "ac", "gov", "edu", "or", "ne", "go", "mil", "nom", "ltd", "plc", "me", "sch", "gob")

        /**
         * The zone a name most likely belongs to: its last two labels, or three under a
         * country domain's generic second level, so that "shop.co.uk" and "bbc.co.uk" are
         * never taken for one zone. A shorter name is its own zone.
         */
        internal fun zoneOf(name: String): String {
            val labels = name.split('.')
            if (labels.size <= 2) return name
            val generic = labels.last().length == 2 && labels[labels.size - 2] in GENERIC_SLD
            return labels.takeLast(if (generic) 3 else 2).joinToString(".")
        }

        /** "Server failure" reply to [q], so that the client stops waiting; null if [q] is not a query. */
        internal fun servfail(q: ByteArray): ByteArray? {
            if (q.size < 12 || (q[2].toInt() and 0x80) != 0) return null
            val end = questionEnd(q)
            val out = if (end > 0) q.copyOf(end) else q.copyOf(12)
            out[2] = (0x80 or (q[2].toInt() and 0x79)).toByte() // response; keep opcode and "recursion desired"
            out[3] = 0x82.toByte()                               // recursion available, RCODE 2
            if (end < 0) { out[4] = 0; out[5] = 0 }
            for (i in 6 until 12) out[i] = 0
            return out
        }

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