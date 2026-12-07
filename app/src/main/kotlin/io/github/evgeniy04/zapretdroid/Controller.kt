package io.github.evgeniy04.zapretdroid

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.TileService
import android.content.ComponentName
import io.github.evgeniy04.zapretdroid.engine.Engine
import io.github.evgeniy04.zapretdroid.vpn.GuardService
import io.github.evgeniy04.zapretdroid.vpn.NetUtil
import io.github.evgeniy04.zapretdroid.vpn.ZapretTileService
import io.github.evgeniy04.zapretdroid.vpn.ZapretVpnService
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Central state machine (main thread). Decides when the tunnel should run:
 * enabled by the user AND no foreign VPN active AND VPN consent present.
 */
object Controller {
    enum class State { OFF, STARTING, RUNNING, PAUSED_OTHER_VPN, NEED_CONSENT, ERROR }

    lateinit var app: Context
        private set
    lateinit var prefs: Prefs
        private set
    val main = Handler(Looper.getMainLooper())

    @Volatile var state = State.OFF; private set
    @Volatile var detail = ""; private set
    @Volatile var vpnUp = false; private set
    @Volatile var engine: Engine? = null; private set
    @Volatile var foreignVpn = false; private set
    @Volatile var warning = ""

    private var revokedAt = 0L
    private var foreignSeenSinceRevoke = false
    private var takeOverOnce = false
    private var errorRetries = 0
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun init(ctx: Context) {
        app = ctx.applicationContext
        prefs = Prefs(app)
        if (prefs.enabled) main.post { startGuard() }
    }

    fun addListener(l: () -> Unit) = listeners.add(l)
    fun removeListener(l: () -> Unit) = listeners.remove(l)

    private fun setState(s: State, d: String = "") {
        val changed = s != state || d != detail
        state = s; detail = d
        if (changed) {
            listeners.forEach { runCatching { it() } }
            runCatching { TileService.requestListeningState(app, ComponentName(app, ZapretTileService::class.java)) }
        }
    }

    private fun ui(f: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) f() else main.post(f) }

    // ---- user actions ----

    /** [takeOver]: start even if another VPN is active (user explicitly asked). */
    fun enable(takeOver: Boolean = false) = ui {
        prefs.enabled = true
        takeOverOnce = takeOver
        errorRetries = 0
        startGuard()
        evaluate()
    }

    fun disable(reason: String = "") = ui {
        prefs.enabled = false
        takeOverOnce = false
        main.removeCallbacks(resumeRunnable)
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(hiddenPoll)
        stopVpn()
        setState(State.OFF, reason)
        runCatching { app.stopService(Intent(app, GuardService::class.java)) }
        if (reason.isNotEmpty()) AppLog.i("ctl", "выключено: $reason")
    }

    fun startGuard() {
        try {
            app.startForegroundService(Intent(app, GuardService::class.java))
        } catch (e: Exception) {
            AppLog.w("ctl", "не удалось запустить сервис-сторож: ${e.javaClass.simpleName}")
        }
    }

    /** Decides what to do now. */
    fun evaluate() = ui {
        if (!prefs.enabled) { if (state != State.OFF) setState(State.OFF); return@ui }
        if (vpnUp) { if (state != State.RUNNING) setState(State.RUNNING); return@ui }
        if (state == State.STARTING) return@ui
        // A VPN that excludes this app from its tunnel is invisible to ConnectivityManager,
        // but its tun interface is still listed.
        val hidden = !foreignVpn && NetUtil.vpnInterfacePresent()
        if ((foreignVpn || hidden) && !takeOverOnce) {
            setState(State.PAUSED_OTHER_VPN, "Обход продолжит работу, когда другой VPN отключится")
            if (hidden) {
                main.removeCallbacks(hiddenPoll)
                main.postDelayed(hiddenPoll, 5000)
            }
            return@ui
        }
        if (VpnService.prepare(app) != null) {
            setState(State.NEED_CONSENT, "Нажмите, чтобы разрешить VPN-подключение")
            return@ui
        }
        takeOverOnce = false
        setState(State.STARTING)
        main.removeCallbacks(startTimeout)
        main.postDelayed(startTimeout, 45_000)
        try {
            app.startService(Intent(app, ZapretVpnService::class.java).setAction(ZapretVpnService.ACTION_START))
        } catch (e: Exception) {
            onVpnFailed("Android не дал запустить сервис (${e.javaClass.simpleName})")
        }
    }

    private val hiddenPoll: Runnable = Runnable {
        if (prefs.enabled && !vpnUp && state == State.PAUSED_OTHER_VPN) evaluate()
    }

    private fun stopVpn() {
        if (vpnUp || engine != null || state == State.STARTING) {
            runCatching { app.startService(Intent(app, ZapretVpnService::class.java).setAction(ZapretVpnService.ACTION_STOP)) }
        }
    }

    /** Full restart of the tunnel (app list, DNS, IPv6, Telegram settings changed). */
    fun reloadConfig() = ui {
        if (vpnUp) runCatching {
            app.startService(Intent(app, ZapretVpnService::class.java).setAction(ZapretVpnService.ACTION_RESTART))
        }
    }

    /** Re-applies strategy / host lists without dropping the tunnel. */
    fun reloadDesync() {
        val e = engine ?: return
        Thread({ e.reloadDesync() }, "reload-desync").apply { isDaemon = true; start() }
    }

    // ---- events from services ----

    fun onVpnStarted(e: Engine) = ui {
        engine = e
        vpnUp = true
        errorRetries = 0
        setState(State.RUNNING)
    }

    fun onVpnFailed(msg: String) = ui {
        vpnUp = false
        engine = null
        AppLog.e("ctl", msg)
        setState(State.ERROR, msg)
        if (prefs.enabled && errorRetries < 5) {
            errorRetries++
            main.removeCallbacks(retryRunnable)
            main.postDelayed(retryRunnable, 15_000L * errorRetries)
        }
    }

    private val startTimeout: Runnable = Runnable {
        if (state == State.STARTING && !vpnUp) onVpnFailed("Запуск занял слишком много времени")
    }

    private val retryRunnable: Runnable = Runnable { if (state == State.ERROR) { setState(State.OFF); evaluate() } }

    fun onVpnStopped() = ui {
        vpnUp = false
        engine = null
        if (state == State.RUNNING || state == State.STARTING) setState(State.OFF)
        if (prefs.enabled) evaluate()
    }

    /** System revoked our VPN: almost always another VPN app took over. */
    fun onRevoked() = ui {
        vpnUp = false
        engine = null
        if (!prefs.enabled) return@ui
        val at = System.currentTimeMillis()
        revokedAt = at
        foreignSeenSinceRevoke = foreignVpn
        AppLog.i("ctl", "VPN отозван системой (вероятно, включён другой VPN)")
        setState(State.PAUSED_OTHER_VPN, "Обход продолжит работу, когда другой VPN отключится")
        main.postDelayed({
            if (revokedAt == at && prefs.enabled && !vpnUp && !foreignVpn && !foreignSeenSinceRevoke) {
                if (NetUtil.vpnInterfacePresent()) evaluate() // hidden foreign VPN: wait for it to go away
                else disable("VPN отключён в системных настройках")
            }
        }, 15_000)
    }

    fun onForeignVpnChanged(present: Boolean) = ui {
        if (present == foreignVpn) return@ui
        foreignVpn = present
        if (present) {
            foreignSeenSinceRevoke = true
            main.removeCallbacks(resumeRunnable)
            if (prefs.enabled && !vpnUp) setState(State.PAUSED_OTHER_VPN, "Обход продолжит работу, когда другой VPN отключится")
            AppLog.i("ctl", "обнаружен другой VPN — пауза")
        } else {
            main.removeCallbacks(resumeRunnable)
            main.postDelayed(resumeRunnable, 3000)
        }
    }

    private val resumeRunnable: Runnable = Runnable {
        if (!foreignVpn && prefs.enabled && !vpnUp) {
            AppLog.i("ctl", "другой VPN отключён — возобновление")
            if (state == State.PAUSED_OTHER_VPN) setState(State.OFF)
            evaluate()
        }
    }

    fun onNetworkChanged() {
        engine?.onNetworkChanged()
    }
}
