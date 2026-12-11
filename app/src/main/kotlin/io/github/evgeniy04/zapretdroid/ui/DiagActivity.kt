package io.github.evgeniy04.zapretdroid.ui

import android.Manifest
import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.widget.TextView
import android.widget.Toast
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.dpi.Probe
import io.github.evgeniy04.zapretdroid.core.dpi.TestSites
import io.github.evgeniy04.zapretdroid.core.net.DohServer
import io.github.evgeniy04.zapretdroid.core.net.Net
import io.github.evgeniy04.zapretdroid.core.net.NetCheck
import io.github.evgeniy04.zapretdroid.core.net.closeQuietly
import io.github.evgeniy04.zapretdroid.core.tg.CfProxy
import io.github.evgeniy04.zapretdroid.core.tg.RawWebSocket
import io.github.evgeniy04.zapretdroid.core.tg.TelegramNet
import io.github.evgeniy04.zapretdroid.core.tg.TgProbe
import io.github.evgeniy04.zapretdroid.core.tg.WsHandshakeException
import io.github.evgeniy04.zapretdroid.core.tg.WsPool
import io.github.evgeniy04.zapretdroid.engine.ByedpiProcess
import io.github.evgeniy04.zapretdroid.engine.EngineFiles
import io.github.evgeniy04.zapretdroid.engine.Health
import io.github.evgeniy04.zapretdroid.engine.StrategyTester
import io.github.evgeniy04.zapretdroid.safely
import io.github.evgeniy04.zapretdroid.vpn.NetUtil
import io.github.evgeniy04.zapretdroid.vpn.TProxy
import io.github.evgeniy04.zapretdroid.vpn.ZapretVpnService
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Self-check: what works on the current network and what does not. The report is shown on
 * screen only; it leaves the phone only if the user copies and sends it. It contains no
 * addresses of the device and no browsing data - only the fixed test targets listed below.
 */
class DiagActivity : Activity() {
    /**
     * The report and the "busy" flag belong to the process, not to one screen: a check runs for
     * minutes, and the screen may be turned, left and opened again meanwhile. Whichever screen
     * is open shows what has been written so far.
     */
    companion object {
        private val handler = Handler(Looper.getMainLooper())
        private val report = StringBuilder()
        private val running = AtomicBoolean(false)
        @Volatile private var current: DiagActivity? = null
    }
    private lateinit var tv: TextView
    private lateinit var runBtn: TextView
    private lateinit var labBtn: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val col = Ui.screen(this, "Диагностика")
        col.addView(Ui.hint(this,
            "Проверка занимает около минуты. Запускайте её в той сети, где есть проблема, при включённом обходе. " +
                "Отчёт никуда не отправляется: его можно скопировать и переслать самостоятельно. " +
                "В нём нет адреса вашего телефона и сайтов, которые вы открывали, — только результаты обращения к тестовым " +
                "адресам и к DNS-серверам из настроек. Имена тестовых сайтов при проверке «без обхода» узнаются через DNS сети."))
        runBtn = Ui.button(this, "Запустить проверку") { start() }
        col.addView(runBtn)
        col.addView(Ui.spacer(this, 8))
        col.addView(Ui.hint(this,
            "Лаборатория сети — серия опытов, которая показывает, как устроена фильтрация в этой сети: блокируется имя " +
                "сайта или адрес, какие приёмы проходят, далеко ли фильтр, запоминает ли он попытки, сколько данных " +
                "пропускает. Идёт 5–10 минут (в плохой сети до 15), результат дописывается к отчёту. Запускайте её " +
                "после обычной проверки, в той сети, где сайты не открываются, и не гасите экран, пока она идёт."))
        labBtn = Ui.softButton(this, "Лаборатория сети") { startLab() }
        col.addView(labBtn)
        col.addView(Ui.softButton(this, "Скопировать отчёт") {
            val text = synchronized(report) { report.toString() }
            getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(ClipData.newPlainText("zapretdroid", text))
            Toast.makeText(this, "Скопировано", Toast.LENGTH_SHORT).show()
        })
        col.addView(Ui.spacer(this, 12))
        tv = Ui.mono(this)
        col.addView(Ui.card(this).apply { addView(tv) })
    }

    override fun onStart() {
        super.onStart()
        // A check started from an earlier copy of this screen may still be running; the screen
        // that is visible is the one that shows it.
        current = this
        tv.text = synchronized(report) { report.toString() }
        buttons(!running.get())
    }

    override fun onDestroy() {
        if (current === this) current = null
        super.onDestroy()
    }

    private fun line(s: String = "") {
        val text = synchronized(report) { report.append(s).append('\n'); report.toString() }
        handler.post { current?.tv?.text = text }
    }

    private fun start() {
        if (!running.compareAndSet(false, true)) return
        buttons(false)
        synchronized(report) { report.setLength(0) }
        val app = applicationContext
        Thread({
            safely("diag") { runAll(app) }
            running.set(false)
            handler.post { current?.buttons(true) }
        }, "diag").apply { isDaemon = true; start() }
    }

    private fun buttons(on: Boolean) {
        for (b in listOf(runBtn, labBtn)) { b.isEnabled = on; b.alpha = if (on) 1f else 0.5f }
    }

    /** The lab adds its findings to the report that is already on the screen. */
    private fun startLab() {
        if (!running.compareAndSet(false, true)) return
        buttons(false)
        val app = applicationContext
        Thread({
            safely("lab") {
                if (synchronized(report) { report.isNotEmpty() }) line()
                if (busy()) {
                    line("Приложение сейчас само проверяет сеть — жду, пока закончит (до пяти минут)…")
                    val until = android.os.SystemClock.elapsedRealtime() + 300_000
                    while (busy() && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(500)
                }
                // Two things measuring the same network at once would spoil each other's results.
                if (busy()) line("Приложение всё ещё занято проверкой или подбором способа обхода. Запустите лабораторию чуть позже.")
                else if (!io.github.evgeniy04.zapretdroid.engine.Lab.run(app) { line(it) }) line("Лаборатория уже идёт.")
            }
            running.set(false)
            handler.post { current?.buttons(true) }
        }, "lab").apply { isDaemon = true; start() }
    }

    private class Res(val ok: Boolean, val ms: Long, val note: String)

    /** Runs [block]; it returns a short note on success and throws on failure. */
    private fun timed(block: () -> String): Res {
        val t = System.nanoTime()
        return try {
            val note = block()
            Res(true, (System.nanoTime() - t) / 1_000_000, note)
        } catch (e: Throwable) {
            val what = if (e is WsHandshakeException) "HTTP ${e.status}" else e.javaClass.simpleName
            Res(false, (System.nanoTime() - t) / 1_000_000, what)
        }
    }

    private fun show(name: String, r: Res) {
        val note = if (r.note.isEmpty()) "" else " — ${r.note}"
        line("${if (r.ok) "[+]" else "[-]"} $name: ${r.ms} мс$note")
    }

    private fun check(name: String, block: () -> String) = show(name, timed(block))

    /** TLS handshake + HEAD straight from the app (outside the tunnel, without byedpi). */
    private fun directHttps(host: String, timeoutMs: Int = 5000): String {
        var stage = "DNS"
        var raw: Socket? = null
        var tls: Socket? = null
        try {
            val addr = InetAddress.getByName(host)
            stage = "TCP"
            raw = Net.connect(InetSocketAddress(addr, 443), timeoutMs)
            stage = "TLS"
            tls = Net.tls(raw, host, 443, verifyHost = true, timeoutMs = timeoutMs)
            stage = "HTTP"
            tls.getOutputStream().apply {
                write("HEAD / HTTP/1.1\r\nHost: $host\r\nUser-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n".toByteArray())
                flush()
            }
            val buf = ByteArray(5)
            var n = 0
            val i = tls.getInputStream()
            while (n < 5) { val k = i.read(buf, n, 5 - n); if (k < 0) break; n += k }
            if (n < 5) throw java.io.EOFException()
            return ""
        } catch (e: Exception) {
            throw RuntimeException("этап $stage: ${e.javaClass.simpleName}").also { it.stackTrace = emptyArray() }
        } finally {
            closeQuietly(tls, raw)
        }
    }

    private fun checkDirect(name: String, host: String) {
        val t = System.nanoTime()
        val r = try { directHttps(host); Res(true, (System.nanoTime() - t) / 1_000_000, "") } catch (e: Throwable) {
            Res(false, (System.nanoTime() - t) / 1_000_000, e.message ?: e.javaClass.simpleName)
        }
        show(name, r)
    }

    private fun stage(r: Probe.Result) = when (r.stage) {
        "" -> ""
        "DNS" -> "этап DNS: имя не получено"
        "proxy" -> "этап соединения: " + when (r.code) {
            4 -> "адрес не ответил byedpi"
            5 -> "адрес отказал в соединении"
            3 -> "сеть недоступна"
            -1 -> "byedpi не отвечает как SOCKS5"
            0 -> "byedpi не ответил на запрос соединения"
            else -> "byedpi не соединил (код ${r.code})"
        }
        "time" -> "нет результата"
        else -> "этап ${r.stage}"
    }

    /**
     * Opens one site of each kind through the running engine and prints one line per site. The
     * first connection to a site may take the engine a few tries; what matters is whether the
     * site opens after that, so a kind that failed is tried once more - on another name of the
     * kind ([sameNames]: on the same name, when the point is that very name). Returns the kinds
     * that did not open.
     */
    private fun throughEngine(
        e: io.github.evgeniy04.zapretdroid.engine.Engine, port: Int,
        picks: List<Pair<TestSites.Kind, String>>, sameNames: Boolean = false,
    ): List<TestSites.Kind> {
        val doh = e.doh
        val resolve: ((String) -> InetAddress?)? = if (doh != null) { h -> doh.lookup(h).firstOrNull() } else null
        val first = Probe.checkAll(port, picks.map { it.second }, 9000, resolve)
        val retry = picks.filterIndexed { i, _ -> !first[i].ok }.map { (k, h) -> k to (if (sameNames) h else k.next()) }
        val second = if (retry.isEmpty()) emptyList() else Probe.checkAll(port, retry.map { it.second }, 9000, resolve)
        val failed = ArrayList<TestSites.Kind>()
        picks.forEachIndexed { i, (k, h) ->
            val r = first[i]
            val j = retry.indexOfFirst { it.first === k }
            val s2 = if (j >= 0) second[j] else null
            when {
                r.ok -> show(h, Res(true, r.ms, ""))
                s2 != null && s2.ok -> show(h, Res(true, s2.ms, "со второй попытки${if (sameNames) "" else " (${retry[j].second})"}; первая: ${r.ms} мс, ${stage(r)}"))
                else -> {
                    failed += k
                    show(h, Res(false, (s2 ?: r).ms, stage(s2 ?: r) + if (s2 != null) "; первая попытка: ${r.ms} мс, ${stage(r)}" else ""))
                }
            }
        }
        return failed
    }

    private fun yn(b: Boolean) = if (b) "да" else "нет"

    private fun human(n: Long): String {
        var v = n.toDouble()
        for (u in listOf("Б", "КБ", "МБ", "ГБ")) {
            if (v < 1024) return String.format(java.util.Locale.US, "%.1f %s", v, u)
            v /= 1024
        }
        return String.format(java.util.Locale.US, "%.1f ТБ", v)
    }

    /** The app is busy re-tuning or replacing the engine: a report made now would describe a moving target. */
    private fun busy() = io.github.evgeniy04.zapretdroid.engine.Care.isRunning ||
        io.github.evgeniy04.zapretdroid.engine.StrategyTester.isRunning || ZapretVpnService.reloading ||
        io.github.evgeniy04.zapretdroid.engine.Lab.isRunning

    private fun runAll(ctx: android.content.Context) {
        val prefs = Prefs(ctx)
        val cm = ctx.getSystemService(ConnectivityManager::class.java)!!
        // A report describes a moving target while the app is still settling on this network:
        // a new engine after a change of network, the self-check that follows every start, a
        // search for a strategy.
        Controller.engine?.let { e0 ->
            if (e0.onOtherNetwork()) {
                line("Сеть только что сменилась — жду, пока движок обхода запустится заново…")
                Controller.onNetworkChanged()
                val until = android.os.SystemClock.elapsedRealtime() + 30_000
                while (Controller.engine === e0 && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(500)
            }
        }
        fun settling() = busy() || (prefs.healthChecks && Controller.vpnUp && Controller.engine != null && Health.checkedAt == 0L)
        if (settling()) {
            line("Приложение сейчас само проверяет сеть — жду, пока закончит (до двух минут)…")
            val until = android.os.SystemClock.elapsedRealtime() + 120_000
            while (settling() && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(500)
            line(if (settling()) "Не дождался — отчёт может быть неточным." else "Готово, начинаю.")
            line()
        }

        // ---- environment ----
        val ver = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
        line("ZapretDroid $ver · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}) · ${Build.MANUFACTURER} ${Build.MODEL}")
        val active = cm.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val lp = active?.let { cm.getLinkProperties(it) }
        val privateDns = when {
            Build.VERSION.SDK_INT < 28 || lp == null -> "?"
            lp.privateDnsServerName != null -> "задан сервер"
            lp.isPrivateDnsActive -> "авто (активен)"
            else -> "не активен"
        }
        line("Сеть: ${NetUtil.networkKey(ctx)}, интернет: ${yn(caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) == true)}, " +
            "проверена системой: ${yn(caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)}, " +
            "IPv6: ${yn(NetUtil.hasGlobalIpv6(ctx))}, частный DNS: $privateDns")
        line("Состояние: ${Controller.state}${if (Controller.detail.isNotEmpty()) " (${Controller.detail})" else ""}")
        if (Controller.warning.isNotEmpty()) line("Предупреждение: ${Controller.warning}")
        if (!Controller.vpnUp) {
            val kind = when (Controller.foreignVpnKind()) {
                Controller.VPN_VISIBLE -> "да, трафик приложения идёт через него"
                Controller.VPN_HIDDEN -> "да, но этому приложению он не виден"
                else -> "нет"
            }
            line("Другой VPN: $kind")
        }
        line("Компоненты: YouTube ${yn(prefs.sitesYoutube)}, Discord ${yn(prefs.sitesDiscord)}, другие сайты ${yn(prefs.sitesOther)}, " +
            "Telegram в VPN-подключении ${yn(prefs.tgEnabled)}, Telegram через прокси ${yn(prefs.mtprotoEnabled)}")
        line("Стратегия: ${EngineFiles.describe(prefs)}; приложения: ${prefs.appMode}; охват: ${prefs.scope}")
        line("DoH: ${yn(prefs.dohEnabled)}, запасной обычный DNS: ${yn(prefs.dnsPlainFallback)}; Telegram: ${yn(prefs.tgEnabled)}, " +
            "резерв CF: ${yn(prefs.cfProxy)}, порт 80: ${yn(prefs.cfAllowPlain)}; QUIC: ${yn(prefs.quicFake)}; IPv6: ${prefs.ipv6Mode}; зависшие соединения: ${yn(prefs.stallDetect)}")
        val checkedAgo = if (Health.checkedAt == 0L) "ещё не закончена" else "${(System.currentTimeMillis() - Health.checkedAt) / 1000} с назад"
        line("Самопроверка ($checkedAgo): сеть ${Health.net}, сайты ${Health.sitesOk}/${Health.sitesTotal}, страницы целиком: ${
            Health.cut.let { c -> if (c.isNotEmpty()) "обрыв у ${c.joinToString(", ")}" else if (Health.pagesAt == 0L) "не проверялись"
                else if (Health.pagesMeasured) "обрывов нет" else "ответы короткие, судить не по чему" }}, Telegram ${if (Health.tgChecked) Health.tgRoute ?: "нет пути" else "не проверялся"}")
        for (k in listOf("wifi", "cell", "eth", "other")) {
            val d = prefs.testDetailFor(k)
            if (d.isNotEmpty()) line("Подбор ($k): $d")
        }
        val pm = ctx.getSystemService(PowerManager::class.java)!!
        val notif = Build.VERSION.SDK_INT < 33 || ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        line("Без ограничений батареи: ${yn(pm.isIgnoringBatteryOptimizations(ctx.packageName))}; уведомления: ${yn(notif)}")

        // ---- engine ----
        line()
        line("== Движок ==")
        val engine = Controller.engine
        if (engine == null) {
            line(if (Controller.state == Controller.State.NO_TUNNEL) "[ ] VPN-подключение не используется: ни один включённый компонент в нём не нуждается"
                else "[-] обход не запущен — включите его и повторите проверку")
        } else {
            val by = engine.byedpi
            line("${if (by?.isAlive == true) "[+]" else "[-]"} byedpi: процесс ${if (by?.isAlive == true) "работает" else "не работает"}, " +
                "порт ${if (by != null && ByedpiProcess.portBusy(by.port)) "открыт" else "закрыт"}, " +
                "запущен ${(android.os.SystemClock.elapsedRealtime() - engine.startedAt) / 1000} с назад для сети «${EngineFiles.netKey}»" +
                if (engine.onOtherNetwork()) " — [-] а телефон уже в другой сети" else "")
            val stats = runCatching { TProxy.TProxyGetStats() }.getOrNull()
            line("${if (ZapretVpnService.tunnelHealthy()) "[+]" else "[-]"} туннель: ${if (ZapretVpnService.tunnelHealthy()) "работает" else "не работает"}" +
                (if (stats != null && stats.size >= 4) ", пакетов ↑ ${stats[0]} ↓ ${stats[2]}, данных ↑ ${human(stats[1])} ↓ ${human(stats[3])}" else ""))
            engine.doh?.let { line("    DNS-запросов: через DoH ${it.viaDoh.get()}, обычным DNS ${it.viaPlain.get()}, без ответа ${it.failed.get()}") }
            engine.bridge?.let { b ->
                line("    Telegram: подключений ${b.connectionsTotal.get()}, WebSocket ${b.connectionsWs.get()}, " +
                    "резерв ${b.connectionsFallback.get()}, напрямую ${b.connectionsPassthrough.get()}, ↑ ${human(b.bytesUp.get())} ↓ ${human(b.bytesDown.get())}")
            }
        }

        // ---- blocked services through the bypass ----
        // First of all, before anything in this report touches the blocked sites without a bypass.
        line()
        line("== Сайты через обход (byedpi) ==")
        // The engine may have been replaced while this report was being made (new strategy,
        // another network): the check is about the one that is running now.
        if (busy()) {
            val until = android.os.SystemClock.elapsedRealtime() + 60_000
            while (busy() && android.os.SystemClock.elapsedRealtime() < until) Thread.sleep(500)
        }
        val now = Controller.engine
        if (now !== engine) line("(пока шла проверка, движок был перезапущен: ${EngineFiles.describe(prefs)})")
        val port = if (Controller.vpnUp) now?.socksPort ?: 0 else 0
        if (port <= 0 || now == null) line("[-] обход не запущен")
        else {
            // A group of sites that is switched off, and with "only the listed sites" every
            // site outside the lists, is left alone by the engine by design: such sites are not
            // part of this check.
            val kinds = io.github.evgeniy04.zapretdroid.Components.kinds(prefs)
            val skipped = TestSites.ALL.filter { it !in kinds }
            if (skipped.isNotEmpty()) line("(${skipped.joinToString(", ") { it.id }} не проверяются: выключены в настройках или вне списков при охвате «только сайты из списков»)")
            val failed = if (kinds.isEmpty()) emptyList() else throughEngine(now, port, TestSites.pick(kinds))
            // What did not open: is it the strategy or the running engine? The same sites through
            // a separate byedpi that knows only the first strategy and remembers nothing.
            val first = if (EngineFiles.customArgs(prefs) == null) EngineFiles.chain(prefs).firstOrNull() else null
            if (failed.isNotEmpty() && first != null) {
                line("-- контроль: те же сайты через отдельный, только что запущенный byedpi с одним способом «${first.title}» --")
                val doh = now.doh
                val resolve: ((String) -> InetAddress?)? = if (doh != null) { h -> doh.lookup(h).firstOrNull() } else null
                // Other names of the same kinds: the ones above were just asked for twice.
                val c = StrategyTester.control(ctx, first, failed.map { it.next() }, resolve, 9000)
                if (c == null) line("[-] отдельный byedpi не запустился")
                else {
                    for (r in c) show(r.host, Res(r.ok, r.ms, if (r.ok) "" else stage(r)))
                    val opened = c.count { it.ok }
                    line(when {
                        opened == 0 -> "Вывод: сейчас эти сайты не открывает и сам способ — дело не в движке."
                        opened == c.size -> "Вывод: способ рабочий, а запущенный движок эти сайты не открыл — дело в движке."
                        else -> "Вывод: часть сайтов ($opened из ${c.size}) открывается отдельным byedpi и не открывается движком."
                    })
                }
            }
        }

        // ---- how much data gets through ----
        // "The site opens" above means the first bytes of the answer arrived. Some networks let
        // a foreign address send only the first kilobytes and then go silent.
        line()
        line("== Данные через обход ==")
        val dPort = if (Controller.vpnUp) Controller.engine?.socksPort ?: 0 else 0
        if (dPort <= 0) line("[-] обход не запущен")
        else {
            val doh = Controller.engine?.doh
            // Without the app's own DNS the system resolver is asked - only where the settings
            // allow a name to go out in clear text, and only for an IPv4 address.
            val plainAllowed = !prefs.dohEnabled || prefs.dnsPlainFallback
            val resolve: (String) -> InetAddress? = { h ->
                doh?.lookup(h)?.firstOrNull()
                    ?: if (doh == null && plainAllowed) runCatching { InetAddress.getAllByName(h).firstOrNull { it is java.net.Inet4Address } }.getOrNull() else null
            }
            val pages = listOfNotNull("www.youtube.com".takeIf { prefs.sitesYoutube }, "discord.com".takeIf { prefs.sitesDiscord })
            if (pages.isEmpty()) line("(проверять нечего: YouTube и Discord выключены в настройках)")
            for (h in pages) line("    $h: " + io.github.evgeniy04.zapretdroid.engine.Lab.fetch(h, dPort, resolve))
        }

        // ---- kind of network ----
        line()
        line("== Тип сети ==")
        val nc = NetCheck.classify()
        line(when (nc.kind) {
            NetCheck.Kind.OK -> "[+] обычная сеть: зарубежные сайты отвечают (${nc.foreignOk}/${NetCheck.FOREIGN.size}), российские ${nc.domesticOk}/${NetCheck.DOMESTIC.size}"
            NetCheck.Kind.WHITELIST -> "[-] похоже на «белый список»: российские сайты отвечают (${nc.domesticOk}/${NetCheck.DOMESTIC.size}), " +
                "зарубежные — ни один (0/${NetCheck.FOREIGN.size}). Обход с телефона в таком режиме невозможен"
            NetCheck.Kind.NO_INTERNET -> "[-] не отвечает ни один сайт: интернета нет"
        })

        // ---- plain connectivity ----
        line()
        line("== Интернет без обхода (напрямую из приложения) ==")
        checkDirect("ya.ru", "ya.ru")
        checkDirect("www.google.com", "www.google.com")
        checkDirect("github (списки доменов)", "raw.githubusercontent.com")

        // ---- DNS ----
        line()
        line("== DNS ==")
        check("системный DNS") { InetAddress.getAllByName("example.com").size.toString() + " адр." }
        check("обычный DNS 8.8.8.8") {
            val d = DohServer(emptyList(), listOf("8.8.8.8"))
            try { d.lookup("example.com").also { if (it.isEmpty()) throw java.io.IOException("нет ответа") }.size.toString() + " адр." } finally { d.stop() }
        }
        for (ep in DohServer.parseEndpoints(prefs.dohEndpoints).ifEmpty { DohServer.DEFAULT_ENDPOINTS }) {
            check("DoH ${ep.removePrefix("https://").substringBefore('/')}") {
                val d = DohServer(listOf(ep), emptyList())
                try { d.lookup("example.com").also { if (it.isEmpty()) throw java.io.IOException("нет ответа") }.size.toString() + " адр." } finally { d.stop() }
            }
        }

        // ---- Telegram ----
        line()
        line("== Telegram ==")
        check("прямое соединение с DC2") {
            Net.connect(InetSocketAddress(InetAddress.getByName(TelegramNet.DC_DEFAULT_IPS.getValue(2)), 443), 5000).close(); ""
        }
        val wsIp = prefs.tgDcRedirects.substringAfter(':', "149.154.167.220").substringBefore(',').trim().ifEmpty { "149.154.167.220" }
        fun wsCheck(sni: String?): String {
            val ws = RawWebSocket.connect(wsIp, "kws2.web.telegram.org", sni = sni, timeoutMs = 6000)
            try { return if (TgProbe.carriesData(ws, 2)) "данные идут" else throw java.io.IOException("соединение есть, данные не идут") } finally { ws.close() }
        }
        check("WebSocket (обычный)") { wsCheck(null) }
        check("WebSocket (с подменой SNI)") { wsCheck(WsPool.FRONTING_SNI) }
        if (engine == null) {
            // Without the engine the app's own encrypted DNS is not running, and the names of the
            // fallback domains are never sent to the network's DNS.
            line("[ ] резерв через Cloudflare: проверяется только при включённом обходе")
        } else {
            // record = false: a diagnostic must not change what the running bridge has learnt.
            check("резерв через Cloudflare (TLS, порт 443)") {
                val c = CfProxy.connect(2, allowPlain = false, record = false) ?: throw java.io.IOException("ни один домен не ответил")
                try { if (TgProbe.carriesData(c.ws, 2)) "данные идут" else throw java.io.IOException("соединение есть, данные не идут") } finally { c.ws.close() }
            }
            if (!prefs.cfAllowPlain) line("[ ] резерв через Cloudflare (порт 80): выключен в настройках")
            else check("резерв через Cloudflare (порт 80)") {
                val c = CfProxy.connect(2, allowPlain = true, plainOnly = true, record = false) ?: throw java.io.IOException("ни один домен не ответил")
                try { if (TgProbe.carriesData(c.ws, 2)) "данные идут" else throw java.io.IOException("соединение есть, данные не идут") } finally { c.ws.close() }
            }
        }

        // ---- Telegram through the local proxy ----
        if (prefs.mtprotoEnabled) {
            val tp = io.github.evgeniy04.zapretdroid.engine.TgProxy
            val pb = tp.bridge
            line("${if (tp.isRunning) "[+]" else "[-]"} прокси для Telegram: " + when {
                tp.isRunning && pb != null -> "работает на порту ${tp.port}; подключений ${pb.connectionsTotal.get()}, WebSocket ${pb.connectionsWs.get()}, " +
                    "резерв ${pb.connectionsFallback.get()}, ↑ ${human(pb.bytesUp.get())} ↓ ${human(pb.bytesDown.get())}"
                else -> "не запущен" + (tp.error?.let { " ($it)" } ?: if (prefs.enabled) "" else " (приложение выключено)")
            })
            if (tp.isRunning && pb != null && pb.connectionsTotal.get() == 0L)
                line("    с последнего запуска прокси к нему никто не подключался" +
                    if (prefs.tgProxyLinked) "" else ": Telegram нужно один раз подключить к нему кнопкой в настройках")
        }

        // ---- blocked services ----
        line()
        line("== Сайты без обхода ==")
        val plainPicks = TestSites.pick(TestSites.ALL)
        val targets = plainPicks.map { it.second }
        val pool = Executors.newFixedThreadPool(targets.size)
        try {
            val fs = pool.invokeAll(targets.map { h ->
                Callable {
                    val t = System.nanoTime()
                    try { directHttps(h); Res(true, (System.nanoTime() - t) / 1_000_000, "") } catch (e: Throwable) {
                        Res(false, (System.nanoTime() - t) / 1_000_000, e.message ?: e.javaClass.simpleName)
                    }
                }
            }, 30, TimeUnit.SECONDS)
            fs.forEachIndexed { i, f -> show(targets[i], runCatching { f.get() }.getOrElse { Res(false, 0, "нет результата") }) }
        } finally { pool.shutdownNow() }

        line()
        line("== Обход ещё раз, после проверки «без обхода» ==")
        // The same sites were just asked for without any bypass, name in clear. If the bypass
        // opened them before that and does not now, the network remembers such attempts.
        val later = Controller.engine
        val laterPort = if (Controller.vpnUp) later?.socksPort ?: 0 else 0
        if (laterPort <= 0) line("[-] обход не запущен")
        else {
            if (later !== engine) line("(движок за время проверки был запущен заново)")
            val again = io.github.evgeniy04.zapretdroid.Components.quickKinds(prefs)
            if (again.isEmpty()) line("(проверять нечего: YouTube и Discord выключены в настройках)")
            else throughEngine(later!!, laterPort, plainPicks.filter { it.first in again }, sameNames = true)
        }

        // ---- log ----
        line()
        line("== Журнал (последние события) ==")
        line(AppLog.dump().lines().takeLast(40).joinToString("\n").ifEmpty { "(пусто)" })
        val by = Controller.engine?.byedpi?.lastLines().orEmpty()
        if (by.isNotEmpty()) { line("-- byedpi (последние сообщения движка, который работает сейчас) --"); line(by.joinToString("\n")) }
        line()
        line("Готово.")
    }
}
