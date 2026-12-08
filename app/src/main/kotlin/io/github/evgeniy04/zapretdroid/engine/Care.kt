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

    /** [again] = a re-check after a re-tune may follow (once). */
    private fun check(ctx: Context, deep: Boolean, again: Boolean = true) {
        val prefs = Prefs(ctx)
        if (!NetUtil.hasInternet(ctx)) { Health.net(Health.Net.NO_INTERNET); return }
        val e = Controller.engine
        // While the engine is being replaced there is nothing to measure; the check that follows
        // every start comes soon enough.
        if (e == null || !Controller.vpnUp || io.github.evgeniy04.zapretdroid.vpn.ZapretVpnService.reloading) return
        val key = NetUtil.networkKey(ctx)
        val auto = prefs.strategyMode == "auto"
        // A kind of network never tuned for (e.g. first time on mobile data): tune once right away.
        val neverTested = auto && prefs.testedChainFor(key).isEmpty() && prefs.lastAutoTestAt(key) == 0L

        Health.busy("Проверяю, открываются ли сайты…")
        val gen = Health.generation
        // The network changed under the check: what was measured belongs to the old one.
        fun stale() = Controller.engine !== e || Health.generation != gen ||
            io.github.evgeniy04.zapretdroid.vpn.ZapretVpnService.reloading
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
        // What works is left alone: tuning means dozens of test connections to blocked sites
        // and a new engine afterwards. It runs when sites do not open (at once on a network never
        // tuned for, otherwise not more often than every few hours) or when the user asks.
        val due = deep || neverTested || System.currentTimeMillis() - prefs.lastAutoTestAt(key) >= RETEST_EVERY_MS
        if (auto && due && (!fine || deep)) {
            if (neverTested && !deep) AppLog.i("care", "сайты не открываются — подбираю способ обхода для этой сети")
            prefs.setLastAutoTestAt(key, System.currentTimeMillis())
            val before = EngineFiles.chain(prefs)
            Health.busy("Подбираю способ обхода…")
            StrategyTester.run(ctx) { Health.busy(it) }
            if (stale()) return
            if (EngineFiles.chain(prefs) != before) {
                AppLog.i("care", "найден новый способ обхода: ${EngineFiles.describe(prefs)}")
                // A new engine with the new chain is started behind the tunnel. What was measured
                // above belongs to the old one, so wait for the new engine and look again: the
                // verdict shown to the user must be about what is running now.
                Health.busy("Применяю новый способ обхода…")
                Controller.reloadDesync()
                val until = android.os.SystemClock.elapsedRealtime() + 30_000
                while (android.os.SystemClock.elapsedRealtime() < until && (Controller.engine === e || !Controller.vpnUp)) {
                    try { Thread.sleep(250) } catch (ex: InterruptedException) { Thread.currentThread().interrupt(); return }
                }
                if (Controller.engine !== e && Controller.vpnUp && again) check(ctx, deep = false, again = false)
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
