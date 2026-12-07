package io.github.evgeniy04.zapretdroid.core.tg

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec

/** AES-256-CTR keystream implemented over AES/ECB so it behaves identically on every JCE provider. */
class AesCtr(key: ByteArray, iv: ByteArray) {
    private val cipher: Cipher = Cipher.getInstance("AES/ECB/NoPadding").apply {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"))
    }
    private val counter = iv.copyOf(16)
    private val block = ByteArray(16)
    private var used = 16
    private val ctrBatch = ByteArray(16 * 64)
    private val ksBatch = ByteArray(16 * 64)

    init { require(key.size == 32 && iv.size == 16) }

    private fun incCounter() {
        for (i in 15 downTo 0) {
            counter[i] = (counter[i] + 1).toByte()
            if (counter[i].toInt() != 0) break
        }
    }

    /** XORs data in place with the keystream. */
    fun apply(data: ByteArray, off: Int = 0, len: Int = data.size - off) {
        var p = off
        val end = off + len
        // drain partial block
        while (p < end && used < 16) {
            data[p] = (data[p].toInt() xor block[used].toInt()).toByte()
            p++; used++
        }
        // full blocks in batches
        while (end - p >= 16) {
            val nBlocks = minOf((end - p) / 16, 64)
            for (b in 0 until nBlocks) {
                System.arraycopy(counter, 0, ctrBatch, b * 16, 16)
                incCounter()
            }
            cipher.update(ctrBatch, 0, nBlocks * 16, ksBatch, 0)
            val n = nBlocks * 16
            for (i in 0 until n) data[p + i] = (data[p + i].toInt() xor ksBatch[i].toInt()).toByte()
            p += n
        }
        if (p < end) {
            cipher.update(counter, 0, 16, block, 0)
            incCounter()
            used = 0
            while (p < end) {
                data[p] = (data[p].toInt() xor block[used].toInt()).toByte()
                p++; used++
            }
        }
    }

    fun process(data: ByteArray): ByteArray = data.copyOf().also { apply(it) }

    fun skip(n: Int) { apply(ByteArray(n)) }
}

/** Identity "cipher" for plain (non-obfuscated) MTProto transports. */
interface StreamXor { fun apply(data: ByteArray, off: Int = 0, len: Int = data.size - off) }

private class CtrXor(private val c: AesCtr) : StreamXor {
    override fun apply(data: ByteArray, off: Int, len: Int) = c.apply(data, off, len)
}

private object NoXor : StreamXor {
    override fun apply(data: ByteArray, off: Int, len: Int) {}
}

/**
 * MTProto obfuscated2 transport helpers. Ported from Flowseal/tg-ws-proxy (MIT).
 */
object Obfs {
    const val HANDSHAKE_LEN = 64
    const val SKIP_LEN = 8
    const val PREKEY_LEN = 32
    const val IV_LEN = 16
    const val PROTO_TAG_POS = 56
    const val DC_IDX_POS = 60

    const val PROTO_ABRIDGED = 0xEFEFEFEF.toInt()
    const val PROTO_INTERMEDIATE = 0xEEEEEEEE.toInt()
    const val PROTO_PADDED_INTERMEDIATE = 0xDDDDDDDD.toInt()

    private val rnd = SecureRandom()

    fun tagToInt(b: ByteArray, off: Int): Int =
        ((b[off].toInt() and 0xFF) shl 24) or ((b[off + 1].toInt() and 0xFF) shl 16) or
            ((b[off + 2].toInt() and 0xFF) shl 8) or (b[off + 3].toInt() and 0xFF)

    fun isValidTag(t: Int) = t == PROTO_ABRIDGED || t == PROTO_INTERMEDIATE || t == PROTO_PADDED_INTERMEDIATE

    private fun sha256(vararg parts: ByteArray): ByteArray {
        val md = MessageDigest.getInstance("SHA-256")
        parts.forEach { md.update(it) }
        return md.digest()
    }

    class ClientHandshake(
        /** Signed DC index as written by the client (negative = media). 0 if absent. */
        val dcIdx: Int,
        val protoTag: Int,
        /** decrypts bytes coming from the client (already advanced past the 64-byte init) */
        val clientDec: StreamXor,
        /** encrypts bytes going to the client */
        val clientEnc: StreamXor,
    )

    /**
     * Parses a 64-byte obfuscated2 init. When [secret] is null the init is treated as a
     * direct (no proxy secret) connection, as a Telegram client sends to a DC.
     */
    fun parseClientInit(init: ByteArray, secret: ByteArray?): ClientHandshake? {
        require(init.size == HANDSHAKE_LEN)
        val prekeyIv = init.copyOfRange(SKIP_LEN, SKIP_LEN + PREKEY_LEN + IV_LEN)
        val decKey = if (secret != null) sha256(prekeyIv.copyOfRange(0, PREKEY_LEN), secret) else prekeyIv.copyOfRange(0, PREKEY_LEN)
        val decIv = prekeyIv.copyOfRange(PREKEY_LEN, PREKEY_LEN + IV_LEN)
        val dec = AesCtr(decKey, decIv)
        val plain = dec.process(init) // advances dec past the init
        val tag = tagToInt(plain, PROTO_TAG_POS)
        if (!isValidTag(tag)) return null
        val dcIdx = ((plain[DC_IDX_POS].toInt() and 0xFF) or (plain[DC_IDX_POS + 1].toInt() shl 8)).toShort().toInt()

        val rev = prekeyIv.reversedArray()
        val encKey = if (secret != null) sha256(rev.copyOfRange(0, PREKEY_LEN), secret) else rev.copyOfRange(0, PREKEY_LEN)
        val encIv = rev.copyOfRange(PREKEY_LEN, PREKEY_LEN + IV_LEN)
        return ClientHandshake(dcIdx, tag, CtrXor(dec), CtrXor(AesCtr(encKey, encIv)))
    }

    /** Handshake for a plain (non-obfuscated) transport, e.g. a 0xEF abridged start. */
    fun plainHandshake(tag: Int) = ClientHandshake(0, tag, NoXor, NoXor)

    private val RESERVED_STARTS = listOf(
        0x48454144, 0x504F5354, 0x47455420, 0xEEEEEEEE.toInt(), 0xDDDDDDDD.toInt(), 0x16030102, 0x4F505449
    )

    class Relay(val init: ByteArray, val tgEnc: StreamXor, val tgDec: StreamXor)

    /** Builds a fresh obfuscated2 init towards Telegram carrying [protoTag] and [dcIdx]. */
    fun generateRelayInit(protoTag: Int, dcIdx: Int): Relay {
        val r = ByteArray(HANDSHAKE_LEN)
        while (true) {
            rnd.nextBytes(r)
            if ((r[0].toInt() and 0xFF) == 0xEF) continue
            if (tagToInt(r, 0) in RESERVED_STARTS) continue
            if (r[4].toInt() == 0 && r[5].toInt() == 0 && r[6].toInt() == 0 && r[7].toInt() == 0) continue
            break
        }
        val encKey = r.copyOfRange(SKIP_LEN, SKIP_LEN + PREKEY_LEN)
        val encIv = r.copyOfRange(SKIP_LEN + PREKEY_LEN, SKIP_LEN + PREKEY_LEN + IV_LEN)
        val ks = AesCtr(encKey, encIv).process(ByteArray(HANDSHAKE_LEN)) // keystream for first 64 bytes
        val tail = byteArrayOf(
            (protoTag ushr 24).toByte(), (protoTag ushr 16).toByte(), (protoTag ushr 8).toByte(), protoTag.toByte(),
            (dcIdx and 0xFF).toByte(), ((dcIdx shr 8) and 0xFF).toByte(), r[62], r[63]
        )
        val out = r.copyOf()
        for (i in 0 until 8) out[56 + i] = (tail[i].toInt() xor ks[56 + i].toInt()).toByte()

        val tgEnc = AesCtr(encKey, encIv).also { it.skip(HANDSHAKE_LEN) }
        val rev = r.copyOfRange(SKIP_LEN, SKIP_LEN + PREKEY_LEN + IV_LEN).reversedArray()
        val tgDec = AesCtr(rev.copyOfRange(0, 32), rev.copyOfRange(32, 48))
        return Relay(out, CtrXor(tgEnc), CtrXor(tgDec))
    }
}
