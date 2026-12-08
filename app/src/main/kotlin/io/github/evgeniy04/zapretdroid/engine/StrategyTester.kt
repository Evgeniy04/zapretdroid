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

    /** Temporary byedpi instances alive right now (the tester's and the control check's). */
    private val instances = java.util.concurrent.atomic.AtomicInteger()
    val hasInstances get() = instances.get() > 0

    /**
     * Blocking; returns null if a test is already running.
     *
     * Two steps, to keep the number of connections to blocked sites small (a long burst of
     * failing connections is itself something filtering equipment reacts to):
     *  1. every strategy against three sites, a few at a time, until one opens all three;
     *  2. the best three of them against the whole set - the chain is built from that.
     */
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

            // Step 1. The strategies in use go first: if they still work, the search ends at once.
            val current = EngineFiles.chain(prefs).map { it.id }
            val head = (current + Strategies.defaultChain).distinct().mapNotNull { Strategies.byId(it) }
            val all = head + Strategies.all.filter { it !in head }
            val quick = ArrayList<Item>()
            val pool = Executors.newFixedThreadPool(PARALLEL) { r -> Thread(r, "tester").apply { isDaemon = true } }
            try {
                var done = 0
                for (batch in all.chunked(PARALLEL)) {
                    progress("Подбираю способ обхода: ${done + 1}–${done + batch.size} из ${all.size}…")
                    val fs = pool.invokeAll(
                        batch.map { s -> Callable { runOne(ctx, files, s, QUICK, resolve) } },
                        TIMEOUT_MS * 4L, TimeUnit.MILLISECONDS,
                    )
                    fs.forEachIndexed { i, f ->
                        quick += runCatching { f.get() }.getOrElse { failed(batch[i], QUICK.size) }
                    }
                    done += batch.size
                    // Nothing can beat a strategy that opens everything: no need to go on knocking.
                    if (quick.any { it.ok.size == QUICK.size }) break
                }
            } finally { pool.shutdownNow() }

            // Step 2. The best ones against all sites, one after another.
            val candidates = quick.filter { it.ok.isNotEmpty() }
                .sortedWith(compareByDescending<Item> { it.ok.size }.thenBy { if (it.id in current) 0 else 1 }.thenBy { it.ms })
                .take(3)
            val items = ArrayList<Item>()
            candidates.forEachIndexed { i, c ->
                progress("Подбираю способ обхода: проверяю лучшие, ${i + 1} из ${candidates.size}…")
                Strategies.byId(c.id)?.let { items += runOne(ctx, files, it, targets, resolve) }
            }
            val sorted = items.sortedWith(compareByDescending<Item> { it.ok.size }.thenBy { it.ms })
            var chain = ChainPicker.pick(baseline.ok, sorted.map { ChainPicker.Score(it.id, it.ok, it.ms) })
            // The chain in use is replaced only by one that did better in this very test: a change
            // costs a restart of the engine and everything it has learnt about the sites.
            val byId = items.associateBy { it.id }
            fun cover(ids: List<String>) = ids.flatMap { byId[it]?.ok ?: emptySet() }.toSet().size
            fun first(ids: List<String>) = ids.firstOrNull()?.let { byId[it]?.ok?.size } ?: 0
            if (prefs.strategyMode == "auto" && chain.isNotEmpty() &&
                (cover(chain) < cover(current) || (cover(chain) == cover(current) && first(chain) <= first(current)))
            ) chain = current
            // Only if the network did not change under the test: the result belongs to that network.
            val sameNet = io.github.evgeniy04.zapretdroid.vpn.NetUtil.networkKey(ctx) == netKey
            if (chain.isNotEmpty() && sameNet) prefs.setTestedChainFor(netKey, chain)
            prefs.lastTestAt = System.currentTimeMillis()
            val best = sorted.firstOrNull()
            prefs.lastTestSummary = buildString {
                append("Без обхода: ${baseline.ok.size}/${baseline.total}")
                if (best != null) append("; лучший способ: ${best.title} ${best.ok.size}/${best.total}")
                if (chain.size > 1) append("; вместе: ${cover(chain)}/${baseline.total}")
            }
            // The whole picture for the diagnostics report: verdicts only, no addresses.
            if (sameNet) prefs.setTestDetailFor(netKey, buildString {
                append(java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US).format(java.util.Date()))
                append(" без обхода ${baseline.ok.size}/${baseline.total}")
                append("; на трёх сайтах: ").append(quick.joinToString(", ") { "${it.id} ${it.ok.size}/${it.total}" })
                if (quick.size < all.size) append(" (остальные ${all.size - quick.size} не понадобились)")
                append("; на всех: ").append(if (items.isEmpty()) "ничего не открылось" else items.joinToString(", ") { "${it.id} ${it.ok.size}/${it.total}" })
            })
            AppLog.i("tester", "подбор завершён: ${prefs.lastTestSummary}")
            return Report(baseline, sorted, chain)
        } finally {
            running.set(false)
        }
    }

    private fun failed(s: Strategy?, total: Int) =
        Item(s?.id ?: "none", s?.title ?: "Без обхода", emptySet(), total, Long.MAX_VALUE / 4)

    /** Opens [targets] through a byedpi of its own that knows only strategy [s] (none = no bypass). */
    private fun probeWith(
        ctx: Context, files: EngineFiles, s: Strategy?, targets: List<String>,
        resolve: ((String) -> InetAddress?)?, timeoutMs: Int,
    ): List<Probe.Result>? {
        val port = ByedpiProcess.freePort()
        val args = ByedpiConfig.build(
            ByedpiOptions(
                listenPort = port, hostsFile = files.hosts.absolutePath, excludeFile = null,
                chain = listOfNotNull(s), quicFake = false, discordVoice = false, scope = SCOPE_ALL,
                ipv4Only = true, tcpTimeoutSec = 3,
            )
        )
        val p = ByedpiProcess(ctx, port, { args }, tag = "tester")
        instances.incrementAndGet()
        try {
            if (!p.start()) return null
            return Probe.checkAll(port, targets, timeoutMs, resolve)
        } finally {
            p.stop()
            instances.decrementAndGet()
        }
    }

    private fun runOne(
        ctx: Context, files: EngineFiles, s: Strategy?, targets: List<String>, resolve: (String) -> InetAddress?,
    ): Item {
        val res = probeWith(ctx, files, s, targets, resolve, TIMEOUT_MS) ?: return failed(s, targets.size)
        return Item(
            s?.id ?: "none", s?.title ?: "Без обхода",
            res.filter { it.ok }.map { it.host }.toSet(), targets.size,
            res.filter { it.ok }.sumOf { it.ms } + res.count { !it.ok } * TIMEOUT_MS.toLong(),
        )
    }

    /**
     * The control check: [hosts] through a separate, just started byedpi that applies only
     * strategy [s] to everything. The running engine remembers what happened to every address
     * and chooses between several groups; this one has no memory and no choice. If a site opens
     * here and not through the engine, the strategy is fine and the engine is not.
     * Null if the temporary byedpi did not start.
     */
    fun control(
        ctx: Context, s: Strategy, hosts: List<String>, resolve: ((String) -> InetAddress?)?, timeoutMs: Int = 7000,
    ): List<Probe.Result>? = probeWith(ctx, EngineFiles(ctx), s, hosts, resolve, timeoutMs)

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

    val QUICK = listOf("www.youtube.com", "discord.com", "i.ytimg.com")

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
