package io.github.evgeniy04.zapretdroid.engine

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
    var byedpi: ByedpiProcess? = null; private set
    val socksPort: Int get() = byedpi?.port ?: 0
    @Volatile private var v6Usable = false

    private fun computeV6() = prefs.ipv6Mode == "auto" && io.github.evgeniy04.zapretdroid.vpn.NetUtil.hasGlobalIpv6(ctx)

    fun tgConfig(): TgConfig {
        val dc = TgConfig.parseDcRedirects(prefs.tgDcRedirects)
        return TgConfig(dcRedirects = dc, cfProxyEnabled = prefs.cfProxy)
    }

    @Synchronized
    fun start(): Boolean {
        stop()
        if (!StrategyTester.isRunning) ByedpiProcess.killStale()
        files.prepare(prefs)
        v6Usable = computeV6()
        prefs.cfDomains.takeIf { it.size >= 3 }?.let { CfProxy.setDomains(it) }

        if (prefs.tgEnabled || prefs.mtprotoEnabled) {
            val b = TgBridge(tgConfig())
            bridge = b
            if (prefs.tgEnabled) {
                tgSocks = runCatching { TgSocksServer(b).also { it.start() } }
                    .onFailure { AppLog.e("engine", "не удалось запустить мост Telegram") }.getOrNull()
            }
            if (prefs.mtprotoEnabled) {
                val secret = MtProtoProxyServer.parseSecret(prefs.mtprotoSecret)!!
                mtproto = runCatching { MtProtoProxyServer(b, prefs.mtprotoPort, secret).also { it.start() } }
                    .onFailure { AppLog.e("engine", "порт MTProto-прокси ${prefs.mtprotoPort} занят") }.getOrNull()
            }
            b.pool.warmup()
        }

        val port = ByedpiProcess.freePort()
        val p = ByedpiProcess(ctx, port, { buildArgs(port) })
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
            allHosts = prefs.allHosts,
            ipv4Only = !v6Usable,
        )
    )

    /** Applies a new strategy / lists without tearing down the tunnel. */
    @Synchronized
    fun reloadDesync(): Boolean {
        files.prepare(prefs)
        return byedpi?.restart() ?: false
    }

    fun onNetworkChanged() {
        bridge?.let { it.pool.reset(); it.pool.warmup() }
        val v6 = computeV6()
        if (v6 != v6Usable) {
            Thread({
                synchronized(this) {
                    if (byedpi != null && v6 != v6Usable) { v6Usable = v6; byedpi?.restart() }
                }
            }, "v6-switch").apply { isDaemon = true; start() }
        }
    }

    @Synchronized
    fun stop() {
        byedpi?.stop(); byedpi = null
        tgSocks?.stop(); tgSocks = null
        mtproto?.stop(); mtproto = null
        bridge?.shutdown(); bridge = null
    }
}
