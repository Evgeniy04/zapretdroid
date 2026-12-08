package io.github.evgeniy04.zapretdroid.ui

import io.github.evgeniy04.zapretdroid.safely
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
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Controller.State
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.tg.MtProtoProxyServer
import io.github.evgeniy04.zapretdroid.engine.EngineFiles
import io.github.evgeniy04.zapretdroid.engine.ListUpdater
import io.github.evgeniy04.zapretdroid.engine.StrategyTester
import io.github.evgeniy04.zapretdroid.vpn.NetUtil
import io.github.evgeniy04.zapretdroid.vpn.TProxy
import java.text.DateFormat
import java.util.Date

class MainActivity : Activity() {
    private val handler = Handler(Looper.getMainLooper())
    private lateinit var prefs: Prefs
    private lateinit var statusCard: LinearLayout
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var toggle: Button
    private lateinit var strategyText: TextView
    private lateinit var testText: TextView
    private lateinit var testButton: Button
    private lateinit var tgText: TextView
    private lateinit var tgLinkButton: Button
    private lateinit var recCard: LinearLayout
    private var testProgress: String? = null
    private var takeOver = false

    private val refresher = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2000)
        }
    }
    private val listener: () -> Unit = { handler.post { refresh() } }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = Prefs(this)
        val col = Ui.screen(this)

        col.addView(Ui.title(this, "ZapretDroid", 24f))
        col.addView(Ui.text(this, "Обход блокировок Discord, YouTube и др. + ускорение Telegram. Без root, без собственных серверов и без телеметрии.", 13f))
        col.addView(Ui.spacer(this, 10))

        statusCard = Ui.card(this)
        statusTitle = Ui.title(this, "", 20f)
        statusDetail = Ui.text(this)
        toggle = Ui.button(this, "") { onToggle() }
        statusCard.addView(statusTitle)
        statusCard.addView(statusDetail)
        statusCard.addView(toggle)
        col.addView(statusCard)

        val sCard = Ui.card(this)
        sCard.addView(Ui.title(this, "Стратегия обхода", 17f))
        strategyText = Ui.text(this)
        testText = Ui.text(this, "", 13f)
        testButton = Ui.button(this, "Подобрать стратегию автоматически") { runTester() }
        sCard.addView(strategyText)
        sCard.addView(testText)
        sCard.addView(testButton)
        col.addView(sCard)

        val tCard = Ui.card(this)
        tCard.addView(Ui.title(this, "Telegram", 17f))
        tgText = Ui.text(this)
        tgLinkButton = Ui.button(this, "Добавить локальный прокси в Telegram") { openTgLink() }
        tCard.addView(tgText)
        tCard.addView(tgLinkButton)
        col.addView(tCard)

        recCard = Ui.card(this)
        col.addView(recCard)

        val nav = Ui.card(this)
        nav.addView(Ui.button(this, "Настройки") { startActivity(Intent(this, SettingsActivity::class.java)) })
        nav.addView(Ui.button(this, "Приложения в туннеле") { startActivity(Intent(this, AppsActivity::class.java)) })
        nav.addView(Ui.button(this, "Обновить списки доменов") { updateLists() })
        nav.addView(Ui.button(this, "Журнал событий") { startActivity(Intent(this, LogActivity::class.java)) })
        nav.addView(Ui.button(this, "Диагностика") { startActivity(Intent(this, DiagActivity::class.java)) })
        col.addView(nav)

        col.addView(Ui.text(this,
            "Конфиденциальность: трафик обрабатывается только на устройстве, своих серверов у приложения нет. Само приложение обращается " +
                "к серверам Telegram (в том числе через его веб-шлюз и резервные адреса за Cloudflare — как tg-ws-proxy), к GitHub за списками доменов, " +
                "к публичным DNS Google и Cloudflare по шифрованному каналу (DoH) и к нескольким сайтам для проверки доступности. " +
                "Содержимое переписки остаётся зашифрованным самим Telegram и приложению недоступно. " +
                "Журнал хранится только в памяти и не содержит адресов и содержимого.", 12f))

        handleIntent(intent)
    }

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
            if (prefs.enabled && Controller.state == State.NEED_CONSENT) requestConsentOrStart()
        }
    }

    /** Asks for the VPN consent, but never while another VPN is up (prepare() would disconnect it). */
    private fun requestConsentOrStart() {
        if (Controller.foreignVpnNow()) { Controller.evaluate(); return }
        val consent = VpnService.prepare(this)
        if (consent != null) {
            try { startActivityForResult(consent, REQ_VPN_RESUME) } catch (e: ActivityNotFoundException) {
                Toast.makeText(this, "На устройстве нет поддержки VPN", Toast.LENGTH_LONG).show()
            }
        } else Controller.evaluate()
    }

    override fun onResume() {
        super.onResume()
        Controller.addListener(listener)
        handler.post(refresher)
        buildRecommendations()
    }

    override fun onPause() {
        super.onPause()
        Controller.removeListener(listener)
        handler.removeCallbacks(refresher)
    }

    private fun refresh() {
        val st = Controller.state
        val enabled = prefs.enabled
        val (t, color) = when {
            !enabled -> "Выключено" to 0xFF9E9E9E.toInt()
            st == State.RUNNING -> "Работает" to 0xFF2E7D32.toInt()
            st == State.STARTING -> "Запуск…" to 0xFF1565C0.toInt()
            st == State.PAUSED_OTHER_VPN -> "Пауза: активен другой VPN" to 0xFFEF6C00.toInt()
            st == State.REVOKED -> "Отключено системой" to 0xFFEF6C00.toInt()
            st == State.NEED_CONSENT -> "Нужно разрешение VPN" to 0xFFEF6C00.toInt()
            st == State.ERROR -> "Ошибка" to 0xFFC62828.toInt()
            else -> "Ожидание" to 0xFF1565C0.toInt()
        }
        statusTitle.text = t
        statusTitle.setTextColor(color)
        val details = ArrayList<String>()
        if (Controller.detail.isNotEmpty()) details += Controller.detail
        if (st == State.RUNNING && Controller.warning.isNotEmpty()) details += "⚠ " + Controller.warning
        if (st == State.RUNNING) {
            runCatching { TProxy.TProxyGetStats() }.getOrNull()?.takeIf { it.size >= 4 }?.let {
                details += "Через туннель: ↑ ${human(it[1])} ↓ ${human(it[3])}"
            }
        }
        statusDetail.text = details.joinToString("\n")
        toggle.text = if (enabled) "Выключить" else "Включить"
        if (st == State.NEED_CONSENT && enabled) toggle.text = "Разрешить VPN"
        if (st == State.REVOKED && enabled) toggle.text = "Возобновить"

        strategyText.text = "Сейчас: " + EngineFiles.describe(prefs)
        testText.text = testProgress ?: buildString {
            if (prefs.lastTestAt > 0) {
                append("Последний подбор: ")
                append(DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(prefs.lastTestAt)))
                if (prefs.lastTestSummary.isNotEmpty()) append("\n").append(prefs.lastTestSummary)
            } else append("Подбор ещё не выполнялся — будет запущен автоматически при первом включении.")
        }
        testButton.isEnabled = !StrategyTester.isRunning

        val b = Controller.engine?.bridge
        tgText.text = when {
            !prefs.tgEnabled && !prefs.mtprotoEnabled -> "Ускорение Telegram выключено в настройках."
            b == null -> "Работает автоматически, когда обход включён: подключения Telegram к своим серверам " +
                "перенаправляются через WebSocket (как tg-ws-proxy). Настраивать Telegram не нужно."
            else -> "Подключений: ${b.connectionsTotal.get()} (WebSocket: ${b.connectionsWs.get()}, " +
                "резерв: ${b.connectionsFallback.get()}, напрямую: ${b.connectionsPassthrough.get()})\n" +
                "Трафик: ↑ ${human(b.bytesUp.get())} ↓ ${human(b.bytesDown.get())}"
        }
        tgLinkButton.visibility = if (prefs.mtprotoEnabled) android.view.View.VISIBLE else android.view.View.GONE
    }

    private fun buildRecommendations() {
        recCard.removeAllViews()
        recCard.addView(Ui.title(this, "Для стабильной работы", 17f))
        var any = false
        val pm = getSystemService(PowerManager::class.java)!!
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            any = true
            recCard.addView(Ui.text(this, "• Разрешите работу в фоне, иначе система может остановить обход."))
            recCard.addView(Ui.button(this, "Отключить оптимизацию батареи") { requestBatteryExemption() })
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            any = true
            recCard.addView(Ui.text(this, "• Разрешите уведомления, чтобы видеть состояние и паузу при другом VPN."))
            recCard.addView(Ui.button(this, "Разрешить уведомления") {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
            })
        }
        if (NetUtil.privateDnsStrict(this)) {
            any = true
            recCard.addView(Ui.text(this,
                "• В Android задан «Частный DNS» с именем сервера. Если ваш оператор блокирует этот сервер, сайты перестают " +
                    "открываться совсем — в том числе с обходом. Выберите «Автоматически» или «Выкл»: приложение само шифрует DNS."))
            recCard.addView(Ui.button(this, "Открыть настройки частного DNS") { openPrivateDns() })
        }
        recCard.addView(Ui.text(this,
            "• «Постоянный VPN» включать не обязательно: приложение само запускается после перезагрузки и само встаёт на паузу при другом VPN. " +
                "Не включайте «Блокировать подключения без VPN» — иначе при другом VPN пропадёт интернет."))
        if (!any) recCard.addView(Ui.text(this, "Фоновая работа разрешена ✓", 13f))
    }

    private fun onToggle() {
        if (prefs.enabled) {
            when (Controller.state) {
                State.NEED_CONSENT -> { requestConsentOrStart(); return }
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
        // Ask about the other VPN first: both VpnService.prepare() (when consent was given
        // earlier) and the system consent dialog disconnect the VPN that is currently active.
        if (Controller.foreignVpnNow()) {
            AlertDialog.Builder(this)
                .setTitle("Активен другой VPN")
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

    private fun askConsent() {
        val consent = VpnService.prepare(this)
        if (consent != null) {
            try {
                startActivityForResult(consent, REQ_VPN)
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
            else Toast.makeText(this, "Без разрешения VPN обход не сможет работать", Toast.LENGTH_LONG).show()
        } else if (requestCode == REQ_VPN_RESUME && resultCode == RESULT_OK) {
            Controller.evaluate()
        }
        buildRecommendations()
    }

    private fun afterConsent() {
        Controller.enable(takeOver = takeOver)
        takeOver = false
        firstRun()
    }

    private fun firstRun() {
        if (prefs.firstRunDone) return
        prefs.firstRunDone = true
        if (prefs.lastTestAt == 0L && prefs.strategyMode == "auto") runTester(silent = true)
        val pm = getSystemService(PowerManager::class.java)!!
        if (!pm.isIgnoringBatteryOptimizations(packageName)) {
            AlertDialog.Builder(this)
                .setTitle("Фоновая работа")
                .setMessage("Чтобы обход работал автономно (автозапуск, пауза и возобновление при другом VPN), разрешите приложению работать без ограничений батареи.")
                .setPositiveButton("Разрешить") { _, _ -> requestBatteryExemption() }
                .setNegativeButton("Позже", null)
                .show()
        }
    }

    private fun runTester(silent: Boolean = false) {
        if (StrategyTester.isRunning) return
        testProgress = "Подбор стратегии…"
        refresh()
        val app = applicationContext
        Thread({ safely("bg") {
            val report = StrategyTester.run(app) { msg -> handler.post { testProgress = msg; refresh() } }
            handler.post {
                testProgress = null
                if (report != null) {
                    if (Prefs(app).strategyMode == "auto") Controller.reloadDesync()
                    if (!silent) {
                        val lines = listOf("Без обхода: ${report.baseline.ok}/${report.baseline.total}") +
                            report.items.map { "${it.title}: ${it.ok}/${it.total}" }
                        AlertDialog.Builder(this)
                            .setTitle(if (report.chain.isNotEmpty()) "Подбор завершён" else "Рабочая стратегия не найдена")
                            .setMessage(lines.joinToString("\n") +
                                if (report.chain.isEmpty()) "\n\nОставлены стратегии по умолчанию. Попробуйте позже или другую сеть." else "")
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
                refresh()
            }
        } }, "tester-ui").apply { isDaemon = true; start() }
    }

    private fun updateLists() {
        Toast.makeText(this, "Обновление списков…", Toast.LENGTH_SHORT).show()
        val app = applicationContext
        Thread({ safely("bg") {
            val changed = ListUpdater.update(app)
            if (changed) Controller.reloadDesync()
            handler.post {
                Toast.makeText(this, if (Prefs(app).lastListUpdate > System.currentTimeMillis() - 60_000)
                    "Списки обновлены" else "Не удалось обновить списки", Toast.LENGTH_SHORT).show()
            }
        } }, "lists-ui").apply { isDaemon = true; start() }
    }

    private fun requestBatteryExemption() {
        try {
            @Suppress("BatteryLife")
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        } catch (e: Exception) {
            runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }
    }

    private fun openPrivateDns() {
        for (action in listOf("android.settings.PRIVATE_DNS_SETTINGS", Settings.ACTION_WIRELESS_SETTINGS, Settings.ACTION_SETTINGS)) {
            try { startActivity(Intent(action)); return } catch (_: Exception) {}
        }
    }

    private fun openTgLink() {
        val secret = MtProtoProxyServer.parseSecret(prefs.mtprotoSecret) ?: return
        val link = MtProtoProxyServer.linkFor(prefs.mtprotoPort, secret)
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(link)))
        } catch (e: Exception) {
            Toast.makeText(this, "Telegram не установлен", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        buildRecommendations()
    }

    private fun human(n: Long): String {
        var v = n.toDouble()
        for (u in listOf("Б", "КБ", "МБ", "ГБ")) {
            if (v < 1024) return String.format(java.util.Locale.US, "%.1f %s", v, u)
            v /= 1024
        }
        return String.format(java.util.Locale.US, "%.1f ТБ", v)
    }

    companion object {
        const val EXTRA_REQUEST_CONSENT = "request_consent"
        private const val REQ_VPN = 1
        private const val REQ_VPN_RESUME = 2
        private const val REQ_NOTIF = 3
    }
}
