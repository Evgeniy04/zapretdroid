package io.github.evgeniy04.zapretdroid.ui

import android.app.Activity
import android.os.Bundle
import android.widget.ArrayAdapter
import android.widget.Spinner
import android.widget.Toast
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiConfig
import io.github.evgeniy04.zapretdroid.core.dpi.Strategies
import io.github.evgeniy04.zapretdroid.core.net.Cidr
import io.github.evgeniy04.zapretdroid.core.tg.TgConfig

class SettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Настройки"
        val p = Prefs(this)
        val col = Ui.screen(this)

        // ---- DPI ----
        val dpi = Ui.card(this)
        dpi.addView(Ui.title(this, "Обход DPI", 17f))
        dpi.addView(Ui.text(this, "Стратегия:"))
        val modes = listOf("auto") + Strategies.all.map { it.id } + "custom"
        val labels = listOf("Авто (подбор и резервные стратегии)") +
            Strategies.all.map { "${it.title} — как ${it.basedOn}" } + "Свои аргументы byedpi"
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        spinner.setSelection(modes.indexOf(p.strategyMode).coerceAtLeast(0))
        dpi.addView(spinner)
        dpi.addView(Ui.text(this, "Свои аргументы byedpi (для режима «Свои аргументы», заменяют TCP-стратегию):", 13f))
        val custom = Ui.edit(this, p.customArgs, "например: --disorder 1 --tlsrec 1+s")
        dpi.addView(custom)
        val quic = Ui.check(this, "Фейки QUIC (UDP 443) — профиль «Domain Quic»", p.quicFake)
        val voice = Ui.check(this, "Голос Discord (UDP 19294-19344, 50000-50100)", p.discordVoice)
        val all = Ui.check(this, "Применять обход ко всем сайтам, а не только к спискам", p.allHosts)
        val health = Ui.check(this, "Проверять работу и подбирать стратегию заново при сбоях", p.healthChecks)
        listOf(quic, voice, all, health).forEach { dpi.addView(it) }
        col.addView(dpi)

        // ---- lists ----
        val lists = Ui.card(this)
        lists.addView(Ui.title(this, "Списки доменов", 17f))
        lists.addView(Ui.text(this, "Свои домены для обхода (по одному в строке; поддомены включаются):", 13f))
        val userHosts = Ui.edit(this, p.userHosts, "example.com", multiline = true)
        lists.addView(userHosts)
        lists.addView(Ui.text(this, "Домены-исключения (обход к ним не применяется):", 13f))
        val userExcl = Ui.edit(this, p.userExclude, "bank.ru", multiline = true)
        lists.addView(userExcl)
        val autoUpd = Ui.check(this, "Еженедельно обновлять списки из репозитория zapret-discord-youtube", p.autoUpdateLists)
        lists.addView(autoUpd)
        col.addView(lists)

        // ---- network ----
        val net = Ui.card(this)
        net.addView(Ui.title(this, "Сеть", 17f))
        val doh = Ui.check(this, "Шифровать DNS (DNS-over-HTTPS)", p.dohEnabled)
        net.addView(doh)
        net.addView(Ui.text(this, "Серверы DoH (https://IP/путь, через запятую):", 13f))
        val dohUrls = Ui.edit(this, p.dohEndpoints, "https://8.8.8.8/dns-query")
        net.addView(dohUrls)
        net.addView(Ui.text(this, "Обычные DNS-серверы (используются, если DoH выключен или недоступен):", 13f))
        val dns = Ui.edit(this, p.dnsServers, "8.8.8.8, 8.8.4.4")
        net.addView(dns)
        val dnsFallback = Ui.check(this, "Если DoH недоступен — использовать обычный DNS (без шифрования)", p.dnsPlainFallback)
        net.addView(dnsFallback)
        net.addView(Ui.text(this,
            "С выключенной галочкой запросы никогда не уходят в открытом виде, но при блокировке DoH-серверов сайты перестанут открываться.", 12f))
        val v6 = Ui.check(this, "Разрешить IPv6 (если сеть его поддерживает)", p.ipv6Mode == "auto")
        net.addView(v6)
        val hiddenVpn = Ui.check(this, "Не ждать VPN, который не касается этого приложения", p.ignoreHiddenVpn)
        net.addView(hiddenVpn)
        net.addView(Ui.text(this,
            "Для VPN рабочего профиля: он работает отдельно и обходу не мешает. Не включайте, если пользуетесь обычным VPN, " +
                "в котором ZapretDroid добавлен в исключения, — тогда при включении обхода такой VPN будет отключён.", 12f))
        col.addView(net)

        // ---- telegram ----
        val tg = Ui.card(this)
        tg.addView(Ui.title(this, "Telegram (tg-ws-proxy)", 17f))
        val tgOn = Ui.check(this, "Ускорять Telegram автоматически (через туннель)", p.tgEnabled)
        tg.addView(tgOn)
        tg.addView(Ui.text(this, "DC → IP для WebSocket (как --dc-ip в tg-ws-proxy):", 13f))
        val dc = Ui.edit(this, p.tgDcRedirects, Prefs.DEFAULT_DC)
        tg.addView(dc)
        val cf = Ui.check(this, "Резерв через Cloudflare-прокси (как в tg-ws-proxy)", p.cfProxy)
        tg.addView(cf)
        tg.addView(Ui.text(this,
            "Сообщения Telegram зашифрованы самим Telegram (MTProto); резервные узлы видят только зашифрованный поток.", 12f))
        val mt = Ui.check(this, "Локальный MTProto-прокси (для ручной настройки в Telegram)", p.mtprotoEnabled)
        tg.addView(mt)
        tg.addView(Ui.text(this, "Порт MTProto-прокси:", 13f))
        val mtPort = Ui.edit(this, p.mtprotoPort.toString(), "1443", number = true)
        tg.addView(mtPort)
        col.addView(tg)

        col.addView(Ui.button(this, "Сохранить") {
            val dnsOk = dns.text.toString().split(',', ' ', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                .all { Cidr.parseLiteral(it) != null }
            if (!dnsOk) { Toast.makeText(this, "Некорректный DNS-сервер", Toast.LENGTH_SHORT).show(); return@button }
            val dcText = dc.text.toString().trim()
            if (dcText.isNotEmpty() && TgConfig.parseDcRedirects(dcText).isEmpty()) {
                Toast.makeText(this, "Формат DC → IP: 2:149.154.167.220,4:149.154.167.220", Toast.LENGTH_LONG).show(); return@button
            }
            val port = mtPort.text.toString().toIntOrNull()
            if (port == null || port !in 1024..65535) {
                Toast.makeText(this, "Порт должен быть 1024–65535", Toast.LENGTH_SHORT).show(); return@button
            }
            val customText = custom.text.toString().trim()
            val rejected = ByedpiConfig.sanitizeCustomArgs(ByedpiConfig.splitArgs(customText)).rejected
            if (modes[spinner.selectedItemPosition] == "custom" && rejected.isNotEmpty()) {
                Toast.makeText(this, "Недопустимые параметры: ${rejected.joinToString(" ")}. Разрешены только параметры стратегии " +
                    "(--split, --disorder, --fake, --tlsrec, --oob…).", Toast.LENGTH_LONG).show()
                return@button
            }
            val oldDns = p.dnsServers + p.dohEnabled + p.dohEndpoints + p.dnsPlainFallback; val oldV6 = p.ipv6Mode; val oldTg = p.tgEnabled; val oldDc = p.tgDcRedirects
            val oldCf = p.cfProxy; val oldMt = p.mtprotoEnabled; val oldPort = p.mtprotoPort
            p.strategyMode = modes[spinner.selectedItemPosition]
            p.customArgs = customText
            p.quicFake = quic.isChecked
            p.discordVoice = voice.isChecked
            p.allHosts = all.isChecked
            p.healthChecks = health.isChecked
            p.userHosts = userHosts.text.toString()
            p.userExclude = userExcl.text.toString()
            p.autoUpdateLists = autoUpd.isChecked
            p.dnsServers = dns.text.toString().trim()
            p.dohEnabled = doh.isChecked
            p.dohEndpoints = dohUrls.text.toString().trim()
            p.dnsPlainFallback = dnsFallback.isChecked
            val hiddenChanged = p.ignoreHiddenVpn != hiddenVpn.isChecked
            p.ignoreHiddenVpn = hiddenVpn.isChecked
            p.ipv6Mode = if (v6.isChecked) "auto" else "off"
            p.tgEnabled = tgOn.isChecked
            p.tgDcRedirects = dcText
            p.cfProxy = cf.isChecked
            p.mtprotoEnabled = mt.isChecked
            p.mtprotoPort = port
            val full = oldDns != p.dnsServers + p.dohEnabled + p.dohEndpoints + p.dnsPlainFallback || oldV6 != p.ipv6Mode || oldTg != p.tgEnabled || oldDc != p.tgDcRedirects ||
                oldCf != p.cfProxy || oldMt != p.mtprotoEnabled || oldPort != p.mtprotoPort
            if (full) Controller.reloadConfig() else Controller.reloadDesync()
            if (hiddenChanged) Controller.evaluate()
            Toast.makeText(this, "Сохранено", Toast.LENGTH_SHORT).show()
            finish()
        })
    }
}
