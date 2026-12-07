package io.github.evgeniy04.zapretdroid.core

import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiConfig
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiOptions
import io.github.evgeniy04.zapretdroid.core.dpi.HostLists
import io.github.evgeniy04.zapretdroid.core.dpi.Strategies
import io.github.evgeniy04.zapretdroid.core.net.Cidr
import io.github.evgeniy04.zapretdroid.core.net.DohServer
import io.github.evgeniy04.zapretdroid.core.tg.AesCtr
import io.github.evgeniy04.zapretdroid.core.tg.CfProxy
import io.github.evgeniy04.zapretdroid.core.tg.MsgSplitter
import io.github.evgeniy04.zapretdroid.core.tg.MtProtoProxyServer
import io.github.evgeniy04.zapretdroid.core.tg.Obfs
import io.github.evgeniy04.zapretdroid.core.tg.TelegramNet
import java.security.MessageDigest
import java.util.Random
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CoreTest {
    @Test fun aesCtrMatchesJce() {
        val r = Random(1)
        val key = ByteArray(32).also { r.nextBytes(it) }
        val iv = ByteArray(16).also { r.nextBytes(it) }
        iv[15] = 0xFE.toByte(); iv[14] = 0xFF.toByte() // force counter carry
        val data = ByteArray(5000).also { r.nextBytes(it) }
        val jce = Cipher.getInstance("AES/CTR/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), IvParameterSpec(iv))
        }.doFinal(data)
        val mine = AesCtr(key, iv)
        val out = data.copyOf()
        // uneven chunking
        var p = 0
        for (n in listOf(1, 3, 16, 17, 100, 1024, 15)) { mine.apply(out, p, n); p += n }
        mine.apply(out, p, out.size - p)
        assertContentEquals(jce, out)
    }

    @Test fun directInitRoundTrip() {
        // A relay init is exactly what a Telegram client sends to a DC directly.
        val client = Obfs.generateRelayInit(Obfs.PROTO_INTERMEDIATE, -4)
        val hs = assertNotNull(Obfs.parseClientInit(client.init, null))
        assertEquals(-4, hs.dcIdx)
        assertEquals(Obfs.PROTO_INTERMEDIATE, hs.protoTag)
        val msg = "hello telegram".toByteArray()
        val wire = msg.copyOf().also { client.tgEnc.apply(it) }
        hs.clientDec.apply(wire)
        assertContentEquals(msg, wire)
        val back = msg.copyOf().also { hs.clientEnc.apply(it) }
        client.tgDec.apply(back)
        assertContentEquals(msg, back)
    }

    @Test fun secretInitParses() {
        val secret = ByteArray(16) { it.toByte() }
        val r = Random(7)
        val init = ByteArray(64).also { r.nextBytes(it) }
        val key = MessageDigest.getInstance("SHA-256").run { update(init, 8, 32); update(secret); digest() }
        val iv = init.copyOfRange(40, 56)
        val ks = AesCtr(key, iv).process(ByteArray(64))
        val tail = byteArrayOf(0xDD.toByte(), 0xDD.toByte(), 0xDD.toByte(), 0xDD.toByte(), 2, 0, 0, 0)
        for (i in 0 until 8) init[56 + i] = (tail[i].toInt() xor ks[56 + i].toInt()).toByte()
        val hs = assertNotNull(Obfs.parseClientInit(init, secret))
        assertEquals(2, hs.dcIdx)
        assertEquals(Obfs.PROTO_PADDED_INTERMEDIATE, hs.protoTag)
        assertNull(Obfs.parseClientInit(init, ByteArray(16)))
    }

    @Test fun splitterIntermediate() {
        val s = MsgSplitter(Obfs.PROTO_INTERMEDIATE)
        val p1 = byteArrayOf(8, 0, 0, 0) + ByteArray(8) { 1 }
        val p2 = byteArrayOf(4, 0, 0, 0) + ByteArray(4) { 2 }
        val all = p1 + p2
        val parts1 = s.split(all.copyOfRange(0, 5), all.copyOfRange(0, 5))
        assertEquals(0, parts1.size)
        val parts2 = s.split(all.copyOfRange(5, all.size), all.copyOfRange(5, all.size))
        assertEquals(2, parts2.size)
        assertContentEquals(p1, parts2[0]); assertContentEquals(p2, parts2[1])
    }

    @Test fun cfDecodeMatchesUpstream() {
        assertEquals("pclead.co.uk", CfProxy.decode("virkgj.com"))
        assertEquals("nothingthere.co.uk", CfProxy.decode("zaftuzsftqdq.com"))
        assertEquals(20, CfProxy.DEFAULT_DOMAINS.size)
    }

    @Test fun telegramRanges() {
        assertTrue(TelegramNet.isTelegram(Cidr.parseLiteral("149.154.167.51")!!))
        assertTrue(TelegramNet.isTelegram(Cidr.parseLiteral("2001:b28:f23d:f001::a")!!))
        assertTrue(!TelegramNet.isTelegram(Cidr.parseLiteral("8.8.8.8")!!))
        assertEquals(2, TelegramNet.dcForAddress(Cidr.parseLiteral("2001:b28:f23d:f002::a")!!))
        assertEquals(4, TelegramNet.dcForAddress(Cidr.parseLiteral("149.154.167.91")!!))
        assertNull(TelegramNet.dcForAddress(Cidr.parseLiteral("149.154.167.200")!!))
    }

    @Test fun hostLists() {
        assertEquals("dns.google", HostLists.normalize("^dns.google"))
        assertEquals("discord.com", HostLists.normalize("https://Discord.com/path # c"))
        assertNull(HostLists.normalize("# comment"))
        assertTrue(!HostLists.looksValid("<html>blocked</html>"))
    }

    @Test fun byedpiArgs() {
        val args = ByedpiConfig.build(
            ByedpiOptions(1080, "/h.txt", "/x.txt", Strategies.defaultChain.map { Strategies.byId(it)!! }, 1443, "/tg.txt")
        )
        assertTrue(args.containsAll(listOf("--connect-to", "socks5://127.0.0.1:1443")))
        assertEquals(listOf("a", "b c", "d"), ByedpiConfig.splitArgs("a 'b c'  d"))
    }

    @Test fun byedpiArgsLayout() {
        val args = ByedpiConfig.build(
            ByedpiOptions(
                1080, "/h.txt", "/x.txt", Strategies.defaultChain.map { Strategies.byId(it)!! }, 1443, "/tg.txt",
                ipv4Only = true, virtualDns = "198.18.0.53",
            )
        )
        // global IPv6 switch, not the per-group --conn-ip
        assertTrue("--no-ipv6" in args && "--conn-ip" !in args)
        // the timeout is lifted once the server answered
        assertEquals("5:1", args[args.indexOf("--tcp-timeout") + 1])
        // first group refuses TCP to the virtual DNS address, before any --auto
        val firstAuto = args.indexOf("--auto")
        val rst = args.indexOf("--rst")
        assertTrue(rst in 0 until firstAuto)
        assertEquals(":198.18.0.53", args[args.indexOf("--ipset") + 1])
        // one cache TTL per TCP strategy group
        assertEquals(Strategies.defaultChain.size, args.count { it == "--cache-ttl" })
        assertTrue(args.indexOf("--cache-ttl") > firstAuto)
        // without DoH there is no rst group
        assertTrue("--rst" !in ByedpiConfig.build(ByedpiOptions(1080, "/h.txt", null, emptyList())))
    }

    @Test fun customArgsSanitizer() {
        fun san(s: String) = ByedpiConfig.sanitizeCustomArgs(ByedpiConfig.splitArgs(s))
        val ok = san("--disorder 1 --tlsrec=1+s -o2 -S --fake-data ':abc' -f -1 --ttl 8")
        assertTrue(ok.rejected.isEmpty())
        assertEquals(
            listOf("--disorder", "1", "--tlsrec", "1+s", "--oob", "2", "--md5sig", "--fake-data", ":abc", "--fake", "-1", "--ttl", "8"),
            ok.kept,
        )
        val bad = san("--ip 0.0.0.0 -p 1080 --connect-to socks5://1.2.3.4:1 --cache-file /x -y/x --fake-data /etc/hosts " +
            "--hosts /h -E -i0.0.0.0 --connect socks5://1.2.3.4:1 stray --split 1")
        assertEquals(listOf("--split", "1"), bad.kept)
        assertTrue(bad.rejected.containsAll(listOf("--ip", "-p", "--connect-to", "--cache-file", "-y", "--fake-data", "--hosts", "-E", "-i", "--connect")))
        // a value is never mistaken for an option
        assertEquals(listOf("--split", "--ip"), san("--split --ip").kept)
    }

    @Test fun mtprotoSecretParsing() {
        val plain = "dd" + "0123456789abcdef0123456789abcd"  // 32 hex digits that start with "dd"
        assertEquals(32, plain.length)
        val a = MtProtoProxyServer.parseSecret(plain)
        assertNotNull(a)
        assertEquals(0xdd.toByte(), a[0])
        val b = MtProtoProxyServer.parseSecret("dd$plain")
        assertContentEquals(a, b)
        assertNull(MtProtoProxyServer.parseSecret("dd1234"))
        assertNull(MtProtoProxyServer.parseSecret("zz" + plain.substring(2)))
    }

    @Test fun dnsCodec() {
        val q = DohServer.buildQuery("kws2.example.co.uk")
        assertNotNull(q)
        assertEquals(12 + 1 + 4 + 1 + 7 + 1 + 2 + 1 + 2 + 1 + 4, q.size)
        assertNull(DohServer.buildQuery("bad host"))
        assertNull(DohServer.buildQuery("a..b"))
        // response: header, question copied, one CNAME, two A records (names compressed)
        val out = java.io.ByteArrayOutputStream()
        out.write(q, 0, 2); out.write(byteArrayOf(0x81.toByte(), 0x80.toByte(), 0, 1, 0, 3, 0, 0, 0, 0))
        out.write(q, 12, q.size - 12)
        fun rr(type: Int, data: ByteArray) {
            out.write(byteArrayOf(0xC0.toByte(), 12, 0, type.toByte(), 0, 1, 0, 0, 0, 60, 0, data.size.toByte()))
            out.write(data)
        }
        rr(5, byteArrayOf(1, 'x'.code.toByte(), 0xC0.toByte(), 12))
        rr(1, byteArrayOf(104, 16, 1, 2))
        rr(1, byteArrayOf(104, 16, 3, 4))
        val addrs = DohServer.parseA(out.toByteArray())
        assertEquals(listOf("104.16.1.2", "104.16.3.4"), addrs.map { it.hostAddress })
        // garbage and truncated input never throw
        assertTrue(DohServer.parseA(ByteArray(5)).isEmpty())
        assertEquals(1, DohServer.parseA(out.toByteArray().copyOf(out.size() - 3)).size)
        val nx = out.toByteArray().also { it[3] = 0x83.toByte() }
        assertTrue(DohServer.parseA(nx).isEmpty())
    }

    @Test fun splitterRefusesHugeDeclaredLength() {
        val sp = MsgSplitter(Obfs.PROTO_INTERMEDIATE)
        val hdr = byteArrayOf(0, 0, 0, 0x7F) // ~2 GB declared
        val parts = sp.split(hdr, hdr)
        assertEquals(1, parts.size) // passed through, nothing buffered
        assertEquals(1, sp.split(ByteArray(10), ByteArray(10)).size)
    }
}
