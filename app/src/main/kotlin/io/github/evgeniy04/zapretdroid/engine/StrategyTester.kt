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
import io.github.evgeniy04.zapretdroid.core.dpi.TestSites
import io.github.evgeniy04.zapretdroid.core.net.DohServer
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Automatic strategy selection, the Android analogue of service.bat -> Run Tests.
 * Every strategy is tried with a temporary byedpi instance against blocked sites; the result is
 * a short chain of strategies that together open as many as possible.
 *
 * A result is a set of *kinds* of sites (see [TestSites]): every try takes the next host name of
 * the kind, so that no single name is asked for again and again within a minute.
 */
object StrategyTester {
    /** [ok] = ids of the kinds of sites that opened, [tried] = of those that were tried at all. */
    data class Item(
        val id: String, val title: String, val ok: Set<String>, val total: Int, val ms: Long,
        val tried: Set<String> = emptySet(),
    )
    data class Report(val baseline: Item, val items: List<Item>, val chain: List<String>)

    // Two at a time: every strategy opens a connection to each kind of site, and a burst of
    // dozens of failing connections to blocked sites is exactly what filtering equipment (and
    // an operator's address translation) reacts to badly.
    private const val PARALLEL = 2
    private const val TIMEOUT_MS = 5000

    private val running = AtomicBoolean(false)
    val isRunning get() = running.get()

    /** Temporary byedpi instances alive right now (the tester's and the control check's). */
    private val instances = java.util.concurrent.atomic.AtomicInteger()
    val hasInstances get() = instances.get() > 0

    /** False when the last run could not measure anything (no addresses of test sites, no byedpi). */
    @Volatile var lastMeasured = true; private set

    /**
     * Blocking; returns null if a test is already running.
     *
     * Three steps, to keep the number of connections to blocked sites small (a long burst of
     * failing connections is itself something filtering equipment reacts to):
     *  0. every kind of site without any bypass - what does not open is what has to be solved;
     *  1. every strategy against up to three of those kinds, two at a time, until one opens
     *     them all;
     *  2. the best two of them against the remaining kinds - the chain is built from both steps.
     */
    fun run(ctx: Context, progress: (String) -> Unit = {}): Report? {
        if (!running.compareAndSet(false, true)) return null
        var names: Names? = null
        try {
            val prefs = Prefs(ctx)
            names = Names(prefs)
            val netKey = io.github.evgeniy04.zapretdroid.vpn.NetUtil.networkKey(ctx)
            EngineFiles.netKey = netKey
            val files = EngineFiles(ctx)
            files.prepare(prefs)
            progress("Подбираю способ обхода: подготовка…")
            // Only what the engine is supposed to open with the current settings: a group of
            // sites that is switched off, or sites outside the lists with "listed sites only",
            // must not decide which strategy is chosen.
            val kindsAll = io.github.evgeniy04.zapretdroid.Components.kinds(prefs)
            val baseline = runOne(ctx, files, null, resolved(kindsAll, names), names)
            lastMeasured = baseline.tried.isNotEmpty()
            val current = EngineFiles.chain(prefs).map { it.id }
            fun sameNet() = io.github.evgeniy04.zapretdroid.vpn.NetUtil.networkKey(ctx) == netKey
            fun stamp() = java.text.SimpleDateFormat("dd.MM HH:mm", java.util.Locale.US).format(java.util.Date())
            if (baseline.tried.isEmpty()) {
                // No name was resolved or the temporary byedpi did not start: nothing was measured.
                AppLog.w("tester", "подбор не состоялся: имена тестовых сайтов не получены или byedpi не запустился")
                if (sameNet()) prefs.setTestDetailFor(netKey, "${stamp()} не состоялся: имена сайтов не получены или byedpi не запустился")
                return Report(baseline, emptyList(), emptyList())
            }
            // What opens without a bypass needs no strategy; the search is about the rest. If
            // everything opens without one, the search is still made, on the three usual kinds:
            // the strategy in use may be what breaks a site here, and one that breaks nothing
            // is found at once.
            val need = kindsAll.filter { it.id in baseline.tried && it.id !in baseline.ok }
            val usual = io.github.evgeniy04.zapretdroid.Components.quickKinds(prefs).ifEmpty { kindsAll.take(3) }
            val quickKinds = if (need.isEmpty()) usual
                else (usual.filter { it in need } + need.filter { it !in usual }).take(3)
            val restKinds = kindsAll.filter { it !in quickKinds }

            // Step 1. The strategies in use go first: if they still work, the search ends at once.
            val head = (current + Strategies.defaultChain).distinct().mapNotNull { Strategies.byId(it) }
            val all = head + Strategies.all.filter { it !in head }
            val quick = ArrayList<Item>()
            val pool = Executors.newFixedThreadPool(PARALLEL) { r -> Thread(r, "tester").apply { isDaemon = true } }
            try {
                var done = 0
                for (batch in all.chunked(PARALLEL)) {
                    progress("Подбираю способ обхода: ${done + 1}–${done + batch.size} из ${all.size}…")
                    // Names are looked up here, before the clock of a try starts: a slow DNS answer
                    // must not count against a strategy.
                    val picks = batch.map { resolved(quickKinds, names) }
                    val fs = pool.invokeAll(
                        batch.mapIndexed { i, s -> Callable { runOne(ctx, files, s, picks[i], names) } },
                        TIMEOUT_MS * 4L, TimeUnit.MILLISECONDS,
                    )
                    fs.forEachIndexed { i, f ->
                        quick += runCatching { f.get() }.getOrElse { failed(batch[i], quickKinds.size) }
                    }
                    done += batch.size
                    // Nothing can beat a strategy that opens everything: no need to go on knocking.
                    if (quick.any { it.tried.size == quickKinds.size && it.ok.size == quickKinds.size }) break
                }
            } finally { pool.shutdownNow() }

            // Step 2. Two of them against the other kinds of sites, one after another: the best
            // one, and the one that adds most to it (not simply the second best - that one often
            // opens the very same sites). What a strategy opened in step 1 stays on its account.
            val ranked = quick.filter { it.ok.isNotEmpty() }
                .sortedWith(compareByDescending<Item> { it.ok.size }.thenBy { if (it.id in current) 0 else 1 }.thenBy { it.ms })
            val c1 = ranked.firstOrNull()
            val c2 = if (c1 == null) null else ranked.filter { it !== c1 }.maxWithOrNull(
                compareBy<Item> { (it.ok - c1.ok).size }.thenBy { it.ok.size }
                    .thenBy { if (it.id in current) 1 else 0 }.thenByDescending { it.ms }
            )
            val candidates = listOfNotNull(c1, c2)
            val items = ArrayList<Item>()
            candidates.forEachIndexed { i, c ->
                progress("Подбираю способ обхода: проверяю лучшие, ${i + 1} из ${candidates.size}…")
                val s = Strategies.byId(c.id)
                val more = if (s == null || restKinds.isEmpty()) null else runOne(ctx, files, s, resolved(restKinds, names), names)
                items += if (more == null) c else c.copy(
                    ok = c.ok + more.ok, total = c.total + more.total, ms = c.ms + more.ms, tried = c.tried + more.tried,
                )
            }
            val sorted = items.sortedWith(compareByDescending<Item> { it.ok.size }.thenBy { it.ms })
            // Not more than two in a chain: every fall-back to the next strategy is one more
            // connection to the same site within seconds.
            var chain = ChainPicker.pick(baseline.ok, sorted.map { ChainPicker.Score(it.id, it.ok, it.ms) }, max = 2)
            // The chain in use is replaced only by one that did better in this very test: a change
            // costs a restart of the engine and everything it has learnt about the sites.
            // A strategy of the chain in use that did not get into step 2 is counted by what it
            // opened in step 1.
            val byId = quick.associateBy { it.id } + items.associateBy { it.id }
            fun cover(ids: List<String>) = ids.flatMap { byId[it]?.ok ?: emptySet() }.toSet().size
            fun first(ids: List<String>) = ids.firstOrNull()?.let { byId[it]?.ok?.size } ?: 0
            val keep = prefs.strategyMode == "auto" && chain.isNotEmpty() && current.isNotEmpty() &&
                (cover(chain) < cover(current) || (cover(chain) == cover(current) && first(chain) <= first(current)))
            // Kept means untouched: nothing is written, the engine is not restarted.
            if (keep) chain = current
            // Only if the network did not change under the test: the result belongs to that network.
            val sameNet = sameNet()
            if (chain.isNotEmpty() && sameNet && !keep) prefs.setTestedChainFor(netKey, chain)
            prefs.lastTestAt = System.currentTimeMillis()
            val best = sorted.firstOrNull()
            prefs.lastTestSummary = buildString {
                append("Без обхода: ${baseline.ok.size}/${baseline.total}")
                if (best != null) append("; лучший способ: ${best.title} ${best.ok.size}/${best.total}")
                if (chain.size > 1) append("; вместе: ${cover(chain)}/${baseline.total}")
            }
            // The whole picture for the diagnostics report: verdicts only, no addresses.
            if (sameNet) prefs.setTestDetailFor(netKey, buildString {
                append(stamp())
                append(" без обхода ${baseline.ok.size}/${baseline.total}")
                append("; на видах ${quickKinds.joinToString(" ") { it.id }}: ")
                append(quick.joinToString(", ") { "${it.id} ${it.ok.size}/${it.total}" })
                if (quick.size < all.size) append(" (остальные ${all.size - quick.size} не понадобились)")
                append("; на всех: ").append(
                    if (items.isEmpty()) "ничего не открылось"
                    else items.joinToString(", ") { "${it.id} ${it.ok.size}/${it.total} [${it.ok.joinToString(" ")}]" }
                )
            })
            AppLog.i("tester", "подбор завершён: ${prefs.lastTestSummary}")
            return Report(baseline, sorted, chain)
        } finally {
            runCatching { names?.close() }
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

    /**
     * One name for each of [kinds]: the next name of the kind whose address is known. A kind with
     * no such name (DNS does not answer) is left out rather than counted as "did not open".
     */
    private fun resolved(kinds: List<TestSites.Kind>, names: Names): List<Pair<TestSites.Kind, String>> =
        kinds.mapNotNull { k ->
            var found: String? = null
            // Two names in a row without an address: DNS is not answering now, do not wait for the rest.
            for (n in 0 until minOf(k.names.size, 2)) {
                val h = k.next()
                if (names.get(h) != null) { found = h; break }
            }
            found?.let { k to it }
        }

    private fun runOne(ctx: Context, files: EngineFiles, s: Strategy?, picked: List<Pair<TestSites.Kind, String>>, names: Names): Item {
        if (picked.isEmpty()) return failed(s, 0)
        val res = probeWith(ctx, files, s, picked.map { it.second }, names::get, TIMEOUT_MS) ?: return failed(s, picked.size)
        return Item(
            s?.id ?: "none", s?.title ?: "Без обхода",
            res.filter { it.ok }.mapNotNull { r -> picked.firstOrNull { it.second == r.host }?.first?.id }.toSet(), picked.size,
            res.filter { it.ok }.sumOf { it.ms } + res.count { !it.ok } * TIMEOUT_MS.toLong(),
            picked.map { it.first.id }.toSet(),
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
     * Addresses of test sites, looked up when first needed through the app's encrypted DNS (the
     * network's own DNS often does not know blocked names) and remembered for the run. The
     * system resolver, which sends the name in clear text, is asked only where the settings
     * allow plain DNS at all.
     */
    class Names(private val prefs: Prefs) {
        private var own: DohServer? = null
        private var closed = false
        private val known = ConcurrentHashMap<String, InetAddress>()
        private val missing = ConcurrentHashMap<String, Long>()

        /**
         * The running engine's resolver when there is one - asked for every time, because the
         * engine may be replaced during a long run - otherwise a resolver of our own.
         */
        private fun doh(): DohServer? {
            Controller.engine?.doh?.let { return it }
            if (!prefs.dohEnabled) return null
            synchronized(this) {
                if (own == null && !closed) own = runCatching {
                    DohServer(
                        DohServer.parseEndpoints(prefs.dohEndpoints).ifEmpty { DohServer.DEFAULT_ENDPOINTS },
                        if (prefs.dnsPlainFallback) EngineFiles.plainDns(prefs) else emptyList(),
                    )
                }.getOrNull()
                return own
            }
        }

        fun get(host: String): InetAddress? {
            known[host]?.let { return it }
            val now = android.os.SystemClock.elapsedRealtime()
            // A name that got no answer is not asked for again at once: every miss costs seconds.
            missing[host]?.let { if (now - it < 60_000) return null }
            val plainAllowed = !prefs.dohEnabled || prefs.dnsPlainFallback
            val a = runCatching { doh()?.lookup(host)?.firstOrNull { it is Inet4Address } }.getOrNull()
                ?: if (!plainAllowed) null
                else runCatching { InetAddress.getAllByName(host).firstOrNull { it is Inet4Address } }.getOrNull()
            if (a != null) known[host] = a else missing[host] = now
            return a
        }

        fun close() {
            val d = synchronized(this) { closed = true; own.also { own = null } }
            d?.stop()
        }
    }

    /**
     * Quick health check through the running engine: one site of each of three kinds.
     * Returns (ok, total).
     */
    fun quickCheck(e: Engine, kinds: List<TestSites.Kind>): Pair<Int, Int> {
        val port = e.socksPort
        if (port <= 0) return 0 to kinds.size
        val doh = e.doh
        val resolve: ((String) -> InetAddress?)? = if (doh != null) { h -> doh.lookup(h).firstOrNull() } else null
        // The first connection to a site may need a strategy of the chain to fail first (about
        // 5 s); the engine then remembers what worked. So: a generous time limit, and one more
        // try for the kinds that failed - on another name of the same kind, so that one name is
        // not asked for twice in a row.
        val first = Probe.checkAll(port, TestSites.pick(kinds).map { it.second }, 9000, resolve)
        val failedKinds = first.filter { !it.ok }.mapNotNull { TestSites.kindOf(it.host) }
        val second = if (failedKinds.isEmpty() || failedKinds.size == kinds.size && first.all { it.stage == "DNS" }) emptyList()
            else Probe.checkAll(port, TestSites.pick(failedKinds).map { it.second }, 9000, resolve)
        return (first.count { it.ok } + second.count { it.ok }) to kinds.size
    }
}
