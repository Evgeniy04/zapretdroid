package io.github.evgeniy04.zapretdroid.core.dpi

/**
 * Turns test results into a chain of strategies. No single strategy opens everything on every
 * network, so after the best one the chain is filled with strategies that open what the ones
 * before them could not; byedpi switches to the next one per site when blocking is detected.
 */
object ChainPicker {
    /** [ok] = test sites that opened with strategy [id]; [ms] = total time (lower is better). */
    class Score(val id: String, val ok: Set<String>, val ms: Long)

    /**
     * @param baseline sites that open without any bypass
     * @return ids in priority order; empty if nothing is better than no bypass at all
     */
    fun pick(baseline: Set<String>, scores: List<Score>, max: Int = 4): List<String> {
        val sorted = scores.filter { it.ok.isNotEmpty() }
            .sortedWith(compareByDescending<Score> { it.ok.size }.thenBy { it.ms })
        // The first strategy is applied to listed sites unconditionally: it must not open fewer
        // sites than no bypass at all - preferably it keeps every site that opens without it.
        val first = sorted.firstOrNull { it.ok.containsAll(baseline) }
            ?: sorted.firstOrNull { it.ok.size >= baseline.size } ?: return emptyList()
        val chain = arrayListOf(first)
        val covered = HashSet(first.ok)
        while (chain.size < max) {
            val next = sorted.filter { it !in chain }
                .map { it to (it.ok - covered).size }
                .filter { it.second > 0 }
                .maxWithOrNull(compareBy<Pair<Score, Int>> { it.second }.thenByDescending { it.first.ms })
                ?.first ?: break
            chain += next
            covered += next.ok
        }
        // Spare strategies of similar quality: blocking equipment changes its behaviour over time.
        for (s in sorted) {
            if (chain.size >= minOf(max, 3)) break
            if (s !in chain && s.ok.size * 2 >= first.ok.size) chain += s
        }
        return chain.map { it.id }
    }
}
