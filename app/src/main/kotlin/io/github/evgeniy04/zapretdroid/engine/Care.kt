package io.github.evgeniy04.zapretdroid.engine

import android.content.Context
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.net.NetCheck
import io.github.evgeniy04.zapretdroid.core.tg.CfProxy
import io.github.evgeniy04.zapretdroid.vpn.NetUtil
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Self-check and self-repair. Runs on its own (after every start, on every new network, then
 * periodically) and when the user presses "check and fix": looks whether blocked sites open,
 * tells an operator "white list" from ordinary blocking, re-tunes the bypass when it stopped
 * working, and looks for a working route to Telegram.
 */
object Care {
    private val running = AtomicBoolean(false)
    val isRunning get() = running.get()

    private const val RETEST_EVERY_MS = 6 * 3600_000L

    /** Blocking. [deep] = the user asked: re-tune even if things look fine. False if already running. */
    fun run(ctx: Context, deep: Boolean): Boolean {
        if (!running.compareAndSet(false, true)) return false
        try {
            check(ctx.applicationContext, deep)
        } finally {
            running.set(false)
            Health.busy(null)
        }
        return true
    }

    private fun check(ctx: Context, deep: Boolean) {
        val prefs = Prefs(ctx)
        if (!NetUtil.hasInternet(ctx)) { Health.net(Health.Net.NO_INTERNET); return }
        val e = Controller.engine
        if (e == null || !Controller.vpnUp) return
        val key = NetUtil.networkKey(ctx)
        val auto = prefs.strategyMode == "auto"
        // A kind of network never tuned for (e.g. first time on mobile data): tune once right away.
        val neverTested = auto && prefs.testedChainFor(key).isEmpty() && prefs.lastAutoTestAt(key) == 0L

        Health.busy("Проверяю, открываются ли сайты…")
        val gen = Health.generation
        // The network changed under the check: what was measured belongs to the old one.
        fun stale() = Controller.engine !== e || Health.generation != gen
        val (ok, total) = StrategyTester.quickCheck(e)
        if (stale()) return
        Health.sites(ok, total)
        val fine = Health.sitesFine
        if (fine) Health.net(Health.Net.OK)
        else {
            // Ordinary blocking or a network where nothing foreign gets through at all?
            // A network that wants a sign-in page first is neither blocked nor a white list.
            if (NetUtil.captivePortal(ctx)) { Health.net(Health.Net.NO_INTERNET); Health.checked(); return }
            val rep = NetCheck.classify()
            if (stale()) return
            when (rep.kind) {
                NetCheck.Kind.WHITELIST -> {
                    if (Health.net != Health.Net.WHITELIST) AppLog.w("care", "похоже на «белый список» оператора: открываются только разрешённые сайты")
                    Health.net(Health.Net.WHITELIST)
                    Health.checked()
                    return
                }
                NetCheck.Kind.NO_INTERNET -> { Health.net(Health.Net.NO_INTERNET); Health.checked(); return }
                NetCheck.Kind.OK -> Health.net(Health.Net.OK)
            }
            AppLog.w("care", "проверка сайтов: $ok/$total — обход на этой сети работает не полностью")
        }

        if (deep) {
            e.doh?.let { it.resetCooldown(); it.warmUp() }
            CfProxy.reset()
            e.bridge?.let { it.pool.reset(); it.pool.warmup() }
        }
        val due = deep || neverTested || System.currentTimeMillis() - prefs.lastAutoTestAt(key) >= RETEST_EVERY_MS
        if (auto && due && (!fine || deep || neverTested)) {
            if (neverTested) AppLog.i("care", "новая сеть — подбираю способ обхода")
            prefs.setLastAutoTestAt(key, System.currentTimeMillis())
            val before = EngineFiles.chain(prefs)
            Health.busy("Подбираю способ обхода…")
            StrategyTester.run(ctx) { Health.busy(it) }
            if (stale()) return
            if (EngineFiles.chain(prefs) != before) {
                AppLog.i("care", "найден новый способ обхода: ${EngineFiles.describe(prefs)}")
                // Restarts the tunnel with the new chain; the check that follows every start
                // looks at the result.
                Controller.reloadDesync()
                return
            }
        }

        val b = e.bridge
        if (prefs.tgEnabled && b != null && (deep || !Health.tgChecked || b.lastDeadAt > b.lastOkAt)) {
            Health.busy("Проверяю Telegram…")
            val route = b.probeRoute()
            if (stale()) return
            if (route == null && Health.tgRoute != null) AppLog.w("care", "путь к Telegram не найден")
            Health.telegram(route)
        }
        Health.checked()
    }
}
