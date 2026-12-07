package io.github.evgeniy04.zapretdroid.core.tg

import java.io.ByteArrayOutputStream

/**
 * Splits the (re-encrypted) upstream byte stream into whole MTProto transport packets
 * so each one is sent as its own WebSocket frame. Port of tg-ws-proxy MsgSplitter.
 */
class MsgSplitter(private val proto: Int) {
    private var cipher = ByteArray(0)
    private var plain = ByteArray(0)
    private var disabled = false

    fun split(chunk: ByteArray, plainChunk: ByteArray): List<ByteArray> {
        if (chunk.isEmpty()) return emptyList()
        if (disabled) return listOf(chunk)
        cipher += chunk
        plain += plainChunk
        val parts = ArrayList<ByteArray>()
        var off = 0
        val len = cipher.size
        while (off < len) {
            val pl = nextLen(off, len - off) ?: break
            if (pl <= 0) {
                parts.add(cipher.copyOfRange(off, len))
                off = len
                disabled = true
                break
            }
            parts.add(cipher.copyOfRange(off, off + pl))
            off += pl
        }
        if (off > 0) {
            cipher = cipher.copyOfRange(off, cipher.size)
            plain = plain.copyOfRange(off, plain.size)
        }
        return parts
    }

    fun flush(): List<ByteArray> {
        if (cipher.isEmpty()) return emptyList()
        val t = cipher
        cipher = ByteArray(0); plain = ByteArray(0)
        return listOf(t)
    }

    private fun u8(i: Int) = plain[i].toInt() and 0xFF

    private fun nextLen(off: Int, avail: Int): Int? {
        if (avail <= 0) return null
        return when (proto) {
            Obfs.PROTO_ABRIDGED -> {
                val first = u8(off)
                val payload: Int
                val hdr: Int
                if (first == 0x7F || first == 0xFF) {
                    if (avail < 4) return null
                    payload = (u8(off + 1) or (u8(off + 2) shl 8) or (u8(off + 3) shl 16)) * 4
                    hdr = 4
                } else {
                    payload = (first and 0x7F) * 4
                    hdr = 1
                }
                if (payload <= 0 || payload > MAX_PACKET) return 0
                if (avail < hdr + payload) null else hdr + payload
            }
            Obfs.PROTO_INTERMEDIATE, Obfs.PROTO_PADDED_INTERMEDIATE -> {
                if (avail < 4) return null
                val payload = (u8(off) or (u8(off + 1) shl 8) or (u8(off + 2) shl 16) or (u8(off + 3) shl 24)) and 0x7FFFFFFF
                if (payload <= 0 || payload > MAX_PACKET) return 0
                if (avail < 4 + payload) null else 4 + payload
            }
            else -> 0
        }
    }

    private companion object {
        /** Larger declared lengths are not real MTProto packets: stop splitting instead of buffering. */
        const val MAX_PACKET = 16 * 1024 * 1024
    }
}
