package io.github.evgeniy04.zapretdroid.core.dpi

import io.github.evgeniy04.zapretdroid.core.net.Net
import io.github.evgeniy04.zapretdroid.core.net.closeQuietly
import io.github.evgeniy04.zapretdroid.core.net.readFully
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Checks reachability of HTTPS targets through a local byedpi SOCKS5 port, like
 * zapret-discord-youtube's "Run Tests" (utils/targets.txt). Only a TLS handshake
 * plus a HEAD request is made to the service itself; nothing is sent elsewhere.
 *
 * A page check goes further and downloads the first [PAGE_BYTES] of a page: filtering equipment
 * of some operators lets the handshake and the first kilobytes through and then silently drops
 * the rest (reported as about 16 KB per connection to foreign hosting companies). A site like
 * that "opens" for a HEAD request and does not open for a person.
 */
object Probe {
    /**
     * Subset of zapret-discord-youtube utils/targets.txt relevant on a phone. The app itself
     * takes its test names from [TestSites], a different one every time.
     */
    val DEFAULT_TARGETS = listOf(
        "discord.com", "gateway.discord.gg", "cdn.discordapp.com",
        "www.youtube.com", "i.ytimg.com", "redirector.googlevideo.com",
    )

    /** Sites blocked in Russia that are not in the zapret lists: shows how far "any site" mode reaches. */
    val EXTRA_TARGETS = listOf("www.instagram.com", "x.com", "rutracker.org")

    /**
     * [stage]: where a failed check stopped ("DNS", "proxy", "TLS", "HTTP"); empty when it passed.
     * [code]: the proxy's SOCKS5 answer when it refused the connection (4 = the address did not
     * answer, 5 = refused, 1 = the proxy itself gave up), 0 otherwise.
     */
    data class Result(
        val host: String, val ok: Boolean, val ms: Long, val stage: String = "", val code: Int = 0,
        /** Page check: how many bytes of the answer arrived. */
        val bytes: Long = 0,
        /** Page check: the answer began and was cut off before its end (never set together with [ok]). */
        val cut: Boolean = false,
        /** With [cut]: it ended in silence (our own read timeout) - not by a reset or an early end from the other side. */
        val silent: Boolean = false,
        /** With [cut]: how long the last read had been waiting when the answer ended. */
        val quietMs: Long = 0,
        /**
         * Page check: [PAGE_BYTES] arrived - the connection is known to carry data. A page check
         * has three outcomes: [deep] (the page loads), [cut], and neither - a short or slow
         * answer ([ok] alone) or no answer at all, which say nothing about the page.
         */
        val deep: Boolean = false,
    )

    /** What to open: [host] alone (handshake and HEAD) or the page [page] of it (see [PAGE_BYTES]). */
    class Target(val host: String, val page: String? = null)

    /** How much of a page is downloaded: twice what the reported per-connection budget allows. */
    const val PAGE_BYTES = 32 * 1024
    /** Silence in the middle of an answer for this long means it was cut off. */
    const val STALL_MS = 5000
    /** The STAGE of a result whose answer was cut off. */
    const val STAGE_DATA = "data"

    // A desktop browser: a phone's one is sent from www.youtube.com to another host name.
    private const val PAGE_UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

    internal enum class End {
        /** As many bytes as wanted arrived. */ ENOUGH,
        /** The answer is complete (by its length, its last chunk, or it has no body). */ COMPLETE,
        /** The server closed the connection and the answer does not say how long it should be. */ CLOSED,
        /** Data was still coming when the time ran out. */ SLOW,
        /** Silence, a reset or an early end in the middle of the answer. */ CUT,
    }
    /** With CUT - [silent]: the read timed out (nobody ended the connection); [quietMs]: how long the last read waited. */
    internal class Drain(
        val bytes: Long, val end: End, val http: Boolean, val status: Int,
        val silent: Boolean = false, val quietMs: Long = 0,
    )

    /** Follows a chunked body byte by byte; [done] once the last chunk and its trailers have passed. */
    internal class Chunks {
        private var state = 0   // 0: size line, 1: chunk data, 2: line end after the data, 3: trailers
        private var size = 0L
        private var digits = 0
        private var ext = false
        private var left = 0L
        private var line = 0
        /** A chunk size that is no number we can hold: the end of such a body is never claimed. */
        private var broken = false
        var done = false; private set

        fun feed(b: ByteArray, off: Int, len: Int) {
            var i = off
            val end = off + len
            while (i < end && !done && !broken) {
                when (state) {
                    0 -> {
                        val c = (b[i++].toInt() and 0xff).toChar()
                        if (c == '\n') {
                            if (digits > 0) {
                                if (size == 0L) { state = 3; line = 0 } else { left = size; state = 1 }
                            }
                            size = 0; digits = 0; ext = false
                        } else if (c != '\r' && !ext) {
                            val d = Character.digit(c, 16)
                            if (d < 0) ext = true
                            else if (digits < 15) { size = size * 16 + d; digits++ }
                            else broken = true
                        }
                    }
                    1 -> {
                        val n = minOf(left, (end - i).toLong()).toInt()
                        i += n; left -= n
                        if (left == 0L) state = 2
                    }
                    2 -> if (b[i++] == '\n'.code.toByte()) state = 0
                    else -> {
                        val c = (b[i++].toInt() and 0xff).toChar()
                        if (c == '\n') { if (line == 0) done = true; line = 0 } else if (c != '\r') line++
                    }
                }
            }
        }
    }

    /**
     * Reads an HTTP/1.1 answer from [input] until [want] bytes arrived, the answer is complete,
     * the stream ends or stalls (the stream's own read timeout), or [deadlineNs] passes.
     */
    internal fun drain(input: java.io.InputStream, want: Int, deadlineNs: Long): Drain {
        val buf = ByteArray(8192)
        val head = java.io.ByteArrayOutputStream()
        /** Where in the stream [head] begins: after an interim answer (1xx) the headers start anew. */
        var headAt = 0L
        var sawHttp = false
        var bodyAt = -1L
        var total = 0L
        var length = -1L
        var chunked = false
        val chunks = Chunks()
        var noBody = false
        var status = 0
        fun http(): Boolean = sawHttp || (head.size() >= 5 && String(head.toByteArray(), 0, 5, Charsets.US_ASCII) == "HTTP/")
        fun complete(): Boolean = bodyAt >= 0 && (noBody || (length >= 0 && total - bodyAt >= length) || (chunked && chunks.done))
        var readAt = System.nanoTime()
        fun done(end: End, silent: Boolean = false) =
            Drain(total, end, http(), status, silent, if (end == End.CUT) (System.nanoTime() - readAt) / 1_000_000 else 0)
        try {
            while (true) {
                readAt = System.nanoTime()
                val k = input.read(buf)
                if (k < 0) {
                    return done(when {
                        complete() -> End.COMPLETE
                        // No headers yet, or the answer said how long it would be and is shorter.
                        bodyAt < 0 || length >= 0 || chunked -> End.CUT
                        else -> End.CLOSED
                    })
                }
                if (k == 0) continue
                val before = total
                total += k
                if (bodyAt < 0) {
                    // (Everything since [headAt] is in [head]; it is given up below once it is too long.)
                    head.write(buf, 0, k)
                    while (bodyAt < 0) {
                        val h = String(head.toByteArray(), Charsets.ISO_8859_1)
                        val end = h.indexOf("\r\n\r\n")
                        if (end < 0) break
                        val lines = h.substring(0, end).split("\r\n")
                        status = lines.firstOrNull()?.split(' ')?.getOrNull(1)?.toIntOrNull() ?: 0
                        if (h.startsWith("HTTP/")) sawHttp = true
                        if (status in 100..199) {
                            // An interim answer (100 Continue, 103 Early Hints): the real one follows.
                            val rest = head.toByteArray().copyOfRange(end + 4, head.size())
                            head.reset(); head.write(rest)
                            headAt += end + 4
                            continue
                        }
                        bodyAt = headAt + end + 4
                        noBody = status == 204 || status == 304
                        for (l in lines.drop(1)) {
                            val name = l.substringBefore(':').trim().lowercase()
                            val value = l.substringAfter(':', "").trim()
                            if (name == "content-length") length = value.toLongOrNull() ?: -1
                            if (name == "transfer-encoding" && value.lowercase().contains("chunked")) chunked = true
                        }
                        // Both given: the chunks decide (RFC 9112, 6.3).
                        if (chunked) length = -1
                        val from = (bodyAt - before).toInt()
                        if (chunked && from in 0 until k) chunks.feed(buf, from, k - from)
                    }
                    if (bodyAt < 0 && head.size() >= 16384) {
                        // Headers that never end: not something to judge by.
                        return done(End.CLOSED)
                    }
                } else if (chunked) chunks.feed(buf, 0, k)
                if (total >= want) return done(End.ENOUGH)
                if (complete()) return done(End.COMPLETE)
                if (System.nanoTime() > deadlineNs) return done(End.SLOW)
            }
        } catch (e: java.net.SocketTimeoutException) {
            // Silence: the answer stopped half-way and nobody ended the connection.
            return done(End.CUT, silent = true)
        } catch (e: java.io.IOException) {
            // A reset or a broken end: somebody on the way ended it.
            return done(End.CUT)
        }
    }

    /**
     * Opens host:443 through SOCKS5 at 127.0.0.1:[socksPort]. The name is resolved by [resolve]
     * (the app's encrypted DNS) when given, because the network's own DNS may simply not know
     * blocked names; without it the proxy resolves the name itself.
     */
    fun check(
        socksPort: Int, host: String, timeoutMs: Int = 7000, resolve: ((String) -> java.net.InetAddress?)? = null,
        page: String? = null, stallMs: Int = STALL_MS,
    ): Result {
        val start = System.nanoTime()
        var raw: Socket? = null
        var tls: Socket? = null
        var stage = "DNS"
        try {
            val ip4 = resolve?.let { r -> runCatching { r(host) }.getOrNull()?.address?.takeIf { it.size == 4 } }
            if (resolve != null && ip4 == null) return Result(host, false, (System.nanoTime() - start) / 1_000_000, stage)
            stage = "proxy"
            raw = Socket()
            raw.connect(InetSocketAddress("127.0.0.1", socksPort), timeoutMs)
            raw.soTimeout = timeoutMs
            val o = raw.getOutputStream(); val i = raw.getInputStream()
            o.write(byteArrayOf(5, 1, 0)); o.flush()
            val g = ByteArray(2); i.readFully(g)
            if (g[0].toInt() != 5 || g[1].toInt() != 0) return Result(host, false, (System.nanoTime() - start) / 1_000_000, stage, -1)
            if (ip4 != null) {
                o.write(byteArrayOf(5, 1, 0, 1) + ip4 + byteArrayOf(1, 0xBB.toByte()))
            } else {
                val hb = host.toByteArray(Charsets.US_ASCII)
                o.write(byteArrayOf(5, 1, 0, 3, hb.size.toByte()) + hb + byteArrayOf(1, 0xBB.toByte()))
            }
            o.flush()
            val r = ByteArray(4); i.readFully(r)
            if (r[1].toInt() != 0) return Result(host, false, (System.nanoTime() - start) / 1_000_000, stage, r[1].toInt() and 0xff)
            val skip = when (r[3].toInt()) { 1 -> 6; 4 -> 18; 3 -> i.read() + 2; else -> 6 }
            i.readFully(ByteArray(skip))
            stage = "TLS"
            tls = Net.tls(raw, host, 443, verifyHost = true, timeoutMs = timeoutMs)
            stage = "HTTP"
            if (page != null) {
                val get = "GET $page HTTP/1.1\r\nHost: $host\r\nUser-Agent: $PAGE_UA\r\nAccept: text/html,*/*\r\n" +
                    "Accept-Encoding: identity\r\nConnection: close\r\n\r\n"
                tls.getOutputStream().apply { write(get.toByteArray()); flush() }
                val stall = minOf(timeoutMs, stallMs)
                tls.soTimeout = stall
                // Three time limits is what checkTargets allows for everything. The last read may
                // wait for one stall, so reading stops that much earlier (and a little more).
                val d = drain(tls.getInputStream(), PAGE_BYTES, start + (timeoutMs * 3L - stall - 500) * 1_000_000L)
                val ms = (System.nanoTime() - start) / 1_000_000
                return when {
                    !d.http -> Result(host, false, ms, stage, bytes = d.bytes)
                    d.end == End.CUT -> Result(host, false, ms, STAGE_DATA, bytes = d.bytes, cut = true, silent = d.silent, quietMs = d.quietMs)
                    else -> Result(host, true, ms, bytes = d.bytes, deep = d.end == End.ENOUGH)
                }
            }
            val req = "HEAD / HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n"
            tls.getOutputStream().apply { write(req.toByteArray()); flush() }
            val buf = ByteArray(16)
            var n = 0
            val ti = tls.getInputStream()
            while (n < 5) { val k = ti.read(buf, n, buf.size - n); if (k < 0) break; n += k }
            val ok = n >= 5 && String(buf, 0, 5, Charsets.US_ASCII) == "HTTP/"
            return Result(host, ok, (System.nanoTime() - start) / 1_000_000, if (ok) "" else stage)
        } catch (e: Exception) {
            return Result(host, false, (System.nanoTime() - start) / 1_000_000, stage)
        } finally {
            closeQuietly(tls, raw)
        }
    }

    fun checkAll(
        socksPort: Int, hosts: List<String> = DEFAULT_TARGETS, timeoutMs: Int = 7000,
        resolve: ((String) -> java.net.InetAddress?)? = null,
    ): List<Result> = checkTargets(socksPort, hosts.map { Target(it) }, timeoutMs, resolve)

    /**
     * All of [targets] at once; the results come in the same order. [stallMs]: how long silence
     * in the middle of a page must last to count as "cut off" (never more than [timeoutMs]).
     */
    fun checkTargets(
        socksPort: Int, targets: List<Target>, timeoutMs: Int = 7000,
        resolve: ((String) -> java.net.InetAddress?)? = null, stallMs: Int = STALL_MS,
    ): List<Result> {
        if (targets.isEmpty()) return emptyList()
        val ex = Executors.newFixedThreadPool(targets.size.coerceIn(1, 10))
        try {
            val fs = ex.invokeAll(
                targets.map { t -> Callable { check(socksPort, t.host, timeoutMs, resolve, t.page, stallMs) } },
                timeoutMs * 3L, TimeUnit.MILLISECONDS,
            )
            return fs.mapIndexed { idx, f -> runCatching { f.get() }.getOrElse { Result(targets[idx].host, false, 0, "time") } }
        } finally { ex.shutdownNow() }
    }
}
