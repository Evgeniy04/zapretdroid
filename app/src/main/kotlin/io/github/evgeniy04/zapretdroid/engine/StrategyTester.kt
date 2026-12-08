package io.github.evgeniy04.zapretdroid.engine

import android.content.Context
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiConfig
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiOptions
import io.github.evgeniy04.zapretdroid.core.dpi.ChainPicker
import io.github.evgeniy04.zapretdroid.core.dpi.Probe
import io.github.evgeniy04.zapretdroid.core.dpi.SCOPE_ALL
import io.github.evgeniy04.zapretdroid.core.dpi.Strategies
import io.github.evgeniy04.zapretdroid.core.dpi.Strategy
import io.github.evgeniy04.zapretdroid.core.net.DohServer
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatic strategy selection, the Android analogue of service.bat -> Run Tests.
 * Every strategy is tried with a temporary byedpi instance against a fixed set of blocked
 * sites; the result is a short chain of strategies that together open as many as possible.
 */
object StrategyTester {
    data class Item(val id: String, val title: String, val ok: Set<String>, val total: Int, val ms: Long)
    data class Report(val baseline: Item, val items: List<Item>, val chain: List<String>)

    // Few at a time: every strategy opens a connection to each test site, and a burst of
    // dozens of failing connections to blocked sites is exactly what filtering equipment (and
    // an operator's address translation) reacts to badly.
    private const val PARALLEL = 3
    private const val TIMEOUT_MS = 5000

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
            val targets = Probe.DEFAULT_TARGETS + Probe.EXTRA_TARGETS
            progress("Подбираю способ обхода: подготовка…")
            val addrs = resolveAll(prefs, targets)
            val resolve: (String) -> InetAddress? = { addrs[it] }
            val baseline = runOne(ctx, files, null, targets, resolve)
            val items = ArrayList<Item>()
            val all = Strategies.all
            val pool = Executors.newFixedThreadPool(PARALLEL) { r -> Thread(r, "tester").apply { isDaemon = true } }
            try {
                var done = 0
                for (batch in all.chunked(PARALLEL)) {
                    progress("Подбираю способ обхода: ${done + 1}–${done + batch.size} из ${all.size}…")
                    val fs = pool.invokeAll(
                        batch.map { s -> Callable { runOne(ctx, files, s, targets, resolve) } },
                        TIMEOUT_MS * 4L, TimeUnit.MILLISECONDS,
                    )
                    fs.forEachIndexed { i, f ->
                        items += runCatching { f.get() }.getOrElse { failed(batch[i], targets.size) }
                    }
                    done += batch.size
                    // Nothing can beat a strategy that opens everything: no need to go on knocking.
                    if (items.any { it.ok.size == targets.size }) break
                }
            } finally { pool.shutdownNow() }
            val sorted = items.sortedWith(compareByDescending<Item> { it.ok.size }.thenBy { it.ms })
            var chain = ChainPicker.pick(baseline.ok, sorted.map { ChainPicker.Score(it.id, it.ok, it.ms) })
            // The chain in use is replaced only by one that did better in this very test: a change
            // costs a restart of the engine and everything it has learnt about the sites.
            val byId = items.associateBy { it.id }
            fun cover(ids: List<String>) = ids.flatMap { byId[it]?.ok ?: emptySet() }.toSet().size
            fun first(ids: List<String>) = ids.firstOrNull()?.let { byId[it]?.ok?.size } ?: 0
            val current = EngineFiles.chain(prefs).map { it.id }
            if (prefs.strategyMode == "auto" && chain.isNotEmpty() &&
                (cover(chain) < cover(current) || (cover(chain) == cover(current) && first(chain) <= first(current)))
            ) chain = current
            // Only if the network did not change under the test: the result belongs to that network.
            if (chain.isNotEmpty() && io.github.evgeniy04.zapretdroid.vpn.NetUtil.networkKey(ctx) == netKey) {
                prefs.setTestedChainFor(netKey, chain)
            }
            prefs.lastTestAt = System.currentTimeMillis()
            val best = sorted.firstOrNull()
            prefs.lastTestSummary = buildString {
                append("Без обхода: ${baseline.ok.size}/${baseline.total}")
                if (best != null) append("; лучший способ: ${best.title} ${best.ok.size}/${best.total}")
                if (chain.size > 1) append("; вместе: ${cover(chain)}/${baseline.total}")
            }
            AppLog.i("tester", "подбор завершён: ${prefs.lastTestSummary}")
            return Report(baseline, sorted, chain)
        } finally {
            running.set(false)
        }
    }

    private fun failed(s: Strategy?, total: Int) =
        Item(s?.id ?: "none", s?.title ?: "Без обхода", emptySet(), total, Long.MAX_VALUE / 4)

    private fun runOne(
        ctx: Context, files: EngineFiles, s: Strategy?, targets: List<String>, resolve: (String) -> InetAddress?,
    ): Item {
        val port = ByedpiProcess.freePort()
        val args = ByedpiConfig.build(
            ByedpiOptions(
                listenPort = port, hostsFile = files.hosts.absolutePath, excludeFile = null,
                chain = listOfNotNull(s), quicFake = false, discordVoice = false, scope = SCOPE_ALL,
                ipv4Only = true, tcpTimeoutSec = 3,
            )
        )
        val p = ByedpiProcess(ctx, port, { args }, tag = "tester")
        try {
            if (!p.start()) return failed(s, targets.size)
            val res = Probe.checkAll(port, targets, TIMEOUT_MS, resolve)
            return Item(
                s?.id ?: "none", s?.title ?: "Без обхода",
                res.filter { it.ok }.map { it.host }.toSet(), targets.size,
                res.filter { it.ok }.sumOf { it.ms } + res.count { !it.ok } * TIMEOUT_MS.toLong(),
            )
        } finally {
            p.stop()
        }
    }

    /**
     * Addresses of the test sites, looked up once through the app's encrypted DNS (the network's
     * own DNS often does not know blocked names). Falls back to the system resolver per name,
     * unless plain DNS is switched off in the settings.
     */
    private fun resolveAll(prefs: Prefs, hosts: List<String>): Map<String, InetAddress> {
        val live = Controller.engine?.doh
        val own = if (live == null && prefs.dohEnabled) runCatching {
            DohServer(
                DohServer.parseEndpoints(prefs.dohEndpoints).ifEmpty { DohServer.DEFAULT_ENDPOINTS },
                if (prefs.dnsPlainFallback) EngineFiles.plainDns(prefs) else emptyList(),
            )
        }.getOrNull() else null
        val doh = live ?: own
        val pool = Executors.newFixedThreadPool(hosts.size.coerceIn(1, 9)) { r -> Thread(r, "tester-dns").apply { isDaemon = true } }
        try {
            val fs = pool.invokeAll(hosts.map { h ->
                Callable<InetAddress?> {
                    // The system resolver sends the name in clear text: only where the settings
                    // allow plain DNS at all.
                    doh?.lookup(h)?.firstOrNull() ?: if (doh != null && !prefs.dnsPlainFallback) null
                    else runCatching { InetAddress.getAllByName(h).firstOrNull { it is Inet4Address } }.getOrNull()
                }
            }, 12, TimeUnit.SECONDS)
            val out = HashMap<String, InetAddress>()
            fs.forEachIndexed { i, f -> runCatching { f.get() }.getOrNull()?.let { out[hosts[i]] = it } }
            return out
        } finally {
            pool.shutdownNow()
            own?.stop()
        }
    }

    private val QUICK = listOf("www.youtube.com", "discord.com", "i.ytimg.com")

    /** Quick health check through the running engine. Returns (ok, total). */
    fun quickCheck(e: Engine): Pair<Int, Int> {
        val port = e.socksPort
        if (port <= 0) return 0 to QUICK.size
        val doh = e.doh
        val resolve: ((String) -> InetAddress?)? = if (doh != null) { h -> doh.lookup(h).firstOrNull() } else null
        // The first connection to a site may need one or two strategies of the chain to fail
        // first (about 5 s each); the engine then remembers what worked. So: a generous time
        // limit, and one more try for what failed - the question is whether the site opens,
        // not whether it opens at the first attempt.
        val first = Probe.checkAll(port, QUICK, 9000, resolve)
        val again = first.filter { !it.ok }.map { it.host }
        val second = if (again.isEmpty() || again.size == QUICK.size && first.all { it.stage == "DNS" }) emptyList()
            else Probe.checkAll(port, again, 9000, resolve)
        return (first.count { it.ok } + second.count { it.ok }) to QUICK.size
    }
}
