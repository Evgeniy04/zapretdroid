package io.github.evgeniy04.zapretdroid.engine

import io.github.evgeniy04.zapretdroid.Controller

/**
 * What the app currently knows about the network and about its own work. Kept in memory only;
 * it holds verdicts ("sites open", "operator lets through only approved sites"), never addresses.
 */
object Health {
    enum class Net { UNKNOWN, OK, WHITELIST, NO_INTERNET }

    @Volatile var net = Net.UNKNOWN; private set
    /** Result of the last check of blocked sites through the bypass; -1 = not checked yet. */
    @Volatile var sitesOk = -1; private set
    @Volatile var sitesTotal = 0; private set
    /** Route to Telegram found by the last check ("ws", "cf", "cf80"); null = none found. */
    @Volatile var tgRoute: String? = null; private set
    @Volatile var tgChecked = false; private set
    @Volatile var checkedAt = 0L; private set
    /** What the app is doing on its own right now (shown on the main screen), or null. */
    @Volatile var busy: String? = null; private set

    /**
     * Site groups ("YouTube", "Discord") whose page begins to load through the bypass and is cut
     * off after the first kilobytes - what operators do to connections to foreign hosting
     * companies. The names of such a group "open" in a quick check and the site does not.
     */
    @Volatile var cut: List<String> = emptyList(); private set
    /** When pages were last looked at for this engine (elapsed realtime); 0 = not yet. */
    @Volatile var pagesAt = 0L; private set
    /** The look at pages measured something: a page loaded or was cut off (a short answer says nothing). */
    @Volatile var pagesMeasured = false; private set

    /** The quick check alone: enough of the test names answer. */
    val namesFine: Boolean get() = sitesOk >= 0 && sitesOk * 3 >= sitesTotal * 2
    val sitesFine: Boolean get() = namesFine && cut.isEmpty()
    /** Checked, but there was nothing to measure on: only "other sites" is on, and they have no test site. */
    val sitesUnmeasured: Boolean get() = sitesOk >= 0 && sitesTotal == 0
    /** Something is known to be wrong: check again sooner than usual. */
    // (Pages that are cut off are not a reason: that is the operator's standing rule, not a passing trouble.)
    val problem: Boolean get() = net == Net.WHITELIST || net == Net.NO_INTERNET || (sitesOk >= 0 && !namesFine)

    /** Bumped by [reset]: a check that started before it must not report its findings. */
    @Volatile var generation = 0; private set

    fun reset() {
        generation++
        net = Net.UNKNOWN; sitesOk = -1; sitesTotal = 0; tgRoute = null; tgChecked = false; checkedAt = 0
        cut = emptyList(); pagesAt = 0; pagesMeasured = false
        Controller.notifyChanged()
    }

    fun net(n: Net) { net = n; Controller.notifyChanged() }
    fun sites(ok: Int, total: Int) { sitesOk = ok; sitesTotal = total; Controller.notifyChanged() }
    /** [at]: when it was measured (elapsed realtime) - earlier than now for a verdict taken over from a previous engine. */
    fun pages(cut: List<String>, measured: Boolean, at: Long = android.os.SystemClock.elapsedRealtime()) {
        this.cut = cut; pagesMeasured = measured; pagesAt = at
        Controller.notifyChanged()
    }
    fun telegram(route: String?) { tgRoute = route; tgChecked = true; Controller.notifyChanged() }
    fun busy(what: String?) { busy = what; Controller.notifyChanged() }
    fun checked() { checkedAt = System.currentTimeMillis(); Controller.notifyChanged() }
}
