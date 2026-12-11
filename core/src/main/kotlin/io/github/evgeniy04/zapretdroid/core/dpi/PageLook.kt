package io.github.evgeniy04.zapretdroid.core.dpi

/**
 * What a page check says about one page (see [TestSites.PAGES]).
 * [result]: the look that counts. [healed]: the first request was cut off and the second loaded,
 * because the engine changed the strategy for the address in between; the page opens, but every
 * new address costs one stalled connection.
 */
class PageLook(val kind: TestSites.Kind, val result: Probe.Result, val healed: Boolean) {
    companion object {
        /**
         * What two looks at a page say together; [first] was cut off. [patient]: the engine
         * itself watches for stalled answers and has another strategy to turn to.
         *
         * Did the engine act on the first look? Only if it could, and the connection was ended
         * from the other side after the silence the engine waits for. Silence up to our own time
         * limit means the engine did nothing; an end that came sooner is a reset on the way or a
         * link that dropped.
         * - The second loads: the page loads - healed by the engine if it acted, else the first
         *   look was a bad moment.
         * - The second is cut off too: cut off.
         * - The engine acted, and the second look reached the site but got no answer from it:
         *   the strategy the engine moved the address to does not open the site, the page is no
         *   better than cut off (the first look is kept, it says after how many bytes). A second
         *   look that did not get as far as the site (no address, no proxy, no time) says
         *   nothing: the link is down.
         * - Anything else (a short or slow answer; no answer from an engine that changed
         *   nothing): not measured.
         */
        fun of(kind: TestSites.Kind, first: Probe.Result, second: Probe.Result, patient: Boolean): PageLook {
            val acted = patient && !first.silent && first.quietMs >= ByedpiConfig.STALL_ACTED_MS
            return when {
                second.deep -> PageLook(kind, second, healed = acted)
                second.cut -> PageLook(kind, second, false)
                acted && !second.ok && (second.stage == "TLS" || second.stage == "HTTP") -> PageLook(kind, first, false)
                else -> PageLook(kind, second, false)
            }
        }
    }
}
