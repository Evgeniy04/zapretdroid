package io.github.evgeniy04.zapretdroid.core.dpi

/**
 * The decisions of the strategy search (StrategyTester in the app), free of any I/O so that
 * they can be tested: what to measure next and what to make of what was measured. Strategies
 * and kinds of sites are named by their ids; [okOf] answers "which kinds of sites opened with
 * this strategy in this search" (empty for a strategy that was not tried).
 */
object TesterRules {
    /** What one strategy did in a test: kinds that opened, kinds that were tried at all, time. */
    class Seen(val id: String, val ok: Set<String>, val tried: Set<String>, val ms: Long)

    /**
     * Step 1 is run against at most three kinds of sites: the [usual] ones if everything opens
     * without a bypass, otherwise those that [need] one - the usual of them first.
     */
    fun <T> quickKinds(all: List<T>, usual: List<T>, need: List<T>): List<T> {
        val u = usual.ifEmpty { all.take(3) }
        return if (need.isEmpty()) u else (u.filter { it in need } + need.filter { it !in u }).take(3)
    }

    /**
     * Step 2 goes on with two strategies: the best one of step 1 and the one that adds most to
     * it - not simply the second best, which often opens the very same sites. Among equals the
     * one in use wins. Ids, best first; empty if nothing opened anything.
     */
    fun bestTwo(quick: List<Seen>, current: List<String>): List<String> {
        val ranked = quick.filter { it.ok.isNotEmpty() }
            .sortedWith(compareByDescending<Seen> { it.ok.size }.thenBy { if (it.id in current) 0 else 1 }.thenBy { it.ms })
        val c1 = ranked.firstOrNull() ?: return emptyList()
        val c2 = ranked.filter { it !== c1 }.maxWithOrNull(
            compareBy<Seen> { (it.ok - c1.ok).size }.thenBy { it.ok.size }
                .thenBy { if (it.id in current) 1 else 0 }.thenByDescending { it.ms }
        )
        return listOfNotNull(c1.id, c2?.id)
    }

    /**
     * Is the chain in use ([current]) kept instead of the freshly picked [chain]? A change costs
     * a restart of the engine and everything it has learnt, so the chain in use gives way only
     * to one that did better in this very test: opens more kinds, or as many with a first
     * strategy that opens more. A chain led by [pageStrategy] (the strategy an earlier search
     * found to get a whole page through; null when pages are not looked at) gives way only to
     * one that opens more kinds - not to an equal one in another order.
     */
    fun keepCurrent(chain: List<String>, current: List<String>, okOf: (String) -> Set<String>, pageStrategy: String?): Boolean {
        if (chain.isEmpty()) return false
        fun cover(ids: List<String>) = ids.flatMap { okOf(it) }.toSet().size
        fun first(ids: List<String>) = ids.firstOrNull()?.let { okOf(it).size } ?: 0
        if (current.isNotEmpty() &&
            (cover(chain) < cover(current) || (cover(chain) == cover(current) && first(chain) <= first(current)))) return true
        return pageStrategy != null && current.firstOrNull() == pageStrategy && cover(chain) <= cover(current)
    }

    /**
     * Step 3: which [pages] to ask of member [n] of the chain [old]. The first strategy is asked
     * for every page (it is what the engine applies first, whatever one try of its names said);
     * a later one only for a page nothing is known about yet ([known]: ids of pages with a
     * verdict) and whose names the first one does not open while this one does.
     */
    fun pagesToAsk(
        n: Int, old: List<String>, pages: List<TestSites.Kind>, known: Set<String>, okOf: (String) -> Set<String>,
    ): List<TestSites.Kind> = pages.filter { p ->
        val parent = TestSites.parentOf(p).id
        p.id !in known && (n == 0 || (parent !in okOf(old[0]) && parent in okOf(old[n])))
    }

    /**
     * Who would serve a page in chain [ids]: the strategy it was measured with ([seen]) if that
     * one is still ahead of every other that opens the names of its site ([parent]), else the
     * first one that opens them.
     */
    fun server(ids: List<String>, parent: String, seen: String?, okOf: (String) -> Set<String>): String? {
        val byNames = ids.firstOrNull { parent in okOf(it) }
        return if (seen != null && seen in ids && (byNames == null || ids.indexOf(seen) <= ids.indexOf(byNames))) seen else byNames
    }

    /** [list] turned so that it starts at [from]: a search goes on where the last one stopped. */
    fun rotated(list: List<String>, from: Int): List<String> = list.indices.map { list[(from + it) % list.size] }

    /**
     * [ahead]: tried first whatever is known about them - the remembered page strategy and the
     * strategies of the chain. [order]: everything to try, in order.
     */
    class PageOrder(val ahead: List<String>, val order: List<String>)

    /**
     * In what order strategies are tried against a page that is cut off. Never those that serve
     * a stuck page now ([servers]). First the strategy that was found to load a page last time
     * ([remembered], may be empty) and the other strategies of the chain, then the [listed] ones.
     */
    fun pageOrder(remembered: String, old: List<String>, servers: Set<String>, listed: List<String>): PageOrder {
        val ahead = (listOf(remembered) + old).filter { it.isNotEmpty() && it !in servers }.distinct()
        return PageOrder(ahead, ahead + listed.filter { it !in ahead && it !in servers })
    }

    /**
     * Is strategy [id] worth a request for the stuck pages? Not if it is already known
     * ([known], null if it was not tried in this search) to fail on a kind that no other
     * strategy of the chain could open in its place: it cannot keep what the chain opens. Nor,
     * unless it is one of those tried first ([ahead]: one try of the names is not held against
     * them), if it is known not to open the names of any site whose page is stuck
     * ([stuckParents]).
     */
    fun worthTrying(
        id: String, known: Seen?, ahead: Boolean, old: List<String>, okOf: (String) -> Set<String>, stuckParents: List<String>,
    ): Boolean {
        if (known == null) return true
        val oldCover = old.flatMap { okOf(it) }.toSet()
        val lost = oldCover.filter { it in known.tried && it !in known.ok }.toSet()
        if (lost.isNotEmpty() && old.none { it != id && okOf(it).containsAll(lost) }) return false
        if (!ahead && stuckParents.all { it in known.tried && it !in known.ok }) return false
        return true
    }

    enum class PageAnswer {
        /** Gets a stuck page through and cuts no other. */ PASSES,
        /** Gets one page through and cuts another that was not stuck. */ CUTS_ANOTHER,
        /** A stuck page is cut off with it too. */ CUT,
        /** No stuck page loaded, none was seen cut off. */ NOTHING,
    }

    /** What one request for all [pages] with a candidate says: [ok] loaded, [cut] were cut off (page ids). */
    fun pageAnswer(pages: List<String>, stuck: List<String>, ok: Set<String>, cut: Set<String>): PageAnswer = when {
        stuck.none { it in ok } -> if (stuck.any { it in cut }) PageAnswer.CUT else PageAnswer.NOTHING
        pages.any { it !in stuck && it in cut } -> PageAnswer.CUTS_ANOTHER
        else -> PageAnswer.PASSES
    }

    enum class Refusal {
        /** The new chain would open fewer kinds of sites than the old one. */ FEWER_SITES,
        /** A page that loads now would go to a strategy that was not seen to load it. */ PAGE_UNVERIFIED,
    }
    /** Either the new [chain], or [refusal] says why there is none. */
    class Swap(val chain: List<String>?, val refusal: Refusal?)

    /**
     * Strategy [id] got a stuck page through: may it lead the chain? It gets the first place,
     * and behind it the strategy of the [old] chain that adds most to it. Accepted only if the
     * new chain still opens every kind the old one opens, and every page that loads now
     * ([loading]; [servedBy]: page id -> the strategy it was measured with) stays with its
     * strategy or goes to [id] - and then [id] must have been seen to load it just now
     * ([loadedNow]: ids of the pages that loaded with [id]). [okOf] must know every kind for
     * [id] and for the strategies of [old].
     */
    fun swap(
        id: String, old: List<String>, okOf: (String) -> Set<String>,
        loading: List<TestSites.Kind>, servedBy: Map<String, String>, loadedNow: Set<String>,
    ): Swap {
        val oldCover = old.flatMap { okOf(it) }.toSet()
        val second = old.filter { it != id }.maxByOrNull { (okOf(it) - okOf(id)).size }
        val next = listOfNotNull(id, second)
        if (!next.flatMap { okOf(it) }.toSet().containsAll(oldCover)) return Swap(null, Refusal.FEWER_SITES)
        val moved = loading.any { p ->
            val now = server(next, TestSites.parentOf(p).id, servedBy[p.id], okOf)
            now != servedBy[p.id] && !(now == id && p.id in loadedNow)
        }
        return if (moved) Swap(null, Refusal.PAGE_UNVERIFIED) else Swap(next, null)
    }
}
