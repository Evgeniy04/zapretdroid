package io.github.evgeniy04.zapretdroid.vpn

import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.net.Cidr
import io.github.evgeniy04.zapretdroid.engine.Engine
import io.github.evgeniy04.zapretdroid.ui.MainActivity
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicInteger

/**
 * Local VPN: all (or selected) apps' traffic -> tun -> hev-socks5-tunnel -> byedpi SOCKS5.
 * The app itself is excluded from the tunnel, so byedpi / Telegram bridge sockets go out directly.
 */
class ZapretVpnService : VpnService() {
    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var engine: Engine? = null
    @Volatile private var hevRunning = false
    @Volatile private var destroyed = false
    @Volatile private var revoked = false
    /** Bumped on every revoke/stop request, so a setup that is already running can notice and abort. */
    private val epoch = AtomicInteger(0)

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_STOP -> {
                epoch.incrementAndGet()
                submit {
                    teardown()
                    Controller.onVpnStopped()
                    // Only stops the service if no newer start command arrived meanwhile.
                    stopSelf(startId)
                }
            }
            ACTION_RESTART -> {
                val ep = epoch.get()
                submit {
                    if (tun != null && !aborted(ep)) {
                        teardown()
                        setup(startId, ep)
                    }
                }
            }
            else -> {
                if (action == SERVICE_INTERFACE) {
                    // Started by the system (Always-on VPN).
                    val prefs = Prefs(this)
                    if (!prefs.enabled) prefs.enabled = true
                    prefs.revokedHold = false
                    Controller.startGuard()
                }
                // The epoch is taken now, so a stop or revoke that arrives before the worker
                // gets to this start cancels it.
                val ep = epoch.get()
                submit { if (tun == null) setup(startId, ep) }
            }
        }
        return START_NOT_STICKY
    }

    private fun submit(task: () -> Unit) {
        try {
            worker.execute {
                try { task() } catch (t: Throwable) {
                    AppLog.e("vpn", "сбой сервиса: ${t.javaClass.simpleName}")
                    runCatching { teardown() }
                    Controller.onVpnFailed("Внутренняя ошибка сервиса VPN")
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun aborted(myEpoch: Int) = destroyed || epoch.get() != myEpoch

    /** A start was cancelled half-way. Stop and revoke report on their own; a destroy does not. */
    private fun abortSetup() {
        teardown()
        // Never after a revoke: onVpnStopped() makes the Controller re-evaluate at once, before it
        // has heard about the revoke, and it would take the VPN slot back from the new VPN.
        if (destroyed && !revoked) Controller.onVpnStopped()
    }

    private fun setup(startId: Int, myEpoch: Int) {
        if (aborted(myEpoch)) { abortSetup(); return }
        val prefs = Prefs(this)
        val e = Engine(this)
        if (!e.start()) {
            Controller.onVpnFailed("Не удалось запустить движок обхода")
            stopSelf(startId)
            return
        }
        engine = e
        if (aborted(myEpoch)) { abortSetup(); return }
        // IPv6 is always routed into the tunnel, otherwise it would silently bypass the
        // desync (and Telegram bridge) after switching to a network that has IPv6.
        val ipv6 = true
        val b = Builder()
            .setSession("ZapretDroid")
            .setMtu(MTU)
            .addAddress(TUN_V4, 32)
            .addRoute("0.0.0.0", 0)
        if (ipv6) {
            b.addAddress(TUN_V6, 128)
            b.addRoute("::", 0)
        }
        var dnsAdded = 0
        if (e.doh != null) {
            // Virtual address inside the tunnel; byedpi hands these queries to the in-app DoH resolver.
            b.addDnsServer(io.github.evgeniy04.zapretdroid.core.net.DohServer.VIRTUAL_DNS)
            dnsAdded++
        } else for (d in prefs.dnsServers.split(',', ' ', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }) {
            val lit = Cidr.parseLiteral(d) ?: continue
            if (lit.size == 16 && !ipv6) continue
            runCatching { b.addDnsServer(d); dnsAdded++ }
        }
        if (dnsAdded == 0) b.addDnsServer("8.8.8.8")
        applyAppRules(b, prefs)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) b.setMetered(false)
        b.setUnderlyingNetworks(null)
        b.setConfigureIntent(
            PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        )
        val pfd = try { b.establish() } catch (ex: Exception) { null }
        if (pfd == null) {
            // Not "prepared" any more: another VPN app claimed the slot after our check.
            val wasAborted = aborted(myEpoch)
            abortSetup()
            if (!wasAborted) Controller.onEstablishRefused()
            stopSelf(startId)
            return
        }
        tun = pfd
        holdsTun = true
        if (aborted(myEpoch)) { abortSetup(); return }
        val cfg = File(filesDir, "hev.yml")
        cfg.writeText(hevConfig(e.socksPort, ipv6))
        val ok = try { TProxy.TProxyStartService(cfg.absolutePath, pfd.fd) } catch (t: Throwable) {
            AppLog.e("vpn", "hev-socks5-tunnel: ${t.javaClass.simpleName}")
            false
        }
        if (!ok) {
            teardown()
            Controller.onVpnFailed("Не удалось запустить туннель")
            stopSelf(startId)
            return
        }
        hevRunning = true
        if (aborted(myEpoch)) { abortSetup(); return }
        tunnelUp = true
        AppLog.i("vpn", "туннель поднят")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && runCatching { isLockdownEnabled }.getOrDefault(false)) {
            Controller.warning = "В настройках Android включено «Блокировать соединения без VPN» — обход не сможет работать. Отключите эту опцию."
            AppLog.e("vpn", "включена блокировка соединений без VPN — отключите её в настройках VPN")
        } else Controller.warning = ""
        Controller.onVpnStarted(e)
    }

    private fun applyAppRules(b: Builder, prefs: Prefs) {
        val pkgs = prefs.appPackages.filter { it != packageName }
        val mode = prefs.appMode
        if (mode == "only") {
            var added = 0
            for (p in pkgs) {
                try { b.addAllowedApplication(p); added++ } catch (_: PackageManager.NameNotFoundException) {}
            }
            if (added > 0) return
            AppLog.w("vpn", "список приложений пуст — туннель для всех приложений")
        }
        runCatching { b.addDisallowedApplication(packageName) }
        if (mode == "exclude") {
            for (p in pkgs) {
                try { b.addDisallowedApplication(p) } catch (_: PackageManager.NameNotFoundException) {}
            }
        }
    }

    private fun hevConfig(port: Int, ipv6: Boolean) = buildString {
        appendLine("tunnel:")
        appendLine("  mtu: $MTU")
        appendLine("  ipv4: $TUN_V4")
        if (ipv6) appendLine("  ipv6: '$TUN_V6'")
        appendLine("socks5:")
        appendLine("  port: $port")
        appendLine("  address: 127.0.0.1")
        appendLine("  udp: 'udp'")
        appendLine("misc:")
        appendLine("  task-stack-size: 81920")
        appendLine("  log-level: error")
    }

    /** Returns true if the tunnel was up (i.e. the Controller believes it is running). */
    private fun teardown(): Boolean {
        val wasUp = tunnelUp
        tunnelUp = false
        if (hevRunning) {
            runCatching { TProxy.TProxyStopService() }
            hevRunning = false
        }
        tun?.let { runCatching { it.close() } }
        tun = null
        holdsTun = false
        engine?.stop()
        engine = null
        return wasUp
    }

    override fun onRevoke() {
        revoked = true
        epoch.incrementAndGet()
        // Notify after the teardown and from the worker, so that a start that was just being
        // reported cannot overtake the revoke on the main thread.
        submit {
            teardown()
            Controller.onRevoked()
        }
        super.onRevoke()
    }

    override fun onDestroy() {
        destroyed = true
        epoch.incrementAndGet()
        submit {
            // Normally everything is already down here; if not, the Controller must learn about it.
            if (teardown() && !revoked) Controller.onVpnStopped()
        }
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "io.github.evgeniy04.zapretdroid.START"
        const val ACTION_STOP = "io.github.evgeniy04.zapretdroid.STOP"
        const val ACTION_RESTART = "io.github.evgeniy04.zapretdroid.RESTART"
        const val MTU = 8500
        // 198.18.0.0/15 is reserved for benchmarking (RFC 2544) and never used by real LANs,
        // unlike 10.x which may collide with home/corporate networks.
        const val TUN_V4 = "198.18.0.1"
        const val TUN_V6 = "fd00::10:10:10:10"

        // One worker for all instances of the service: the native tunnel is a process-wide
        // singleton, so a new instance must not start it while an old one is still stopping it.
        private val worker: ExecutorService =
            Executors.newSingleThreadExecutor { r -> Thread(r, "vpn-worker").apply { isDaemon = true } }

        /** True while the tun + hev-socks5-tunnel pair is believed to be up. */
        @Volatile var tunnelUp = false
            private set

        /** True from establish() until the tun is closed, whatever the Controller believes. */
        @Volatile var holdsTun = false
            private set

        /** Watchdog helper: false if the native tunnel thread has died behind our back. */
        fun tunnelHealthy(): Boolean =
            tunnelUp && runCatching { TProxy.TProxyIsRunning() }.getOrDefault(true)
    }
}
