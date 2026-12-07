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
    private val exec: ExecutorService = ThreadPoolExecutor(
        2, 12, 30, TimeUnit.SECONDS, LinkedBlockingQueue(256),
        { r -> Thread(r, "doh").apply { isDaemon = true } }, ThreadPoolExecutor.DiscardOldestPolicy(),
    ).apply { allowCoreThreadTimeOut(true) }
    @Volatile private var running = true
    @Volatile private var preferred = 0
    val viaDoh = AtomicLong()
    val viaPlain = AtomicLong()
    val failed = AtomicLong()
    @Volatile private var lastWarn = 0L

    fun start(): DohServer {
        Thread({
            val buf = ByteArray(4096)
            while (running) {
                val p = DatagramPacket(buf, buf.size)
                try { socket.receive(p) } catch (e: Exception) { if (running) continue else break }
                if (p.length < 12 || !p.address.isLoopbackAddress) continue
                val q = buf.copyOf(p.length)
                val from = p.socketAddress
                try {
                    exec.execute {
                        val ans = resolve(q)
                        if (ans != null) runCatching { socket.send(DatagramPacket(ans, ans.size, from)) }
                    }
                } catch (_: Exception) {}
            }
        }, "doh-recv").apply { isDaemon = true; start() }
        return this
    }

    fun resolve(query: ByteArray): ByteArray? {
        val n = endpoints.size
        for (i in 0 until n) {
            val idx = (preferred + i) % n
            val ans = doh(endpoints[idx], query)
            if (ans != null) {
                preferred = idx
                viaDoh.incrementAndGet()
                return ans
            }
        }
        for (s in fallbackServers) {
            val ans = plain(s, query)
            if (ans != null) {
                viaPlain.incrementAndGet()
                val now = System.currentTimeMillis()
                if (now - lastWarn > 600_000) {
                    lastWarn = now
                    Log.w(TAG, "DoH недоступен, используется обычный DNS")
                }
                return ans
            }
        }
        failed.incrementAndGet()
        return null
    }

    private fun doh(endpoint: String, query: ByteArray): ByteArray? {
        var c: HttpsURLConnection? = null
        return try {
            c = URL(endpoint).openConnection() as HttpsURLConnection
            c.connectTimeout = 4000
            c.readTimeout = 4000
            c.requestMethod = "POST"
            c.doOutput = true
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.setRequestProperty("Content-Type", "application/dns-message")
            c.setRequestProperty("Accept", "application/dns-message")
            c.setFixedLengthStreamingMode(query.size)
            c.outputStream.use { it.write(query) }
            if (c.responseCode != 200) return null
            val out = ByteArrayOutputStream()
            c.inputStream.use { i ->
                val b = ByteArray(2048)
                while (true) {
                    val k = i.read(b)
                    if (k < 0) break
                    out.write(b, 0, k)
                    if (out.size() > 65535) return null
                }
            }
            val ans = out.toByteArray()
            if (ans.size < 12) return null
            // keep the client's transaction id
            ans[0] = query[0]; ans[1] = query[1]
            ans
        } catch (e: Exception) {
            null
        } finally {
            // no disconnect(): lets the platform keep the HTTPS connection alive between queries
        }
    }

    private fun plain(server: String, query: ByteArray): ByteArray? {
        val ip = Cidr.parseLiteral(server) ?: return null
        return try {
            DatagramSocket().use { s ->
                s.soTimeout = 3000
                s.send(DatagramPacket(query, query.size, InetAddress.getByAddress(ip), 53))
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
        const val VIRTUAL_DNS = "10.10.10.53"
        val DEFAULT_ENDPOINTS = listOf("https://8.8.8.8/dns-query", "https://8.8.4.4/dns-query", "https://1.1.1.1/dns-query")

        /** Accepts only https://<IP literal>/path endpoints. */
        fun parseEndpoints(s: String): List<String> =
            s.split(',', ' ', ';', '\n').map { it.trim() }.filter { e ->
                e.startsWith("https://") && runCatching {
                    val u = URL(e)
                    Cidr.parseLiteral(u.host.removePrefix("[").removeSuffix("]")) != null
                }.getOrDefault(false)
            }.distinct()
    }
}
