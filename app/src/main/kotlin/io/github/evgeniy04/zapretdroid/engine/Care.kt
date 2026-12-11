package io.github.evgeniy04.zapretdroid.engine

import android.content.Context
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Components
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.dpi.TestSites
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
    /** A fresh engine as a cure is tried not more often than this. */
    private const val REPAIR_EVERY_MS = 10 * 60_000L
    /** ... and much more rarely once it did not help. */
    private const val REPAIR_BACKOFF_MS = 50 * 60_000L
    @Volatile private var lastRepairAt = -REPAIR_EVERY_MS

    /** Waits (up to 30 s) until engine [old] has been replaced by a running one. */
    private fun waitForNewEngine(old: Engine): Boolean {
        val until = android.os.SystemClock.elapsedRealtime() + 30_000
        while (android.os.SystemClock.elapsedRealtime() < until &&
            (Controller.engine === old || !Controller.vpnUp || io.github.evgeniy04.zapretdroid.vpn.ZapretVpnService.reloading)
        ) {
            try { Thread.sleep(250) } catch (ex: InterruptedException) { Thread.currentThread().interrupt(); return false }
        }
        val now = Controller.engine
        return now != null && now !== old && Controller.vpnUp && !io.github.evgeniy04.zapretdroid.vpn.ZapretVpnService.reloading
    }

    /** Blocking. [deep] = the user asked: re-tune even if things look fine. False if already running. */
    fun run(ctx: Context, deep: Boolean): Boolean {
        // The lab measures the network on its own; a search for a strategy in the middle of it
        // would spoil both.
        if (Lab.isRunning) return false
        if (!running.compareAndSet(false, true)) return false
        try {
            check(ctx.applicationContext, deep)
        } finally {
            running.set(false)
            Health.busy(null)
        }
        return true
    }

    /**
     * [left] = how many more times the check may start over after replacing the engine (a fresh
     * engine as a cure, then a new strategy, then the look at the result).
     */
    private fun check(ctx: Context, deep: Boolean, left: Int = 2) {
        val again = left > 0
        val prefs = Prefs(ctx)
        if (!NetUtil.hasInternet(ctx)) { Health.net(Health.Net.NO_INTERNET); Health.checked(); return }
        val e = Controller.engine
        // While the engine is being replaced there is nothing to measure; the check that follows
        // every start comes soon enough.
        if (e == null || !Controller.vpnUp || io.github.evgeniy04.zapretdroid.vpn.ZapretVpnService.reloading) return
        // The engine was started on another network (the system has not told yet, or the news is
        // on its way): everything below would measure the wrong thing. A fresh engine first.
        if (e.onOtherNetwork()) {
            Controller.onNetworkChanged()
            if (again && waitForNewEngine(e)) check(ctx, deep, left - 1)
            return
        }
        val key = NetUtil.networkKey(ctx)
        val auto = prefs.strategyMode == "auto"
        // A kind of network never tuned for (e.g. first time on mobile data): tune once right away.
        val neverTested = auto && prefs.testedChainFor(key).isEmpty() && prefs.lastAutoTestAt(key) == 0L

        val gen = Health.generation
        // The network changed under the check: what was measured belongs to the old one.
        fun stale() = Controller.engine !== e || Health.generation != gen ||
            io.github.evgeniy04.zapretdroid.vpn.ZapretVpnService.reloading
        // Only the groups of sites that are switched on are looked at. With none of them (or
        // only "other sites", which have no reliable test site) there is nothing to measure:
        // zero of zero is shown as "on, not measured", no strategy is searched for on its own,
        // and the network itself is still looked at (a white list must not go unnoticed).
        val kinds = Components.quickKinds(prefs)
        if (kinds.isNotEmpty()) Health.busy("Проверяю, открываются ли сайты…")
        val (ok, total) = if (kinds.isEmpty()) 0 to 0 else StrategyTester.quickCheck(e, kinds)
        if (stale()) return
        Health.sites(ok, total)
        val fine = Health.sitesFine
        if (fine && kinds.isNotEmpty()) Health.net(Health.Net.OK)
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
            if (kinds.isNotEmpty()) {
                AppLog.w("care", "проверка сайтов: $ok/$total — обход на этой сети работает не полностью")
                // Is it the strategy that does not work here, or the engine that lost its way? The
                // engine remembers what happened to every address and chooses between several groups
                // of settings; a separate byedpi with the first strategy alone has neither memory nor
                // choice. If the sites open there, a fresh engine is all that is needed - no new
                // search, no dozens of test connections.
                val first = if (EngineFiles.customArgs(prefs) == null) EngineFiles.chain(prefs).firstOrNull() else null
                val nowMs = android.os.SystemClock.elapsedRealtime()
                if (first != null && again && nowMs - lastRepairAt > REPAIR_EVERY_MS) {
                    Health.busy("Проверяю движок обхода…")
                    val doh = e.doh
                    val resolve: ((String) -> java.net.InetAddress?)? = if (doh != null) { h -> doh.lookup(h).firstOrNull() } else null
                    val c = StrategyTester.control(ctx, first, TestSites.pick(kinds).map { it.second }, resolve)
                    if (stale()) return
                    if (c != null) {
                        val cok = c.count { it.ok }
                        AppLog.i("care", "контроль: через движок $ok/$total, через отдельный byedpi с одним способом «${first.title}» $cok/${c.size}")
                        if (cok * 3 >= c.size * 2) {
                            lastRepairAt = nowMs
                            AppLog.w("care", "способ обхода рабочий, а движок сайты не открывает — движок запускается заново")
                            // What the engine said last, for the report: after the restart it is gone.
                            // (The time of a line would be taken for an address by the log's mask: dots instead of colons.)
                            e.byedpi?.lastLines()?.takeLast(6)?.forEach { l ->
                                val t = l.take(8)
                                val shown = if (Regex("\\d\\d:\\d\\d:\\d\\d").matches(t)) t.replace(':', '.') + l.drop(8) else l
                                AppLog.i("care", "byedpi до перезапуска: $shown")
                            }
                            Health.busy("Перезапускаю движок обхода…")
                            Controller.reloadDesync()
                            if (waitForNewEngine(e)) {
                                check(ctx, deep = false, left = left - 1)
                                // A fresh engine that does not open the sites either (measured, not
                                // "no result"): restarting it again and again would only keep
                                // cutting connections.
                                if (Health.sitesOk >= 0 && !Health.sitesFine) lastRepairAt = nowMs + REPAIR_BACKOFF_MS
                            }
                            return
                        }
                    }
                }
            }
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
        // (When the user asks, the search also runs for "other sites" alone.)
        if (auto && due && (!fine || deep) && Components.kinds(prefs).isNotEmpty()) {
            if (neverTested && !deep) AppLog.i("care", "сайты не открываются — подбираю способ обхода для этой сети")
            val lastTest = prefs.lastAutoTestAt(key)
            prefs.setLastAutoTestAt(key, System.currentTimeMillis())
            val before = EngineFiles.chain(prefs)
            Health.busy("Подбираю способ обхода…")
            val rep = StrategyTester.run(ctx) { Health.busy(it) }
            // A search that could not measure anything (no addresses of the test sites yet, the
            // temporary byedpi did not start) is not a search: the next check may try again.
            if (rep == null || rep.baseline.tried.isEmpty()) prefs.setLastAutoTestAt(key, lastTest)
            if (stale()) return
            if (EngineFiles.chain(prefs) != before) {
                AppLog.i("care", "найден новый способ обхода: ${EngineFiles.describe(prefs)}")
                // A new engine with the new chain is started behind the tunnel. What was measured
                // above belongs to the old one, so wait for the new engine and look again: the
                // verdict shown to the user must be about what is running now.
                Health.busy("Применяю новый способ обхода…")
                Controller.reloadDesync()
                if (again && waitForNewEngine(e)) check(ctx, deep = false, left = left - 1)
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
