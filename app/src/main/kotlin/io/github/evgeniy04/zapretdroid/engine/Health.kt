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

    val sitesFine: Boolean get() = sitesOk >= 0 && sitesOk * 3 >= sitesTotal * 2
    /** Checked, but there was nothing to measure on: only "other sites" is on, and they have no test site. */
    val sitesUnmeasured: Boolean get() = sitesOk >= 0 && sitesTotal == 0
    /** Something is known to be wrong: check again sooner than usual. */
    val problem: Boolean get() = net == Net.WHITELIST || net == Net.NO_INTERNET || (sitesOk >= 0 && !sitesFine)

    /** Bumped by [reset]: a check that started before it must not report its findings. */
    @Volatile var generation = 0; private set

    fun reset() {
        generation++
        net = Net.UNKNOWN; sitesOk = -1; sitesTotal = 0; tgRoute = null; tgChecked = false; checkedAt = 0
        Controller.notifyChanged()
    }

    fun net(n: Net) { net = n; Controller.notifyChanged() }
    fun sites(ok: Int, total: Int) { sitesOk = ok; sitesTotal = total; Controller.notifyChanged() }
    fun telegram(route: String?) { tgRoute = route; tgChecked = true; Controller.notifyChanged() }
    fun busy(what: String?) { busy = what; Controller.notifyChanged() }
    fun checked() { checkedAt = System.currentTimeMillis(); Controller.notifyChanged() }
}
