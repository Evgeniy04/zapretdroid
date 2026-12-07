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
    val connectionsWs = AtomicLong()
    val connectionsFallback = AtomicLong()
    val connectionsPassthrough = AtomicLong()
    val bytesUp = AtomicLong()
    val bytesDown = AtomicLong()

    // Safety net: if bridged sessions to a DC keep dying without a single byte from
    // Telegram, stop bridging that DC for a while and let the client talk to it directly.
    private val deadSessions = java.util.concurrent.ConcurrentHashMap<Int, Int>()
    private val bypassUntil = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    private fun bypassed(dc: Int) = (bypassUntil[dc] ?: 0L) > System.currentTimeMillis()

    private fun sessionResult(dc: Int, gotData: Boolean) {
        if (gotData) { deadSessions.remove(dc); return }
        val n = (deadSessions[dc] ?: 0) + 1
        deadSessions[dc] = n
        if (n >= DEAD_LIMIT) {
            deadSessions.remove(dc)
            bypassUntil[dc] = System.currentTimeMillis() + BYPASS_MS
            Log.w(TAG, "DC$dc: мост не отвечает, 10 минут прямое соединение")
        }
    }

    fun updateConfig(c: TgConfig) {
        config = c
        pool.config = c
        pool.reset()
        pool.warmup()
    }

    fun handleTransparent(client: Socket, dstIp: ByteArray, dstPort: Int) {
        connectionsTotal.incrementAndGet()
        val cin = client.getInputStream()
        val cout = client.getOutputStream()
        try {
            client.soTimeout = 15_000
            val first = ByteArray(1)
            cin.readFully(first)

            // Plain abridged transport (0xEF), no obfuscation.
            if ((first[0].toInt() and 0xFF) == 0xEF) {
                val dc = TelegramNet.dcForAddress(dstIp)
                    ?: return passthrough(client, cin, cout, dstIp, dstPort, first)
                val hs = Obfs.plainHandshake(Obfs.PROTO_ABRIDGED)
                return bridge(client, cin, cout, hs, dc, false, false, dstIp, dstPort, ByteArray(0), first)
            }
            val init = ByteArray(Obfs.HANDSHAKE_LEN)
            init[0] = first[0]
            cin.readFully(init, 1, init.size - 1)

            val tag0 = Obfs.tagToInt(init, 0)
            if (tag0 == Obfs.PROTO_INTERMEDIATE || tag0 == Obfs.PROTO_PADDED_INTERMEDIATE) {
                val dc = TelegramNet.dcForAddress(dstIp)
                    ?: return passthrough(client, cin, cout, dstIp, dstPort, init)
                val hs = Obfs.plainHandshake(tag0)
                return bridge(client, cin, cout, hs, dc, false, false, dstIp, dstPort, init.copyOfRange(4, 64), init)
            }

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
        var ws = pool.get(dc, media, test)
            ?: if (config.dcRedirects.containsKey(dc)) pool.connectNow(dc, media, test) else null
        var via = "ws"
        if (ws == null && config.cfProxyEnabled && !test) {
            ws = CfProxy.connect(dc, config.cfNoTls)
            via = "cf"
        }
        if (ws == null) {
            connectionsFallback.incrementAndGet()
            if (rawForPassthrough != null) {
                Log.d(TAG, "$tag: no WS route, direct TCP")
                return passthrough(client, cin, cout, dstIp, dstPort, rawForPassthrough)
            }
            val s = Net.connect(InetSocketAddress(InetAddress.getByAddress(dstIp), dstPort), 10_000)
            return tcpReencrypt(client, cin, cout, s, hs, relay, plainPending)
        }
        if (via == "ws") connectionsWs.incrementAndGet() else connectionsFallback.incrementAndGet()
        Log.d(TAG, "$tag via $via")
        client.soTimeout = 0
        val splitter = MsgSplitter(hs.protoTag)
        val wsConn = ws
        val gotData = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            wsConn.send(relay.init)
            if (plainPending.isNotEmpty()) {
                val enc = plainPending.copyOf().also { relay.tgEnc.apply(it) }
                val parts = splitter.split(enc, plainPending)
                if (parts.isNotEmpty()) wsConn.sendBatch(parts)
            }
            val down = Thread({
                try {
                    while (true) {
                        val data = wsConn.recv() ?: break
                        gotData.set(true)
                        bytesDown.addAndGet(data.size.toLong())
                        relay.tgDec.apply(data)
                        hs.clientEnc.apply(data)
                        cout.write(data); cout.flush()
                    }
                } catch (_: Exception) {
                } finally {
                    closeQuietly(client)
                    wsConn.close()
                }
            }, "tg-down-$tag").apply { isDaemon = true; start() }

            val buf = ByteArray(64 * 1024)
            try {
                while (true) {
                    val n = cin.read(buf)
                    if (n < 0) break
                    bytesUp.addAndGet(n.toLong())
                    val plain = buf.copyOf(n)
                    hs.clientDec.apply(plain)
                    val enc = plain.copyOf()
                    relay.tgEnc.apply(enc)
                    val parts = splitter.split(enc, plain)
                    if (parts.size == 1) wsConn.send(parts[0]) else if (parts.isNotEmpty()) wsConn.sendBatch(parts)
                }
                val tail = splitter.flush()
                if (tail.isNotEmpty()) wsConn.sendBatch(tail)
            } catch (_: Exception) {
            } finally {
                wsConn.close()
                closeQuietly(client)
                down.join(2_000)
            }
        } finally {
            wsConn.close()
            sessionResult(dc, gotData.get())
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
                } catch (_: Exception) {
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
                pump(remote.getInputStream(), cout) { bytesDown.addAndGet(it.toLong()) }
                closeQuietly(client, remote)
            }, "tg-pass-down").apply { isDaemon = true; start() }
            pump(cin, rout) { bytesUp.addAndGet(it.toLong()) }
            closeQuietly(client, remote)
            down.join(2_000)
        } finally {
            closeQuietly(remote, client)
        }
    }

    fun shutdown() = pool.shutdown()

    companion object {
        private const val TAG = "TgBridge"
        private const val DEAD_LIMIT = 4
        private const val BYPASS_MS = 10 * 60_000L
    }
}
