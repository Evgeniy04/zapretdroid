package io.github.evgeniy04.zapretdroid.engine

import android.content.Context
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Controller
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiConfig
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiOptions
import io.github.evgeniy04.zapretdroid.core.dpi.ChainPicker
import io.github.evgeniy04.zapretdroid.core.dpi.PageLook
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
        /** Page kinds whose page began to load and was cut off (see [Probe.Result.cut]). */
        val cut: Set<String> = emptySet(),
    )
    data class Report(val baseline: Item, val items: List<Item>, val chain: List<String>)

    // Two at a time: every strategy opens a connection to each kind of site, and a burst of
    // dozens of failing connections to blocked sites is exactly what filtering equipment (and
    // an operator's address translation) reacts to badly.
    private const val PARALLEL = 2
    private const val TIMEOUT_MS = 5000

    // Step 3: strategies tried, one after another, when a page is cut off with the chosen one.
    // First those that show the filter an approved name before the real one (a connection that
    // looks like one to an approved site is reported not to get the byte budget), then one of
    // each other idea. A search tries a few of them and the next search goes on from there.
    private val PAGE_FIRST = listOf(
        "fake_md5_vk", "fake_sni_ya", "hostfakesplit", "tlsrec_sni_mid", "split_sni_mid", "oob_tlsrec_end", "fake_tlsrec", "disorder_sni",
    )
    private const val PAGE_TRIES = 4
    /**
     * Between two requests for a page: every one of them goes to the same single name, and
     * filtering equipment is reported to punish more than three connections to a name a minute.
     */
    const val PAGE_PAUSE_MS = 20_000L
    /** When a page was last asked for, by the search or by the self-check (elapsed realtime). */
    @Volatile private var lastPageAt = 0L

    /**
     * Waits until a page may be asked for again and takes the turn. False if interrupted. For
     * everything in the app that opens the name of a page kind (the lab and the report too).
     */
    @Synchronized
    fun pacePages(): Boolean {
        val wait = lastPageAt + PAGE_PAUSE_MS - android.os.SystemClock.elapsedRealtime()
        if (lastPageAt != 0L && wait > 0) {
            try { Thread.sleep(wait) } catch (e: InterruptedException) { Thread.currentThread().interrupt(); return false }
        }
        lastPageAt = android.os.SystemClock.elapsedRealtime()
        return true
    }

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
     *  2. the best two of them against the remaining kinds - the chain is built from both steps;
     *  3. does a whole page load (see [TestSites.PAGES]) with the strategy of the chain that
     *     serves the site? Only if it is cut off: a few more strategies, one at a time, against
     *     that page; one that gets it through is put first if nothing is lost by that.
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
            val pages = io.github.evgeniy04.zapretdroid.Components.pages(prefs)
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
                items += if (more == null) c else c.plus(more)
            }

            val sorted = items.sortedWith(compareByDescending<Item> { it.ok.size }.thenBy { it.ms })
            // Not more than two in a chain: every fall-back to the next strategy is one more
            // connection to the same site within seconds.
            var chain = ChainPicker.pick(baseline.ok, sorted.map { ChainPicker.Score(it.id, it.ok, it.ms) }, max = 2)
            // The chain in use is replaced only by one that did better in this very test: a change
            // costs a restart of the engine and everything it has learnt about the sites.
            // A strategy of the chain in use that did not get into step 2 is counted by what it
            // opened in step 1.
            var byId = quick.associateBy { it.id } + items.associateBy { it.id }
            fun cover(ids: List<String>) = ids.flatMap { byId[it]?.ok ?: emptySet() }.toSet().size
            fun first(ids: List<String>) = ids.firstOrNull()?.let { byId[it]?.ok?.size } ?: 0
            var keep = prefs.strategyMode == "auto" && chain.isNotEmpty() && current.isNotEmpty() &&
                (cover(chain) < cover(current) || (cover(chain) == cover(current) && first(chain) <= first(current)))
            // A chain led by the strategy that an earlier search found to get a whole page
            // through gives way only to one that opens more kinds of sites - not to an equal one
            // in another order (which would start with a strategy that cuts the page again).
            if (!keep && pages.isNotEmpty() && prefs.strategyMode == "auto" && chain.isNotEmpty() &&
                current.firstOrNull() == prefs.pageStrategyFor(netKey) && cover(chain) <= cover(current)) keep = true
            // Kept means untouched: nothing is written, the engine is not restarted.
            if (keep) chain = current

            // Step 3. The names answer - does a whole page load? Asked of the strategy of the
            // chain that serves the site: the first one that opens its names. byedpi moves on
            // to the next strategy only when a connection fails at its very start, never when a
            // page stalls half-way, so whoever opens the names carries the whole page.
            // If a page is cut off (twice in a row), other strategies are tried against it,
            // slowly: the other one of the chain, then a few from a list. One that gets the page
            // through is put first - if the new chain still opens everything the old one opens
            // and no page that loads now is handed to a strategy that was not seen to load it.
            val pageNotes = ArrayList<String>()
            if (pages.isNotEmpty() && chain.isNotEmpty() && sameNet()) {
                progress("Подбираю способ обхода: проверяю, загружаются ли страницы целиком…")
                // Every strategy of the chain measured on every kind: who serves what must be known.
                fun complete(id: String): Item? {
                    val s = Strategies.byId(id) ?: return byId[id]
                    val known = byId[id]
                    val missing = kindsAll.filter { known == null || it.id !in known.tried }
                    if (missing.isEmpty()) return known
                    val extra = runOne(ctx, files, s, resolved(missing, names), names)
                    val full = if (known == null) extra else known.plus(extra)
                    byId = byId + (id to full)
                    return full
                }
                fun okOf(id: String) = byId[id]?.ok ?: emptySet()
                chain.forEach { complete(it) }
                val old = chain
                val oldCover = old.flatMap { okOf(it) }.toSet()
                // "да" = loads, "обрыв" = cut off twice, absent = could not be told; [servedBy] =
                // the strategy of the old chain a page was measured with. The first strategy is
                // asked for every page (it is what the engine applies first, whatever one try of
                // its names said); a later one only for a page the first one said nothing about
                // and whose names the first one does not open.
                val state = HashMap<String, String>()
                val servedBy = HashMap<String, String>()
                for ((n, id) in old.withIndex()) {
                    val s = Strategies.byId(id) ?: continue
                    val ask = pages.filter { p ->
                        p.id !in state && (n == 0 || (TestSites.parentOf(p).id !in okOf(old[0]) && TestSites.parentOf(p).id in okOf(id)))
                    }
                    if (ask.isEmpty()) continue
                    val r = pageTry(ctx, files, s, ask, names, confirm = true)
                    for (p in ask) {
                        if (p.id in r.ok) state[p.id] = "да" else if (p.id in r.cut) state[p.id] = "обрыв" else continue
                        servedBy[p.id] = id
                    }
                    pageNotes += "$id: " + ask.joinToString(" ") { it.id + "=" + (state[it.id] ?: "неясно") }
                }
                // Who would serve page [p] in chain [ids]: the strategy it was measured with if
                // that one is still ahead of every other that opens its names, else the first
                // one that opens them.
                fun server(ids: List<String>, p: TestSites.Kind): String? {
                    val byNames = ids.firstOrNull { TestSites.parentOf(p).id in okOf(it) }
                    val seen = servedBy[p.id]
                    return if (seen != null && seen in ids && (byNames == null || ids.indexOf(seen) <= ids.indexOf(byNames))) seen else byNames
                }
                val stuck = pages.filter { state[it.id] == "обрыв" }
                if (stuck.isNotEmpty()) {
                    val from = prefs.pageTryIndexFor(netKey)
                    val listed = PAGE_FIRST.indices.map { PAGE_FIRST[(from + it) % PAGE_FIRST.size] }
                    // The strategies of the chain that do not serve a stuck page go first: one of
                    // them may be the one that was found to load it last time.
                    val servers = stuck.mapNotNull { servedBy[it.id] }.toSet()
                    val remembered = prefs.pageStrategyFor(netKey)
                    val ahead = (listOf(remembered) + old).filter { it.isNotEmpty() && it !in servers }.distinct()
                    val order = ahead + listed.filter { it !in ahead && it !in servers }
                    var usedListed = 0
                    var tries = 0
                    for (id in order) {
                        if (tries >= PAGE_TRIES || !sameNet() || Thread.currentThread().isInterrupted) break
                        if (id !in ahead) usedListed = listed.indexOf(id) + 1
                        val s = Strategies.byId(id) ?: continue
                        // Not one already known to fail on a kind that no strategy of the chain
                        // could open in its place: it cannot keep what the chain opens.
                        val known = byId[id]
                        val lost = if (known == null) emptySet() else oldCover.filter { it in known.tried && it !in known.ok }.toSet()
                        if (lost.isNotEmpty() && old.none { it != id && okOf(it).containsAll(lost) }) continue
                        // Nor one known not to open the names of the site whose page is stuck.
                        // (One try of the names is not held against a strategy of the chain itself.)
                        if (id !in ahead && known != null && stuck.all { p -> TestSites.parentOf(p).id.let { it in known.tried && it !in known.ok } }) continue
                        tries++
                        progress("Подбираю способ обхода: ищу способ, с которым страница грузится целиком, $tries из $PAGE_TRIES…")
                        // Asked for every page at once (they are different names): what it does
                        // to the pages that are not stuck is part of the answer.
                        val r = pageTry(ctx, files, s, pages, names, confirm = false)
                        if (stuck.none { it.id in r.ok }) { pageNotes += "$id: " + if (stuck.any { it.id in r.cut }) "обрыв" else "нет"; continue }
                        if (pages.any { it !in stuck && it.id in r.cut }) { pageNotes += "$id: одну страницу проходит, другую обрывает"; continue }
                        // It gets a page through. What else does it open?
                        val full = complete(id)
                        if (full == null) continue
                        // First place for it, and behind it the strategy of the old chain that adds most.
                        val second = old.filter { it != id }.maxByOrNull { (okOf(it) - full.ok).size }
                        val next = listOfNotNull(id, second)
                        if (!next.flatMap { okOf(it) }.toSet().containsAll(oldCover)) {
                            pageNotes += "$id: страницу проходит, но с ним открылось бы меньше сайтов"
                            continue
                        }
                        // A page that loads now stays with its strategy, or goes to this one - and
                        // then this one must have been seen to load it just now.
                        val loading = pages.filter { state[it.id] == "да" }
                        if (loading.any { p -> server(next, p).let { it != servedBy[p.id] && !(it == id && p.id in r.ok) } }) {
                            pageNotes += "$id: страницу проходит, но другая страница перешла бы к способу, с которым она не проверена"
                            continue
                        }
                        // The result belongs to the network it was measured on.
                        if (!sameNet()) break
                        pageNotes += "$id: да, ставлю первым"
                        chain = next
                        prefs.setPageStrategyFor(netKey, id)
                        break
                    }
                    if (sameNet() && usedListed > 0) prefs.setPageTryIndexFor(netKey, (from + usedListed) % PAGE_FIRST.size)
                }
                // Whatever came out: the chain in use is not "replaced" by itself.
                keep = chain == current
            }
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
                if (pageNotes.isNotEmpty()) append("; страницы целиком: ${pageNotes.joinToString(", ")}")
            })
            AppLog.i("tester", "подбор завершён: ${prefs.lastTestSummary}")
            return Report(baseline, sorted, chain)
        } finally {
            runCatching { names?.close() }
            running.set(false)
        }
    }

    /** Two measurements of one strategy on different kinds of sites, as one. */
    private fun Item.plus(o: Item) = copy(
        ok = ok + o.ok, total = total + o.total, ms = ms + o.ms, tried = tried + o.tried, cut = cut + o.cut,
    )

    private fun failed(s: Strategy?, total: Int) =
        Item(s?.id ?: "none", s?.title ?: "Без обхода", emptySet(), total, Long.MAX_VALUE / 4)

    /** Opens [targets] through a byedpi of its own that knows only strategy [s] (none = no bypass). */
    private fun probeWith(
        ctx: Context, files: EngineFiles, s: Strategy?, targets: List<Probe.Target>,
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
            return Probe.checkTargets(port, targets, timeoutMs, resolve)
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
        val res = probeWith(ctx, files, s, TestSites.targets(picked), names::get, TIMEOUT_MS) ?: return failed(s, picked.size)
        val ok = HashSet<String>()
        val cut = HashSet<String>()
        val tried = HashSet<String>()
        picked.forEachIndexed { i, (k, _) ->
            val r = res.getOrNull(i)
            if (k.page == null) {
                tried += k.id
                if (r != null && r.ok) ok += k.id
            } else if (r != null && (r.deep || r.cut)) {
                // A page has three outcomes: it loads, it is cut off, or the answer was too short
                // or too slow to tell - and that third one is not a measurement at all.
                tried += k.id
                if (r.deep) ok += k.id else cut += k.id
            }
        }
        return Item(
            s?.id ?: "none", s?.title ?: "Без обхода", ok, picked.size,
            res.filter { it.ok }.sumOf { it.ms } + res.count { !it.ok } * TIMEOUT_MS.toLong(),
            tried, cut,
        )
    }

    /**
     * Strategy [s] against page kinds, not sooner than [PAGE_PAUSE_MS] after the last request for
     * a page. In the result [Item.ok] are the pages that load and [Item.cut] those cut off. With
     * [confirm] a page that was cut off is asked for once more: only twice in a row counts, a
     * mobile link has bad seconds of its own.
     */
    private fun pageTry(
        ctx: Context, files: EngineFiles, s: Strategy, pages: List<TestSites.Kind>, names: Names, confirm: Boolean,
    ): Item {
        if (!pacePages()) return failed(s, 0)
        val r = runOne(ctx, files, s, resolved(pages, names), names)
        if (!confirm || r.cut.isEmpty()) return r
        if (!pacePages()) return r.copy(cut = emptySet())
        val again = runOne(ctx, files, s, resolved(pages.filter { it.id in r.cut }, names), names)
        return r.copy(ok = r.ok + again.ok, cut = again.cut)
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
    ): List<Probe.Result>? = probeWith(ctx, EngineFiles(ctx), s, hosts.map { Probe.Target(it) }, resolve, timeoutMs)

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
        val picks = TestSites.pick(kinds)
        val first = Probe.checkTargets(port, TestSites.targets(picks), 9000, resolve)
        val failedKinds = picks.filterIndexed { i, _ -> !first[i].ok }.map { it.first }
        val second = if (failedKinds.isEmpty() || failedKinds.size == kinds.size && first.all { it.stage == "DNS" }) emptyList()
            else Probe.checkTargets(port, TestSites.targets(TestSites.pick(failedKinds)), 9000, resolve)
        return (first.count { it.ok } + second.count { it.ok }) to kinds.size
    }

    /**
     * Does a whole page load through the running engine (see [TestSites.PAGES])? One result per
     * kind. A page that was cut off is asked for once more after [PAGE_PAUSE_MS]: only twice in a
     * row counts, a mobile link has bad seconds of its own. Empty if interrupted.
     *
     * [patient]: the engine itself watches for stalled answers (byedpi --tls-timeout) and has
     * another strategy to turn to. It then drops a stalled connection and takes the next strategy
     * for that address, so the first request ends as "cut off" and the second one, a little
     * later, shows what the engine made of it - which is what an app on the phone gets after its
     * own first retry. The check waits longer than the engine does, to see it act.
     */
    fun pageCheck(e: Engine, pages: List<TestSites.Kind>, patient: Boolean): List<PageLook> {
        val port = e.socksPort
        if (port <= 0 || pages.isEmpty()) return emptyList()
        val doh = e.doh
        val resolve: ((String) -> InetAddress?)? = if (doh != null) { h -> doh.lookup(h).firstOrNull() } else null
        val picks = TestSites.pick(pages)
        if (!pacePages()) return emptyList()
        val wait = if (patient) ByedpiConfig.STALL_SEEN_MS else 9000
        val stall = if (patient) ByedpiConfig.STALL_SEEN_MS else Probe.STALL_MS
        val first = Probe.checkTargets(port, TestSites.targets(picks), wait, resolve, stall)
        val again = picks.filterIndexed { i, _ -> first[i].cut }
        if (again.isEmpty()) return picks.mapIndexed { i, (k, _) -> PageLook(k, first[i], false) }
        if (!pacePages()) return emptyList()
        val second = Probe.checkTargets(port, TestSites.targets(again), wait, resolve, stall)
        return picks.mapIndexed { i, (k, _) ->
            val j = again.indexOfFirst { it.first === k }
            if (j < 0) PageLook(k, first[i], false) else PageLook.of(k, first[i], second[j], patient)
        }
    }
}
