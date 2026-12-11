package io.github.evgeniy04.zapretdroid.ui

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.evgeniy04.zapretdroid.Components
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Controller.State
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.engine.Care
import io.github.evgeniy04.zapretdroid.engine.Health
import io.github.evgeniy04.zapretdroid.engine.TgProxy
import io.github.evgeniy04.zapretdroid.safely
import io.github.evgeniy04.zapretdroid.vpn.NetUtil

/**
 * The only screen most people need: one big button, a plain-language status and three lines
 * that say whether sites, Telegram and DNS protection work. Everything else is automatic.
 */
class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var pal: Palette
    private lateinit var power: PowerButton
    private lateinit var statusTitle: TextView
    private lateinit var statusText: TextView
    private lateinit var busyText: TextView
    private lateinit var rows: LinearLayout
    private lateinit var notices: LinearLayout
    private lateinit var fixButton: TextView
    private var takeOver = false
    /** What the notices were last built from; they are rebuilt only when this changes. */
    private var noticeKey = ""

    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 3000)
        }
    }
    private val listener: () -> Unit = { handler.post { refresh() } }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        // survives a re-creation of the screen while the system consent dialog is on top
        outState.putBoolean("consentByUser", consentByUser)
        outState.putBoolean("takeOver", takeOver)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        consentByUser = savedInstanceState?.getBoolean("consentByUser") ?: false
        takeOver = savedInstanceState?.getBoolean("takeOver") ?: false
        prefs = Prefs(this)
        pal = Ui.palette(this)
        val col = Ui.screen(this)
        col.gravity = Gravity.CENTER_HORIZONTAL

        val top = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        top.addView(Ui.title(this, "ZapretDroid", 22f).apply { setPadding(0, 0, 0, 0) },
            LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        top.addView(Ui.softButton(this, "Настройки") { startActivity(Intent(this, SettingsActivity::class.java)) }.apply {
            minHeight = Ui.dp(this@MainActivity, 40)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        col.addView(top, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        power = PowerButton(this).apply { setOnClickListener { onToggle() } }
        col.addView(power, LinearLayout.LayoutParams(Ui.dp(this, 230), Ui.dp(this, 230)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = Ui.dp(this@MainActivity, 6)
        })

        statusTitle = Ui.title(this, "", 25f).apply { gravity = Gravity.CENTER }
        statusText = Ui.text(this, "", 15f, dim = true).apply { gravity = Gravity.CENTER }
        busyText = Ui.text(this, "", 14f).apply { gravity = Gravity.CENTER; setTextColor(pal.accent) }
        col.addView(statusTitle, matchWrap())
        col.addView(statusText, matchWrap())
        col.addView(busyText, matchWrap())
        col.addView(Ui.spacer(this, 14))

        rows = Ui.card(this)
        col.addView(rows)

        notices = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(notices, matchWrap())

        fixButton = Ui.softButton(this, "Что-то не работает? Проверить и починить") { runCare() }
        col.addView(fixButton)

        col.addView(Ui.spacer(this, 16))
        col.addView(Ui.hint(this,
            "Всё происходит на вашем телефоне: у приложения нет своих серверов, рекламы и сбора данных. " +
                "Переписка в Telegram остаётся зашифрованной самим Telegram.").apply { gravity = Gravity.CENTER })

        handleIntent(intent)
    }

    private fun matchWrap() = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(i: Intent?) {
        if (i?.getBooleanExtra(EXTRA_REQUEST_CONSENT, false) == true) {
            i.removeExtra(EXTRA_REQUEST_CONSENT)
            // The activity is exported, so this extra may come from any app. It is honoured only
            // when the Controller itself is waiting for consent - it can neither switch the
            // bypass on nor make us take over somebody else's VPN.
            if (prefs.enabled && Controller.state == State.NEED_CONSENT) requestConsentOrStart(byUser = false)
        }
    }

    /** Was the consent dialog opened by a tap inside this screen (and not by an intent, which any app can send)? */
    private var consentByUser = false

    /** Asks for the VPN consent, but never while another VPN is up (prepare() would disconnect it). */
    private fun requestConsentOrStart(byUser: Boolean) {
        if (Controller.foreignVpnNow()) { Controller.evaluate(); return }
        val consent = prepareVpn() ?: return
        consentByUser = byUser
        if (consent.intent != null) {
            try { startActivityForResult(consent.intent, REQ_VPN_RESUME) } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, "На устройстве нет поддержки VPN", Toast.LENGTH_LONG).show()
            }
        } else Controller.evaluate()
    }

    override fun onResume() {
        super.onResume()
        Controller.addListener(listener)
        power.setActive(true)
        noticeKey = ""
        handler.post(refresher)
    }

    override fun onPause() {
        super.onPause()
        Controller.removeListener(listener)
        power.setActive(false)
        handler.removeCallbacks(refresher)
    }

    // ---- what is shown ----

    private class Row(val color: Int, val name: String, val text: String)

    private fun refresh() {
        val st = Controller.state
        val enabled = prefs.enabled
        val running = enabled && st == State.RUNNING
        val net = if (running) Health.net else Health.Net.UNKNOWN

        val title: String
        val text: String
        val color: Int
        var mode = PowerButton.MODE_STILL
        when {
            !enabled -> {
                title = "Обход выключен"; color = pal.grey
                text = "Нажмите на кнопку — остальное приложение сделает само"
            }
            st == State.RUNNING && net == Health.Net.WHITELIST -> {
                title = "Оператор ограничил интернет"; color = pal.amber
                text = "Сейчас открываются только разрешённые сайты. Обход заработает сам, когда ограничение снимут"
            }
            st == State.RUNNING && net == Health.Net.NO_INTERNET -> {
                title = "Нет интернета"; color = pal.amber
                text = "Обход заработает сам, когда появится связь"
            }
            st == State.RUNNING && !Components.anySites(prefs) -> {
                title = "Работает: только Telegram"; color = pal.green; mode = PowerButton.MODE_BREATHE
                text = "Обход для сайтов выключен в настройках"
            }
            st == State.NO_TUNNEL && TgProxy.isRunning -> {
                title = "Telegram работает"; color = pal.green; mode = PowerButton.MODE_BREATHE
                text = "Через встроенный прокси, без VPN-подключения. Обход для сайтов выключен в настройках"
            }
            st == State.NO_TUNNEL && prefs.mtprotoEnabled -> {
                title = "Прокси для Telegram не запущен"; color = pal.amber
                text = TgProxy.error?.let { "Причина: $it" } ?: "Запускается…"
            }
            st == State.NO_TUNNEL -> {
                title = "Все компоненты выключены"; color = pal.grey
                text = "Включите нужные в настройках"
            }
            st == State.RUNNING && Health.sitesOk < 0 -> {
                title = "Обход включён"; color = pal.green; mode = PowerButton.MODE_BREATHE
                text = "Проверяю, как он работает в этой сети…"
            }
            st == State.RUNNING && Health.sitesUnmeasured -> {
                title = "Обход включён"; color = pal.green; mode = PowerButton.MODE_BREATHE
                text = "Для остальных заблокированных сайтов. Проверить их само приложение не может: откройте нужный сайт"
            }
            st == State.RUNNING && !Health.sitesFine -> {
                title = "Работает не полностью"; color = pal.amber
                val cut = Health.cut
                text = if (Health.namesFine && cut.isNotEmpty()) "${cut.joinToString(" и ")}: соединение есть, но загрузка обрывается после первых килобайт"
                else if (Health.sitesOk > 0) "Часть заблокированных сайтов в этой сети не открывается"
                else "В этой сети заблокированные сайты пока не открываются"
            }
            st == State.RUNNING -> {
                title = "Обход работает"; color = pal.green; mode = PowerButton.MODE_BREATHE
                text = "Заблокированные сайты открываются как обычно"
            }
            st == State.STARTING -> {
                title = "Включаю…"; color = pal.accent; mode = PowerButton.MODE_PULSE
                text = "Это займёт пару секунд"
            }
            st == State.PAUSED_OTHER_VPN -> {
                title = "Пауза: включён другой VPN"; color = pal.amber
                text = (if (TgProxy.isRunning) "Telegram работает через прокси. " else "") +
                    Controller.detail.ifEmpty { "Обход включится сам, когда другой VPN отключится" }
            }
            st == State.REVOKED -> {
                title = "Отключено системой"; color = pal.amber
                text = "Нажмите на кнопку, чтобы включить снова"
            }
            st == State.NEED_CONSENT -> {
                title = "Нужно ваше разрешение"; color = pal.accent; mode = PowerButton.MODE_PULSE
                text = "Нажмите на кнопку и разрешите подключение. Это внутренний VPN: трафик не уходит ни на какой сервер"
            }
            st == State.ERROR -> {
                title = "Не удалось включить"; color = pal.red
                text = Controller.detail.ifEmpty { "Неизвестная ошибка" } + ". Пробую снова автоматически"
            }
            else -> {
                title = "Подождите…"; color = pal.accent; mode = PowerButton.MODE_PULSE
                text = Controller.detail
            }
        }
        statusTitle.text = title
        statusText.text = text
        power.show(color, mode)
        power.contentDescription = when {
            !enabled -> "Включить обход"
            st == State.NEED_CONSENT -> "Разрешить подключение. $title"
            st == State.REVOKED -> "Включить обход снова. $title"
            else -> "Выключить обход. $title"
        }

        val busy = if (running) Health.busy else null
        busyText.text = busy ?: ""
        busyText.visibility = if (busy != null) View.VISIBLE else View.GONE

        showRows(listOf(sitesRow(running, net), telegramRow(running, net), dnsRow(running)))
        showNotices(running, net)
        fixButton.visibility = if (running) View.VISIBLE else View.GONE
        fixButton.isEnabled = !Care.isRunning
        fixButton.alpha = if (Care.isRunning) 0.5f else 1f
    }

    private fun sitesRow(running: Boolean, net: Health.Net): Row {
        val name = "Сайты"
        val on = Components.siteNames(prefs)
        return when {
            !Components.anySites(prefs) -> Row(pal.grey, name, "Выключены в настройках")
            !running && Controller.state == State.PAUSED_OTHER_VPN -> Row(pal.amber, name, "$on — когда другой VPN отключится")
            !running -> Row(pal.grey, name, "$on — после включения")
            net == Health.Net.WHITELIST -> Row(pal.red, name, "Оператор пропускает только разрешённые")
            net == Health.Net.NO_INTERNET -> Row(pal.grey, name, "Нет интернета")
            Health.sitesOk < 0 -> Row(pal.accent, name, "Проверяю…")
            // Nothing to measure on (only "other sites" is on): the bypass is on, that is all that is known.
            Health.sitesUnmeasured -> Row(pal.green, name, "Обход включён: $on")
            Health.sitesFine -> Row(pal.green, name, "Открываются: $on")
            // (Before "searching": with pages cut off a search runs once a day, a check far more often.)
            Health.namesFine -> Row(pal.amber, name, Health.cut.joinToString(", ").ifEmpty { on } + ": загрузка обрывается после первых килобайт")
            Care.isRunning -> Row(pal.amber, name, "Подбираю способ обхода для этой сети…")
            Health.sitesOk > 0 -> Row(pal.amber, name, "Открываются не все — нажмите «Проверить и починить»")
            else -> Row(pal.red, name, "Не открываются — нажмите «Проверить и починить»")
        }
    }

    private fun telegramRow(running: Boolean, net: Health.Net): Row {
        val name = "Telegram"
        val b = Controller.engine?.bridge
        // Through the local proxy: it does not depend on the VPN interface at all.
        if (prefs.mtprotoEnabled && prefs.enabled) {
            val pb = TgProxy.bridge
            val viaTunnel = running && b != null && b.lastOkAt > 0 && b.lastOkAt >= b.lastDeadAt
            when {
                TgProxy.error != null -> return Row(pal.red, name, "Прокси не запущен: ${TgProxy.error}")
                !TgProxy.isRunning || pb == null -> return Row(pal.accent, name, "Запускаю прокси…")
                pb.lastOkAt > 0 && pb.lastOkAt >= pb.lastDeadAt ->
                    return Row(pal.green, name, if (pb.lastRoute == "ws") "Работает через прокси" else "Работает через прокси, запасным путём")
                viaTunnel -> {} // not through the proxy yet, but it works inside the VPN interface: said below
                pb.proxyClients.get() == 0L && !prefs.tgProxyLinked ->
                    return Row(pal.amber, name, "Прокси готов — подключите к нему Telegram (кнопка ниже)")
                pb.lastDeadAt > 0 -> return Row(pal.red, name, "Через прокси подключиться не удаётся")
                else -> return Row(pal.accent, name, "Прокси работает, жду Telegram")
            }
        }
        return when {
            !prefs.tgEnabled && !prefs.mtprotoEnabled -> Row(pal.grey, name, "Выключено в настройках")
            !prefs.tgEnabled -> Row(pal.grey, name, "Заработает после включения")
            !running || b == null -> Row(pal.grey, name, "Заработает после включения")
            net == Health.Net.WHITELIST -> Row(pal.red, name, "Недоступен, пока действует ограничение")
            net == Health.Net.NO_INTERNET -> Row(pal.grey, name, "Нет интернета")
            b.lastOkAt > 0 && b.lastOkAt >= b.lastDeadAt ->
                Row(pal.green, name, if (b.lastRoute == "ws") "Работает" else "Работает через запасной путь")
            Health.tgChecked && Health.tgRoute != null ->
                Row(pal.green, name, if (Health.tgRoute == "ws") "Путь к Telegram найден" else "Найден запасной путь к Telegram")
            Health.tgChecked -> Row(pal.red, name, "На этой сети подключиться не удаётся")
            else -> Row(pal.accent, name, "Проверяю…")
        }
    }

    private fun dnsRow(running: Boolean): Row {
        val name = "Защита DNS"
        val d = Controller.engine?.doh
        if (!prefs.dohEnabled) return Row(pal.grey, name, "Выключена в настройках")
        if (!running || d == null) return Row(pal.grey, name, "Запросы шифруются после включения")
        // What actually happened to the latest queries decides, not what a start-up test said.
        val doh = d.lastDohAt
        val plain = d.lastPlainAt
        return when {
            plain > doh -> Row(pal.amber, name, "Шифрование заблокировано сетью — сейчас работает обычный DNS")
            doh > 0 -> Row(pal.green, name, "Запросы зашифрованы")
            d.anyReachable == true -> Row(pal.green, name, "Запросы шифруются")
            d.anyReachable == false && !prefs.dnsPlainFallback -> Row(pal.red, name, "Шифрованный DNS заблокирован сетью")
            d.anyReachable == false -> Row(pal.amber, name, "Шифрование заблокировано сетью — будет работать обычный DNS")
            else -> Row(pal.accent, name, "Проверяю…")
        }
    }

    private fun showRows(list: List<Row>) {
        if (rows.childCount != list.size * 2 - 1) {
            rows.removeAllViews()
            list.forEachIndexed { i, _ ->
                if (i > 0) rows.addView(Ui.divider(this))
                val line = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, Ui.dp(this@MainActivity, 4), 0, Ui.dp(this@MainActivity, 4))
                }
                val dot = View(this)
                line.addView(dot, LinearLayout.LayoutParams(Ui.dp(this, 12), Ui.dp(this, 12)).apply { rightMargin = Ui.dp(this@MainActivity, 14) })
                val texts = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
                texts.addView(Ui.text(this, "", 16f).apply { typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL) })
                texts.addView(Ui.hint(this, ""))
                line.addView(texts, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
                rows.addView(line)
            }
        }
        list.forEachIndexed { i, r ->
            val line = rows.getChildAt(i * 2) as LinearLayout
            line.getChildAt(0).background = android.graphics.drawable.GradientDrawable().apply {
                shape = android.graphics.drawable.GradientDrawable.OVAL
                setColor(r.color)
            }
            val texts = line.getChildAt(1) as LinearLayout
            (texts.getChildAt(0) as TextView).text = r.name
            (texts.getChildAt(1) as TextView).text = r.text
        }
    }

    /** Things that need the user's attention, most important first. */
    private fun showNotices(running: Boolean, net: Health.Net) {
        val pm = getSystemService(PowerManager::class.java)!!
        val whitelist = running && net == Health.Net.WHITELIST
        val warning = if (running) Controller.warning else ""
        val privateDns = NetUtil.privateDnsStrict(this)
        // Android's own answer decides. On some phones (Xiaomi and others have a switch of
        // their own for the same thing) the answer stays "no" whatever the user allows there:
        // the notice can be told to go away.
        val battery = prefs.enabled && !prefs.batteryNoticeOff && !pm.isIgnoringBatteryOptimizations(packageName)
        // The system itself says background work is forbidden for this app: that is not a guess.
        val restricted = prefs.enabled && Build.VERSION.SDK_INT >= 28 &&
            runCatching { getSystemService(android.app.ActivityManager::class.java)!!.isBackgroundRestricted }.getOrDefault(false)
        val pb = TgProxy.bridge
        // Remembered: after a restart of the proxy the count starts from zero again, and Telegram
        // may simply not be running at the moment.
        if (pb != null && pb.proxyClients.get() > 0 && !prefs.tgProxyLinked) prefs.tgProxyLinked = true
        val tgConnect = prefs.enabled && prefs.mtprotoEnabled && TgProxy.isRunning && !prefs.tgProxyLinked
        val notif = prefs.enabled && Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        val key = "$whitelist|$warning|$privateDns|$battery|$notif|$restricted|$tgConnect"
        if (key == noticeKey) return
        noticeKey = key
        notices.removeAllViews()

        fun notice(
            color: Int, title: String, text: String, action: String? = null, onClick: (() -> Unit)? = null,
            second: String? = null, onSecond: (() -> Unit)? = null,
        ) {
            val card = Ui.card(this, color)
            card.addView(Ui.title(this, title, 17f))
            card.addView(Ui.text(this, text, 14f))
            if (action != null && onClick != null) card.addView(Ui.softButton(this, action, color) { onClick() })
            if (second != null && onSecond != null) card.addView(Ui.softButton(this, second, pal.grey) { onSecond() })
            notices.addView(card)
        }
        if (tgConnect) notice(pal.accent, "Подключите Telegram к прокси",
            "Нажмите кнопку — Telegram предложит добавить прокси; это нужно один раз. После этого Telegram работает и тогда, " +
                "когда включён другой VPN. Если выключите ZapretDroid, отключите прокси и в Telegram (значок щита вверху списка чатов), " +
                "иначе Telegram будет его ждать.",
            "Подключить Telegram", onClick = { TgProxy.openInTelegram(this) })
        if (restricted) notice(pal.amber, "Работа в фоне запрещена",
            "В настройках телефона для ZapretDroid включено ограничение фоновой работы: обход и прокси будут останавливаться, " +
                "когда экран выключен. Снимите ограничение в разделе «Батарея» приложения.",
            "Открыть настройки приложения", onClick = { openAppSettings() })
        if (whitelist) notice(pal.amber, "Включён «белый список»",
            "Оператор сейчас пропускает только одобренные сайты (Яндекс, VK, Госуслуги и подобные). Это не обычная блокировка: " +
                "обойти её программой на телефоне нельзя — нужен VPN с сервером, адрес которого оператор пропускает. " +
                "Подключитесь к Wi-Fi или подождите: приложение проверяет сеть само и заработает, как только ограничение снимут.")
        if (warning.isNotEmpty()) notice(pal.amber, "Обратите внимание", warning)
        if (privateDns) notice(pal.amber, "Мешает «Частный DNS»",
            "В настройках Android задан свой DNS-сервер. Если оператор его блокирует, сайты не открываются совсем — даже с обходом. " +
                "Выберите «Автоматически» или «Выкл»: приложение шифрует DNS само.",
            "Открыть настройки DNS", onClick = { openPrivateDns() })
        if (battery && !restricted) notice(pal.accent, "Разрешите работу в фоне",
            "Иначе Android может остановить обход, когда экран выключен. Если вы уже разрешили это в настройках телефона " +
                "(на Xiaomi и некоторых других телефонах у этого разрешения отдельный переключатель), просто скройте подсказку.",
            "Разрешить", onClick = { requestBatteryExemption() },
            second = "Уже разрешено, скрыть", onSecond = { prefs.batteryNoticeOff = true; noticeKey = ""; refresh() })
        if (notif) notice(pal.accent, "Разрешите уведомления",
            "В уведомлении видно, работает ли обход, и можно быстро его выключить.",
            "Разрешить", onClick = { requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF) })
    }

    // ---- actions ----

    private fun onToggle() {
        if (prefs.enabled) {
            when (Controller.state) {
                State.NEED_CONSENT -> { requestConsentOrStart(byUser = true); return }
                State.REVOKED -> Controller.enable()
                else -> Controller.disable("выключено пользователем")
            }
        } else startEnable()
        refresh()
    }

    private fun startEnable() {
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        // Nothing that is switched on needs the VPN interface (only Telegram through the local
        // proxy): no VPN consent, and another app's VPN is none of our business.
        if (!Components.needsTunnel(prefs)) {
            Controller.enable()
            firstRun()
            return
        }
        // Ask about the other VPN first: both VpnService.prepare() (when consent was given
        // earlier) and the system consent dialog disconnect the VPN that is currently active.
        if (Controller.foreignVpnNow()) {
            AlertDialog.Builder(this)
                .setTitle("Включён другой VPN")
                .setMessage("Android позволяет только один VPN одновременно. Включить обход вместо него сейчас или подождать, " +
                    "пока другой VPN отключится (тогда обход включится сам)?")
                .setPositiveButton("Включить сейчас") { _, _ -> takeOver = true; askConsent() }
                .setNegativeButton("Подождать") { _, _ -> Controller.enable(takeOver = false); firstRun() }
                .show()
        } else {
            takeOver = false
            askConsent()
        }
    }

    private class Consent(val intent: Intent?)

    /** VpnService.prepare() that cannot crash the screen; null = Android refused outright. */
    private fun prepareVpn(): Consent? = try { Consent(VpnService.prepare(this)) } catch (e: Exception) {
        Toast.makeText(this, "Android не разрешает этому приложению VPN-подключение", Toast.LENGTH_LONG).show()
        null
    }

    private fun askConsent() {
        val consent = prepareVpn() ?: return
        if (consent.intent != null) {
            try {
                startActivityForResult(consent.intent, REQ_VPN)
            } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, "На устройстве нет поддержки VPN", Toast.LENGTH_LONG).show()
            }
        } else afterConsent()
    }

    @Deprecated("Activity API")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN) {
            if (resultCode == RESULT_OK) afterConsent()
            else Toast.makeText(this, "Без этого разрешения обход работать не сможет", Toast.LENGTH_LONG).show()
        } else if (requestCode == REQ_VPN_RESUME) {
            // Saying no to the system dialog is how the bypass is switched off from this state -
            // but only if the user opened the dialog here. A dialog another app made appear
            // must not be a way to switch the bypass off.
            if (resultCode == RESULT_OK) Controller.evaluate()
            else if (consentByUser) Controller.disable("разрешение на VPN не дано")
            else Toast.makeText(this, "Без этого разрешения обход работать не сможет", Toast.LENGTH_LONG).show()
            consentByUser = false
        }
        noticeKey = ""
        refresh()
    }

    private fun afterConsent() {
        Controller.enable(takeOver = takeOver)
        takeOver = false
        firstRun()
    }

    private fun firstRun() {
        if (prefs.firstRunDone) return
        prefs.firstRunDone = true
        val pm = getSystemService(PowerManager::class.java)!!
        if (!prefs.batteryNoticeOff && !pm.isIgnoringBatteryOptimizations(packageName)) {
            AlertDialog.Builder(this)
                .setTitle("Работа в фоне")
                .setMessage("Чтобы обход не выключался сам, когда экран погашен, разрешите приложению работать без ограничений батареи.")
                .setPositiveButton("Разрешить") { _, _ -> requestBatteryExemption() }
                .setNegativeButton("Позже", null)
                .show()
        }
    }

    /** "Check and fix": the same self-repair the app runs on its own, started by hand. */
    private fun runCare() {
        if (Care.isRunning) { Toast.makeText(this, "Проверка уже идёт", Toast.LENGTH_SHORT).show(); return }
        if (io.github.evgeniy04.zapretdroid.engine.Lab.isRunning) {
            Toast.makeText(this, "Идёт лаборатория сети — проверка возможна после неё", Toast.LENGTH_LONG).show(); return
        }
        val app = applicationContext
        Thread({ safely("bg") {
            val done = Care.run(app, deep = true)
            handler.post {
                refresh()
                if (done && !isFinishing && !isDestroyed) showCareResult()
            }
        } }, "care-ui").apply { isDaemon = true; start() }
        handler.postDelayed({ refresh() }, 200)
    }

    private fun showCareResult() {
        val lines = ArrayList<String>()
        when {
            Controller.state != State.RUNNING -> lines += "Обход сейчас не включён."
            Health.net == Health.Net.NO_INTERNET -> lines += "Нет подключения к интернету. Проверьте Wi-Fi или мобильную сеть."
            Health.net == Health.Net.WHITELIST -> lines += "Оператор сейчас пропускает только одобренные сайты («белый список»). " +
                "С телефона это не обойти: поможет Wi-Fi или VPN с сервером, который оператор пропускает."
            else -> {
                lines += when {
                    Health.sitesUnmeasured -> "Сайты: обход включён. Из групп сайтов включены только «остальные», а у них нет проверочного адреса — откройте нужный сайт и посмотрите сами."
                    Health.sitesFine -> "Сайты: всё в порядке."
                    Health.namesFine -> "Сайты: соединение устанавливается, но загрузка страницы обрывается после первых килобайт" +
                        Health.cut.joinToString(" и ").let { if (it.isEmpty()) "" else " ($it)" } + ". " +
                        "Так операторы ограничивают зарубежные хостинги. " +
                        (if (prefs.strategyMode == "auto") "Приложение раз в сутки само ищет способ обхода, с которым страница проходит; пока такого нет, "
                        else "Включите в настройках автоматический выбор способа обхода: тогда приложение само ищет способ, с которым страница проходит. Если такого нет, ") +
                        "поможет Wi-Fi или VPN с сервером."
                    Health.sitesOk < 0 -> "Сайты: движок обхода только что запущен заново, проверка ещё идёт. Результат появится на главном экране через несколько секунд."
                    !io.github.evgeniy04.zapretdroid.engine.StrategyTester.lastMeasured ->
                        "Сайты: не открываются, а подобрать способ обхода сейчас не получилось — не удалось узнать адреса проверочных сайтов (DNS не отвечает). Повторите проверку позже."
                    Health.sitesOk > 0 -> "Сайты: открываются не все. Подобран лучший из доступных способов; часть сайтов на этой сети может не работать."
                    else -> "Сайты: ни один способ обхода на этой сети не сработал. Попробуйте другую сеть или повторите позже — блокировки меняются."
                }
                if (prefs.tgEnabled && Health.tgChecked) {
                    lines += if (Health.tgRoute != null) "Telegram: путь найден." else
                        "Telegram: на этой сети подключиться не удалось — его адреса закрыты полностью."
                }
            }
        }
        AlertDialog.Builder(this)
            .setTitle("Проверка завершена")
            .setMessage(lines.joinToString("\n\n"))
            .setPositiveButton("Понятно", null)
            .show()
    }

    private fun requestBatteryExemption() {
        try {
            @Suppress("BatteryLife")
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun openAppSettings() {
        runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
    }

    private fun openPrivateDns() {
        for (action in listOf("android.settings.PRIVATE_DNS_SETTINGS", Settings.ACTION_WIRELESS_SETTINGS, Settings.ACTION_SETTINGS)) {
            try { startActivity(Intent(action)); return } catch (_: Exception) {}
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        noticeKey = ""
        refresh()
    }

    companion object {
        const val EXTRA_REQUEST_CONSENT = "request_consent"
        private const val REQ_VPN = 1
        private const val REQ_VPN_RESUME = 2
        private const val REQ_NOTIF = 3
    }
}
