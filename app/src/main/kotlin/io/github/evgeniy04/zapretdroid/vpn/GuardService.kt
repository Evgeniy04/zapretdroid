package io.github.evgeniy04.zapretdroid.vpn

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import io.github.evgeniy04.zapretdroid.App
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Controller.State
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.R
import io.github.evgeniy04.zapretdroid.safely
import io.github.evgeniy04.zapretdroid.engine.Care
import io.github.evgeniy04.zapretdroid.engine.Health
import io.github.evgeniy04.zapretdroid.engine.ListUpdater
import io.github.evgeniy04.zapretdroid.ui.MainActivity
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Foreground "guard" that lives while the user wants the bypass on. It watches for
 * other VPNs (pause/resume), network changes, runs health checks and list updates,
 * and owns the single status notification.
 */
class GuardService : Service() {
    private val handler = Handler(Looper.getMainLooper())
    private val bg = Executors.newSingleThreadExecutor { r -> Thread(r, "guard-bg").apply { isDaemon = true } }
    private lateinit var prefs: Prefs
    private lateinit var cm: ConnectivityManager
    private val vpnNets = ConcurrentHashMap<Network, Boolean>()
    private var registered = false
    @Volatile private var destroyed = false
    private var lastState: State? = null
    private var lastEngine: Any? = null
    private val listener: () -> Unit = {
        handler.post {
            updateNotification()
            val st = Controller.state
            val eng = Controller.engine
            if (st == State.RUNNING && (lastState != State.RUNNING || (eng != null && eng !== lastEngine))) {
                // Check soon after every start (and restart): this network may need other strategies.
                handler.removeCallbacks(healthTick)
                handler.postDelayed(healthTick, 8_000)
            }
            lastState = st
            if (eng != null) lastEngine = eng
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        prefs = Prefs(this)
        cm = getSystemService(ConnectivityManager::class.java)!!
        goForeground()
        Controller.addListener(listener)
        // The local Telegram proxy lives as long as this service: it does not depend on the tunnel.
        io.github.evgeniy04.zapretdroid.engine.TgProxy.sync(this)
        registerCallbacks()
        handler.postDelayed(healthTick, HEALTH_INTERVAL)
        handler.postDelayed(listsTick, 60_000)
        handler.postDelayed(watchdogTick, WATCHDOG_INTERVAL)
    }

    /** Catches a tunnel that died without telling anybody (native thread exit, lost service). */
    private val watchdogTick: Runnable = object : Runnable {
        private var bad = 0
        override fun run() {
            handler.removeCallbacks(this)
            handler.postDelayed(this, WATCHDOG_INTERVAL)
            // Does nothing when the proxy already matches the settings; starts it again if its
            // port was busy a moment ago.
            io.github.evgeniy04.zapretdroid.engine.TgProxy.sync(this@GuardService)
            if (!Controller.vpnUp) { bad = 0; return }
            if (ZapretVpnService.reloading) {
                bad = 0
                // A replacement that never ends would leave an open tunnel with nothing behind
                // it and a status that says "working".
                if (ZapretVpnService.reloadStuck()) Controller.onReloadStuck()
                return
            }
            val serviceUp = ZapretVpnService.tunnelUp
            // The tunnel is only as alive as the engine behind it.
            val engineUp = Controller.engine?.byedpi?.isAlive != false
            if (serviceUp && engineUp && ZapretVpnService.tunnelHealthy()) {
                bad = 0
                // The system does not always tell about a new network in time (or at all): the
                // engine remembers which one it was started on.
                if (Controller.engine?.onOtherNetwork() == true) {
                    handler.removeCallbacks(netChanged)
                    handler.post(netChanged)
                }
                return
            }
            // Two bad looks in a row, so a restart that is in progress is not mistaken for a failure.
            if (++bad < 2) return
            bad = 0
            if (serviceUp) Controller.onTunnelDied() else Controller.onServiceLost()
        }
    }

    private fun goForeground() {
        val n = buildNotification()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                startForeground(NOTIF_ID, n)
            }
        } catch (e: Exception) {
            AppLog.w("guard", "не удалось перейти в foreground: ${e.javaClass.simpleName}")
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_DISABLE) {
            Controller.disable("выключено из уведомления")
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_RESUME) {
            if (prefs.enabled) Controller.enable()
            updateNotification()
            return START_STICKY
        }
        if (!prefs.enabled) {
            stopSelf()
            return START_NOT_STICKY
        }
        // evaluate() takes its own fresh look at other VPNs.
        Controller.evaluate()
        updateNotification()
        return START_STICKY
    }

    private val vpnCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            val ours = Controller.vpnUp || Controller.state == State.STARTING
            vpnNets[network] = NetUtil.isForeignVpn(caps, ours)
            publishForeign()
        }

        override fun onLost(network: Network) {
            vpnNets.remove(network)
            publishForeign()
        }
    }

    private fun publishForeign() {
        val present = vpnNets.values.any { it }
        handler.post { Controller.onForeignVpnChanged(present) }
    }

    private val defaultCallback = object : ConnectivityManager.NetworkCallback() {
        private var last: Network? = null
        override fun onAvailable(network: Network) {
            if (network != last) {
                last = network
                handler.removeCallbacks(netChanged)
                handler.postDelayed(netChanged, 2000)
            }
        }

        override fun onLost(network: Network) {
            if (network == last) last = null
        }
    }

    private val netChanged = Runnable {
        Controller.onNetworkChanged()
        io.github.evgeniy04.zapretdroid.engine.TgProxy.onNetworkChanged()
        handler.removeCallbacks(healthTick)
        handler.postDelayed(healthTick, 20_000)
    }

    private fun registerCallbacks() {
        // Start from a clean slate: the callbacks below report every existing VPN network anew.
        Controller.onForeignVpnChanged(false)
        try {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_VPN)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
                .build()
            cm.registerNetworkCallback(req, vpnCallback)
            cm.registerDefaultNetworkCallback(defaultCallback)
            registered = true
        } catch (e: Exception) {
            AppLog.w("guard", "не удалось подписаться на сетевые события: ${e.javaClass.simpleName}")
        }
    }

    private val healthTick: Runnable = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            handler.postDelayed(this, HEALTH_INTERVAL)
            if (!prefs.healthChecks || !Controller.vpnUp) return
            val tick: Runnable = this
            if (Care.isRunning || io.github.evgeniy04.zapretdroid.engine.Lab.isRunning) {
                // A check is in flight (maybe for the previous network), or the lab is measuring
                // the network and must not be disturbed: come back when it is over.
                handler.removeCallbacks(tick)
                handler.postDelayed(tick, 20_000)
                return
            }
            submitBg {
                Care.run(this@GuardService, deep = false)
                // Something is wrong (blocked network, bypass not working): look again sooner.
                if (Health.problem && !destroyed) handler.post {
                    handler.removeCallbacks(tick)
                    handler.postDelayed(tick, HEALTH_RETRY_INTERVAL)
                }
            }
        }
    }

    private fun submitBg(task: () -> Unit) {
        try { bg.execute { safely("guard") { task() } } } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private val listsTick: Runnable = object : Runnable {
        override fun run() {
            handler.removeCallbacks(this)
            handler.postDelayed(this, 6 * 3600_000L)
            if (!ListUpdater.isDue(prefs) || !NetUtil.hasInternet(this@GuardService)) return
            submitBg {
                if (ListUpdater.update(this@GuardService)) Controller.reloadDesync()
            }
        }
    }

    private fun buildNotification(): Notification {
        val st = Controller.state
        val proxyUp = io.github.evgeniy04.zapretdroid.engine.TgProxy.isRunning
        val (title, text) = when (st) {
            State.RUNNING -> when (Health.net) {
                Health.Net.WHITELIST -> "Оператор ограничил интернет" to "Сейчас открываются только разрешённые сайты — обход здесь бессилен"
                Health.Net.NO_INTERNET -> "Нет интернета" to "Обход включится, когда появится связь"
                else -> when {
                    !io.github.evgeniy04.zapretdroid.Components.anySites(prefs) ->
                        "Работает: только Telegram" to "Обход для сайтов выключен в настройках"
                    Health.sitesOk < 0 -> "Обход включён" to (Health.busy ?: "Проверяю, как он работает в этой сети…")
                    Health.sitesUnmeasured -> "Обход включён" to (Health.busy ?: "Для остальных заблокированных сайтов")
                    Health.sitesFine -> "Обход работает" to (Health.busy ?: "Заблокированные сайты открываются")
                    Health.namesFine -> "Обход работает не полностью" to
                        (Health.busy ?: (Health.cut.joinToString(" и ").ifEmpty { "Сайты" } + ": загрузка обрывается после первых килобайт"))
                    else -> "Обход работает не полностью" to (Health.busy ?: "Часть заблокированных сайтов в этой сети не открывается")
                }
            }
            State.STARTING -> "Запуск…" to ""
            State.PAUSED_OTHER_VPN -> "Пауза: активен другой VPN" to
                (if (proxyUp) "Telegram работает через прокси. Обход для сайтов включится, когда другой VPN отключится"
                else "Включится сам, когда другой VPN отключится")
            State.NO_TUNNEL -> when {
                proxyUp -> "Telegram работает через прокси" to "Обход для сайтов выключен в настройках"
                prefs.mtprotoEnabled -> "Прокси для Telegram не запущен" to (io.github.evgeniy04.zapretdroid.engine.TgProxy.error ?: "Запускается…")
                else -> "Все компоненты выключены" to "Включите нужные в настройках"
            }
            State.REVOKED -> "Отключено системой" to "Нажмите «Возобновить», чтобы включить обход снова"
            State.NEED_CONSENT -> "Нужно подтверждение" to "Нажмите, чтобы разрешить VPN-подключение"
            State.ERROR -> "Ошибка" to Controller.detail
            State.OFF -> "Ожидание" to Controller.detail
        }
        val open = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java).apply {
                if (st == State.NEED_CONSENT) putExtra(MainActivity.EXTRA_REQUEST_CONSENT, true)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val off = PendingIntent.getService(
            this, 2, Intent(this, GuardService::class.java).setAction(ACTION_DISABLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val nb = Notification.Builder(this, if (st == State.NEED_CONSENT || st == State.REVOKED) App.CH_ALERT else App.CH_STATUS)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(title)
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
        if (st == State.REVOKED) {
            // Goes to this (non-exported) service, so other apps cannot trigger it.
            val resume = PendingIntent.getService(
                this, 4, Intent(this, GuardService::class.java).setAction(ACTION_RESUME),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            nb.addAction(Notification.Action.Builder(null, "Возобновить", resume).build())
        }
        return nb.addAction(Notification.Action.Builder(null, "Выключить", off).build()).build()
    }

    private fun updateNotification() {
        if (!prefs.enabled) return
        runCatching { getSystemService(NotificationManager::class.java)!!.notify(NOTIF_ID, buildNotification()) }
    }

    override fun onDestroy() {
        destroyed = true
        Controller.removeListener(listener)
        handler.removeCallbacksAndMessages(null)
        if (registered) {
            runCatching { cm.unregisterNetworkCallback(vpnCallback) }
            runCatching { cm.unregisterNetworkCallback(defaultCallback) }
        }
        bg.shutdownNow()
        super.onDestroy()
    }

    companion object {
        const val NOTIF_ID = 1
        const val ACTION_DISABLE = "io.github.evgeniy04.zapretdroid.DISABLE"
        const val ACTION_RESUME = "io.github.evgeniy04.zapretdroid.RESUME"
        const val WATCHDOG_INTERVAL = 30_000L
        const val HEALTH_INTERVAL = 30 * 60_000L
        const val HEALTH_RETRY_INTERVAL = 10 * 60_000L
    }
}
