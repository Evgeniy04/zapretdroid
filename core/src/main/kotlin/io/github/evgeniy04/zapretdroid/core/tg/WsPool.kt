package io.github.evgeniy04.zapretdroid.core.tg

import io.github.evgeniy04.zapretdroid.core.Log
import io.github.evgeniy04.zapretdroid.core.net.closeQuietly
import java.util.ArrayDeque
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Pool of pre-opened WebSocket connections per (DC, media). Port of tg-ws-proxy _WsPool. */
class WsPool(@Volatile var config: TgConfig) {
    private data class Key(val dc: Int, val media: Boolean, val test: Boolean)

    private val idle = HashMap<Key, ArrayDeque<RawWebSocket>>()
    private val refilling = HashSet<Key>()
    private val failures = HashMap<Key, Int>()
    private val retryAfter = HashMap<Key, Long>()
    private val lock = Any()
    private val threadNo = AtomicInteger()
    private val exec: ExecutorService = Executors.newCachedThreadPool { r ->
        Thread(r, "ws-pool-${threadNo.incrementAndGet()}").apply { isDaemon = true }
    }
    @Volatile private var frontingFirst = false
    @Volatile private var stopped = false

    fun get(dc: Int, media: Boolean, test: Boolean): RawWebSocket? {
        val ip = config.dcRedirects[dc] ?: return null
        if (config.poolSize <= 0) return null
        val key = Key(dc, media, test)
        synchronized(lock) {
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

    /** Opens a fresh connection synchronously (used when the pool is empty). */
    fun connectNow(dc: Int, media: Boolean, test: Boolean): RawWebSocket? {
        val ip = config.dcRedirects[dc] ?: return null
        return connectOne(ip, TelegramNet.wsDomains(dc, media), if (test) TelegramNet.WS_PATH_TEST else TelegramNet.WS_PATH)
    }

    private fun scheduleRefill(key: Key, ip: String) {
        if (stopped || key in refilling) return
        if (System.currentTimeMillis() < (retryAfter[key] ?: 0)) return
        refilling.add(key)
        try { exec.execute { refill(key, ip) } } catch (e: java.util.concurrent.RejectedExecutionException) {
            refilling.remove(key) // shutting down
        }
    }

    private fun refill(key: Key, ip: String) {
        try {
            val need = synchronized(lock) { config.poolSize - (idle[key]?.size ?: 0) }
            if (need <= 0) return
            val path = if (key.test) TelegramNet.WS_PATH_TEST else TelegramNet.WS_PATH
            val domains = TelegramNet.wsDomains(key.dc, key.media)
            var ok = 0
            val futures = (0 until need).map { exec.submit<RawWebSocket?> { connectOne(ip, domains, path) } }
            for (f in futures) {
                val ws = runCatching { f.get() }.getOrNull() ?: continue
                synchronized(lock) {
                    if (stopped) ws.close() else { idle.getOrPut(key) { ArrayDeque() }.addLast(ws); ok++ }
                }
            }
            synchronized(lock) {
                if (ok > 0) { failures.remove(key); retryAfter.remove(key) } else {
                    val f = (failures[key] ?: 0) + 1
                    failures[key] = f
                    val delay = minOf(1000L shl minOf(f - 1, 12), 3_600_000L)
                    retryAfter[key] = System.currentTimeMillis() + delay
                    Log.i(TAG, "WS refill failed for DC${key.dc}${if (key.media) "m" else ""}, retry in ${delay / 1000}s")
                }
            }
        } catch (e: Throwable) {
            // e.g. the pool was shut down in the middle of a refill; must not escape the thread
        } finally {
            synchronized(lock) { refilling.remove(key) }
        }
    }

    private fun connectOne(ip: String, domains: List<String>, path: String): RawWebSocket? {
        for (domain in domains) {
            val modes = if (frontingFirst) listOf(true, false) else listOf(false, true)
            for (fronted in modes) {
                try {
                    val ws = RawWebSocket.connect(
                        ip, domain, path,
                        sni = if (fronted) FRONTING_SNI else null,
                        timeoutMs = if (fronted) 7_000 else 8_000,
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
            for ((dc, ip) in config.dcRedirects) for (m in listOf(false, true)) scheduleRefill(Key(dc, m, false), ip)
        }
    }

    /** Drops all idle connections and back-off state (e.g. after a network change). */
    fun reset() {
        synchronized(lock) {
            idle.values.forEach { q -> q.forEach { it.close() } }
            idle.clear(); failures.clear(); retryAfter.clear()
            frontingFirst = false
        }
    }

    fun shutdown() {
        stopped = true
        reset()
        exec.shutdownNow()
    }

    companion object {
        private const val TAG = "WsPool"
        const val MAX_AGE_MS = 120_000L
        /** SNI used by tg-ws-proxy for domain fronting. */
        const val FRONTING_SNI = "sprinthost.ru"
    }
}
