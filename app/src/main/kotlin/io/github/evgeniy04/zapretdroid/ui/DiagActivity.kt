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
    private val handler = Handler(Looper.getMainLooper())
    private val report = StringBuilder()
    private val running = AtomicBoolean(false)
    private lateinit var tv: TextView
    private lateinit var runBtn: TextView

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
        col.addView(Ui.softButton(this, "Скопировать отчёт") {
            val text = synchronized(report) { report.toString() }
            getSystemService(ClipboardManager::class.java)!!.setPrimaryClip(ClipData.newPlainText("zapretdroid", text))
            Toast.makeText(this, "Скопировано", Toast.LENGTH_SHORT).show()
        })
        col.addView(Ui.spacer(this, 12))
        tv = Ui.mono(this)
        col.addView(Ui.card(this).apply { addView(tv) })
    }

    private fun line(s: String = "") {
        val text = synchronized(report) { report.append(s).append('\n'); report.toString() }
        handler.post { tv.text = text }
    }

    private fun start() {
        if (!running.compareAndSet(false, true)) return
        runBtn.isEnabled = false
        runBtn.alpha = 0.5f
        synchronized(report) { report.setLength(0) }
        val app = applicationContext
        Thread({
            safely("diag") { runAll(app) }
            running.set(false)
            handler.post { runBtn.isEnabled = true; runBtn.alpha = 1f }
        }, "diag").apply { isDaemon = true; start() }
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
     * Opens [hosts] through the running engine and prints one line per site. The first
     * connection to a site may take the engine a few tries; what matters is whether the site
     * opens after that, so what failed is tried once more. Returns the sites that did not open.
     */
    private fun throughEngine(e: io.github.evgeniy04.zapretdroid.engine.Engine, port: Int, hosts: List<String>): List<String> {
        val doh = e.doh
        val resolve: ((String) -> InetAddress?)? = if (doh != null) { h -> doh.lookup(h).firstOrNull() } else null
        val first = Probe.checkAll(port, hosts, 9000, resolve)
        val again = first.filter { !it.ok }.map { it.host }
        val second = if (again.isEmpty()) emptyMap() else Probe.checkAll(port, again, 9000, resolve).associateBy { it.host }
        val failed = ArrayList<String>()
        for (r in first) {
            val s = second[r.host]
            when {
                r.ok -> show(r.host, Res(true, r.ms, ""))
                s != null && s.ok -> show(r.host, Res(true, s.ms, "со второй попытки (первая: ${r.ms} мс, ${stage(r)})"))
                else -> {
                    failed += r.host
                    show(r.host, Res(false, (s ?: r).ms, stage(s ?: r) + if (s != null) "; первая попытка: ${r.ms} мс, ${stage(r)}" else ""))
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
        io.github.evgeniy04.zapretdroid.engine.StrategyTester.isRunning || ZapretVpnService.reloading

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
        line("Стратегия: ${EngineFiles.describe(prefs)}; приложения: ${prefs.appMode}; охват: ${prefs.scope}")
        line("DoH: ${yn(prefs.dohEnabled)}, запасной обычный DNS: ${yn(prefs.dnsPlainFallback)}; Telegram: ${yn(prefs.tgEnabled)}, " +
            "резерв CF: ${yn(prefs.cfProxy)}, порт 80: ${yn(prefs.cfAllowPlain)}; QUIC: ${yn(prefs.quicFake)}; IPv6: ${prefs.ipv6Mode}")
        val checkedAgo = if (Health.checkedAt == 0L) "ещё не закончена" else "${(System.currentTimeMillis() - Health.checkedAt) / 1000} с назад"
        line("Самопроверка ($checkedAgo): сеть ${Health.net}, сайты ${Health.sitesOk}/${Health.sitesTotal}, Telegram ${if (Health.tgChecked) Health.tgRoute ?: "нет пути" else "не проверялся"}")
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
            line("[-] обход не запущен — включите его и повторите проверку")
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
        val targets = Probe.DEFAULT_TARGETS + Probe.EXTRA_TARGETS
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
            val failed = throughEngine(now, port, targets)
            // What did not open: is it the strategy or the running engine? The same sites through
            // a separate byedpi that knows only the first strategy and remembers nothing.
            val first = if (EngineFiles.customArgs(prefs) == null) EngineFiles.chain(prefs).firstOrNull() else null
            if (failed.isNotEmpty() && first != null) {
                line("-- контроль: те же сайты через отдельный, только что запущенный byedpi с одним способом «${first.title}» --")
                val doh = now.doh
                val resolve: ((String) -> InetAddress?)? = if (doh != null) { h -> doh.lookup(h).firstOrNull() } else null
                val c = StrategyTester.control(ctx, first, failed, resolve, 9000)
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

        // ---- blocked services ----
        line()
        line("== Сайты без обхода ==")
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
            throughEngine(later!!, laterPort, StrategyTester.QUICK)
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
