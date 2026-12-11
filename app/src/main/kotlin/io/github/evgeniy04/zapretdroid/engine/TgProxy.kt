package io.github.evgeniy04.zapretdroid.engine

import android.content.Context
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.net.DohServer
import io.github.evgeniy04.zapretdroid.core.tg.CfProxy
import io.github.evgeniy04.zapretdroid.core.tg.MtProtoProxyServer
import io.github.evgeniy04.zapretdroid.core.tg.TgBridge
import io.github.evgeniy04.zapretdroid.core.tg.TgConfig
import io.github.evgeniy04.zapretdroid.core.tg.WsPool
import io.github.evgeniy04.zapretdroid.safely
import java.util.concurrent.Executors

/**
 * Telegram through the built-in local proxy (an MTProto proxy on 127.0.0.1, the way tg-ws-proxy
 * itself works on a computer). Unlike everything else in the app it does not need the VPN
 * interface: Telegram connects to the proxy by itself once it has been pointed at it. So it
 * runs whenever the app is switched on - also while another app's VPN holds the only VPN slot
 * Android has, and the bypass for sites is paused.
 *
 * It has a bridge of its own, separate from the one the engine uses behind the VPN interface.
 */
object TgProxy {
    private val worker = Executors.newSingleThreadExecutor { r -> Thread(r, "tg-proxy").apply { isDaemon = true } }

    private var bridgeRef: TgBridge? = null
    private var server: MtProtoProxyServer? = null
    private var doh: DohServer? = null
    private var key = ""

    /** The port the proxy listens on, 0 when it is not running. */
    @Volatile var port = 0; private set
    /** Why the proxy is not running although it should be, or null. */
    @Volatile var error: String? = null; private set
    @Volatile var bridge: TgBridge? = null; private set

    val isRunning get() = port > 0

    /** Brings the proxy in line with the settings: starts, stops or restarts it. Returns at once. */
    fun sync(ctx: Context) {
        val app = ctx.applicationContext
        submit { apply(app) }
    }

    fun stop() = submit { halt(null); error = null }

    /** Another network (or another app's VPN came or went): connections and what was learnt are stale. */
    fun onNetworkChanged() = submit {
        val b = bridgeRef ?: return@submit
        // With an engine running, the engine forgets what the old network taught on its own restart.
        if (Controller.engine == null) {
            CfProxy.reset()
            WsPool.forgetNetwork()
        }
        doh?.resetCooldown()
        b.pool.reset()
        b.pool.warmup()
    }

    /** The tg:// link that makes Telegram offer to add this proxy; null if the secret is damaged. */
    fun link(p: Prefs): String? =
        MtProtoProxyServer.parseSecret(p.mtprotoSecret)?.let { MtProtoProxyServer.linkFor(p.mtprotoPort, it) }

    /** Opens Telegram on its "add proxy" sheet. The link stays on the phone: it is handed to Telegram only. */
    fun openInTelegram(activity: android.app.Activity) {
        val link = link(Prefs(activity)) ?: return
        try {
            activity.startActivity(android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(link)))
        } catch (e: Exception) {
            android.widget.Toast.makeText(activity, "Telegram не установлен", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    private fun submit(task: () -> Unit) {
        try { worker.execute { safely("tg-proxy") { task() } } } catch (_: java.util.concurrent.RejectedExecutionException) {}
    }

    private fun settingsKey(p: Prefs) = listOf(
        p.mtprotoPort, p.mtprotoSecret, p.tgDcRedirects, p.cfProxy, p.cfAllowPlain,
        p.dohEnabled, p.dohEndpoints, p.dnsPlainFallback, p.dnsServers,
    ).joinToString("|")

    private fun apply(ctx: Context) {
        val p = Prefs(ctx)
        if (!p.enabled || !p.mtprotoEnabled) { halt(p.dohEnabled); error = null; return }
        val k = settingsKey(p)
        if (server != null && k == key) {
            // Telegram has come with the right secret: the "connect Telegram" hint is not needed
            // any more (remembered, the count starts from zero with every restart of the proxy).
            if (!p.tgProxyLinked && (bridgeRef?.proxyClients?.get() ?: 0L) > 0) { p.tgProxyLinked = true; Controller.notifyChanged() }
            return
        }
        // Between the old proxy and the new one a connection that is still winding down finds no
        // resolver at all when encrypted DNS is on - never the system one.
        halt(p.dohEnabled)
        val secret = MtProtoProxyServer.parseSecret(p.mtprotoSecret)
        if (secret == null) {
            fail("секрет прокси повреждён")
            return
        }
        val b = TgBridge(TgConfig(
            dcRedirects = TgConfig.parseDcRedirects(p.tgDcRedirects), cfProxyEnabled = p.cfProxy, cfAllowPlain = p.cfAllowPlain,
        ))
        val s = try { MtProtoProxyServer(b, p.mtprotoPort, secret).also { it.start() } } catch (e: Exception) {
            runCatching { b.shutdown() }
            fail("порт ${p.mtprotoPort} занят другим приложением")
            return
        }
        // Names of the fallback domains are resolved through encrypted DNS, the same way the
        // engine does it; this resolver only answers the app's own questions.
        val d = if (!p.dohEnabled) null else runCatching {
            DohServer(
                DohServer.parseEndpoints(p.dohEndpoints).ifEmpty { DohServer.DEFAULT_ENDPOINTS },
                if (p.dnsPlainFallback) EngineFiles.plainDns(p) else emptyList(),
            )
        }.getOrNull()
        p.cfDomains.takeIf { it.size >= 3 }?.let { CfProxy.setDomains(it) }
        doh = d
        OwnDns.proxy(d, p.dohEnabled && (d != null || !p.dnsPlainFallback))
        bridgeRef = b
        bridge = b
        server = s
        key = k
        port = s.port
        error = null
        b.pool.warmup()
        AppLog.i("tgproxy", "прокси для Telegram работает на порту ${s.port}")
        Controller.notifyChanged()
    }

    /** The watchdog asks again every half a minute: the same failure is written to the log once. */
    private fun fail(why: String) {
        if (error == why) return
        error = why
        AppLog.e("tgproxy", "прокси для Telegram не запущен: $why")
        Controller.notifyChanged()
    }

    /** [encrypted]: whether encrypted DNS is on in the settings; null when the caller cannot tell. */
    private fun halt(encrypted: Boolean?) {
        val was = server != null
        runCatching { server?.stop() }
        server = null
        runCatching { bridgeRef?.shutdown() }
        bridgeRef = null
        bridge = null
        OwnDns.proxy(null, encrypted)
        runCatching { doh?.stop() }
        doh = null
        key = ""
        port = 0
        if (was) {
            AppLog.i("tgproxy", "прокси для Telegram остановлен")
            Controller.notifyChanged()
        }
    }
}
