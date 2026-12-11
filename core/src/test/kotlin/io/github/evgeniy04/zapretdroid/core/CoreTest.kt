package io.github.evgeniy04.zapretdroid.core

import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiConfig
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiOptions
import io.github.evgeniy04.zapretdroid.core.dpi.ChainPicker
import io.github.evgeniy04.zapretdroid.core.dpi.HostLists
import io.github.evgeniy04.zapretdroid.core.dpi.PageLook
import io.github.evgeniy04.zapretdroid.core.dpi.Probe
import io.github.evgeniy04.zapretdroid.core.dpi.RawTls
import io.github.evgeniy04.zapretdroid.core.dpi.TestSites
import io.github.evgeniy04.zapretdroid.core.dpi.TesterRules
import io.github.evgeniy04.zapretdroid.core.dpi.SCOPE_ALL
import io.github.evgeniy04.zapretdroid.core.dpi.SCOPE_LIST
import io.github.evgeniy04.zapretdroid.core.dpi.SCOPE_SMART
import io.github.evgeniy04.zapretdroid.core.dpi.Strategies
import io.github.evgeniy04.zapretdroid.core.net.Cidr
import io.github.evgeniy04.zapretdroid.core.net.DohServer
import io.github.evgeniy04.zapretdroid.core.tg.AesCtr
import io.github.evgeniy04.zapretdroid.core.tg.CfProxy
import io.github.evgeniy04.zapretdroid.core.tg.MsgSplitter
import io.github.evgeniy04.zapretdroid.core.tg.MtProtoProxyServer
import io.github.evgeniy04.zapretdroid.core.tg.Obfs
import io.github.evgeniy04.zapretdroid.core.tg.TelegramNet
import io.github.evgeniy04.zapretdroid.core.tg.TgConfig
import io.github.evgeniy04.zapretdroid.core.tg.TgProbe
import io.github.evgeniy04.zapretdroid.core.tg.WsPool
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
        // the stall watch is off unless asked for, global (before the first group), and pointless without desync
        assertTrue("--tls-timeout" !in args)
        val chain = Strategies.defaultChain.map { Strategies.byId(it)!! }
        val watched = ByedpiConfig.build(ByedpiOptions(1080, "/h.txt", null, chain, tlsTimeout = ByedpiConfig.TLS_TIMEOUT))
        val at = watched.indexOf("--tls-timeout")
        assertTrue(at > 0 && watched[at + 1] == "5:1:65536" && at < watched.indexOf("--auto"))
        assertTrue("--tls-timeout" !in ByedpiConfig.build(ByedpiOptions(1080, "/h.txt", null, emptyList(), desync = false, tlsTimeout = ByedpiConfig.TLS_TIMEOUT)))
        // a check that wants to see byedpi act must outwait it: two periods in the middle of an answer
        assertTrue(ByedpiConfig.STALL_SEEN_MS >= 2 * ByedpiConfig.TLS_TIMEOUT_SEC * 1000 + 2000)
        // the watch belongs to the app: a user-entered strategy cannot change it
        val custom = ByedpiConfig.sanitizeCustomArgs(listOf("--split", "1", "--tls-timeout", "1:1:1"))
        assertEquals(listOf("--split", "1"), custom.kept)
        assertEquals(listOf("--tls-timeout", "1:1:1"), custom.rejected)
        assertEquals(listOf("--tls-timeout"), ByedpiConfig.sanitizeCustomArgs(listOf("--tls-timeout=1:1:1")).rejected)
        val short = ByedpiConfig.sanitizeCustomArgs(listOf("-W", "1"))
        assertTrue(short.kept.isEmpty() && "-W" in short.rejected)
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

    @Test fun byedpiWithoutSites() {
        // every group of sites is switched off: no desync of any kind, Telegram and DNS stay
        val args = ByedpiConfig.build(
            ByedpiOptions(
                1080, "/h.txt", "/x.txt", Strategies.defaultChain.map { Strategies.byId(it)!! }, 1443, "/tg.txt",
                customTcpArgs = listOf("--split", "1"), scope = "smart", virtualDns = "198.18.0.53", desync = false,
            )
        )
        assertTrue(args.containsAll(listOf("--connect-to", "socks5://127.0.0.1:1443", "--rst")))
        assertTrue("/h.txt" !in args && "--udp-fake" !in args && "--cache-ttl" !in args && "--split" !in args)
        // the exceptions stay harmless, and the last group is the plain one
        assertEquals("none", args[args.lastIndexOf("--auto") + 1])
    }

    @Test fun byedpiSmartScope() {
        val chain = Strategies.defaultChain.map { Strategies.byId(it)!! }
        fun build(scope: String) = ByedpiConfig.build(ByedpiOptions(1080, "/h.txt", null, chain, scope = scope))
        fun groups(args: List<String>): List<List<String>> {
            val out = ArrayList<MutableList<String>>(); out += ArrayList<String>()
            val it = args.iterator()
            while (it.hasNext()) {
                val a = it.next()
                if (a == "--auto") { out += arrayListOf("auto=" + it.next()) } else out.last() += a
            }
            return out
        }
        val list = groups(build(SCOPE_LIST)).filter { "--cache-ttl" in it }
        assertEquals(chain.size, list.size)
        assertTrue(list.all { "--hosts" in it })
        val all = groups(build(SCOPE_ALL)).filter { "--cache-ttl" in it }
        assertTrue(all.none { "--hosts" in it })

        val smart = groups(build(SCOPE_SMART))
        val tcp = smart.filter { "--cache-ttl" in it }
        assertEquals(chain.size * 2, tcp.size)
        // listed hosts: desync at once, then fallbacks on detection
        assertEquals("auto=none", tcp[0][0])
        assertTrue(tcp.take(chain.size).all { "--hosts" in it })
        assertTrue(tcp.drop(1).take(chain.size - 1).all { it[0] == "auto=torst,ssl_err" })
        // any other host: a plain unconditional group, directly followed by conditional strategies
        val plainIdx = smart.indexOfFirst { it == listOf("auto=none", "--proto", "tls,http") }
        assertTrue(plainIdx > 0)
        val after = smart.subList(plainIdx + 1, plainIdx + 1 + chain.size)
        assertTrue(after.all { it[0] == "auto=torst,ssl_err" && "--hosts" !in it && "--cache-ttl" in it })
        // and the default group closes the list
        assertEquals(listOf("auto=none"), smart.last())
        // what was learnt for a listed site is kept long, what was learnt on the fly only briefly
        fun ttl(g: List<String>) = g[g.indexOf("--cache-ttl") + 1].toInt()
        assertTrue(tcp.take(chain.size).all { ttl(it) == ByedpiConfig.TTL_LISTED })
        assertTrue(after.all { ttl(it) == ByedpiConfig.TTL_SMART })
        assertTrue(ByedpiConfig.TTL_SMART < ByedpiConfig.TTL_LISTED)
        // the tester may use a shorter blocking timeout
        val quick = ByedpiConfig.build(ByedpiOptions(1080, "/h.txt", null, chain, tcpTimeoutSec = 3))
        assertEquals("3:1", quick[quick.indexOf("--tcp-timeout") + 1])
    }

    @Test fun telegramProbePacket() {
        val p = TgProbe.packet(1_700_000_000_000L)
        assertEquals(44, p.size)
        val b = java.nio.ByteBuffer.wrap(p).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        assertEquals(40, b.getInt())            // intermediate transport length
        assertEquals(0L, b.getLong())           // unencrypted message: no auth key
        val msgId = b.getLong()
        assertEquals(1_700_000_000L, msgId ushr 32)
        assertEquals(0L, msgId % 4)
        assertEquals(20, b.getInt())
        assertEquals(0xbe7e8ef1.toInt(), b.getInt())
        // the nonce differs from call to call
        assertTrue(!p.copyOfRange(28, 44).contentEquals(TgProbe.packet().copyOfRange(28, 44)))
    }

    @Test fun cfBalancerPrefersWhatCarriedData() {
        CfProxy.reset()
        val d = CfProxy.DEFAULT_DOMAINS
        // a dead TLS session makes port 80 the first thing to try
        CfProxy.reportDead(2, CfProxy.Choice(d[0], true))
        assertTrue(!CfProxy.candidates(2, allowPlain = true, plainOnly = false)[0].tls)
        // unless port 80 is not allowed at all
        assertTrue(CfProxy.candidates(2, allowPlain = false, plainOnly = false).all { it.tls })
        // a way that carried data goes first and is remembered per DC
        val good = CfProxy.Choice(d[3], false)
        CfProxy.reportAlive(2, good)
        assertEquals(good, CfProxy.candidates(2, allowPlain = true, plainOnly = false)[0])
        assertEquals(good, CfProxy.lastChoice(2))
        assertNull(CfProxy.lastChoice(4))
        // ... until it goes silent
        CfProxy.reportDead(2, good)
        assertNull(CfProxy.lastChoice(2))
        // a verdict that belongs to the previous network is ignored
        val before = CfProxy.epoch()
        CfProxy.reset()
        CfProxy.reportAlive(2, good, before)
        assertNull(CfProxy.lastChoice(2))
        CfProxy.reportAlive(2, good, CfProxy.epoch())
        CfProxy.reportDead(2, good, before)
        assertEquals(good, CfProxy.lastChoice(2))
        CfProxy.reset()
    }

    @Test fun poolIgnoresVerdictsOfAnotherNetwork() {
        val pool = WsPool(TgConfig(poolSize = 0))
        val gen = pool.generation()
        pool.reset()
        assertTrue(pool.generation() != gen)
        assertTrue(!pool.reportDead(2, media = false, test = false, gen = gen))
        assertTrue(!pool.routeDown(2, media = false, test = false))
        assertTrue(pool.reportDead(2, media = false, test = false, gen = pool.generation()))
        assertTrue(pool.routeDown(2, media = false, test = false))
        // a session that started before the route was found dead proves nothing about it now
        pool.reportAlive(2, false, false, pool.clock() - 60_000, pool.generation())
        assertTrue(pool.routeDown(2, media = false, test = false))
        pool.reportAlive(2, false, false, pool.clock() + 1, pool.generation())
        assertTrue(!pool.routeDown(2, media = false, test = false))
        pool.shutdown()
    }

    @Test fun dnsServfail() {
        val q = DohServer.buildQuery("Slow.Example.com")!!
        val r = DohServer.servfail(q)!!
        assertEquals(q.size, r.size)                       // header + the question, nothing else
        assertEquals(q[0], r[0]); assertEquals(q[1], r[1])  // same transaction id
        assertEquals(0x81, r[2].toInt() and 0xFF)           // a response, recursion desired kept
        assertEquals(2, r[3].toInt() and 0x0F)              // SERVFAIL
        assertTrue(DohServer.parseA(r).isEmpty())
        // a reply is never answered, rubbish gets a bare header
        assertNull(DohServer.servfail(r))
        val junk = ByteArray(20) { 0x7F }.also { it[2] = 0 }
        assertEquals(12, DohServer.servfail(junk)!!.size)
        assertNull(DohServer.questionKey(junk))
        // the same question, whatever the letter case and the transaction id
        assertEquals(DohServer.questionKey(q), DohServer.questionKey(DohServer.buildQuery("slow.example.COM")!!))
        assertTrue(DohServer.questionKey(q) != DohServer.questionKey(DohServer.buildQuery("other.example.com")!!))
        // names are grouped by the zone they live in
        fun zone(n: String) = DohServer.zoneOf(DohServer.nameOf(DohServer.buildQuery(n)!!)!!)
        assertEquals("example.com", zone("a1.b.Example.com"))
        assertEquals("example.co.uk", zone("x.example.co.uk"))
        // two registrants under one registry are never one zone
        assertEquals("shop.co.uk", zone("shop.co.uk"))
        assertTrue(zone("bbc.co.uk") != zone("shop.co.uk"))
        assertEquals("example.com", zone("example.com"))
        assertEquals("ab.com", zone("x.ab.com"))
        assertNull(DohServer.nameOf(junk))
    }

    @Test fun chainPicker() {
        fun sc(id: String, ms: Long, vararg ok: String) = ChainPicker.Score(id, ok.toSet(), ms)
        // best first, then the one that adds what is missing, then a spare of similar quality
        val chain = ChainPicker.pick(
            setOf("a"),
            listOf(sc("s1", 100, "a", "b", "c"), sc("s2", 50, "a", "b"), sc("s3", 500, "d"), sc("s4", 10), sc("s5", 70, "a", "c")),
        )
        assertEquals(listOf("s1", "s3", "s2"), chain)
        // nothing beats "no bypass": keep the defaults
        assertTrue(ChainPicker.pick(setOf("a", "b"), listOf(sc("s1", 1, "a"))).isEmpty())
        assertTrue(ChainPicker.pick(emptySet(), listOf(sc("s1", 1))).isEmpty())
        // never longer than the limit
        val many = (1..8).map { sc("s$it", it.toLong(), "t$it") }
        assertEquals(4, ChainPicker.pick(emptySet(), many).size)
    }

    @Test fun cfCandidatesAlternate() {
        CfProxy.reset()
        val both = CfProxy.candidates(2, allowPlain = true, plainOnly = false)
        assertEquals(CfProxy.DEFAULT_DOMAINS.size * 2, both.size)
        assertEquals(both.size, both.toSet().size)
        // TLS and plain alternate from the very first attempts
        assertTrue(both[0].tls != both[1].tls)
        assertTrue(CfProxy.candidates(2, allowPlain = false, plainOnly = false).all { it.tls })
        assertTrue(CfProxy.candidates(2, allowPlain = true, plainOnly = true).none { it.tls })
    }

    @Test fun dohDefaults() {
        val eps = DohServer.parseEndpoints(DohServer.DEFAULT_ENDPOINTS.joinToString(", "))
        assertEquals(DohServer.DEFAULT_ENDPOINTS, eps)
        assertTrue(eps.size >= 6)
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

    /** Walks a ClientHello record the way a server does; returns the extension types in order. */
    private fun parseHello(rec: ByteArray): List<Int> {
        assertEquals(0x16, rec[0].toInt())
        val recLen = ((rec[3].toInt() and 0xff) shl 8) or (rec[4].toInt() and 0xff)
        assertEquals(rec.size - 5, recLen)
        assertEquals(1, rec[5].toInt())
        val hsLen = ((rec[6].toInt() and 0xff) shl 16) or ((rec[7].toInt() and 0xff) shl 8) or (rec[8].toInt() and 0xff)
        assertEquals(rec.size - 9, hsLen)
        var p = 9 + 2 + 32
        p += 1 + rec[p]
        p += 2 + (((rec[p].toInt() and 0xff) shl 8) or (rec[p + 1].toInt() and 0xff))
        p += 1 + rec[p]
        val extLen = ((rec[p].toInt() and 0xff) shl 8) or (rec[p + 1].toInt() and 0xff)
        p += 2
        assertEquals(rec.size, p + extLen)
        val types = ArrayList<Int>()
        while (p < rec.size) {
            types += ((rec[p].toInt() and 0xff) shl 8) or (rec[p + 1].toInt() and 0xff)
            p += 4 + (((rec[p + 2].toInt() and 0xff) shl 8) or (rec[p + 3].toInt() and 0xff))
        }
        assertEquals(rec.size, p)
        return types
    }

    @Test fun rawClientHello() {
        val h = RawTls.clientHello("www.example.org")
        val types = parseHello(h)
        assertEquals(0, types.first())
        assertTrue(51 in types && 43 in types)
        val at = RawTls.sniOffset(h, "www.example.org")
        assertTrue(at > 0)
        assertEquals("www.example.org", String(h, at, 15, Charsets.US_ASCII))
        // without a name: no server_name extension, nothing else changes
        assertTrue(0 !in parseHello(RawTls.clientHello(null)))
        // padded: exactly the asked length, still well-formed
        val big = RawTls.clientHello("www.example.org", 2000)
        assertEquals(2000, big.size)
        assertTrue(21 in parseHello(big))
        // two records carry the same handshake bytes
        val two = RawTls.twoRecords(h, at + 7)
        val l1 = ((two[3].toInt() and 0xff) shl 8) or (two[4].toInt() and 0xff)
        assertEquals(at + 7 - 5, l1)
        assertEquals(0x16, two[5 + l1].toInt())
        val joined = two.copyOfRange(5, 5 + l1) + two.copyOfRange(10 + l1, two.size)
        assertContentEquals(h.copyOfRange(5, h.size), joined)
        // every technique sends exactly the greeting, whatever the pieces
        for (t in RawTls.TECHNIQUES) {
            val sent = t.build(h, at, 15).fold(ByteArray(0)) { a, p -> a + p.data }
            if (t.id.startsWith("tlsrec")) assertEquals(h.size + 5, sent.size) else assertContentEquals(h, sent)
        }
    }

    @Test fun testSitesRotate() {
        val k = TestSites.YOUTUBE
        val seen = (1..k.names.size).map { k.next() }.toSet()
        assertEquals(k.names.toSet(), seen)
        assertEquals(TestSites.DISCORD, TestSites.kindOf("gateway.discord.gg"))
        assertNull(TestSites.kindOf("example.com"))
        // no name belongs to two kinds
        val all = (TestSites.ALL + TestSites.PAGES).flatMap { it.names }
        assertEquals(all.size, all.toSet().size)
        assertEquals(TestSites.DISCORD_PAGE, TestSites.kindOf("discord.com"))
        // a page kind has one name and a path, and is not among the ordinary kinds
        for (p in TestSites.PAGES) {
            assertEquals(1, p.names.size)
            assertTrue(p.page!!.startsWith("/"))
            assertTrue(p !in TestSites.ALL)
        }
        val t = TestSites.targets(TestSites.pick(listOf(TestSites.DISCORD_PAGE, TestSites.RUTRACKER)))
        assertEquals(listOf("discord.com" to "/", "rutracker.org" to null), t.map { it.host to it.page })
    }

    /** Gives [parts] one read at a time, then ends, stalls (a read timeout) or resets. */
    private class Scripted(parts: List<ByteArray>, private val then: String) : java.io.InputStream() {
        private val left = ArrayDeque(parts)
        override fun read(): Int = throw UnsupportedOperationException()
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val p = left.removeFirstOrNull() ?: when (then) {
                "end" -> return -1
                "stall" -> throw java.net.SocketTimeoutException("read timed out")
                else -> throw java.net.SocketException("Connection reset")
            }
            if (p.size > len) { left.addFirst(p.copyOfRange(len, p.size)); System.arraycopy(p, 0, b, off, len); return len }
            System.arraycopy(p, 0, b, off, p.size)
            return p.size
        }
    }

    @Test fun testerRules() {
        val R = TesterRules
        val yt = TestSites.YOUTUBE_PAGE; val dc = TestSites.DISCORD_PAGE
        fun seen(id: String, ok: String, tried: String = "youtube ytimg discord x", ms: Long = 100) =
            TesterRules.Seen(id, ok.split(' ').filter { it.isNotEmpty() }.toSet(), tried.split(' ').toSet(), ms)
        fun table(vararg s: TesterRules.Seen): (String) -> Set<String> = { id -> s.firstOrNull { it.id == id }?.ok ?: emptySet() }

        // step 1: what needs a bypass, the usual kinds first, three at most
        assertEquals(listOf("a", "b", "c"), R.quickKinds(listOf("a", "b", "c", "d"), emptyList(), emptyList()))
        assertEquals(listOf("u1", "u2"), R.quickKinds(listOf("a", "u1", "u2"), listOf("u1", "u2"), emptyList()))
        assertEquals(listOf("u2", "a", "b"), R.quickKinds(listOf("a", "b", "c", "u1", "u2"), listOf("u1", "u2"), listOf("a", "b", "u2", "c")))

        // step 2: the best one, then the one that adds most to it - not the second best
        assertEquals(
            listOf("A", "C"),
            R.bestTwo(listOf(seen("A", "youtube ytimg"), seen("B", "youtube ytimg", ms = 150), seen("C", "discord", ms = 900), seen("D", "")), emptyList()),
        )
        // ... among equals the one in use is the best one, and a quicker one beats a slower one
        assertEquals(listOf("B", "A"), R.bestTwo(listOf(seen("A", "youtube"), seen("B", "youtube", ms = 500)), listOf("B")))
        assertEquals(listOf("A"), R.bestTwo(listOf(seen("A", "youtube"), seen("D", "")), emptyList()))
        assertTrue(R.bestTwo(listOf(seen("D", "")), emptyList()).isEmpty())

        // the chain in use is kept unless the new one did better in this very test
        val a = seen("A", "youtube ytimg"); val b = seen("B", "discord"); val c = seen("C", "youtube ytimg discord")
        val ok = table(a, b, c)
        assertTrue(R.keepCurrent(listOf("B", "A"), listOf("A", "B"), ok, null))      // same cover, weaker first
        assertTrue(R.keepCurrent(listOf("A"), listOf("A", "B"), ok, null))           // opens less
        assertTrue(!R.keepCurrent(listOf("C"), listOf("A", "B"), ok, null))          // same cover, stronger first
        assertTrue(!R.keepCurrent(listOf("A", "B"), listOf("A"), ok, null))          // opens more
        assertTrue(!R.keepCurrent(listOf("A"), emptyList(), ok, null))               // nothing in use
        assertTrue(!R.keepCurrent(emptyList(), listOf("A"), ok, null))               // nothing found: nothing to compare
        // a chain led by the remembered page strategy gives way only to one that opens more
        assertTrue(R.keepCurrent(listOf("C"), listOf("B", "A"), ok, "B"))
        assertTrue(!R.keepCurrent(listOf("C"), listOf("B", "A"), ok, "A"))
        assertTrue(!R.keepCurrent(listOf("C"), listOf("B"), ok, "B"))

        // step 3: the leader is asked for every page; the second one only for a page still
        // unknown whose names the leader does not open and it does
        val pages = listOf(yt, dc)
        assertEquals(pages, R.pagesToAsk(0, listOf("A", "B"), pages, emptySet(), ok))
        assertEquals(listOf(dc), R.pagesToAsk(1, listOf("A", "B"), pages, setOf("youtube-page"), ok))
        assertTrue(R.pagesToAsk(1, listOf("A", "B"), pages, setOf("youtube-page", "discord-page"), ok).isEmpty())
        assertTrue(R.pagesToAsk(1, listOf("C", "B"), pages, emptySet(), ok).isEmpty())   // the leader opens discord itself

        // who serves a page: the strategy it was measured with while it is ahead, else the first that opens the names
        assertEquals("A", R.server(listOf("A", "C"), "youtube", "A", ok))
        assertEquals("C", R.server(listOf("C", "A"), "youtube", "A", ok))
        assertEquals("B", R.server(listOf("A", "B"), "discord", null, ok))
        assertEquals("A", R.server(listOf("A", "B"), "discord", "A", ok))   // measured with A although one try of its names failed
        assertEquals(null, R.server(listOf("A"), "discord", "B", ok))

        // the order of candidates: remembered and the rest of the chain first, never the one that serves the stuck page
        assertEquals(listOf("c", "d", "a", "b"), R.rotated(listOf("a", "b", "c", "d"), 2))
        R.pageOrder("P", listOf("A", "B"), setOf("A"), listOf("x", "P", "A", "y")).let {
            assertEquals(listOf("P", "B"), it.ahead)
            assertEquals(listOf("P", "B", "x", "y"), it.order)
        }
        R.pageOrder("", listOf("A"), setOf("A"), listOf("x")).let { assertTrue(it.ahead.isEmpty()); assertEquals(listOf("x"), it.order) }

        // a candidate known to lose a kind nobody else in the chain opens is not worth a request
        val loses = seen("L", "youtube")                       // tried ytimg, did not open it
        assertTrue(!R.worthTrying("L", loses, false, listOf("A", "B"), table(a, b, loses), listOf("youtube")))
        // ... unless another strategy of the chain opens that kind in its place
        val a2 = seen("A2", "ytimg")
        assertTrue(R.worthTrying("L", loses, false, listOf("A", "A2"), table(a, a2, loses), listOf("youtube")))
        // one known not to open the names of the stuck site: no, unless it is one of those tried first
        val deaf = seen("N", "ytimg discord", tried = "youtube ytimg discord")
        assertTrue(!R.worthTrying("N", deaf, false, listOf("A2", "B"), table(a2, b, deaf), listOf("youtube")))
        assertTrue(R.worthTrying("N", deaf, true, listOf("A2", "B"), table(a2, b, deaf), listOf("youtube")))
        assertTrue(R.worthTrying("new", null, false, listOf("A", "B"), ok, listOf("youtube")))

        // what one request with a candidate says
        val ids = listOf("youtube-page", "discord-page"); val stuck = listOf("youtube-page")
        assertEquals(TesterRules.PageAnswer.PASSES, R.pageAnswer(ids, stuck, setOf("youtube-page"), emptySet()))
        assertEquals(TesterRules.PageAnswer.CUTS_ANOTHER, R.pageAnswer(ids, stuck, setOf("youtube-page"), setOf("discord-page")))
        assertEquals(TesterRules.PageAnswer.CUT, R.pageAnswer(ids, stuck, setOf("discord-page"), setOf("youtube-page")))
        assertEquals(TesterRules.PageAnswer.NOTHING, R.pageAnswer(ids, stuck, emptySet(), emptySet()))
        assertEquals(TesterRules.PageAnswer.PASSES, R.pageAnswer(ids, ids, setOf("discord-page"), setOf("youtube-page")))   // one of two stuck pages is progress

        // the swap. Old chain [A, B]: A opens youtube + ytimg and cuts the youtube page, B opens discord.
        val served = mapOf("youtube-page" to "A", "discord-page" to "B")
        // P opens youtube only: [P, B] would lose ytimg, [P, A] would lose discord - refused (found by the second review)
        val p1 = seen("P", "youtube")
        R.swap("P", listOf("A", "B"), table(a, b, p1), listOf(dc), served, setOf("youtube-page")).let {
            assertEquals(null, it.chain); assertEquals(TesterRules.Refusal.FEWER_SITES, it.refusal)
        }
        // P opens youtube + ytimg: [P, B] keeps everything, the discord page stays with B
        val p2 = seen("P", "youtube ytimg")
        assertEquals(listOf("P", "B"), R.swap("P", listOf("A", "B"), table(a, b, p2), listOf(dc), served, setOf("youtube-page")).chain)
        // P opens discord too: the discord page, which loads with B, would go to P - only if P was seen to load it
        val p3 = seen("P", "youtube ytimg discord")
        R.swap("P", listOf("A", "B"), table(a, b, p3), listOf(dc), served, setOf("youtube-page")).let {
            assertEquals(null, it.chain); assertEquals(TesterRules.Refusal.PAGE_UNVERIFIED, it.refusal)
        }
        assertEquals(2, R.swap("P", listOf("A", "B"), table(a, b, p3), listOf(dc), served, setOf("youtube-page", "discord-page")).chain?.size)
        // the other member of the chain takes the lead: B opens everything, the order is turned round
        val b2 = seen("B", "youtube ytimg discord")
        assertEquals(listOf("B", "A"), R.swap("B", listOf("A", "B"), table(a, b2), listOf(dc), served, setOf("youtube-page")).chain)
        // a chain of one: the candidate leads and the old strategy stays behind it, so nothing can be lost
        assertEquals(listOf("P", "A"), R.swap("P", listOf("A"), table(a, p2), emptyList(), mapOf("youtube-page" to "A"), setOf("youtube-page")).chain)
        assertEquals(listOf("P", "C"), R.swap("P", listOf("C"), table(c, p2), emptyList(), mapOf("youtube-page" to "C"), setOf("youtube-page")).chain)
        // ... but the discord page that loads with C must not end up with P unseen: P does not open discord, so it stays with C
        assertEquals(listOf("P", "C"), R.swap("P", listOf("C"), table(c, p2), listOf(dc), mapOf("youtube-page" to "C", "discord-page" to "C"), setOf("youtube-page")).chain)
    }

    @Test fun pageLooks() {
        val k = TestSites.YOUTUBE_PAGE
        // ended from the other side after the silence byedpi waits for: the engine's doing
        val engine = Probe.Result("h", false, 1, Probe.STAGE_DATA, bytes = 16000, cut = true, quietMs = 10_050)
        // a reset that came at once: somebody on the way, or the link
        val reset = engine.copy(quietMs = 40)
        // our own time limit ran out: nobody ended it
        val quiet = engine.copy(silent = true, quietMs = 12_000)
        val loads = Probe.Result("h", true, 1, bytes = 32768, deep = true)
        val short = Probe.Result("h", true, 1, bytes = 900)
        val dead = Probe.Result("h", false, 1, "TLS")
        fun of(first: Probe.Result, second: Probe.Result, patient: Boolean) = PageLook.of(k, first, second, patient)
        assertTrue(engine.quietMs >= ByedpiConfig.STALL_ACTED_MS && ByedpiConfig.STALL_ACTED_MS < 2 * ByedpiConfig.TLS_TIMEOUT_SEC * 1000)
        // the engine ended the first connection and the second loads: healed by the engine
        of(engine, loads, true).let { assertTrue(it.healed && it.result.deep) }
        // ... but not when the engine could not have acted, or did not
        of(engine, loads, false).let { assertTrue(!it.healed && it.result.deep) }
        of(reset, loads, true).let { assertTrue(!it.healed && it.result.deep) }
        of(quiet, loads, true).let { assertTrue(!it.healed && it.result.deep) }
        // cut off twice is cut off, whoever watches
        for (p in listOf(true, false)) for (f in listOf(engine, reset, quiet)) of(f, quiet, p).let { assertTrue(it.result.cut && !it.healed) }
        // the engine moved the address on and the next strategy does not open the site: cut off, with the first look's bytes
        of(engine, dead, true).let { assertTrue(it.result.cut && it.result.bytes == 16000L && !it.healed) }
        of(engine, dead.copy(stage = "HTTP"), true).let { assertTrue(it.result.cut) }
        // ... but a second look that never reached the site is the link, not the site
        for (stage in listOf("DNS", "proxy", "time")) of(engine, dead.copy(stage = stage), true).let { assertTrue(!it.result.cut && !it.result.deep) }
        // an engine that changed nothing and a second look without an answer: not measured
        of(engine, dead, false).let { assertTrue(!it.result.cut && !it.result.deep) }
        of(reset, dead, true).let { assertTrue(!it.result.cut && !it.result.deep) }
        of(quiet, dead, true).let { assertTrue(!it.result.cut && !it.result.deep) }
        // a short answer says nothing either way
        for (p in listOf(true, false)) of(engine, short, p).let { assertTrue(!it.result.cut && !it.result.deep && !it.healed) }
    }

    @Test fun pageDrain() {
        val far = System.nanoTime() + 60_000_000_000L
        fun head(extra: String, status: String = "200 OK") = "HTTP/1.1 $status\r\nServer: x\r\n$extra\r\n".toByteArray()
        fun body(n: Int) = ByteArray(n) { 'a'.code.toByte() }
        fun run(parts: List<ByteArray>, then: String, want: Int = Probe.PAGE_BYTES) = Probe.drain(Scripted(parts, then), want, far)

        // a large page that keeps coming: enough is enough, the rest is not read
        run(listOf(head("Content-Length: 500000\r\n")) + List(10) { body(8000) }, "stall").let {
            assertEquals(Probe.End.ENOUGH, it.end); assertTrue(it.http); assertEquals(200, it.status)
            assertTrue(it.bytes >= Probe.PAGE_BYTES && it.bytes < Probe.PAGE_BYTES + 8192)
        }
        // the 16 KB curtain: headers and some kilobytes, then silence
        run(listOf(head("Content-Length: 500000\r\n"), body(8000), body(6000)), "stall").let {
            assertEquals(Probe.End.CUT, it.end); assertTrue(it.http); assertTrue(it.bytes > 14000); assertTrue(it.silent)
        }
        // the same with a reset (somebody ended it: not "silent"), and with an early end of a body of known length
        run(listOf(head("Content-Length: 500000\r\n"), body(9000)), "reset").let { assertEquals(Probe.End.CUT, it.end); assertTrue(!it.silent) }
        assertEquals(Probe.End.CUT, run(listOf(head("Content-Length: 500000\r\n"), body(9000)), "end").end)
        // a chunked body that never got its last chunk
        assertEquals(Probe.End.CUT, run(listOf(head("Transfer-Encoding: chunked\r\n"), "1f40\r\n".toByteArray(), body(8000)), "end").end)
        // a short answer that is complete says nothing about the curtain: not "cut"
        assertEquals(Probe.End.COMPLETE, run(listOf(head("Content-Length: 1000\r\n"), body(1000)), "stall").end)
        assertEquals(Probe.End.COMPLETE, run(listOf(head("Content-Length: 0\r\nLocation: https://other.example/\r\n", "302 Found")), "stall").end)
        assertEquals(Probe.End.COMPLETE, run(listOf(head("", "304 Not Modified")), "stall").end)
        assertEquals(Probe.End.COMPLETE,
            run(listOf(head("Transfer-Encoding: chunked\r\n"), "3e8\r\n".toByteArray(), body(1000), "\r\n0\r\n\r\n".toByteArray()), "stall").end)
        // the last chunk split between two reads
        assertEquals(Probe.End.COMPLETE,
            run(listOf(head("Transfer-Encoding: chunked\r\n"), "3e8\r\n".toByteArray(), body(1000), "\r\n0\r".toByteArray(), "\n\r\n".toByteArray()), "stall").end)
        // a last chunk with a trailer is still the end
        assertEquals(Probe.End.COMPLETE,
            run(listOf(head("Transfer-Encoding: chunked\r\n"), "3e8\r\n".toByteArray(), body(1000), "\r\n0\r\nX-T: 1\r\n\r\n".toByteArray()), "end").end)
        // headers that end with "0", or chunk data that does, are not a last chunk
        assertEquals(Probe.End.CUT, run(listOf(head("Transfer-Encoding: chunked\r\nAge: 0\r\n")), "stall").end)
        assertEquals(Probe.End.CUT,
            run(listOf(head("Transfer-Encoding: chunked\r\n"), "1f40\r\n".toByteArray(), body(100) + "0\r\n\r\n".toByteArray()), "stall").end)
        // a chunk size with an extension, sizes in upper case, several chunks, headers and body in one read
        assertEquals(Probe.End.COMPLETE,
            run(listOf(head("Transfer-Encoding: chunked\r\n") + "A;x=1\r\n".toByteArray() + body(10) + "\r\n5\r\n".toByteArray() + body(5) + "\r\n0\r\n\r\n".toByteArray()), "stall").end)
        // an interim answer first, then the real one; both a length and chunks: the chunks decide
        run(listOf("HTTP/1.1 103 Early Hints\r\nLink: </a>\r\n\r\n".toByteArray() + head("Content-Length: 5\r\n"), "hello".toByteArray()), "stall").let {
            assertEquals(Probe.End.COMPLETE, it.end); assertEquals(200, it.status); assertTrue(it.http)
        }
        assertEquals(Probe.End.CUT, run(listOf("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(), head("Content-Length: 500000\r\n"), body(9000)), "stall").end)
        assertEquals(Probe.End.CUT,
            run(listOf(head("Content-Length: 3\r\nTransfer-Encoding: chunked\r\n"), "1f40\r\n".toByteArray(), body(100)), "stall").end)
        // a chunk size too long to be a number is never taken for the last chunk
        assertEquals(Probe.End.CUT,
            run(listOf(head("Transfer-Encoding: chunked\r\n"), "0000000000000000\r\n\r\n".toByteArray()), "stall").end)
        // a long interim answer, then a complete one, in reads of 5000
        (("HTTP/1.1 103 Early Hints\r\nLink: " + "a".repeat(12000) + "\r\n\r\n").toByteArray() +
            head("X-Pad: " + "b".repeat(5000) + "\r\nContent-Length: 300\r\n") + body(300)).let { all ->
            val parts = (all.indices step 5000).map { all.copyOfRange(it, minOf(it + 5000, all.size)) }
            run(parts, "stall").let { assertEquals(Probe.End.COMPLETE, it.end); assertEquals(200, it.status) }
        }
        // headers that never end are given up
        assertEquals(Probe.End.CLOSED, run(listOf("HTTP/1.1 200 OK\r\nX: ".toByteArray()) + List(5) { body(5000) }, "stall", want = 1 shl 20).end)
        // headers split between reads
        run(listOf("HTTP/1.1 200 OK\r\nContent-Le".toByteArray(), "ngth: 5\r\n\r".toByteArray(), "\nhello".toByteArray()), "stall").let {
            assertEquals(Probe.End.COMPLETE, it.end); assertEquals(200, it.status)
        }
        // no length, the server simply closes: cannot tell, not "cut"
        assertEquals(Probe.End.CLOSED, run(listOf(head(""), body(3000)), "end").end)
        // nothing at all, or something that is not HTTP
        run(emptyList(), "stall").let { assertEquals(Probe.End.CUT, it.end); assertTrue(!it.http); assertEquals(0L, it.bytes) }
        assertTrue(!run(listOf("\u0015\u0003\u0003".toByteArray()), "end").http)
        // data still coming when the time is up: slow, not cut
        assertEquals(Probe.End.SLOW, Probe.drain(Scripted(listOf(head("Content-Length: 500000\r\n"), body(4000), body(4000)), "stall"), Probe.PAGE_BYTES, System.nanoTime() - 1).end)
    }
}
