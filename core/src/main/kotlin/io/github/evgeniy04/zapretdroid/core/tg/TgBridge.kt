package io.github.evgeniy04.zapretdroid.core.tg

import io.github.evgeniy04.zapretdroid.core.Log
import io.github.evgeniy04.zapretdroid.core.net.Cidr
import io.github.evgeniy04.zapretdroid.core.net.Net
import io.github.evgeniy04.zapretdroid.core.net.closeQuietly
import io.github.evgeniy04.zapretdroid.core.net.pump
import io.github.evgeniy04.zapretdroid.core.net.readFully
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.atomic.AtomicLong

/**
 * Telegram -> WebSocket bridge. Port of the core of Flowseal/tg-ws-proxy.
 *
 * Two entry points:
 *  - [handleTransparent]: a Telegram client connected (through our VPN) straight to a DC
 *    address; we see its obfuscated2 stream with no proxy secret.
 *  - [handleProxy]: classic local MTProto proxy with a dd-secret (tg://proxy link).
 *
 * MTProto payload stays end-to-end encrypted between the Telegram app and Telegram
 * servers; this code only strips/applies the transport obfuscation layer and never
 * inspects, stores or logs message contents.
 */
class TgBridge(@Volatile var config: TgConfig) {
    val pool = WsPool(config)

    val connectionsTotal = AtomicLong()
    /** Connections to the local proxy that knew its secret: a Telegram that was pointed at it. */
    val proxyClients = AtomicLong()
    val connectionsWs = AtomicLong()
    val connectionsFallback = AtomicLong()
    val connectionsPassthrough = AtomicLong()
    val bytesUp = AtomicLong()
    val bytesDown = AtomicLong()
    /** Route of the last session that carried data from Telegram: "ws", "cf" (TLS) or "cf80". */
    @Volatile var lastRoute: String? = null; private set
    @Volatile var lastOkAt = 0L; private set
    @Volatile var lastDeadAt = 0L; private set

    /**
     * Looks for a route that really carries data to Telegram right now (for the status screen
     * and self-repair) and makes it the one sessions use: "ws", "cf", "cf80", or null when
     * neither the direct WebSocket nor a fallback gets an answer from Telegram.
     */
    fun probeRoute(dc: Int = 2): String? {
        val cfg = config
        if (cfg.dcRedirects.containsKey(dc) && !pool.routeDown(dc, media = false, test = false)) {
            val gen = pool.generation()
            val started = pool.clock()
            val ws = pool.connectNow(dc, media = false, test = false)
            if (ws != null) {
                val alive = TgProbe.carriesData(ws, dc)
                ws.close()
                if (alive) { pool.reportAlive(dc, false, false, started, gen); return "ws" }
                pool.reportDead(dc, false, false, gen)
            }
        }
        if (!cfg.cfProxyEnabled) return null
        repeat(3) {
            val c = CfProxy.connect(dc, cfg.cfAllowPlain, cfg.cfNoTls) ?: return null
            val alive = TgProbe.carriesData(c.ws, dc)
            c.ws.close()
            if (alive) { CfProxy.reportAlive(dc, c.choice, c.epoch); return if (c.choice.tls) "cf" else "cf80" }
            CfProxy.reportDead(dc, c.choice, c.epoch)
        }
        return null
    }

    // ---- verdicts about a route ----
    // A session that got nothing back is only a suspicion: the connection may have gone stale
    // while it waited in the pool, the radio may have dropped out, the device may have slept.
    // So before a route is given up, Telegram is asked once more over a brand new connection of
    // the same kind, and only that answer counts.
    private val checker = java.util.concurrent.ThreadPoolExecutor(
        0, 4, 30, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.SynchronousQueue(),
        { r -> Thread(r, "tg-route-check").apply { isDaemon = true } },
    )
    private val checking = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** Route -> silent sessions in a row for which the check still got an answer. */
    private val doubts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    private fun routeKey(dc: Int, media: Boolean, test: Boolean, cf: CfProxy.Choice?) =
        if (cf != null) "cf/$dc/${cf.domain}/${cf.tls}" else "ws/$dc/$media/$test"

    private fun suspect(dc: Int, media: Boolean, test: Boolean, cf: CfProxy.Choice?, gen: Int, epoch: Int) {
        // a session of the previous network says nothing about this one
        if (if (cf != null) epoch != CfProxy.epoch() else gen != pool.generation()) return
        val key = routeKey(dc, media, test, cf)
        if (!checking.add(key)) return // one check per route at a time; its answer covers this session too
        try {
            checker.execute {
                try {
                    confirm(key, dc, media, test, cf, gen, epoch)
                } catch (_: Throwable) {
                } finally { checking.remove(key) }
            }
        } catch (e: java.util.concurrent.RejectedExecutionException) {
            checking.remove(key) // busy checking other routes, or shutting down
        }
    }

    private fun confirm(key: String, dc: Int, media: Boolean, test: Boolean, cf: CfProxy.Choice?, gen: Int, epoch: Int) {
        val dcIdx = (if (test) dc + 10000 else dc).let { if (media) -it else it }
        val started = pool.clock()
        // Not even a connection: nothing new is learnt about what the route does with data. (The
        // pool and the balancer keep their own account of failed connects.)
        val ws = (if (cf != null) CfProxy.open(dc, cf) else pool.connectNow(dc, media, test)) ?: return
        var alive = TgProbe.carriesData(ws, dcIdx)
        ws.close()
        if (alive) {
            // The route answers a fresh connection. Believe that - unless sessions keep coming
            // back empty all the same.
            val n = (doubts[key] ?: 0) + 1
            if (n >= DOUBT_LIMIT) { doubts.remove(key); alive = false } else doubts[key] = n
        }
        if (alive) {
            if (cf == null) pool.dropIdle(dc, media, test) // whatever was waiting there may be stale
            return
        }
        doubts.remove(key)
        val counted = if (cf != null) {
            if (epoch == CfProxy.epoch()) { CfProxy.reportDead(dc, cf, epoch); true } else false
        } else pool.reportDead(dc, media, test, gen)
        if (!counted) return
        lastDeadAt = System.currentTimeMillis()
        Log.i(TAG, "DC$dc: маршрут ${if (cf == null) "ws" else if (cf.tls) "cf" else "cf80"} не передаёт данные, пробую другой")
        val n = (deadSessions[dc] ?: 0) + 1
        deadSessions[dc] = n
        if (n >= DEAD_LIMIT) {
            deadSessions.remove(dc)
            bypassUntil[dc] = pool.clock() + BYPASS_MS
            Log.w(TAG, "DC$dc: мост не отвечает, 10 минут прямое соединение")
        }
    }

    /** Closes sessions in which the client has been talking to a silent upstream for too long. */
    private val watchdog = java.util.concurrent.ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "tg-watchdog").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true }

    // Safety net: if one route after another to a DC is found not to carry data, stop bridging
    // that DC for a while and let the client talk to it directly.
    private val deadSessions = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private val bypassUntil = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    private fun bypassed(dc: Int) = (bypassUntil[dc] ?: Long.MIN_VALUE) > pool.clock()

    fun updateConfig(c: TgConfig) {
        config = c
        pool.config = c
        pool.reset()
        deadSessions.clear(); bypassUntil.clear(); doubts.clear()
        pool.warmup()
    }

    fun handleTransparent(client: Socket, dstIp: ByteArray, dstPort: Int) {
        connectionsTotal.incrementAndGet()
        val cin = client.getInputStream()
        val cout = client.getOutputStream()
        try {
            client.soTimeout = FIRST_BYTES_TIMEOUT_MS
            val init = ByteArray(Obfs.HANDSHAKE_LEN)
            var got = 0
            // Read the first flight step by step: anything that is clearly not an obfuscated
            // MTProto init (or stalls before 64 bytes) is relayed untouched right away.
            var eof = false
            fun readUpTo(target: Int): Boolean {
                while (got < target) {
                    val n = try { cin.read(init, got, target - got) } catch (e: java.net.SocketTimeoutException) { 0 }
                    if (n < 0) eof = true
                    if (n <= 0) return false
                    got += n
                }
                return true
            }
            fun raw() = init.copyOf(got)

            if (!readUpTo(1)) {
                // Silent client: not MTProto (there the client always speaks first). Relay as is.
                return if (eof) Unit else passthrough(client, cin, cout, dstIp, dstPort, raw())
            }

            // Plain abridged transport (0xEF), no obfuscation.
            if ((init[0].toInt() and 0xFF) == 0xEF) {
                val dc = TelegramNet.dcForAddress(dstIp)
                    ?: return passthrough(client, cin, cout, dstIp, dstPort, raw())
                val hs = Obfs.plainHandshake(Obfs.PROTO_ABRIDGED)
                return bridge(client, cin, cout, hs, dc, false, false, dstIp, dstPort, ByteArray(0), raw())
            }
            if (!readUpTo(4)) return passthrough(client, cin, cout, dstIp, dstPort, raw())

            val tag0 = Obfs.tagToInt(init, 0)
            if (tag0 == Obfs.PROTO_INTERMEDIATE || tag0 == Obfs.PROTO_PADDED_INTERMEDIATE) {
                val dc = TelegramNet.dcForAddress(dstIp)
                    ?: return passthrough(client, cin, cout, dstIp, dstPort, raw())
                val hs = Obfs.plainHandshake(tag0)
                return bridge(client, cin, cout, hs, dc, false, false, dstIp, dstPort, ByteArray(0), raw())
            }
            // TLS and HTTP never start an obfuscated init (the protocol reserves these prefixes).
            if (looksLikeTlsOrHttp(init)) return passthrough(client, cin, cout, dstIp, dstPort, raw())
            if (!readUpTo(init.size)) return passthrough(client, cin, cout, dstIp, dstPort, raw())

            val hs = Obfs.parseClientInit(init, null)
                ?: return passthrough(client, cin, cout, dstIp, dstPort, init)
            var dcIdx = hs.dcIdx
            var test = false
            var dc = kotlin.math.abs(dcIdx)
            if (dc >= 10000) { test = true; dc -= 10000 }
            if (dc !in 1..5 && dc != 203) {
                // Handshake carries no usable DC id: only bridge if the address is known for sure.
                dc = TelegramNet.dcForAddress(dstIp) ?: return passthrough(client, cin, cout, dstIp, dstPort, init)
                dcIdx = dc
                test = false
            }
            bridge(client, cin, cout, hs, dc, dcIdx < 0, test, dstIp, dstPort, ByteArray(0), init)
        } catch (e: Exception) {
            Log.d(TAG, "transparent session ended: ${e.javaClass.simpleName}")
        } finally {
            closeQuietly(client)
        }
    }

    fun handleProxy(client: Socket, secret: ByteArray) {
        connectionsTotal.incrementAndGet()
        try {
            client.soTimeout = 15_000
            val cin = client.getInputStream()
            val cout = client.getOutputStream()
            val init = ByteArray(Obfs.HANDSHAKE_LEN)
            cin.readFully(init)
            val hs = Obfs.parseClientInit(init, secret)
            if (hs == null) {
                Log.w(TAG, "proxy: bad handshake (wrong secret?)")
                return
            }
            proxyClients.incrementAndGet()
            var dc = kotlin.math.abs(hs.dcIdx)
            var test = false
            if (dc >= 10000) { test = true; dc -= 10000 }
            if (dc !in 1..5 && dc != 203) return
            val fallbackIp = Cidr.parseLiteral(TelegramNet.DC_DEFAULT_IPS[dc] ?: return)!!
            bridge(client, cin, cout, hs, dc, hs.dcIdx < 0, test, fallbackIp, 443, ByteArray(0), null)
        } catch (e: Exception) {
            Log.d(TAG, "proxy session ended: ${e.javaClass.simpleName}")
        } finally {
            closeQuietly(client)
        }
    }

    /**
     * @param plainPending client bytes already read (decrypted) that follow the init.
     * @param rawForPassthrough original raw client bytes; non-null means a raw TCP
     *        passthrough to [dstIp]:[dstPort] is an acceptable last-resort fallback.
     */
    private fun bridge(
        client: Socket, cin: InputStream, cout: OutputStream,
        hs: Obfs.ClientHandshake, dc: Int, media: Boolean, test: Boolean,
        dstIp: ByteArray, dstPort: Int, plainPending: ByteArray, rawForPassthrough: ByteArray?,
    ) {
        val base = if (test) dc + 10000 else dc
        val relay = Obfs.generateRelayInit(hs.protoTag, if (media) -base else base)
        val tag = "DC$dc${if (media) "m" else ""}"

        if (rawForPassthrough != null && bypassed(dc)) {
            return passthrough(client, cin, cout, dstIp, dstPort, rawForPassthrough)
        }
        val startedAt = pool.clock()
        val gen = pool.generation()
        var ws = pool.get(dc, media, test)
        // If the direct WebSocket route has just been failing, do not make the client wait for
        // another attempt: use the fallback at once (the pool keeps retrying in the background).
        // The same when the direct route has not connected once on this network yet, while a
        // fallback is already known to carry data.
        if (ws == null && config.dcRedirects.containsKey(dc) && !pool.routeDown(dc, media, test) &&
            (test || !config.cfProxyEnabled || pool.proved(dc, media, test) || CfProxy.lastChoice(dc) == null)
        ) {
            ws = pool.connectNow(dc, media, test)
        }
        var via = "ws"
        var cfChoice: CfProxy.Choice? = null
        var cfEpoch = 0
        if (ws == null && config.cfProxyEnabled && !test) {
            val c = CfProxy.connect(dc, config.cfAllowPlain, config.cfNoTls)
            ws = c?.ws
            cfChoice = c?.choice
            cfEpoch = c?.epoch ?: 0
            via = if (c?.choice?.tls == false) "cf80" else "cf"
        }
        if (ws == null) {
            if (rawForPassthrough != null) {
                Log.d(TAG, "$tag: no WS route, direct TCP")
                return passthrough(client, cin, cout, dstIp, dstPort, rawForPassthrough)
            }
            connectionsFallback.incrementAndGet()
            val s = Net.connect(InetSocketAddress(InetAddress.getByAddress(dstIp), dstPort), 10_000)
            return tcpReencrypt(client, cin, cout, s, hs, relay, plainPending)
        }
        if (via == "ws") connectionsWs.incrementAndGet() else connectionsFallback.incrementAndGet()
        Log.d(TAG, "$tag via $via")
        client.soTimeout = 0
        val splitter = MsgSplitter(hs.protoTag)
        val wsConn = ws
        val route = routeKey(dc, media, test, cfChoice)
        val gotData = java.util.concurrent.atomic.AtomicBoolean(false)
        val clientDone = java.util.concurrent.atomic.AtomicBoolean(false)
        val over = java.util.concurrent.atomic.AtomicBoolean(false)
        val upstreamEndedFirst = java.util.concurrent.atomic.AtomicBoolean(false)
        // Monotonic times of the client's first and latest payload after the init, 0 = none yet.
        val firstSentAt = AtomicLong(0)
        val lastSentAt = AtomicLong(0)
        val sending = java.util.concurrent.atomic.AtomicBoolean(false)
        val stalled = java.util.concurrent.atomic.AtomicBoolean(false)
        val stallDue = AtomicLong(0)
        val stallCheck = java.util.concurrent.atomic.AtomicReference<java.util.concurrent.Future<*>?>(null)
        // The upgrade succeeded, but does anything come back? Telegram always answers what a
        // client sends first; a long silence after the client has finished saying it means the
        // route swallows data. The clock runs from the client's LATEST write, so a long first
        // message (an upload over a slow link) is not mistaken for silence.
        lateinit var stallTask: Runnable
        fun arm(delayMs: Long) {
            stallDue.set(pool.clock() + delayMs)
            stallCheck.set(try {
                watchdog.schedule(stallTask, delayMs, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: java.util.concurrent.RejectedExecutionException) { null })
        }
        stallTask = Runnable {
            try {
                if (!gotData.get() && !over.get()) {
                    val now = pool.clock()
                    val quiet = now - lastSentAt.get()
                    when {
                        // the timer itself ran late (the device slept): an answer may be waiting to be read
                        now - stallDue.get() > LATE_MS -> arm(STALL_MS)
                        now - firstSentAt.get() >= STALL_TOTAL_MS -> stalled.set(true)
                        sending.get() -> arm(STALL_MS)
                        quiet < STALL_MS -> arm(STALL_MS - quiet)
                        else -> stalled.set(true)
                    }
                    // abort(), not close(): this thread serves every session and must never wait
                    if (stalled.get()) { wsConn.abort(); closeQuietly(client) }
                }
            } catch (_: Throwable) {}
        }
        fun clientSent() {
            val now = pool.clock().coerceAtLeast(1)
            lastSentAt.set(now)
            if (firstSentAt.compareAndSet(0, now)) arm(STALL_MS)
        }
        try {
            wsConn.send(relay.init)
            if (plainPending.isNotEmpty()) {
                val enc = plainPending.copyOf().also { relay.tgEnc.apply(it) }
                val parts = splitter.split(enc, plainPending)
                if (parts.isNotEmpty()) wsConn.sendBatch(parts)
                clientSent()
            }
            val down = Thread({
                try {
                    while (true) {
                        val data = wsConn.recv() ?: break
                        if (gotData.compareAndSet(false, true)) {
                            // proof that this route works, as soon as it is there
                            doubts.remove(route)
                            deadSessions.remove(dc)
                            if (cfChoice != null) {
                                if (cfEpoch == CfProxy.epoch()) { lastRoute = via; lastOkAt = System.currentTimeMillis() }
                                CfProxy.reportAlive(dc, cfChoice, cfEpoch)
                            } else {
                                if (gen == pool.generation()) { lastRoute = via; lastOkAt = System.currentTimeMillis() }
                                pool.reportAlive(dc, media, test, startedAt, gen)
                            }
                        }
                        bytesDown.addAndGet(data.size.toLong())
                        relay.tgDec.apply(data)
                        hs.clientEnc.apply(data)
                        cout.write(data); cout.flush()
                    }
                } catch (_: Throwable) {
                } finally {
                    if (!clientDone.get()) upstreamEndedFirst.set(true)
                    closeQuietly(client)
                    wsConn.close()
                }
            }, "tg-down-$tag").apply { isDaemon = true; start() }

            val buf = ByteArray(64 * 1024)
            try {
                while (true) {
                    // A reset from the client is the client's doing, not a dead upstream. (If the
                    // upstream side closed the client socket, it has already recorded that.)
                    val n = try { cin.read(buf) } catch (e: Exception) { -1 }
                    if (n < 0) { clientDone.set(true); break }
                    bytesUp.addAndGet(n.toLong())
                    val plain = buf.copyOf(n)
                    hs.clientDec.apply(plain)
                    val enc = plain.copyOf()
                    relay.tgEnc.apply(enc)
                    val parts = splitter.split(enc, plain)
                    sending.set(true)
                    try {
                        if (parts.size == 1) wsConn.send(parts[0]) else if (parts.isNotEmpty()) wsConn.sendBatch(parts)
                    } finally { sending.set(false) }
                    clientSent()
                }
                clientDone.set(true)
                val tail = splitter.flush()
                if (tail.isNotEmpty()) wsConn.sendBatch(tail)
            } catch (_: Exception) {
            } finally {
                wsConn.close()
                closeQuietly(client)
                down.join(2_000)
            }
        } finally {
            over.set(true)
            wsConn.close()
            stallCheck.get()?.cancel(false)
            if (!gotData.get()) {
                val sentAt = lastSentAt.get()
                // The client talked and got nothing back for a while (it may have given up first).
                val blackHole = stalled.get() || (sentAt != 0L && pool.clock() - sentAt >= STALL_MIN_MS)
                // The upstream hung up without a word.
                val refused = upstreamEndedFirst.get() && !stalled.get()
                // Either way the route is only suspected: see [suspect].
                if (blackHole || refused) suspect(dc, media, test, cfChoice, gen, cfEpoch)
            }
        }
    }

    private fun tcpReencrypt(
        client: Socket, cin: InputStream, cout: OutputStream, remote: Socket,
        hs: Obfs.ClientHandshake, relay: Obfs.Relay, plainPending: ByteArray,
    ) {
        try {
            client.soTimeout = 0
            val rout = remote.getOutputStream()
            val rin = remote.getInputStream()
            rout.write(relay.init)
            if (plainPending.isNotEmpty()) rout.write(plainPending.copyOf().also { relay.tgEnc.apply(it) })
            rout.flush()
            val down = Thread({
                val buf = ByteArray(64 * 1024)
                try {
                    while (true) {
                        val n = rin.read(buf); if (n < 0) break
                        relay.tgDec.apply(buf, 0, n); hs.clientEnc.apply(buf, 0, n)
                        cout.write(buf, 0, n); cout.flush()
                        bytesDown.addAndGet(n.toLong())
                    }
                } catch (_: Throwable) {
                } finally { closeQuietly(client, remote) }
            }, "tg-tcp-down").apply { isDaemon = true; start() }
            val buf = ByteArray(64 * 1024)
            try {
                while (true) {
                    val n = cin.read(buf); if (n < 0) break
                    hs.clientDec.apply(buf, 0, n); relay.tgEnc.apply(buf, 0, n)
                    rout.write(buf, 0, n); rout.flush()
                    bytesUp.addAndGet(n.toLong())
                }
            } catch (_: Exception) {
            } finally { closeQuietly(client, remote); down.join(2_000) }
        } finally {
            closeQuietly(remote)
        }
    }

    /** Raw relay to the original destination (used for anything we cannot bridge safely). */
    fun passthrough(client: Socket, cin: InputStream, cout: OutputStream, dstIp: ByteArray, dstPort: Int, already: ByteArray) {
        connectionsPassthrough.incrementAndGet()
        val remote = try {
            Net.connect(InetSocketAddress(InetAddress.getByAddress(dstIp), dstPort), 10_000)
        } catch (e: Exception) {
            closeQuietly(client); return
        }
        try {
            client.soTimeout = 0
            val rout = remote.getOutputStream()
            if (already.isNotEmpty()) { rout.write(already); rout.flush() }
            val down = Thread({
                try {
                    pump(remote.getInputStream(), cout) { bytesDown.addAndGet(it.toLong()) }
                } catch (_: Throwable) {
                } finally { closeQuietly(client, remote) }
            }, "tg-pass-down").apply { isDaemon = true; start() }
            pump(cin, rout) { bytesUp.addAndGet(it.toLong()) }
            closeQuietly(client, remote)
            down.join(2_000)
        } finally {
            closeQuietly(remote, client)
        }
    }

    fun shutdown() {
        watchdog.shutdownNow()
        checker.shutdownNow()
        pool.shutdown()
    }

    companion object {
        private const val TAG = "TgBridge"
        private const val FIRST_BYTES_TIMEOUT_MS = 5_000

        private val RESERVED_STARTS = listOf("GET ", "POST", "HEAD", "PUT ", "OPTI", "DELE", "PATC", "CONN", "TRAC", "PRI ")
            .map { it.toByteArray(Charsets.US_ASCII) }

        /** First 4 bytes of a TLS record (handshake) or of an HTTP request line. */
        internal fun looksLikeTlsOrHttp(b: ByteArray): Boolean {
            if (b.size < 4) return false
            if (b[0].toInt() == 0x16 && b[1].toInt() == 0x03 && (b[2].toInt() and 0xFF) <= 0x04) return true
            return RESERVED_STARTS.any { r -> r[0] == b[0] && r[1] == b[1] && r[2] == b[2] && r[3] == b[3] }
        }
        private const val DEAD_LIMIT = 6
        /** No answer this long after the client's latest write: close the session and check the route. */
        private const val STALL_MS = 12_000L
        /** However long the client keeps writing, a session without a single answer ends after this. */
        private const val STALL_TOTAL_MS = 120_000L
        /** A timer that fires this late means the device was asleep in between. */
        private const val LATE_MS = 3_000L
        /** If the client gives up earlier, silence of at least this long still makes the route suspect. */
        private const val STALL_MIN_MS = 5_000L
        /** Silent sessions in a row after which a route is given up although the check still gets an answer. */
        private const val DOUBT_LIMIT = 3
        private const val BYPASS_MS = 10 * 60_000L
    }
}
