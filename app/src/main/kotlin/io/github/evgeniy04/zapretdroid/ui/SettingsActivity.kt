package io.github.evgeniy04.zapretdroid.ui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.ArrayAdapter
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.Spinner
import android.widget.Toast
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiConfig
import io.github.evgeniy04.zapretdroid.core.dpi.SCOPE_ALL
import io.github.evgeniy04.zapretdroid.core.dpi.SCOPE_LIST
import io.github.evgeniy04.zapretdroid.core.dpi.SCOPE_SMART
import io.github.evgeniy04.zapretdroid.core.dpi.Strategies
import io.github.evgeniy04.zapretdroid.core.net.Cidr
import io.github.evgeniy04.zapretdroid.core.net.DohServer
import io.github.evgeniy04.zapretdroid.core.tg.TgConfig
import io.github.evgeniy04.zapretdroid.engine.ListUpdater
import io.github.evgeniy04.zapretdroid.safely

/**
 * Settings. The few things an ordinary user may want are at the top; everything technical is
 * folded away under "advanced" and has working defaults.
 */
class SettingsActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = Prefs(this)
        var save: () -> Unit = {}
        val col = Ui.screen(this, "Настройки", Ui.button(this, "Сохранить") { save() })

        // ---- main: the components, each switched on and off on its own ----
        col.addView(Ui.section(this, "Сайты"))
        val comp = Ui.card(this)
        val sitesYt = Ui.toggle(this, "YouTube", "Видео, картинки и сервисы Google из списка", p.sitesYoutube)
        val sitesDs = Ui.toggle(this, "Discord", "Сайт, приложение и голосовые каналы", p.sitesDiscord)
        val sitesOther = Ui.toggle(this, "Другие заблокированные сайты",
            "Приложение само замечает блокировку и включает обход. Сюда же относятся «Свои сайты»", p.sitesOther)
        comp.addView(sitesYt.view)
        comp.addView(Ui.divider(this))
        comp.addView(sitesDs.view)
        comp.addView(Ui.divider(this))
        comp.addView(sitesOther.view)
        comp.addView(Ui.hint(this,
            "Обход для сайтов работает через VPN-подключение ZapretDroid. Android разрешает только один VPN одновременно: " +
                "пока включён другой VPN, обход для сайтов ждёт. Обычные сайты и банки открываются напрямую."))
        col.addView(comp)

        col.addView(Ui.section(this, "Telegram"))
        val tgCard = Ui.card(this)
        val tgModes = listOf(
            "Выключен",
            "Автоматически — ничего настраивать не нужно",
            "Через встроенный прокси — работает и при другом VPN",
        )
        val tgGroup = RadioGroup(this)
        val tgNow = if (p.mtprotoEnabled) 2 else if (p.tgEnabled) 1 else 0
        tgModes.forEachIndexed { i, label ->
            tgGroup.addView(RadioButton(this).apply {
                this.id = 300 + i
                text = label
                textSize = 16f
                setTextColor(Ui.palette(this@SettingsActivity).text)
                isChecked = tgNow == i
                minHeight = Ui.dp(this@SettingsActivity, 44)
            })
        }
        tgCard.addView(tgGroup)
        tgCard.addView(Ui.hint(this,
            "«Автоматически» работает внутри VPN-подключения ZapretDroid и встаёт на паузу вместе с ним, когда включён другой VPN. " +
                "В режиме прокси Telegram подключается к ZapretDroid сам и от VPN-подключения не зависит. Выберите его, сохраните, " +
                "включите ZapretDroid и нажмите кнопку ниже — Telegram предложит добавить прокси (один раз). " +
                "Если потом выключите ZapretDroid, отключите прокси и в Telegram."))
        tgCard.addView(Ui.softButton(this, "Подключить Telegram к прокси") {
            if (!p.mtprotoEnabled) toast("Сначала выберите «Через встроенный прокси» и нажмите «Сохранить»")
            else io.github.evgeniy04.zapretdroid.engine.TgProxy.openInTelegram(this)
        })
        col.addView(tgCard)

        val basics = Ui.card(this)
        val doh = Ui.toggle(this, "Шифровать DNS", "Оператор не видит, какие сайты вы открываете, и не может подменить ответ", p.dohEnabled)
        basics.addView(doh.view)
        basics.addView(Ui.divider(this))
        basics.addView(Ui.navRow(this, "Приложения", "Выбрать, какие приложения работают через обход") {
            startActivity(Intent(this, AppsActivity::class.java))
        })
        col.addView(basics)

        col.addView(Ui.section(this, "Свои сайты"))
        val sites = Ui.card(this)
        sites.addView(Ui.hint(this, "Если какой-то сайт не открывается — добавьте его сюда, по одному в строке. Поддомены учитываются сами. " +
            "Работают, когда включены «Другие заблокированные сайты»."))
        val userHosts = Ui.edit(this, p.userHosts, "example.com", multiline = true)
        sites.addView(userHosts)
        col.addView(sites)

        col.addView(Ui.section(this, "Помощь"))
        val help = Ui.card(this)
        help.addView(Ui.navRow(this, "Диагностика", "Отчёт о том, что работает в вашей сети") {
            startActivity(Intent(this, DiagActivity::class.java))
        })
        help.addView(Ui.divider(this))
        help.addView(Ui.navRow(this, "Журнал событий") { startActivity(Intent(this, LogActivity::class.java)) })
        help.addView(Ui.divider(this))
        help.addView(Ui.navRow(this, "Обновить списки сайтов", "Обычно обновляются сами раз в неделю") { updateLists() })
        col.addView(help)

        // ---- advanced ----
        val adv = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        lateinit var advButton: android.widget.TextView
        advButton = Ui.softButton(this, "Показать расширенные настройки") {
            val show = adv.visibility != View.VISIBLE
            adv.visibility = if (show) View.VISIBLE else View.GONE
            advButton.text = if (show) "Скрыть расширенные настройки" else "Показать расширенные настройки"
        }
        col.addView(advButton)
        col.addView(Ui.spacer(this, 8))
        col.addView(adv)

        adv.addView(Ui.section(this, "Способ обхода"))
        val dpi = Ui.card(this)
        val modes = listOf("auto") + Strategies.all.map { it.id } + "custom"
        val labels = listOf("Автоматически (рекомендуется)") + Strategies.all.map { it.title } + "Свои параметры byedpi"
        val spinner = Spinner(this)
        spinner.adapter = ArrayAdapter(this, android.R.layout.simple_spinner_dropdown_item, labels)
        spinner.setSelection(modes.indexOf(p.strategyMode).coerceAtLeast(0))
        dpi.addView(spinner)
        dpi.addView(Ui.hint(this, "Для «Других заблокированных сайтов» обход включается:"))
        val scopes = listOf(
            SCOPE_SMART to "Когда сайт оказался заблокирован (рекомендуется)",
            SCOPE_LIST to "Только для сайтов из списков и своих сайтов",
            SCOPE_ALL to "Для всех сайтов подряд",
        )
        val scopeGroup = RadioGroup(this)
        scopes.forEachIndexed { i, (id, label) ->
            scopeGroup.addView(RadioButton(this).apply {
                this.id = 200 + i
                text = label
                textSize = 16f
                setTextColor(Ui.palette(this@SettingsActivity).text)
                isChecked = p.scope == id
                minHeight = Ui.dp(this@SettingsActivity, 44)
            })
        }
        dpi.addView(scopeGroup)
        dpi.addView(Ui.hint(this, "В автоматическом режиме приложение само проверяет ${Strategies.all.size} способов и выбирает подходящие для каждой сети."))
        dpi.addView(Ui.hint(this, "Свои параметры byedpi (для режима «Свои параметры»):"))
        val custom = Ui.edit(this, p.customArgs, "--disorder 1 --tlsrec 1+s")
        dpi.addView(custom)
        val health = Ui.toggle(this, "Следить за работой", "Проверять обход и подбирать другой способ, если он перестал работать", p.healthChecks)
        val quic = Ui.toggle(this, "Обход для QUIC", "Протокол, которым пользуются YouTube и Google (UDP 443)", p.quicFake)
        val stall = Ui.toggle(this, "Замечать зависшие соединения",
            "Если сервер молчит или ответ оборвался на первых килобайтах, перейти на запасной способ обхода для этого адреса", p.stallDetect)
        val voice = Ui.toggle(this, "Голосовые каналы Discord", null, p.discordVoice)
        val autoUpd = Ui.toggle(this, "Обновлять списки сайтов", "Раз в неделю, из репозитория zapret-discord-youtube на GitHub", p.autoUpdateLists)
        listOf(health, quic, stall, voice, autoUpd).forEach { dpi.addView(it.view) }
        dpi.addView(Ui.hint(this, "Сайты-исключения — обход для них не включается (если сайт не делит адрес с заблокированным):"))
        val userExcl = Ui.edit(this, p.userExclude, "bank.ru", multiline = true)
        dpi.addView(userExcl)
        adv.addView(dpi)

        adv.addView(Ui.section(this, "Сеть"))
        val net = Ui.card(this)
        net.addView(Ui.hint(this, "Серверы шифрованного DNS (https://IP/путь, через запятую). По умолчанию — Google, Cloudflare и Quad9:"))
        val dohUrls = Ui.edit(this, p.dohEndpoints, DohServer.DEFAULT_ENDPOINTS.first())
        net.addView(dohUrls)
        net.addView(Ui.hint(this, "Обычные DNS-серверы:"))
        val dns = Ui.edit(this, p.dnsServers, "8.8.8.8, 8.8.4.4")
        net.addView(dns)
        val dnsFallback = Ui.toggle(this, "Запасной обычный DNS",
            "Если шифрованный DNS заблокирован — использовать обычный. Без этого запросы никогда не уходят открыто, но сайты могут перестать открываться",
            p.dnsPlainFallback)
        val v6 = Ui.toggle(this, "IPv6", "Выключен по умолчанию: обход через IPv6 работает ненадёжно", p.ipv6Mode == "auto")
        val hiddenVpn = Ui.toggle(this, "Не ждать VPN рабочего профиля",
            "Не включайте, если пользуетесь обычным VPN, в котором ZapretDroid добавлен в исключения: при включении обхода такой VPN будет отключён",
            p.ignoreHiddenVpn)
        listOf(dnsFallback, v6, hiddenVpn).forEach { net.addView(it.view) }
        adv.addView(net)

        adv.addView(Ui.section(this, "Telegram"))
        val tg = Ui.card(this)
        tg.addView(Ui.hint(this, "Адреса для прямого подключения (номер дата-центра:IP, как --dc-ip в tg-ws-proxy):"))
        val dc = Ui.edit(this, p.tgDcRedirects, Prefs.DEFAULT_DC)
        tg.addView(dc)
        val cf = Ui.toggle(this, "Запасной путь через Cloudflare", "Используется, когда прямое подключение к Telegram закрыто (как в tg-ws-proxy)", p.cfProxy)
        val cfPlain = Ui.toggle(this, "Запасной путь без TLS (порт 80)",
            "Во многих мобильных сетях работает только он. Переписка остаётся зашифрованной самим Telegram; снаружи видно лишь, что это Telegram",
            p.cfAllowPlain)
        listOf(cf, cfPlain).forEach { tg.addView(it.view) }
        tg.addView(Ui.hint(this, "Порт встроенного прокси для Telegram (после смены подключите Telegram к прокси заново):"))
        val mtPort = Ui.edit(this, p.mtprotoPort.toString(), "1443", number = true)
        tg.addView(mtPort)
        adv.addView(tg)

        val ver = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: ""
        col.addView(Ui.hint(this, "ZapretDroid $ver · открытый исходный код, лицензия MIT").apply { gravity = android.view.Gravity.CENTER })

        save = save@{
            val dnsOk = dns.text.toString().split(',', ' ', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                .all { Cidr.parseLiteral(it) != null }
            if (!dnsOk) { toast("Обычный DNS-сервер нужно указать IP-адресом"); return@save }
            val dohText = dohUrls.text.toString().trim()
            if (dohText.isNotEmpty() && DohServer.parseEndpoints(dohText).isEmpty()) {
                toast("Серверы шифрованного DNS указываются так: https://8.8.8.8/dns-query"); return@save
            }
            val dcText = dc.text.toString().trim()
            if (dcText.isNotEmpty() && TgConfig.parseDcRedirects(dcText).isEmpty()) {
                toast("Формат адресов Telegram: 2:149.154.167.220,4:149.154.167.220"); return@save
            }
            val port = mtPort.text.toString().toIntOrNull()
            if (port == null || port !in 1024..65535) { toast("Порт должен быть от 1024 до 65535"); return@save }
            val mode = modes[spinner.selectedItemPosition.coerceIn(0, modes.size - 1)]
            val customText = custom.text.toString().trim()
            val rejected = ByedpiConfig.sanitizeCustomArgs(ByedpiConfig.splitArgs(customText)).rejected
            if (mode == "custom" && rejected.isNotEmpty()) {
                toast("Недопустимые параметры: ${rejected.joinToString(" ")}. Разрешены только параметры способа обхода " +
                    "(--split, --disorder, --fake, --tlsrec, --oob…).")
                return@save
            }
            if (mode == "custom" && customText.isEmpty()) { toast("Введите параметры byedpi или выберите другой способ"); return@save }

            // What the VPN interface itself is built from ...
            fun vpnKey() = listOf(p.dnsServers, p.dohEnabled).joinToString("|")
            // ... and what only the engine behind it reads when it starts.
            fun engineKey() = listOf(p.dohEndpoints, p.dnsPlainFallback, p.ipv6Mode, p.tgEnabled,
                p.tgDcRedirects, p.cfProxy, p.cfAllowPlain, p.scope, p.strategyMode,
                p.customArgs, p.quicFake, p.stallDetect, p.discordVoice, p.userHosts, p.userExclude,
                p.sitesYoutube, p.sitesDiscord, p.sitesOther).joinToString("|")
            val vpnBefore = vpnKey()
            val engineBefore = engineKey()
            val hiddenChanged = p.ignoreHiddenVpn != hiddenVpn.isChecked
            p.scope = scopes[(scopeGroup.checkedRadioButtonId - 200).coerceIn(0, scopes.size - 1)].first
            p.strategyMode = mode
            p.customArgs = customText
            p.quicFake = quic.isChecked
            p.stallDetect = stall.isChecked
            p.discordVoice = voice.isChecked
            p.healthChecks = health.isChecked
            p.userHosts = userHosts.text.toString()
            p.userExclude = userExcl.text.toString()
            p.autoUpdateLists = autoUpd.isChecked
            p.dnsServers = dns.text.toString().trim()
            p.dohEnabled = doh.isChecked
            p.dohEndpoints = dohText
            p.dnsPlainFallback = dnsFallback.isChecked
            p.ignoreHiddenVpn = hiddenVpn.isChecked
            p.ipv6Mode = if (v6.isChecked) "auto" else "off"
            val tgMode = (tgGroup.checkedRadioButtonId - 300).coerceIn(0, 2)
            // In proxy mode Telegram is still picked up inside the VPN interface as well, for
            // as long as Telegram has not been pointed at the proxy.
            p.tgEnabled = tgMode != 0
            p.mtprotoEnabled = tgMode == 2
            p.sitesYoutube = sitesYt.isChecked
            p.sitesDiscord = sitesDs.isChecked
            p.sitesOther = sitesOther.isChecked
            p.tgDcRedirects = dcText
            p.cfProxy = cf.isChecked
            p.cfAllowPlain = cfPlain.isChecked
            // Another port: Telegram still points at the old one and has to be linked again.
            if (p.mtprotoPort != port) p.tgProxyLinked = false
            p.mtprotoPort = port
            // Nothing changed - nothing to restart. Neither kind of restart lets traffic past the tunnel.
            // (A VPN interface that is no longer needed at all is taken down by onComponentsChanged.)
            if (io.github.evgeniy04.zapretdroid.Components.needsTunnel(p)) {
                if (vpnBefore != vpnKey()) Controller.reloadConfig()
                else if (engineBefore != engineKey()) Controller.reloadDesync()
            }
            // Starts, stops or restarts the local Telegram proxy and brings the VPN interface
            // up or down to match the components that are switched on now.
            Controller.onComponentsChanged()
            if (hiddenChanged) Controller.evaluate()
            toast("Сохранено")
            finish()
        }
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_LONG).show()

    private fun updateLists() {
        Toast.makeText(this, "Обновляю списки…", Toast.LENGTH_SHORT).show()
        val app = applicationContext
        Thread({ safely("bg") {
            val changed = ListUpdater.update(app)
            if (changed) Controller.reloadDesync()
            val ok = Prefs(app).lastListUpdate > System.currentTimeMillis() - 60_000
            handler.post {
                Toast.makeText(app, if (ok) "Списки обновлены" else "Не удалось обновить списки", Toast.LENGTH_SHORT).show()
            }
        } }, "lists-ui").apply { isDaemon = true; start() }
    }
}
