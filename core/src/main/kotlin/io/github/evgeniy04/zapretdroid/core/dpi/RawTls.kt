package io.github.evgeniy04.zapretdroid.core.dpi

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.security.SecureRandom

/**
 * A TLS probe of our own for the "network lab": it sends a ClientHello it has built itself, in
 * exactly the pieces and in exactly the order an experiment asks for, and looks only at the first
 * bytes of the answer. No TLS session is ever completed and nothing but the handshake greeting is
 * sent, so the probe can show what the filtering equipment between the phone and a site reacts
 * to - the name, the way the greeting is cut, the order of the pieces - one thing at a time.
 */
object RawTls {
    private val rnd = SecureRandom()

    /** Things a plain Java socket cannot do; the Android app supplies them, tests leave them out. */
    interface Tuner {
        /** Sets the IP time-to-live of everything the socket sends from now on. */
        fun ttl(s: Socket, ttl: Int): Boolean
        /** The time-to-live the socket uses by default. */
        fun defaultTtl(s: Socket): Int
        /** Largest segment the socket announces and sends (before connecting). */
        fun mss(s: Socket, mss: Int): Boolean
        /** The socket has been closed: whatever the tuner kept for it can go. */
        fun release(s: Socket) {}
    }

    /**
     * A ClientHello as one TLS record, the way a modern client writes it (TLS 1.3 offered, an
     * x25519 key share, ALPN). [sni] null = no server name at all. [padTo] > 0 adds a padding
     * extension so that the record is at least that long (a greeting that does not fit into one
     * packet).
     */
    fun clientHello(sni: String?, padTo: Int = 0): ByteArray {
        val exts = ByteArrayOutputStream()
        fun ext(type: Int, body: ByteArray) {
            exts.write(type shr 8); exts.write(type); exts.write(body.size shr 8); exts.write(body.size); exts.write(body)
        }
        if (sni != null) {
            val n = sni.toByteArray(Charsets.US_ASCII)
            val b = ByteArrayOutputStream()
            b.write((n.size + 3) shr 8); b.write(n.size + 3); b.write(0); b.write(n.size shr 8); b.write(n.size); b.write(n)
            ext(0, b.toByteArray())
        }
        ext(23, ByteArray(0))                                        // extended_master_secret
        ext(0xff01, byteArrayOf(0))                                  // renegotiation_info
        ext(10, bytes(0, 6, 0, 0x1d, 0, 0x17, 0, 0x18))              // groups: x25519, p256, p384
        ext(11, bytes(1, 0))                                         // ec_point_formats
        ext(35, ByteArray(0))                                        // session_ticket
        ext(16, bytes(0, 12, 2) + "h2".toByteArray() + bytes(8) + "http/1.1".toByteArray())
        ext(5, bytes(1, 0, 0, 0, 0))                                 // status_request
        ext(13, bytes(0, 16, 4, 3, 8, 4, 4, 1, 5, 3, 8, 5, 5, 1, 8, 6, 6, 1))
        ext(18, ByteArray(0))                                        // signed_certificate_timestamp
        ext(51, bytes(0, 36, 0, 0x1d, 0, 32) + ByteArray(32).also { rnd.nextBytes(it) })
        ext(45, bytes(1, 1))                                         // psk_key_exchange_modes
        ext(43, bytes(4, 3, 4, 3, 3))                                // supported_versions: 1.3, 1.2

        val suites = intArrayOf(
            0x1301, 0x1302, 0x1303, 0xc02b, 0xc02f, 0xc02c, 0xc030, 0xcca9, 0xcca8,
            0xc013, 0xc014, 0x009c, 0x009d, 0x002f, 0x0035,
        )
        fun body(extensions: ByteArray): ByteArray {
            val h = ByteArrayOutputStream()
            h.write(3); h.write(3)
            h.write(ByteArray(32).also { rnd.nextBytes(it) })
            h.write(32); h.write(ByteArray(32).also { rnd.nextBytes(it) })
            h.write((suites.size * 2) shr 8); h.write(suites.size * 2)
            for (s in suites) { h.write(s shr 8); h.write(s) }
            h.write(1); h.write(0)
            h.write(extensions.size shr 8); h.write(extensions.size); h.write(extensions)
            return h.toByteArray()
        }
        var b = body(exts.toByteArray())
        val want = padTo - 9
        if (b.size + 4 < want) {
            ext(21, ByteArray(want - b.size - 4))                    // padding
            b = body(exts.toByteArray())
        }
        val out = ByteArrayOutputStream()
        out.write(0x16); out.write(3); out.write(1); out.write((b.size + 4) shr 8); out.write(b.size + 4)
        out.write(1); out.write(b.size shr 16); out.write(b.size shr 8); out.write(b.size)
        out.write(b)
        return out.toByteArray()
    }

    private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    /** Where the bytes of [sni] start inside [hello]; -1 if they are not there. */
    fun sniOffset(hello: ByteArray, sni: String): Int {
        val n = sni.toByteArray(Charsets.US_ASCII)
        outer@ for (i in 0..hello.size - n.size) {
            for (j in n.indices) if (hello[i + j] != n[j]) continue@outer
            return i
        }
        return -1
    }

    /**
     * The same ClientHello written as two TLS records, cut at byte [at] of the one-record form
     * (must lie inside the handshake message). TLS allows a handshake message to span records;
     * equipment that reads only the first record no longer sees the whole greeting.
     */
    fun twoRecords(hello: ByteArray, at: Int): ByteArray {
        require(at in 6 until hello.size) { "cut outside the handshake" }
        val payload = hello.copyOfRange(5, hello.size)
        val cut = at - 5
        val out = ByteArrayOutputStream()
        fun rec(from: Int, to: Int) {
            out.write(0x16); out.write(3); out.write(1); out.write((to - from) shr 8); out.write(to - from)
            out.write(payload, from, to - from)
        }
        rec(0, cut); rec(cut, payload.size)
        return out.toByteArray()
    }

    /** One write. [ttl] > 0: sent with this time-to-live (then the default is restored). */
    class Piece(val data: ByteArray, val ttl: Int = 0, val urgentAfter: Boolean = false, val pauseMs: Long = 40)

    class Options(
        val connectTimeoutMs: Int = 4000,
        val answerTimeoutMs: Int = 3500,
        /** > 0: announce and use this maximum segment size. */
        val mss: Int = 0,
        /** > 0: a receive buffer this small, so the server has to answer in small pieces. */
        val receiveBuffer: Int = 0,
        /** > 0: the SYN itself is sent with this time-to-live (measures the distance to the server). */
        val connectTtl: Int = 0,
        /** Wait this long between connecting and the first write. */
        val waitBeforeMs: Long = 0,
    )

    enum class Outcome {
        /** The server's own greeting arrived: the ClientHello got through and so did the answer. */
        SERVER_HELLO,
        /** The server answered with a TLS alert: both directions work, the server just said no. */
        ALERT,
        OTHER_ANSWER,
        /** The connection was reset after the greeting was sent. */
        RESET,
        CLOSED,
        /** Connected, the greeting went out, nothing came back. */
        NO_ANSWER,
        /** The address did not answer the connection request at all. */
        NO_CONNECT,
        REFUSED,
        /** The experiment needs something this device does not allow. */
        UNSUPPORTED,
        ERROR,
    }

    class Result(val outcome: Outcome, val connectMs: Long, val answerMs: Long) {
        /** The path works in both directions (the server answered, even if with a refusal). */
        val passed get() = outcome == Outcome.SERVER_HELLO || outcome == Outcome.ALERT
        /** The server took the greeting: the way it was sent is of use, not only let through. */
        val accepted get() = outcome == Outcome.SERVER_HELLO
    }

    fun run(ip: InetAddress, port: Int, pieces: List<Piece>, opt: Options = Options(), tuner: Tuner? = null): Result {
        val s = Socket()
        val t0 = System.nanoTime()
        fun ms(from: Long) = (System.nanoTime() - from) / 1_000_000
        try {
            s.tcpNoDelay = true
            if (opt.receiveBuffer > 0) s.receiveBufferSize = opt.receiveBuffer
            if (opt.mss > 0 || opt.connectTtl > 0) {
                if (tuner == null) return Result(Outcome.UNSUPPORTED, 0, 0)
                s.bind(null)
                if (opt.mss > 0 && !tuner.mss(s, opt.mss)) return Result(Outcome.UNSUPPORTED, 0, 0)
                if (opt.connectTtl > 0 && !tuner.ttl(s, opt.connectTtl)) return Result(Outcome.UNSUPPORTED, 0, 0)
            }
            try {
                s.connect(InetSocketAddress(ip, port), opt.connectTimeoutMs)
            } catch (e: SocketTimeoutException) {
                return Result(Outcome.NO_CONNECT, ms(t0), 0)
            } catch (e: java.net.ConnectException) {
                val m = e.message.orEmpty()
                return Result(if (m.contains("refused", true)) Outcome.REFUSED else Outcome.NO_CONNECT, ms(t0), 0)
            } catch (e: java.net.NoRouteToHostException) {
                return Result(Outcome.NO_CONNECT, ms(t0), 0)
            }
            val connectMs = ms(t0)
            if (pieces.isEmpty()) return Result(Outcome.CLOSED, connectMs, 0)
            if (opt.waitBeforeMs > 0) Thread.sleep(opt.waitBeforeMs)
            val normal = if (pieces.any { it.ttl > 0 }) {
                if (tuner == null) return Result(Outcome.UNSUPPORTED, connectMs, 0)
                tuner.defaultTtl(s).takeIf { it > 0 } ?: 64
            } else 0
            val o = s.getOutputStream()
            val t1 = System.nanoTime()
            pieces.forEachIndexed { i, p ->
                if (p.ttl > 0 && !tuner!!.ttl(s, p.ttl)) return Result(Outcome.UNSUPPORTED, connectMs, 0)
                o.write(p.data); o.flush()
                if (p.urgentAfter) s.sendUrgentData(0x21)
                // The piece must be on the wire before the next one (or the next time-to-live).
                if (i < pieces.size - 1 || p.ttl > 0) Thread.sleep(p.pauseMs)
                // Without the normal value back, everything after this piece would die on the way
                // and the outcome would say "no answer" about the network.
                if (p.ttl > 0 && !tuner!!.ttl(s, normal)) return Result(Outcome.UNSUPPORTED, connectMs, 0)
            }
            s.soTimeout = opt.answerTimeoutMs
            val buf = ByteArray(6)
            var n = 0
            val i = s.getInputStream()
            try {
                while (n < buf.size) { val k = i.read(buf, n, buf.size - n); if (k < 0) break; n += k }
            } catch (e: SocketTimeoutException) {
                return Result(if (n == 0) Outcome.NO_ANSWER else Outcome.OTHER_ANSWER, connectMs, ms(t1))
            } catch (e: SocketException) {
                return Result(Outcome.RESET, connectMs, ms(t1))
            }
            val out = when {
                n == 0 -> Outcome.CLOSED
                buf[0].toInt() == 0x15 -> Outcome.ALERT
                n >= 6 && buf[0].toInt() == 0x16 && buf[5].toInt() == 2 -> Outcome.SERVER_HELLO
                else -> Outcome.OTHER_ANSWER
            }
            return Result(out, connectMs, ms(t1))
        } catch (e: SocketException) {
            return Result(Outcome.RESET, ms(t0), 0)
        } catch (e: Exception) {
            return Result(Outcome.ERROR, ms(t0), 0)
        } finally {
            runCatching { s.close() }
            runCatching { tuner?.release(s) }
        }
    }

    /** A named way of sending the greeting. */
    class Technique(val id: String, val title: String, val build: (hello: ByteArray, sniAt: Int, sniLen: Int) -> List<Piece>, val options: Options = Options())

    private fun cut(h: ByteArray, vararg at: Int): List<ByteArray> {
        val out = ArrayList<ByteArray>()
        var from = 0
        for (a in at.filter { it in 1 until h.size }.sorted().distinct()) { out += h.copyOfRange(from, a); from = a }
        out += h.copyOfRange(from, h.size)
        return out
    }

    /**
     * The elementary techniques a rootless app has: each is one idea, so a pass or a fail says
     * something definite about the equipment. (Fake packets need byedpi's own machinery and are
     * tested through it.)
     */
    val TECHNIQUES: List<Technique> = listOf(
        Technique("plain", "как есть, одним куском", { h, _, _ -> listOf(Piece(h)) }),
        Technique("split-sni", "разрез посреди имени", { h, s, n -> cut(h, s + n / 2).map { Piece(it) } }),
        Technique("split-1", "разрез после первого байта", { h, _, _ -> cut(h, 1).map { Piece(it) } }),
        Technique("split-many", "пять кусков, имя в четырёх", { h, s, n -> cut(h, 1, s + 1, s + n / 2, s + n - 1).map { Piece(it) } }),
        Technique("tlsrec-sni", "две записи TLS, граница посреди имени", { h, s, n -> listOf(Piece(twoRecords(h, s + n / 2))) }),
        Technique("tlsrec-split", "две записи TLS двумя пакетами", { h, s, n ->
            val two = twoRecords(h, s + n / 2)
            cut(two, s + n / 2).map { Piece(it) }
        }),
        Technique("oob-sni", "срочный байт посреди имени", { h, s, n ->
            val p = cut(h, s + n / 2)
            listOf(Piece(p[0], urgentAfter = true), Piece(p[1]))
        }),
        Technique("disorder-sni", "обратный порядок: вторая половина имени приходит первой", { h, s, n ->
            val p = cut(h, s + n / 2)
            listOf(Piece(p[0], ttl = 1), Piece(p[1]))
        }),
        Technique("disorder-1", "обратный порядок, разрез после первого байта", { h, _, _ ->
            val p = cut(h, 1)
            listOf(Piece(p[0], ttl = 1), Piece(p[1]))
        }),
        Technique("tlsrec-disorder", "две записи TLS в обратном порядке", { h, s, n ->
            val two = twoRecords(h, s + n / 2)
            val p = cut(two, s + n / 2)
            listOf(Piece(p[0], ttl = 1), Piece(p[1]))
        }),
        Technique("big", "длинное приветствие (2 КБ, не помещается в пакет)", { h, _, _ -> listOf(Piece(h)) }),
        Technique("mss", "мелкие пакеты в обе стороны (MSS 88)", { h, _, _ -> listOf(Piece(h)) }, Options(mss = 88)),
        Technique("small-window", "маленькое окно приёма: сервер отвечает по кусочку", { h, _, _ -> listOf(Piece(h)) }, Options(receiveBuffer = 256)),
    )

    /** Runs [t] against [host] at [ip]. */
    fun probe(ip: InetAddress, host: String, t: Technique, tuner: Tuner?): Result {
        val hello = clientHello(host, if (t.id == "big") 2000 else 0)
        val at = sniOffset(hello, host)
        if (at < 0) return Result(Outcome.ERROR, 0, 0)
        return run(ip, 443, t.build(hello, at, host.length), t.options, tuner)
    }
}
