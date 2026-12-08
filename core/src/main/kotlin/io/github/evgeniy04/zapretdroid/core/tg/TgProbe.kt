package io.github.evgeniy04.zapretdroid.core.tg

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.SecureRandom

/**
 * Finds out whether a WebSocket route really carries data to Telegram and back. An accepted
 * WebSocket proves nothing (filtering equipment often lets the upgrade through and then drops
 * the data), so the probe sends the very first message of the MTProto key exchange - the public,
 * unauthenticated `req_pq_multi` every Telegram client starts with - and waits for any reply.
 * Nothing about the user or the device is in that message: it is a constant plus a random nonce.
 */
object TgProbe {
    private val rnd = SecureRandom()
    private const val REQ_PQ_MULTI = 0xbe7e8ef1.toInt()

    /** The probe packet in the "intermediate" transport framing (before transport obfuscation). */
    internal fun packet(nowMs: Long = System.currentTimeMillis()): ByteArray {
        val b = ByteBuffer.allocate(4 + 40).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(40)                          // transport: payload length
        b.putLong(0)                          // auth_key_id = 0: not encrypted, no account involved
        b.putLong((nowMs / 1000) shl 32)      // message id: unix time in the upper half, divisible by 4
        b.putInt(20)                          // body length
        b.putInt(REQ_PQ_MULTI)
        b.put(ByteArray(16).also { rnd.nextBytes(it) })
        return b.array()
    }

    private val deadlines = java.util.concurrent.ScheduledThreadPoolExecutor(1) { r ->
        Thread(r, "tg-probe-deadline").apply { isDaemon = true }
    }.apply { removeOnCancelPolicy = true; setKeepAliveTime(30, java.util.concurrent.TimeUnit.SECONDS); allowCoreThreadTimeOut(true) }

    /**
     * Uses [ws] up: the caller closes it afterwards whatever the result. Never takes longer than
     * [timeoutMs], whatever the other side does (a peer that keeps sending pings would otherwise
     * keep a plain read time-out from ever firing).
     */
    fun carriesData(ws: RawWebSocket, dc: Int, timeoutMs: Int = 6_000): Boolean {
        val deadline = try {
            deadlines.schedule({ try { ws.abort() } catch (_: Throwable) {} }, timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        } catch (e: java.util.concurrent.RejectedExecutionException) { null }
        return try {
            val relay = Obfs.generateRelayInit(Obfs.PROTO_INTERMEDIATE, dc)
            val pkt = packet().also { relay.tgEnc.apply(it) }
            ws.setReadTimeout(timeoutMs)
            ws.send(relay.init)
            ws.send(pkt)
            ws.recv() != null
        } catch (e: Exception) { false } finally { deadline?.cancel(false) }
    }
}
