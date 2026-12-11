package io.github.evgeniy04.zapretdroid

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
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
 * Another app's VPN is never disconnected unless the user explicitly chose that.
 */
object Controller {
    enum class State {
        OFF, STARTING, RUNNING, PAUSED_OTHER_VPN, REVOKED, NEED_CONSENT, ERROR,
        /**
         * Switched on, and nothing that is switched on needs the VPN interface (only Telegram
         * through the local proxy, or no component at all): no tunnel is started.
         */
        NO_TUNNEL,
    }

    private const val MSG_PAUSED = "Обход продолжит работу, когда другой VPN отключится"
    private const val MSG_PAUSED_HIDDEN = "На устройстве работает VPN, который этому приложению не виден. Обход включится, " +
        "когда он отключится. Если это VPN рабочего профиля — включите в настройках «Не ждать VPN, который не касается этого приложения»"
    private const val BOOT_HOLD_MS = 20_000L
    private const val BOOT_WINDOW_MS = 180_000L
    private const val MSG_REVOKED = "VPN был отключён системой. Нажмите «Возобновить», чтобы включить обход снова"
    private const val POLL_MS = 5_000L
    private const val REVOKE_GRACE_MS = 20_000L
    private const val RESUME_DEBOUNCE_MS = 10_000L
    private const val STABLE_MS = 120_000L

    lateinit var app: Context
        private set
    lateinit var prefs: Prefs
        private set
    val main = Handler(Looper.getMainLooper())

    @Volatile var state = State.OFF; private set
    @Volatile var detail = ""; private set
    @Volatile var vpnUp = false; private set
    @Volatile var engine: Engine? = null; private set
    /** Last value reported by the network callbacks. Only a trigger: decisions use [foreignVpnNow]. */
    @Volatile var foreignVpn = false; private set
    @Volatile var warning = ""

    /** elapsedRealtime of the last revoke that is not yet explained by a foreign VPN, or 0. */
    private var revokedAt = 0L
    /** elapsedRealtime of the first look that found no other VPN while paused; 0 = none yet, 1 = skip the debounce. */
    private var clearSince = 0L
    private var takeOverOnce = false
    /** Do not start before this moment (elapsedRealtime) unless the user asks: another VPN may be coming up. */
    private var holdUntil = 0L
    private var errorRetries = 0
    private val listeners = CopyOnWriteArraySet<() -> Unit>()

    fun init(ctx: Context) {
        app = ctx.applicationContext
        prefs = Prefs(app)
        if (prefs.enabled) main.post { startGuard() }
    }

    /**
     * The set of components changed in the settings: the local Telegram proxy is started or
     * stopped, and the VPN interface is taken down or brought up if it is no longer / now needed.
     */
    fun onComponentsChanged() = ui {
        io.github.evgeniy04.zapretdroid.engine.TgProxy.sync(app)
        if (!prefs.enabled) return@ui
        if (state == State.NO_TUNNEL && Components.needsTunnel(prefs)) setState(State.OFF)
        evaluate()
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

    /** Something shown on screen changed (state, health, progress). May be called from any thread. */
    fun notifyChanged() = ui {
        listeners.forEach { runCatching { it() } }
    }

    private fun ui(f: () -> Unit) { if (Looper.myLooper() == Looper.getMainLooper()) f() else main.post(f) }

    const val VPN_NONE = 0
    /** Another app's VPN carries this app's traffic. */
    const val VPN_VISIBLE = 1
    /** A VPN exists on the device, but not for this app: it excludes us or runs in another profile. */
    const val VPN_HIDDEN = 2

    /**
     * Fresh look at the system: is another app's VPN up right now? Covers VPNs that are invisible
     * to ConnectivityManager for this app by looking for a tun interface.
     *
     * Must be consulted before every VpnService.prepare(): for an app that already has the user's
     * consent, prepare() silently disconnects whatever VPN is currently active.
     */
    fun foreignVpnKind(): Int {
        // Since Android 11 a VPN network names its owner, so another app's VPN is recognised even
        // while our own tunnel is still being set up or torn down.
        val precise = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R
        if (ZapretVpnService.holdsTun) {
            // Below Android 11 a VPN network and a tun interface cannot be told from our own.
            if (!precise) return VPN_NONE
            if (NetUtil.activeNetworkIsForeignVpn(app)) return VPN_VISIBLE
            return if (!prefs.ignoreHiddenVpn && NetUtil.foreignVpnActive(app, false)) VPN_HIDDEN else VPN_NONE
        }
        if (NetUtil.activeNetworkIsForeignVpn(app)) return VPN_VISIBLE
        if (prefs.ignoreHiddenVpn) return VPN_NONE
        return if (NetUtil.foreignVpnActive(app, false) || NetUtil.vpnInterfacePresent()) VPN_HIDDEN else VPN_NONE
    }

    fun foreignVpnNow(): Boolean = foreignVpnKind() != VPN_NONE

    /**
     * Called at boot: other VPN apps start at the same time, give them a moment to show up.
     * [fromSystem] = the broadcast is one only Android itself can send. It may arrive long after
     * the device was switched on (it waits for the first unlock), so it always counts. The boot
     * broadcasts of some vendors can be sent by any app: those count only right after a real boot
     * and only once, so that repeating them cannot keep the bypass from starting.
     */
    fun holdAfterBoot(fromSystem: Boolean) = ui {
        if (!fromSystem && (SystemClock.elapsedRealtime() >= BOOT_WINDOW_MS || bootHoldUsed)) return@ui
        bootHoldUsed = true
        holdUntil = SystemClock.elapsedRealtime() + BOOT_HOLD_MS
    }
    private var bootHoldUsed = false

    // ---- user actions ----

    /** [takeOver]: start even if another VPN is active (user explicitly asked). */
    fun enable(takeOver: Boolean = false) = ui {
        prefs.enabled = true
        prefs.revokedHold = false
        revokedAt = 0
        clearSince = 1 // an explicit user action needs no debounce
        holdUntil = 0
        takeOverOnce = takeOver
        errorRetries = 0
        if (state == State.REVOKED || state == State.ERROR) setState(State.OFF)
        startGuard()
        io.github.evgeniy04.zapretdroid.engine.TgProxy.sync(app)
        evaluate()
    }

    fun disable(reason: String = "") = ui {
        prefs.enabled = false
        prefs.revokedHold = false
        revokedAt = 0
        takeOverOnce = false
        main.removeCallbacks(resumeRunnable)
        main.removeCallbacks(retryRunnable)
        main.removeCallbacks(pollRunnable)
        main.removeCallbacks(startTimeout)
        main.removeCallbacks(stableRunnable)
        stopVpn()
        io.github.evgeniy04.zapretdroid.engine.TgProxy.stop()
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

    private fun poll(ms: Long) {
        main.removeCallbacks(pollRunnable)
        main.postDelayed(pollRunnable, ms)
    }

    private val pollRunnable: Runnable = Runnable {
        if (prefs.enabled && !vpnUp && state != State.STARTING) evaluate()
    }

    /** Decides what to do now. */
    fun evaluate(): Unit = ui {
        main.removeCallbacks(pollRunnable)
        if (!prefs.enabled) { if (state != State.OFF) setState(State.OFF); return@ui }
        if (!Components.needsTunnel(prefs)) {
            // Nothing that is switched on needs the VPN interface. A tunnel that is up or coming
            // up is taken down (its "stopped" report brings us back here); no VPN consent is
            // asked for and no other VPN is waited for.
            main.removeCallbacks(retryRunnable)
            if (vpnUp || engine != null || state == State.STARTING || ZapretVpnService.holdsTun || ZapretVpnService.tunnelUp) {
                stopVpn()
                poll(1_000)
                return@ui
            }
            revokedAt = 0
            takeOverOnce = false
            if (prefs.revokedHold) prefs.revokedHold = false
            setState(State.NO_TUNNEL)
            return@ui
        }
        if (vpnUp) { if (state != State.RUNNING) setState(State.RUNNING); return@ui }
        if (state == State.STARTING) return@ui
        if (ZapretVpnService.holdsTun) {
            // Our own service is still starting or stopping a tunnel; look again when it settled.
            poll(1_000)
            return@ui
        }
        if (!takeOverOnce) {
            val now = SystemClock.elapsedRealtime()
            val kind = foreignVpnKind()
            if (kind != VPN_NONE) {
                // Another VPN is up: this also explains a preceding revoke.
                clearSince = 0
                revokedAt = 0
                holdUntil = 0
                if (prefs.revokedHold) prefs.revokedHold = false
                setState(State.PAUSED_OTHER_VPN, if (kind == VPN_HIDDEN) MSG_PAUSED_HIDDEN else MSG_PAUSED)
                poll(POLL_MS)
                return@ui
            }
            if (clearSince == 0L) clearSince = now
            if (now < holdUntil) {
                // Another VPN app may be about to connect (boot, or it just claimed the VPN slot).
                poll(minOf(holdUntil - now, 2_000L))
                return@ui
            }
            if (revokedAt != 0L) {
                // Just revoked and no other VPN visible yet: its handover may still be in progress.
                if (now - revokedAt < REVOKE_GRACE_MS) {
                    setState(State.PAUSED_OTHER_VPN, MSG_PAUSED)
                    poll(2_000)
                    return@ui
                }
                // Nobody took over: the user disconnected us in the system settings. Respect that,
                // but keep watching - if a VPN shows up later, we go back to automatic pause/resume.
                revokedAt = 0
                prefs.revokedHold = true
                AppLog.i("ctl", "VPN отключён в системных настройках — жду команды пользователя")
            }
            if (prefs.revokedHold) {
                setState(State.REVOKED, MSG_REVOKED)
                poll(POLL_MS * 2)
                return@ui
            }
            if (state == State.PAUSED_OTHER_VPN) {
                // Resume only when no other VPN has been seen for a while: a VPN app that is
                // reconnecting or switching servers has no tun for a moment, and starting in that
                // gap would take the VPN slot away from it.
                val waited = now - clearSince
                if (waited < RESUME_DEBOUNCE_MS) {
                    poll(minOf(RESUME_DEBOUNCE_MS - waited, 2_000L))
                    return@ui
                }
                AppLog.i("ctl", "другой VPN отключён — возобновление")
            }
        }
        clearSince = 0
        holdUntil = 0
        // Safe: either no other VPN is up, or the user explicitly asked to replace it.
        val consent = try { VpnService.prepare(app) } catch (e: Exception) {
            // e.g. another app's always-on VPN with lockdown, or a restricted profile
            takeOverOnce = false
            onVpnFailed("Android не разрешает этому приложению VPN (${e.javaClass.simpleName})")
            return@ui
        }
        if (consent != null) {
            takeOverOnce = false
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

    private fun stopVpn() {
        if (vpnUp || engine != null || state == State.STARTING || ZapretVpnService.tunnelUp) {
            runCatching { app.startService(Intent(app, ZapretVpnService::class.java).setAction(ZapretVpnService.ACTION_STOP)) }
        }
    }

    private fun tell(action: String) {
        runCatching { app.startService(Intent(app, ZapretVpnService::class.java).setAction(action)) }
    }

    /**
     * The VPN parameters themselves changed (which apps go through it, DNS): a new VPN interface
     * is set up. The old one stays until the new one exists, so nothing leaks in between.
     */
    fun reloadConfig() = ui { if (vpnUp) tell(ZapretVpnService.ACTION_RESTART) }

    /**
     * Re-applies everything else (strategy, host lists, Telegram, encrypted DNS servers). byedpi
     * reads its settings at start and is never restarted on the same port (see ByedpiProcess),
     * so a new engine is started behind the VPN interface, which stays up meanwhile.
     */
    fun reloadDesync() = ui { if (vpnUp) tell(ZapretVpnService.ACTION_RELOAD) }

    private var engineDeaths = 0
    private var engineDeathAt = 0L
    /** An engine whose byedpi exited before the engine was reported as started. */
    private var deadEarly: Engine? = null
    private var deadHandled: Engine? = null

    /** The watchdog found a replacement of the engine that does not come to an end. */
    fun onReloadStuck() = ui {
        if (!vpnUp || state == State.ERROR) return@ui
        // The service's worker is stuck in native code; nothing queued behind it will run.
        // At least the status must not go on saying "working".
        AppLog.e("ctl", "перезапуск движка обхода не завершился")
        setState(State.ERROR, "Перезапуск обхода не завершился. Закройте приложение (в списке недавних) и откройте снова")
    }

    /** byedpi of engine [e] exited on its own: its port must not be used any more. */
    fun onEngineDead(e: Engine) = ui {
        if (engine !== e) {
            // Perhaps the tunnel with this engine is just coming up: onVpnStarted() will ask.
            deadEarly = e
            return@ui
        }
        // The same death can be reported twice (noticed at start, then by the process watcher).
        if (deadHandled === e) return@ui
        deadHandled = e
        if (!vpnUp || !prefs.enabled) return@ui
        val now = SystemClock.elapsedRealtime()
        if (now - engineDeathAt > 120_000) engineDeaths = 0
        engineDeathAt = now
        if (++engineDeaths <= 2) {
            AppLog.w("ctl", "движок обхода остановился — перезапуск на новом порту")
            tell(ZapretVpnService.ACTION_RELOAD)
        } else {
            // It keeps dying: stop the tunnel instead of leaving it up with nothing behind it.
            engineDeaths = 0
            stopVpn()
            onVpnFailed(
                if (prefs.strategyMode == "custom") "Движок обхода не запускается — проверьте свои параметры byedpi в настройках"
                else "Движок обхода не запускается"
            )
        }
    }

    // ---- events from services ----

    fun onVpnStarted(e: Engine) = ui {
        main.removeCallbacks(startTimeout)
        main.removeCallbacks(retryRunnable)
        engine = e
        vpnUp = true
        deadHandled = null
        clearSince = 0
        if (!prefs.enabled) { stopVpn(); return@ui } // switched off while starting
        if (!Components.needsTunnel(prefs)) { evaluate(); return@ui } // the components changed while starting
        // The count of failed starts is forgotten only when this start proves stable: an engine
        // that comes up and dies again a moment later must not be retried at full speed forever.
        main.removeCallbacks(stableRunnable)
        main.postDelayed(stableRunnable, STABLE_MS)
        setState(State.RUNNING)
        // Also after a restart, when the state itself did not change: there is a new engine.
        notifyChanged()
        val died = deadEarly === e || e.byedpi?.isAlive == false
        deadEarly = null
        if (died) onEngineDead(e)
    }

    private val stableRunnable: Runnable = Runnable { if (vpnUp) { errorRetries = 0; engineDeaths = 0 } }

    fun onVpnFailed(msg: String): Unit = ui {
        vpnUp = false
        engine = null
        deadEarly = null
        AppLog.e("ctl", msg)
        main.removeCallbacks(startTimeout)
        main.removeCallbacks(stableRunnable)
        if (!prefs.enabled) { setState(State.OFF); return@ui }
        // The tunnel is not wanted any more (the components were changed meanwhile): no error, no retry.
        if (!Components.needsTunnel(prefs)) { setState(State.OFF); evaluate(); return@ui }
        setState(State.ERROR, msg)
        // Keep trying on our own: quickly at first, then every five minutes.
        if (errorRetries < 20) errorRetries++
        main.removeCallbacks(retryRunnable)
        main.postDelayed(retryRunnable, minOf(15_000L * errorRetries, 300_000L))
    }

    private val startTimeout: Runnable = Runnable {
        if (state == State.STARTING && !vpnUp) onVpnFailed("Запуск занял слишком много времени")
    }

    private val retryRunnable: Runnable = Runnable { if (state == State.ERROR) { setState(State.OFF); evaluate() } }

    fun onVpnStopped() = ui {
        vpnUp = false
        engine = null
        deadEarly = null
        main.removeCallbacks(startTimeout)
        main.removeCallbacks(stableRunnable)
        if (state == State.RUNNING || state == State.STARTING) setState(State.OFF)
        // After an error the retry timer decides when to try again - unless no tunnel is wanted
        // any more: then there is no retry timer, and nobody else would leave the error state.
        if (prefs.enabled && (state != State.ERROR || !Components.needsTunnel(prefs))) evaluate()
    }

    /** System revoked our VPN: almost always another VPN app took over. */
    fun onRevoked() = ui {
        vpnUp = false
        engine = null
        deadEarly = null
        main.removeCallbacks(startTimeout)
        main.removeCallbacks(stableRunnable)
        if (!prefs.enabled) { if (state != State.OFF) setState(State.OFF); return@ui }
        revokedAt = SystemClock.elapsedRealtime()
        clearSince = 0
        AppLog.i("ctl", "VPN отозван системой (вероятно, включён другой VPN)")
        setState(State.PAUSED_OTHER_VPN, MSG_PAUSED)
        poll(2_000)
    }

    /**
     * establish() returned null although prepare() had passed: another VPN app claimed the slot in
     * between. Step back and give it time to appear instead of retrying right away.
     */
    fun onEstablishRefused() = ui {
        vpnUp = false
        engine = null
        main.removeCallbacks(startTimeout)
        if (!prefs.enabled) { if (state != State.OFF) setState(State.OFF); return@ui }
        AppLog.i("ctl", "Android не дал создать VPN — вероятно, подключается другой VPN")
        holdUntil = SystemClock.elapsedRealtime() + REVOKE_GRACE_MS
        clearSince = 0
        setState(State.PAUSED_OTHER_VPN, MSG_PAUSED)
        poll(2_000)
    }

    /** The native tunnel died without anybody asking (watchdog). */
    fun onTunnelDied() = ui {
        if (!vpnUp || !prefs.enabled) return@ui
        AppLog.w("ctl", "туннель остановился сам — перезапуск")
        tell(ZapretVpnService.ACTION_RESTART)
    }

    /** The service that was running the tunnel is gone, but nobody told us (watchdog). */
    fun onServiceLost() = ui {
        if (!vpnUp) return@ui
        AppLog.w("ctl", "сервис VPN пропал — перезапуск")
        onVpnStopped()
    }

    fun onForeignVpnChanged(present: Boolean) = ui {
        if (present == foreignVpn) return@ui
        foreignVpn = present
        main.removeCallbacks(resumeRunnable)
        if (present) {
            if (prefs.enabled && !vpnUp && state != State.STARTING) {
                AppLog.i("ctl", "обнаружен другой VPN — пауза")
                evaluate()
            }
        } else {
            main.postDelayed(resumeRunnable, 1000)
        }
    }

    private val resumeRunnable: Runnable = Runnable {
        if (prefs.enabled && !vpnUp && state == State.PAUSED_OTHER_VPN) evaluate()
    }

    fun onNetworkChanged() {
        engine?.onNetworkChanged()
    }
}
