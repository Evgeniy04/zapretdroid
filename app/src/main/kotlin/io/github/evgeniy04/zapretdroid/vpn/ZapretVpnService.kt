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

/**
 * Local VPN: all (or selected) apps' traffic -> tun -> hev-socks5-tunnel -> byedpi SOCKS5.
 * The app itself is excluded from the tunnel, so byedpi / Telegram bridge sockets go out directly.
 */
class ZapretVpnService : VpnService() {
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { r -> Thread(r, "vpn-worker") }
    @Volatile private var tun: ParcelFileDescriptor? = null
    @Volatile private var engine: Engine? = null
    @Volatile private var hevRunning = false

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        when (action) {
            ACTION_STOP -> worker.execute {
                teardown()
                Controller.onVpnStopped()
                stopSelf()
            }
            ACTION_RESTART -> worker.execute {
                teardown()
                setup()
            }
            else -> {
                if (action == SERVICE_INTERFACE) {
                    // Started by the system (Always-on VPN).
                    val prefs = Prefs(this)
                    if (!prefs.enabled) prefs.enabled = true
                    Controller.startGuard()
                }
                worker.execute { if (tun == null) setup() }
            }
        }
        return START_NOT_STICKY
    }

    private fun setup() {
        val prefs = Prefs(this)
        val e = Engine(this)
        if (!e.start()) {
            Controller.onVpnFailed("Не удалось запустить движок обхода")
            stopSelf()
            return
        }
        engine = e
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
            e.stop(); engine = null
            Controller.onVpnFailed("Android не разрешил создать VPN (нет согласия?)")
            stopSelf()
            return
        }
        tun = pfd
        val cfg = File(filesDir, "hev.yml")
        cfg.writeText(hevConfig(e.socksPort, ipv6))
        val ok = try { TProxy.TProxyStartService(cfg.absolutePath, pfd.fd) } catch (t: Throwable) {
            AppLog.e("vpn", "hev-socks5-tunnel: ${t.javaClass.simpleName}")
            false
        }
        if (!ok) {
            teardown()
            Controller.onVpnFailed("Не удалось запустить туннель")
            stopSelf()
            return
        }
        hevRunning = true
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

    private fun teardown() {
        if (hevRunning) {
            runCatching { TProxy.TProxyStopService() }
            hevRunning = false
        }
        tun?.let { runCatching { it.close() } }
        tun = null
        engine?.stop()
        engine = null
    }

    override fun onRevoke() {
        worker.execute { teardown() }
        Controller.onRevoked()
        super.onRevoke()
    }

    override fun onDestroy() {
        worker.execute { teardown() }
        worker.shutdown()
        super.onDestroy()
    }

    companion object {
        const val ACTION_START = "io.github.evgeniy04.zapretdroid.START"
        const val ACTION_STOP = "io.github.evgeniy04.zapretdroid.STOP"
        const val ACTION_RESTART = "io.github.evgeniy04.zapretdroid.RESTART"
        const val MTU = 8500
        const val TUN_V4 = "10.10.10.10"
        const val TUN_V6 = "fd00::10:10:10:10"
    }
}
