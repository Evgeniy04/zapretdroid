package io.github.evgeniy04.zapretdroid.engine

import android.content.Context
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiConfig
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiOptions
import io.github.evgeniy04.zapretdroid.core.dpi.Probe
import io.github.evgeniy04.zapretdroid.core.dpi.Strategies
import io.github.evgeniy04.zapretdroid.core.dpi.Strategy
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatic strategy selection, the Android analogue of service.bat -> Run Tests.
 * Each strategy is tried with a temporary byedpi instance against the zapret targets.
 */
object StrategyTester {
    data class Item(val id: String, val title: String, val ok: Int, val total: Int, val ms: Long)
    data class Report(val baseline: Item, val items: List<Item>, val chain: List<String>)

    private val running = AtomicBoolean(false)
    val isRunning get() = running.get()

    /** Blocking; returns null if a test is already running. */
    fun run(ctx: Context, progress: (String) -> Unit = {}): Report? {
        if (!running.compareAndSet(false, true)) return null
        try {
            val prefs = Prefs(ctx)
            val netKey = io.github.evgeniy04.zapretdroid.vpn.NetUtil.networkKey(ctx)
            EngineFiles.netKey = netKey
            val files = EngineFiles(ctx)
            files.prepare(prefs)
            val targets = Probe.DEFAULT_TARGETS
            progress("Проверка без обхода…")
            val baseline = runOne(ctx, files, null, targets)
            val items = ArrayList<Item>()
            Strategies.all.forEachIndexed { i, s ->
                progress("Стратегия ${i + 1}/${Strategies.all.size}: ${s.title}…")
                items += runOne(ctx, files, s, targets)
            }
            val sorted = items.sortedWith(compareByDescending<Item> { it.ok }.thenBy { it.ms })
            val chain = sorted.filter { it.ok > 0 && it.ok >= baseline.ok }.take(3).map { it.id }
            // Only if the network did not change under the test: the result belongs to that network.
            if (chain.isNotEmpty() && io.github.evgeniy04.zapretdroid.vpn.NetUtil.networkKey(ctx) == netKey) {
                prefs.setTestedChainFor(netKey, chain)
            }
            prefs.lastTestAt = System.currentTimeMillis()
            val best = sorted.firstOrNull()
            prefs.lastTestSummary = buildString {
                append("Без обхода: ${baseline.ok}/${baseline.total}")
                if (best != null) append("; лучшая: ${best.title} ${best.ok}/${best.total}")
            }
            AppLog.i("tester", "подбор завершён: ${prefs.lastTestSummary}")
            return Report(baseline, sorted, chain)
        } finally {
            running.set(false)
        }
    }

    private fun runOne(ctx: Context, files: EngineFiles, s: Strategy?, targets: List<String>): Item {
        val port = ByedpiProcess.freePort()
        val args = ByedpiConfig.build(
            ByedpiOptions(
                listenPort = port, hostsFile = files.hosts.absolutePath, excludeFile = null,
                chain = listOfNotNull(s), quicFake = false, discordVoice = false, allHosts = true,
            )
        )
        val p = ByedpiProcess(ctx, port, { args }, autoRestart = false, tag = "tester")
        try {
            if (!p.start()) return Item(s?.id ?: "none", s?.title ?: "Без обхода", 0, targets.size, Long.MAX_VALUE / 4)
            val res = Probe.checkAll(port, targets, 5000)
            return Item(
                s?.id ?: "none", s?.title ?: "Без обхода",
                res.count { it.ok }, targets.size, res.filter { it.ok }.sumOf { it.ms } + res.count { !it.ok } * 5000L,
            )
        } finally {
            p.stop()
        }
    }

    /** Quick health check through the running engine. Returns (ok, total). */
    fun quickCheck(port: Int): Pair<Int, Int> {
        val t = listOf("www.youtube.com", "discord.com", "i.ytimg.com")
        val r = Probe.checkAll(port, t, 6000)
        return r.count { it.ok } to t.size
    }
}
