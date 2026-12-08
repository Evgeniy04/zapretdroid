package io.github.evgeniy04.zapretdroid.engine

import io.github.evgeniy04.zapretdroid.safely
import android.content.Context
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiConfig
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiOptions
import io.github.evgeniy04.zapretdroid.core.tg.CfProxy
import io.github.evgeniy04.zapretdroid.core.tg.MtProtoProxyServer
import io.github.evgeniy04.zapretdroid.core.tg.TgBridge
import io.github.evgeniy04.zapretdroid.core.tg.TgConfig
import io.github.evgeniy04.zapretdroid.core.tg.TgSocksServer

/**
 * The traffic-processing stack that sits behind the VPN tunnel:
 * byedpi (DPI desync, SOCKS5) + Telegram WebSocket bridge (+ optional local MTProto proxy).
 */
class Engine(private val ctx: Context) {
    private val prefs = Prefs(ctx)
    val files = EngineFiles(ctx)
    var bridge: TgBridge? = null; private set
    private var tgSocks: TgSocksServer? = null
    var mtproto: MtProtoProxyServer? = null; private set
    @Volatile var byedpi: ByedpiProcess? = null; private set
    val socksPort: Int get() = byedpi?.port ?: 0
    @Volatile private var v6Usable = false
    /** The network this engine was started on, and when (elapsed realtime). */
    @Volatile private var network: android.net.Network? = null
    @Volatile var startedAt = 0L; private set
    var doh: io.github.evgeniy04.zapretdroid.core.net.DohServer? = null; private set

    /** Only our own process (byedpi is our child, same UID) may use the Telegram SOCKS port. */
    private val ownUidOnly: (java.net.Socket) -> Boolean = { s ->
        if (android.os.Build.VERSION.SDK_INT < 29) true else {
            val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)!!
            val uid = try {
                cm.getConnectionOwnerUid(
                    android.system.OsConstants.IPPROTO_TCP,
                    s.remoteSocketAddress as java.net.InetSocketAddress,
                    s.localSocketAddress as java.net.InetSocketAddress,
                )
            } catch (e: Exception) { android.os.Process.INVALID_UID }
            // Only a clear answer "another app" is refused; no answer must not break Telegram.
            !(uid >= android.os.Process.FIRST_APPLICATION_UID && uid != android.os.Process.myUid())
        }
    }

    private fun computeV6() = prefs.ipv6Mode == "auto" && io.github.evgeniy04.zapretdroid.vpn.NetUtil.hasGlobalIpv6(ctx)

    fun tgConfig(): TgConfig {
        val dc = TgConfig.parseDcRedirects(prefs.tgDcRedirects)
        return TgConfig(dcRedirects = dc, cfProxyEnabled = prefs.cfProxy, cfAllowPlain = prefs.cfAllowPlain)
    }

    @Synchronized
    fun start(): Boolean {
        stop()
        if (!StrategyTester.isRunning && !StrategyTester.hasInstances) ByedpiProcess.killStale()
        EngineFiles.netKey = io.github.evgeniy04.zapretdroid.vpn.NetUtil.networkKey(ctx)
        Health.reset()
        // What was learnt about the routes to Telegram stays valid for a new engine on the same
        // network a moment later (new settings, a new strategy); on another network it does not.
        val net = EngineFiles.netKey
        val now = android.os.SystemClock.elapsedRealtime()
        val nw = io.github.evgeniy04.zapretdroid.vpn.NetUtil.activeNetwork(ctx)
        if (net != lastNet || nw != lastNetwork || now - lastStopAt > 600_000) {
            CfProxy.reset()
            io.github.evgeniy04.zapretdroid.core.tg.WsPool.forgetNetwork()
        }
        lastNet = net
        lastNetwork = nw
        network = nw
        startedAt = now
        files.prepare(prefs)
        v6Usable = computeV6()
        prefs.cfDomains.takeIf { it.size >= 3 }?.let { CfProxy.setDomains(it) }

        if (prefs.tgEnabled || prefs.mtprotoEnabled) {
            val b = TgBridge(tgConfig())
            bridge = b
            if (prefs.tgEnabled) {
                tgSocks = runCatching { TgSocksServer(b).also { it.acceptFilter = ownUidOnly; it.start() } }
                    .onFailure { AppLog.e("engine", "не удалось запустить мост Telegram") }.getOrNull()
            }
            if (prefs.mtprotoEnabled) {
                val secret = MtProtoProxyServer.parseSecret(prefs.mtprotoSecret)
                if (secret == null) AppLog.e("engine", "секрет MTProto-прокси повреждён — локальный прокси не запущен")
                else mtproto = runCatching { MtProtoProxyServer(b, prefs.mtprotoPort, secret).also { it.start() } }
                    .onFailure { AppLog.e("engine", "порт MTProto-прокси ${prefs.mtprotoPort} занят") }.getOrNull()
            }
            b.pool.warmup()
        }

        if (prefs.dohEnabled) {
            val eps = io.github.evgeniy04.zapretdroid.core.net.DohServer.parseEndpoints(prefs.dohEndpoints)
                .ifEmpty { io.github.evgeniy04.zapretdroid.core.net.DohServer.DEFAULT_ENDPOINTS }
            // Plain DNS is used only when every DoH endpoint is unreachable, and only if allowed.
            val fallback = if (!prefs.dnsPlainFallback) emptyList()
            else EngineFiles.plainDns(prefs)
            doh = runCatching { io.github.evgeniy04.zapretdroid.core.net.DohServer(eps, fallback).start() }
                .onFailure { AppLog.e("engine", "не удалось запустить DoH") }.getOrNull()
            doh?.warmUp()
        }
        // The app's own name lookups (Cloudflare fallback domains for Telegram) use the same
        // encrypted resolver instead of the network's DNS.
        val resolverDoh = doh
        io.github.evgeniy04.zapretdroid.core.net.Net.resolver =
            if (resolverDoh != null) { host -> resolverDoh.lookup(host).firstOrNull() } else null
        val dohPort = doh?.port
        val port = ByedpiProcess.freePort()
        val p = ByedpiProcess(ctx, port, { buildArgs(port) }, env = {
            if (dohPort != null) mapOf(
                "ZD_DNS_FROM" to io.github.evgeniy04.zapretdroid.core.net.DohServer.VIRTUAL_DNS,
                "ZD_DNS_TO_PORT" to dohPort.toString(),
            ) else emptyMap()
        }, onFatal = { io.github.evgeniy04.zapretdroid.Controller.onEngineDead(this) })
        byedpi = p
        if (!p.start()) {
            AppLog.e("engine", "byedpi не запустился")
            stop()
            return false
        }
        AppLog.i("engine", "запущено: ${EngineFiles.describe(prefs)}")
        return true
    }

    private fun buildArgs(port: Int): List<String> = ByedpiConfig.build(
        ByedpiOptions(
            listenPort = port,
            hostsFile = files.hosts.absolutePath,
            excludeFile = if (files.hasExclude()) files.exclude.absolutePath else null,
            chain = EngineFiles.chain(prefs),
            tgSocksPort = tgSocks?.port,
            tgIpsetFile = if (tgSocks != null) files.tgIpset.absolutePath else null,
            quicFake = prefs.quicFake,
            quicFakeFile = files.quic.absolutePath.takeIf { files.quic.exists() },
            discordVoice = prefs.discordVoice,
            stunFakeFile = files.stun.absolutePath.takeIf { files.stun.exists() },
            customTcpArgs = EngineFiles.customArgs(prefs),
            scope = prefs.scope,
            ipv4Only = !v6Usable,
            virtualDns = if (doh != null) io.github.evgeniy04.zapretdroid.core.net.DohServer.VIRTUAL_DNS else null,
        )
    )

    /** True if the device is now on another network than the one this engine was started on. */
    fun onOtherNetwork(): Boolean {
        val now = io.github.evgeniy04.zapretdroid.vpn.NetUtil.activeNetwork(ctx) ?: return false
        return now != network
    }

    /** Runs on a background thread: closing sockets and probing must stay off the main thread. */
    fun onNetworkChanged() {
        Thread({ safely("bg") {
            if (byedpi == null) return@safely
            if (!onOtherNetwork()) {
                // The network the engine was started on: nothing it has learnt is out of date.
                if (computeV6() != v6Usable) io.github.evgeniy04.zapretdroid.Controller.reloadDesync()
                return@safely
            }
            // Another network: another provider, other filtering, another address of our own.
            // Everything this engine has learnt (which strategy suits which address, which route
            // to Telegram works) belongs to the old network, and the connections it holds are
            // dead. A fresh engine is started behind the open tunnel; it takes the strategies
            // remembered for the new kind of network.
            // Not more often than once in 20 s for the whole app. A change that comes sooner is
            // not dropped: it waits for its turn and looks again whether it is still needed.
            val wait = 20_000 - (android.os.SystemClock.elapsedRealtime() - switchAskedAt)
            if (wait > 0) {
                Thread.sleep(wait)
                if (byedpi == null || io.github.evgeniy04.zapretdroid.Controller.engine !== this || !onOtherNetwork()) return@safely
            }
            synchronized(Companion) {
                val now = android.os.SystemClock.elapsedRealtime()
                if (now - switchAskedAt < 20_000) return@safely
                switchAskedAt = now
            }
            val key = io.github.evgeniy04.zapretdroid.vpn.NetUtil.networkKey(ctx)
            AppLog.i("engine", "сеть сменилась (${EngineFiles.netKey} → $key) — движок запускается заново")
            Health.reset()
            io.github.evgeniy04.zapretdroid.Controller.reloadDesync()
        } }, "net-switch").apply { isDaemon = true; start() }
    }
    @Synchronized
    fun stop() {
        if (byedpi != null) lastStopAt = android.os.SystemClock.elapsedRealtime()
        byedpi?.stop(); byedpi = null
        // Fail closed: a bridge thread that is still winding down must not fall back to the
        // system resolver for the fallback domain names.
        if (doh != null) io.github.evgeniy04.zapretdroid.core.net.Net.resolver = { null }
        doh?.stop(); doh = null
        tgSocks?.stop(); tgSocks = null
        mtproto?.stop(); mtproto = null
        bridge?.shutdown(); bridge = null
    }

    companion object {
        @Volatile private var lastNet = ""
        @Volatile private var lastNetwork: android.net.Network? = null
        @Volatile private var lastStopAt = 0L
        /**
         * When a fresh engine was last asked for because of a new network (elapsed realtime).
         * Shared by all engines: a network that flaps every few seconds must not restart the
         * engine every time - the watchdog looks again half a minute later.
         */
        @Volatile private var switchAskedAt = -60_000L
    }
}
