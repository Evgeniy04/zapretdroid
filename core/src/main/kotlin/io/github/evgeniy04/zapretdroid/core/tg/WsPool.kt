package io.github.evgeniy04.zapretdroid.core.tg

import io.github.evgeniy04.zapretdroid.core.Log
import io.github.evgeniy04.zapretdroid.core.net.Net
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Pool of pre-opened WebSocket connections per (DC, media). Port of tg-ws-proxy _WsPool. */
class WsPool(@Volatile var config: TgConfig) {
    private data class Key(val dc: Int, val media: Boolean, val test: Boolean)

    private val idle = HashMap<Key, ArrayDeque<RawWebSocket>>()
    /** Keys a refill is running for (never more than one per key, whatever the generation). */
    private val refilling = HashSet<Key>()
    private val failures = HashMap<Key, Int>()
    private val retryAfter = HashMap<Key, Long>()
    private val deadStrikes = HashMap<Key, Int>()
    private val deadUntil = HashMap<Key, Long>()
    private val lock = Any()
    private val threadNo = AtomicInteger()
    private val exec: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "ws-pool-${threadNo.incrementAndGet()}").apply { isDaemon = true }
    }
    @Volatile private var frontingFirst = false
    @Volatile private var stopped = false
    /** Bumped by [reset]: connections and verdicts that belong to the previous network are dropped. */
    private var generation = 0
    private val lastDeadAt = HashMap<Key, Long>()

    private fun nowMs() = Net.now()

    /** Monotonic clock for session start times passed to [reportAlive]. */
    fun clock(): Long = nowMs()

    /** Changes whenever the network does; verdicts of sessions from another generation are ignored. */
    fun generation(): Int = synchronized(lock) { generation }

    fun get(dc: Int, media: Boolean, test: Boolean): RawWebSocket? {
        val ip = config.dcRedirects[dc] ?: return null
        if (config.poolSize <= 0) return null
        val key = Key(dc, media, test)
        synchronized(lock) {
            if (dead(key)) return null
            val q = idle.getOrPut(key) { ArrayDeque() }
            while (q.isNotEmpty()) {
                val ws = q.pollFirst()
                if (ws.closed || ws.ageMs() >= MAX_AGE_MS) { ws.close(); continue }
                scheduleRefill(key, ip)
                return ws
            }
            scheduleRefill(key, ip)
        }
        return null
    }

    /**
     * True while the direct WebSocket route for this DC is known not to work: the last attempt
     * failed and none has succeeded since. Callers should go straight to a fallback; the pool
     * keeps probing the route in the background (with a growing delay) and clears this itself.
     */
    fun routeDown(dc: Int, media: Boolean, test: Boolean): Boolean = synchronized(lock) {
        val key = Key(dc, media, test)
        (failures[key] ?: 0) > 0 || dead(key)
    }

    /**
     * A session over this route connected but Telegram never answered through it. An accepted
     * WebSocket alone proves nothing, so the route is not used again for a while (longer each
     * time), whatever the background refills say; callers use a fallback meanwhile.
     */
    fun reportDead(dc: Int, media: Boolean, test: Boolean, gen: Int): Boolean {
        synchronized(lock) {
            if (gen != generation) return false
            val key = Key(dc, media, test)
            idle.remove(key)?.forEach { it.close() }
            val n = minOf((deadStrikes[key] ?: 0) + 1, 5)
            deadStrikes[key] = n
            val now = nowMs()
            lastDeadAt[key] = now
            deadUntil[key] = now + minOf(DEAD_MS shl (n - 1), DEAD_MAX_MS)
            return true
        }
    }

    /**
     * A session over this route, started at [startedAt] (see [clock]), carried data from Telegram.
     * A session that began before the route was last found dead proves nothing about it now.
     */
    fun reportAlive(dc: Int, media: Boolean, test: Boolean, startedAt: Long, gen: Int) {
        synchronized(lock) {
            if (gen != generation) return
            val key = Key(dc, media, test)
            if (startedAt < (lastDeadAt[key] ?: Long.MIN_VALUE)) return
            deadStrikes.remove(key); deadUntil.remove(key)
        }
    }

    /**
     * A connection taken from the pool turned out to be closed already (the server or a NAT
     * dropped it while it was waiting): throw the other waiting ones away too. This says
     * nothing about the route itself.
     */
    fun dropIdle(dc: Int, media: Boolean, test: Boolean) {
        synchronized(lock) { idle.remove(Key(dc, media, test))?.forEach { it.close() } }
    }

    // call with lock held
    private fun dead(key: Key) = (deadUntil[key] ?: Long.MIN_VALUE) > nowMs()

    /** Opens a fresh connection synchronously (used when the pool is empty). */
    fun connectNow(dc: Int, media: Boolean, test: Boolean): RawWebSocket? {
        val ip = config.dcRedirects[dc] ?: return null
        val key = Key(dc, media, test)
        val gen = synchronized(lock) { generation }
        val ws = connectOne(ip, TelegramNet.wsDomains(dc, media), if (test) TelegramNet.WS_PATH_TEST else TelegramNet.WS_PATH, SYNC_BUDGET_MS)
        synchronized(lock) { if (gen == generation) { if (ws != null) markOk(key) else markFailed(key) } }
        return ws
    }

    // call with lock held
    private fun markOk(key: Key) { failures.remove(key); retryAfter.remove(key); proved.add(key); downHints.remove(key) }

    /** Keys the direct route has connected for since the last [reset]. */
    private val proved = HashSet<Key>()

    /** True once the direct WebSocket route has connected on this network. */
    fun proved(dc: Int, media: Boolean, test: Boolean): Boolean = synchronized(lock) { Key(dc, media, test) in proved }

    // call with lock held
    private fun markFailed(key: Key): Long {
        downHints[key] = nowMs()
        val f = (failures[key] ?: 0) + 1
        failures[key] = f
        val delay = minOf(BACKOFF_MS shl minOf(f - 1, 8), BACKOFF_MAX_MS)
        retryAfter[key] = nowMs() + delay
        return delay
    }

    private fun scheduleRefill(key: Key, ip: String) {
        // One refill per key at a time. One left over from the previous network gives up at its
        // next step and starts the refill for the new network itself (see the end of refill()).
        if (stopped || key in refilling) return
        if (nowMs() < (retryAfter[key] ?: Long.MIN_VALUE)) return
        val gen = generation
        refilling.add(key)
        try { exec.execute { refill(key, ip, gen) } } catch (e: java.util.concurrent.RejectedExecutionException) {
            refilling.remove(key) // shutting down
        }
    }

    private fun refill(key: Key, ip: String, gen: Int) {
        try {
            val need = synchronized(lock) { if (gen != generation) 0 else config.poolSize - (idle[key]?.size ?: 0) }
            if (need <= 0) return
            val path = if (key.test) TelegramNet.WS_PATH_TEST else TelegramNet.WS_PATH
            val domains = TelegramNet.wsDomains(key.dc, key.media)
            var ok = 0
            val futures = (0 until need).map { exec.submit<RawWebSocket?> { connectOne(ip, domains, path, REFILL_BUDGET_MS, gen) } }
            for (f in futures) {
                val ws = runCatching { f.get() }.getOrNull() ?: continue
                synchronized(lock) {
                    // made on the previous network (or for a route found dead meanwhile): useless now
                    if (stopped || gen != generation || dead(key)) ws.close()
                    else { idle.getOrPut(key) { ArrayDeque() }.addLast(ws); ok++ }
                }
            }
            val current = synchronized(lock) {
                if (gen != generation) false else {
                    if (ok > 0) markOk(key) else {
                        val delay = markFailed(key)
                        Log.i(TAG, "WS refill failed for DC${key.dc}${if (key.media) "m" else ""}, retry in ${delay / 1000}s")
                    }
                    true
                }
            }
            // The direct route is down: find a fallback that really carries data now, before a
            // client has to wait for it.
            val cfg = config
            if (current && ok == 0 && !stopped && !key.test && !key.media && cfg.cfProxyEnabled && CfProxy.lastChoice(key.dc) == null) {
                val c = CfProxy.connect(key.dc, cfg.cfAllowPlain, cfg.cfNoTls)
                if (c != null) {
                    val alive = TgProbe.carriesData(c.ws, key.dc)
                    c.ws.close()
                    if (alive) CfProxy.reportAlive(key.dc, c.choice, c.epoch) else CfProxy.reportDead(key.dc, c.choice, c.epoch)
                }
            }
        } catch (e: Throwable) {
            // e.g. the pool was shut down in the middle of a refill; must not escape the thread
        } finally {
            synchronized(lock) {
                refilling.remove(key)
                // the network changed while this refill was running: now the new one can have its own
                if (!stopped && gen != generation) config.dcRedirects[key.dc]?.let { scheduleRefill(key, it) }
            }
        }
    }

    /** [gen] >= 0: give up as soon as the pool has moved on to another generation. */
    private fun connectOne(ip: String, domains: List<String>, path: String, budgetMs: Long, gen: Int = -1): RawWebSocket? {
        val deadline = nowMs() + budgetMs
        for (domain in domains) {
            val modes = if (frontingFirst) listOf(true, false) else listOf(false, true)
            for (fronted in modes) {
                val left = deadline - nowMs()
                if (left < 500) return null
                if (gen >= 0 && synchronized(lock) { stopped || gen != generation }) return null
                try {
                    val ws = RawWebSocket.connect(
                        ip, domain, path,
                        sni = if (fronted) FRONTING_SNI else null,
                        timeoutMs = minOf(CONNECT_TIMEOUT_MS, left).toInt(),
                    )
                    frontingFirst = fronted
                    return ws
                } catch (e: Exception) {
                    Log.d(TAG, "WS connect failed fronting=$fronted (${e.javaClass.simpleName}: ${e.message?.take(60)})")
                }
            }
        }
        return null
    }

    fun warmup() {
        synchronized(lock) {
            val now = nowMs()
            for ((dc, ip) in config.dcRedirects) for (m in listOf(false, true)) {
                val key = Key(dc, m, false)
                // The pool before this one (same network, a moment ago) could not connect: do not
                // make the first clients wait for the same failure again. The refill started
                // right below finds out whether the route is back.
                val hint = downHints[key]
                if (hint != null && now - hint < HINT_MS && key !in proved && key !in failures) failures[key] = 1
                scheduleRefill(key, ip)
            }
            if (stopped || !config.cfProxyEnabled) return
            val gen = generation
            val dcs = config.dcRedirects.keys.toList()
            try { exec.execute { scout(dcs, gen) } } catch (e: java.util.concurrent.RejectedExecutionException) {}
        }
    }

    /**
     * Looks for a working fallback early, so that clients do not have to wait for it when the
     * direct route turns out to be closed (on many mobile networks it is). Does nothing for a
     * DC whose direct route connects within a moment.
     */
    private fun scout(dcs: List<Int>, gen: Int) {
        try {
            Thread.sleep(SCOUT_DELAY_MS)
            for (dc in dcs) {
                val cfg = config
                val skip = synchronized(lock) { stopped || gen != generation || Key(dc, false, false) in proved }
                if (skip || !cfg.cfProxyEnabled || CfProxy.lastChoice(dc) != null) continue
                // both ways at once: which of TLS and port 80 gets through differs from network to network
                val plain = if (cfg.cfAllowPlain) exec.submit<Pair<CfProxy.Conn, Boolean>?> { tryFallback(dc, plainOnly = true) } else null
                val tls = if (!cfg.cfNoTls) tryFallback(dc, plainOnly = false) else null
                val p = plain?.let { runCatching { it.get() }.getOrNull() }
                for (r in listOf(p, tls)) { // TLS is reported last: if both work, it is the one to use
                    if (r == null) continue
                    if (r.second) CfProxy.reportAlive(dc, r.first.choice, r.first.epoch) else CfProxy.reportDead(dc, r.first.choice, r.first.epoch)
                }
            }
        } catch (e: Throwable) {
            // interrupted by shutdown; must not escape the thread
        }
    }

    private fun tryFallback(dc: Int, plainOnly: Boolean): Pair<CfProxy.Conn, Boolean>? {
        val c = CfProxy.connect(dc, allowPlain = plainOnly, plainOnly = plainOnly) ?: return null
        val alive = TgProbe.carriesData(c.ws, dc)
        c.ws.close()
        return c to alive
    }

    /** Drops all idle connections and back-off state (e.g. after a network change). */
    fun reset() = reset(sameNetwork = false)

    private fun reset(sameNetwork: Boolean) {
        synchronized(lock) {
            if (!sameNetwork) downHints.clear()
            proved.clear()
            idle.values.forEach { q -> q.forEach { it.close() } }
            idle.clear(); failures.clear(); retryAfter.clear(); deadStrikes.clear(); deadUntil.clear(); lastDeadAt.clear()
            generation++ // refills still running notice this, give up and start again for the new generation
            frontingFirst = false
        }
    }

    fun shutdown() {
        stopped = true
        reset(sameNetwork = true) // what was learnt about the network is of use to the next pool
        exec.shutdownNow()
    }

    companion object {
        private const val TAG = "WsPool"
        const val MAX_AGE_MS = 120_000L
        private const val CONNECT_TIMEOUT_MS = 4_000L
        /** A client is waiting: do not spend longer than this before trying a fallback route. */
        private const val SYNC_BUDGET_MS = 6_000L
        private const val REFILL_BUDGET_MS = 16_000L
        private const val BACKOFF_MS = 15_000L
        private const val BACKOFF_MAX_MS = 600_000L
        private const val DEAD_MS = 120_000L
        private const val DEAD_MAX_MS = 1_800_000L
        private const val SCOUT_DELAY_MS = 2_500L
        private const val HINT_MS = 600_000L

        /**
         * Keys whose direct route could not be connected lately -> when. Shared by all pools of
         * the process, so that a new engine on the same network starts with what the previous
         * one found out. Cleared when the network changes.
         */
        private val downHints = java.util.concurrent.ConcurrentHashMap<Any, Long>()

        fun forgetNetwork() = downHints.clear()
        /** SNI used by tg-ws-proxy for domain fronting. */
        const val FRONTING_SNI = "sprinthost.ru"
    }
}
