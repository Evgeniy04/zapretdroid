package io.github.evgeniy04.zapretdroid.engine

import android.content.Context
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.dpi.RawTls
import io.github.evgeniy04.zapretdroid.core.dpi.Strategy
import io.github.evgeniy04.zapretdroid.core.dpi.TestSites
import io.github.evgeniy04.zapretdroid.core.net.Net
import io.github.evgeniy04.zapretdroid.core.net.closeQuietly
import io.github.evgeniy04.zapretdroid.core.net.readFully
import io.github.evgeniy04.zapretdroid.vpn.NetUtil
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The network lab: a series of small experiments that show how the filtering equipment of the
 * current network behaves - what it reacts to (the name or the address), which elementary ways
 * of sending the TLS greeting get past it, how far away it sits, whether it remembers failed
 * attempts or punishes a series of them, and how much data it lets through on one connection.
 *
 * It is started by hand from the diagnostics screen and takes five to ten minutes. It talks only to
 * the fixed test sites (see [TestSites]) and to a few well-known foreign sites for the data
 * test; the result is text on the screen, without any addresses.
 */
object Lab {
    private val running = AtomicBoolean(false)
    val isRunning get() = running.get()

    /** Blocking. False if a lab is already running (nothing is said then). */
    fun run(ctx: Context, say: (String) -> Unit): Boolean {
        if (!running.compareAndSet(false, true)) return false
        var names: StrategyTester.Names? = null
        try {
            names = StrategyTester.Names(Prefs(ctx))
            experiments(ctx.applicationContext, names, say)
        } finally {
            runCatching { names?.close() }
            running.set(false)
        }
        return true
    }

    private fun o(r: RawTls.Result) = when (r.outcome) {
        RawTls.Outcome.SERVER_HELLO -> "сервер ответил (${r.answerMs} мс)"
        RawTls.Outcome.ALERT -> "сервер ответил отказом TLS (${r.answerMs} мс)"
        RawTls.Outcome.OTHER_ANSWER -> "пришло что-то другое (${r.answerMs} мс)"
        RawTls.Outcome.RESET -> "соединение сброшено (${r.answerMs} мс)"
        RawTls.Outcome.CLOSED -> "соединение закрыто (${r.answerMs} мс)"
        RawTls.Outcome.NO_ANSWER -> "ответа нет"
        RawTls.Outcome.NO_CONNECT -> "адрес не отвечает"
        RawTls.Outcome.REFUSED -> "в соединении отказано"
        RawTls.Outcome.UNSUPPORTED -> "телефон не позволяет"
        RawTls.Outcome.ERROR -> "ошибка"
    }

    private fun mark(ok: Boolean) = if (ok) "[+]" else "[-]"

    /** A way of sending the greeting counts as working only if the server took the greeting. */
    private fun mark(r: RawTls.Result) = if (r.outcome == RawTls.Outcome.UNSUPPORTED) "[ ]" else mark(r.accepted)

    private fun pause(ms: Long) { try { Thread.sleep(ms) } catch (e: InterruptedException) { Thread.currentThread().interrupt() } }

    /** Number of hops to [ip]: the smallest time-to-live with which a connection request is answered. */
    private fun hops(ip: InetAddress): Int? {
        fun reaches(ttl: Int): Boolean? {
            // Twice: one lost packet must not read as "too far".
            repeat(2) {
                val r = RawTls.run(ip, 443, emptyList(), RawTls.Options(connectTimeoutMs = 900, connectTtl = ttl), SockTuner)
                when (r.outcome) {
                    RawTls.Outcome.UNSUPPORTED, RawTls.Outcome.ERROR -> return null
                    RawTls.Outcome.CLOSED -> return true
                    else -> {}
                }
            }
            return false
        }
        var hi = 32
        if (reaches(hi) != true) return null
        var lo = 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            when (reaches(mid)) { null -> return null; true -> hi = mid; false -> lo = mid + 1 }
        }
        return lo
    }

    private enum class Block { NONE, NAME, ADDRESS, TLS_TO_ADDRESS, UNKNOWN }

    private fun experiments(ctx: Context, names: StrategyTester.Names, say: (String) -> Unit) {
        val prefs = Prefs(ctx)
        say("== Лаборатория сети ==")
        say("Сеть: ${NetUtil.networkKey(ctx)}; обход ${if (Controller.vpnUp) "включён" else "выключен"}; " +
            java.text.SimpleDateFormat("dd.MM HH:mm:ss", java.util.Locale.US).format(java.util.Date()))
        say("Опыты идут мимо обхода, своим зондом: он отправляет только приветствие TLS и смотрит, ответил ли сервер.")
        if (!Controller.vpnUp && Controller.foreignVpnKind() == Controller.VPN_VISIBLE) {
            say("Внимание: работает другой VPN, и опыты идут через него — они описывают его, а не вашу сеть.")
        }

        // ---- 1. distance ----
        say("")
        say("-- 1. Расстояние до серверов --")
        val distance = HashMap<String, Int>()
        for (k in listOf(TestSites.YOUTUBE, TestSites.DISCORD)) {
            val h = k.names[0]
            val ip = names.get(h)
            val n = if (ip == null) null else hops(ip)
            if (n != null) distance[k.id] = n
            say("  ${k.id}: " + when {
                ip == null -> "имя не получено через DNS"
                n == null -> "не измерено (адрес не отвечает или телефон не позволяет менять TTL)"
                // A server of a large site is never this close: something on the way accepts
                // connections in its place.
                n <= 3 -> "$n узл. — так близко сервера не бывает: соединение принимает узел оператора"
                else -> "$n узлов"
            })
        }

        // ---- 2. name or address ----
        say("")
        say("-- 2. Что блокируется: имя сайта или адрес --")
        val blocks = HashMap<String, Block>()
        for (k in listOf(TestSites.YOUTUBE, TestSites.GOOGLEVIDEO, TestSites.DISCORD, TestSites.INSTAGRAM, TestSites.X, TestSites.RUTRACKER)) {
            val h = k.next()
            val ip = names.get(h)
            if (ip == null) { say("  $h: имя не получено через DNS"); blocks[k.id] = Block.UNKNOWN; continue }
            // The harmless greetings first: whatever the blocked name triggers must not touch them.
            val none = RawTls.run(ip, 443, listOf(RawTls.Piece(RawTls.clientHello(null))))
            val other = RawTls.run(ip, 443, listOf(RawTls.Piece(RawTls.clientHello("ya.ru"))))
            val own = RawTls.probe(ip, h, RawTls.TECHNIQUES[0], null)
            val b = when {
                own.passed -> Block.NONE
                own.outcome == RawTls.Outcome.NO_CONNECT && none.outcome == RawTls.Outcome.NO_CONNECT -> Block.ADDRESS
                none.passed || other.passed -> Block.NAME
                else -> Block.TLS_TO_ADDRESS
            }
            blocks[k.id] = b
            say("  $h: без имени — ${o(none)}; с чужим именем ya.ru — ${o(other)}; со своим именем — ${o(own)}")
            say("     вывод: " + when (b) {
                Block.NONE -> "не блокируется"
                Block.NAME -> "блокировка по имени сайта" + when (own.outcome) {
                    RawTls.Outcome.RESET -> " (сбросом соединения)"
                    RawTls.Outcome.NO_ANSWER -> " (молчанием)"
                    else -> ""
                }
                Block.ADDRESS -> "адрес не отвечает вовсе: блокировка по адресу (или сервер недоступен)"
                Block.TLS_TO_ADDRESS -> "соединение есть, но TLS к этому адресу не проходит ни с каким именем: фильтр по адресу"
                Block.UNKNOWN -> "?"
            })
            pause(400)
        }

        // ---- 3. elementary techniques ----
        say("")
        say("-- 3. Какие приёмы проходят (каждый на новом имени того же вида) --")
        val passing = HashMap<String, List<RawTls.Technique>>()
        for (k in listOf(TestSites.YOUTUBE, TestSites.DISCORD)) {
            say("  ${k.id}:")
            // Only where the name is what is blocked: elsewhere every technique "passes" (or none
            // can), and the list would say nothing about the filter.
            when (blocks[k.id]) {
                Block.NAME -> {}
                Block.NONE -> { say("    пропущено: сайт не блокируется, проверять приёмы не на чем"); continue }
                Block.ADDRESS, Block.TLS_TO_ADDRESS -> { say("    пропущено: блокировка по адресу, приёмы с приветствием не помогут"); continue }
                else -> { say("    пропущено: имя не получено через DNS"); continue }
            }
            val ok = ArrayList<RawTls.Technique>()
            for (t in RawTls.TECHNIQUES) {
                val h = k.next()
                val ip = names.get(h)
                if (ip == null) { say("    [ ] ${t.title}: имя $h не получено"); continue }
                val r = RawTls.probe(ip, h, t, SockTuner)
                if (t.id != "plain" && r.accepted) ok += t
                say("    ${mark(r)} ${t.title}: ${o(r)} · $h")
                if (t.id == "plain" && r.passed) {
                    say("        внимание: это имя открылось без всяких приёмов — имена этого вида блокируются по-разному, строки ниже надёжны не все")
                }
                pause(600)
            }
            passing[k.id] = ok
        }

        // ---- 4. where the filter sits ----
        say("")
        say("-- 4. Расстояние до фильтра --")
        // (a) with our own probe: the first half of the name is sent so that it dies after N hops
        // and is re-sent a moment later. While it dies before the filter, the filter sees the
        // second half first (and is fooled); once it lives long enough to reach the filter, the
        // halves arrive in order - the same as a plain cut.
        var filterHop: Int? = null
        var unstable = false
        var swept = 0
        var sweepRan = false
        for (k in listOf(TestSites.YOUTUBE, TestSites.DISCORD)) {
            val ids = passing[k.id].orEmpty().map { it.id }
            if ("disorder-sni" in ids && "split-sni" !in ids) {
                fun lives(n: Int): Boolean? {
                    val h = k.next()
                    val ip = names.get(h) ?: return null
                    val hello = RawTls.clientHello(h)
                    val at = RawTls.sniOffset(hello, h)
                    val cut = at + h.length / 2
                    val r = RawTls.run(ip, 443, listOf(
                        RawTls.Piece(hello.copyOfRange(0, cut), ttl = n), RawTls.Piece(hello.copyOfRange(cut, hello.size)),
                    ), RawTls.Options(), SockTuner)
                    pause(600)
                    return r.accepted
                }
                sweepRan = true
                val line = StringBuilder("  ${k.id}, первая половина имени живёт N узлов:")
                for (n in 1..8) {
                    // A failure is asked about once more, on another name: one lost packet is not a filter.
                    val ok = when (lives(n)) { null -> continue; true -> true; false -> lives(n) == true }
                    line.append(" $n${if (ok) "+" else "−"}")
                    swept++
                    if (!ok) { if (n == 1) unstable = true else filterHop = n; break }
                }
                say(line.toString())
                break
            }
        }
        say(when {
            filterHop != null -> "  фильтр стоит на узле $filterHop от телефона"
            unstable -> "  не определено: обратный порядок то проходит, то нет"
            sweepRan && swept == 8 -> "  не определено: проходит при любом N до 8 — фильтр дальше восьми узлов, либо этот опыт расходится с опытом 3"
            sweepRan -> "  не определено: не для всех N получен результат (имена сайтов не получены через DNS)"
            else -> "  своим зондом не определяется (нужно, чтобы обратный порядок проходил, а простой разрез нет)"
        })
        // (b) through byedpi: a fake greeting that lives N hops. Too few - the filter never sees
        // it; enough to reach the server - the server takes it for the real one.
        say("  Fake-приветствие через byedpi, живущее N узлов (+ открылось, − нет):")
        val sweep = listOf(1, 2, 3, 4, 5, 6, 8, 10)
        val pool = Executors.newFixedThreadPool(2) { r -> Thread(r, "lab").apply { isDaemon = true } }
        try {
            val jobs = listOf(TestSites.YOUTUBE, TestSites.DISCORD).filter { blocks[it.id] == Block.NAME }.map { k ->
                Callable {
                    val line = StringBuilder("    ${k.id}:")
                    // "?" = no result: the name has no address or the temporary byedpi did not start.
                    fun opens(s: Strategy): String {
                        val h = k.next()
                        if (names.get(h) == null) return "?"
                        val r = StrategyTester.control(ctx, s, listOf(h), names::get, 4000)
                        return if (r == null) "?" else if (r.all { it.ok }) "+" else "−"
                    }
                    for (n in sweep) {
                        line.append(" $n${opens(Strategy("lab", "fake", "", listOf("--fake", "-1", "--ttl", n.toString(), "--fake-tls-mod", "rand", "--fake-sni", "www.google.com")))}")
                        pause(500)
                    }
                    line.append("; с md5sig вместо TTL: ${opens(Strategy("lab", "fake md5", "", listOf("--fake", "-1", "--md5sig", "--fake-tls-mod", "rand", "--fake-sni", "www.google.com")))}")
                    line.toString()
                }
            }
            if (jobs.isEmpty()) say("    пропущено: нет сайта, заблокированного по имени")
            else pool.invokeAll(jobs, 120, TimeUnit.SECONDS).forEach { f -> say(runCatching { f.get() }.getOrElse { "    нет результата" }) }
        } finally { pool.shutdownNow() }

        // ---- 5. memory and bursts ----
        say("")
        say("-- 5. Память фильтра --")
        val memKind = listOf(TestSites.YOUTUBE, TestSites.DISCORD).firstOrNull { blocks[it.id] == Block.NAME && passing[it.id].orEmpty().isNotEmpty() }
        val tech = memKind?.let { passing[it.id]!!.first() }
        if (memKind == null || tech == null) say("  проверить нечем: ни один приём зонда не прошёл")
        else {
            say("  приём: «${tech.title}», сайты вида ${memKind.id}")
            fun go(h: String): Boolean { val ip = names.get(h) ?: return false; return RawTls.probe(ip, h, tech, SockTuner).accepted }
            // (a) does an ordinary, blocked attempt spoil the next ones?
            val a = memKind.next()
            val ipA = names.get(a)
            if (ipA != null) {
                val plain = RawTls.probe(ipA, a, RawTls.TECHNIQUES[0], null)
                val line = StringBuilder("  обычная попытка к $a: ${o(plain)}; затем приёмом: сразу ${mark(go(a))}")
                if (!line.endsWith("[+]")) {
                    line.append(", на другом имени ${mark(go(memKind.next()))}")
                    for (wait in listOf(20, 40)) {
                        pause(wait * 1000L)
                        val ok = go(a)
                        line.append(", ещё через $wait с ${mark(ok)}")
                        if (ok) break
                    }
                }
                say(line.toString())
            }
            // (b) is a series of connections to one name punished?
            val b = memKind.next()
            var passed = 0
            repeat(5) { if (go(b)) passed++; pause(150) }
            val line = StringBuilder("  пять соединений подряд к $b: прошло $passed из 5")
            pause(3000)
            var ok = go(b)
            line.append("; через 3 с ${mark(ok)}")
            if (!ok) for (wait in listOf(30, 90)) {
                pause(wait * 1000L)
                ok = go(b)
                line.append(", ещё через $wait с ${mark(ok)}")
                if (ok) break
            }
            say(line.toString())
        }

        // ---- 6. how much data gets through ----
        say("")
        say("-- 6. Сколько данных проходит по одному соединению --")
        say("  Напрямую, без обхода (зарубежные сайты, которые не заблокированы):")
        for (h in listOf("www.cloudflare.com", "www.hetzner.com", "github.com", "www.wikipedia.org")) {
            say("    $h: " + fetch(h, 0, names::get))
        }
        // "Not blocked" above means the server answered the greeting. A site can still be
        // strangled after that: the page itself shows it.
        val open = listOf(TestSites.YOUTUBE to "www.youtube.com", TestSites.DISCORD to "discord.com").filter { blocks[it.first.id] == Block.NONE }
        if (open.isNotEmpty()) {
            say("  Напрямую, сайты, которые по опыту 2 не блокируются:")
            for ((_, h) in open) say("    $h: " + fetch(h, 0, names::get))
        }
        val e = Controller.engine
        val port = if (Controller.vpnUp) e?.socksPort ?: 0 else 0
        if (port > 0) {
            say("  Через обход:")
            // Only the groups of sites the engine is told to handle.
            val pages = listOfNotNull("www.youtube.com".takeIf { prefs.sitesYoutube }, "discord.com".takeIf { prefs.sitesDiscord })
            if (pages.isEmpty()) say("    YouTube и Discord выключены в настройках")
            for (h in pages) say("    $h: " + fetch(h, port, names::get))
        } else say("  Через обход: обход выключен")

        // ---- 7. are the test names blocked alike ----
        // The app compares strategies on different names of one kind. That is fair only if all
        // of them are blocked; a name that opens without any bypass spoils the comparison. Last,
        // because it knocks on every name once, without a bypass.
        say("")
        say("-- 7. Тестовые имена без обхода (все должны быть заблокированы одинаково) --")
        val pool7 = Executors.newFixedThreadPool(3) { r -> Thread(r, "lab").apply { isDaemon = true } }
        try {
            for (k in TestSites.ALL) {
                val fs = pool7.invokeAll(k.names.map { h ->
                    Callable {
                        val ip = names.get(h) ?: return@Callable null
                        RawTls.run(ip, 443, listOf(RawTls.Piece(RawTls.clientHello(h))), RawTls.Options(connectTimeoutMs = 3000, answerTimeoutMs = 2500))
                    }
                }, 40, TimeUnit.SECONDS)
                val res = fs.map { f -> runCatching { f.get() }.getOrNull() }
                val opens = k.names.filterIndexed { i, _ -> res[i]?.passed == true }
                val noDns = k.names.filterIndexed { i, _ -> res[i] == null }
                say("  ${k.id}: заблокировано ${k.names.size - opens.size - noDns.size} из ${k.names.size}" +
                    (if (opens.isNotEmpty()) "; открываются без обхода: ${opens.joinToString(", ")}" else "") +
                    (if (noDns.isNotEmpty()) "; нет адреса или результата: ${noDns.joinToString(", ")}" else ""))
                pause(300)
            }
        } finally { pool7.shutdownNow() }

        // ---- summary ----
        say("")
        say("-- Итог --")
        say("  по имени: " + blocks.filter { it.value == Block.NAME }.keys.sorted().joinToString(", ").ifEmpty { "—" } +
            "; по адресу: " + blocks.filter { it.value == Block.ADDRESS || it.value == Block.TLS_TO_ADDRESS }.keys.sorted().joinToString(", ").ifEmpty { "—" } +
            "; не блокируется: " + blocks.filter { it.value == Block.NONE }.keys.sorted().joinToString(", ").ifEmpty { "—" })
        for (k in listOf(TestSites.YOUTUBE, TestSites.DISCORD)) {
            val p = passing[k.id]
            say("  ${k.id}: " + (if (p == null) "приёмы не проверялись" else "проходят приёмы — " + p.joinToString(", ") { it.id }.ifEmpty { "ни один" }) +
                (distance[k.id]?.let { "; до сервера $it узл." } ?: ""))
        }
        memKind?.let { say("  опыт с памятью фильтра шёл на сайтах вида ${it.id}") }
        say("")
        say("Лаборатория закончила.")
    }

    /**
     * Downloads the front page of [host] (up to 300 KB) and says how much arrived and how it
     * ended. [socksPort] > 0: through the running engine; 0: straight from the app.
     */
    fun fetch(host: String, socksPort: Int, resolve: (String) -> InetAddress?): String {
        var path = "/"
        var total = 0L
        // The names of the page checks are asked for by one at a time in the whole app.
        if (TestSites.PAGES.any { host in it.names } && !StrategyTester.pacePages()) return "прервано"
        // The whole thing, redirects included: a connection that trickles must not hold the report.
        val deadline = System.nanoTime() + 30_000_000_000L
        repeat(3) {
            if (System.nanoTime() > deadline) return "не уложилось в 30 с (получено ${kb(total)})"
            var raw: Socket? = null
            var tls: Socket? = null
            var stage = "DNS"
            val t0 = System.nanoTime()
            fun ms() = (System.nanoTime() - t0) / 1_000_000
            try {
                val ip = resolve(host) ?: return "имя не получено"
                stage = "соединение"
                raw = if (socksPort > 0) socks(socksPort, ip) else Net.connect(InetSocketAddress(ip, 443), 6000)
                stage = "TLS"
                tls = Net.tls(raw, host, 443, verifyHost = true, timeoutMs = 9000)
                stage = "запрос"
                tls.getOutputStream().apply {
                    write(("GET $path HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                        "(KHTML, like Gecko) Chrome/126.0 Mobile Safari/537.36\r\nAccept: */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n").toByteArray())
                    flush()
                }
                tls.soTimeout = 6000
                val i = tls.getInputStream()
                val buf = ByteArray(16384)
                var n = 0L
                var head: String? = null
                var end = "сервер закончил"
                try {
                    while (true) {
                        val k = i.read(buf)
                        if (k < 0) break
                        if (head == null) head = String(buf, 0, minOf(k, 2048), Charsets.ISO_8859_1)
                        n += k
                        if (n >= 300_000) { end = "дальше не качал"; break }
                        if (System.nanoTime() > deadline) { end = "идёт слишком медленно, остановлено через 30 с"; break }
                    }
                } catch (e: SocketTimeoutException) {
                    end = "затем тишина 6 с"
                } catch (e: Exception) {
                    end = "затем обрыв (${e.javaClass.simpleName})"
                }
                total = n
                if (n == 0L) return "соединение и TLS есть, а данных не пришло (${ms()} мс)"
                // A redirect to another page of the same site: the page itself is what matters.
                val status = head?.substringBefore("\r\n")?.split(' ')?.getOrNull(1)?.toIntOrNull()
                val loc = head?.lineSequence()?.firstOrNull { it.startsWith("location:", true) }?.substringAfter(':')?.trim()
                if (status != null && status in 300..399 && loc != null) {
                    val next = when {
                        loc.startsWith("/") -> loc
                        loc.startsWith("https://$host/") -> loc.removePrefix("https://$host")
                        else -> null
                    }
                    if (next != null && next != path) { path = next.take(512); return@repeat }
                    return "перенаправление на другой сайт (ответ $status, ${n} байт)"
                }
                return "получено ${kb(n)} за ${ms()} мс, $end" + (status?.let { " (ответ $it)" } ?: "")
            } catch (e: Exception) {
                return "не открылось, этап «$stage»: ${e.javaClass.simpleName} (${ms()} мс)"
            } finally {
                closeQuietly(tls, raw)
            }
        }
        return "слишком много перенаправлений (последний ответ ${kb(total)})"
    }

    private fun kb(n: Long) = String.format(java.util.Locale.US, "%.1f КБ", n / 1024.0)

    /** A connection to [ip]:443 through the SOCKS5 port of the running byedpi. */
    private fun socks(port: Int, ip: InetAddress): Socket {
        val s = Socket()
        try {
            s.connect(InetSocketAddress("127.0.0.1", port), 3000)
            s.soTimeout = 12000
            val o = s.getOutputStream(); val i = s.getInputStream()
            o.write(byteArrayOf(5, 1, 0)); o.flush()
            val g = ByteArray(2); i.readFully(g)
            if (g[1].toInt() != 0) throw java.io.IOException("socks")
            // Address type 1 = four bytes, 4 = sixteen: the wrong type would send byedpi elsewhere.
            val a = ip.address
            o.write(byteArrayOf(5, 1, 0, if (a.size == 4) 1 else 4) + a + byteArrayOf(1, 0xBB.toByte())); o.flush()
            val r = ByteArray(4); i.readFully(r)
            if (r[1].toInt() != 0) throw java.io.IOException("socks ${r[1]}")
            i.readFully(ByteArray(when (r[3].toInt()) { 1 -> 6; 4 -> 18; 3 -> i.read() + 2; else -> 6 }))
            return s
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
    }
}
