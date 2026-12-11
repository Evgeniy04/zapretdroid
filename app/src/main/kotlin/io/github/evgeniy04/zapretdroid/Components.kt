package io.github.evgeniy04.zapretdroid

import io.github.evgeniy04.zapretdroid.core.dpi.SCOPE_LIST
import io.github.evgeniy04.zapretdroid.core.dpi.TestSites

/**
 * The parts of the app the user can switch on and off separately: three groups of sites
 * (YouTube, Discord, everything else) and Telegram (inside the VPN interface and/or through the
 * built-in local proxy). Everything else in the app asks here what is switched on.
 */
object Components {
    fun anySites(p: Prefs) = p.sitesYoutube || p.sitesDiscord || p.sitesOther

    /**
     * Does anything need the VPN interface? Sites always do: an app cannot be told to use a
     * proxy, so its traffic has to be taken from a VPN interface. Telegram does only when it is
     * not served by the local proxy.
     */
    fun needsTunnel(p: Prefs) = anySites(p) || (p.tgEnabled && !p.mtprotoEnabled)

    /** Anything at all to do while the app is switched on? */
    fun anything(p: Prefs) = needsTunnel(p) || p.mtprotoEnabled

    /** Without "other sites" only the listed sites of the remaining groups get the bypass. */
    fun scope(p: Prefs): String = if (p.sitesOther) p.scope else SCOPE_LIST

    /** A Discord domain, in whichever upstream list it stands. */
    fun isDiscord(host: String): Boolean {
        val h = host.trimStart('^').lowercase()
        return h.contains("discord") || h == "dis.gd"
    }

    /** The kinds of test sites the running engine is supposed to open with these settings. */
    fun kinds(p: Prefs): List<TestSites.Kind> = buildList {
        if (p.sitesYoutube) { add(TestSites.YOUTUBE); add(TestSites.YTIMG); add(TestSites.GOOGLEVIDEO) }
        if (p.sitesDiscord) { add(TestSites.DISCORD); add(TestSites.DISCORD_CDN) }
        // Sites outside the lists are touched only when the engine looks for blocked sites itself.
        if (p.sitesOther && p.scope != SCOPE_LIST) addAll(TestSites.UNLISTED)
    }

    /**
     * Up to three kinds for the quick self-check. Only YouTube and Discord: sites outside the
     * lists are often blocked in ways no bypass on the phone can help, and a self-check that
     * can never pass would keep the app searching for a strategy for ever.
     */
    fun quickKinds(p: Prefs): List<TestSites.Kind> {
        val on = kinds(p)
        val order = listOf(TestSites.YOUTUBE, TestSites.DISCORD, TestSites.YTIMG, TestSites.GOOGLEVIDEO, TestSites.DISCORD_CDN)
        return order.filter { it in on }.take(3)
    }

    /**
     * "Does a whole page load" checks for the groups that are on (see [TestSites.PAGES]). Not
     * part of [kinds]: they are asked for rarely and never decide the quick self-check alone.
     */
    fun pages(p: Prefs): List<TestSites.Kind> = listOfNotNull(
        TestSites.YOUTUBE_PAGE.takeIf { p.sitesYoutube }, TestSites.DISCORD_PAGE.takeIf { p.sitesDiscord },
    )

    /** The site group a page check speaks for, as the user knows it. */
    fun pageTitle(k: TestSites.Kind): String = if (k === TestSites.YOUTUBE_PAGE) "YouTube" else "Discord"

    /** Names of the site groups that are on, for status lines. */
    fun siteNames(p: Prefs): String = listOfNotNull(
        "YouTube".takeIf { p.sitesYoutube }, "Discord".takeIf { p.sitesDiscord }, "другие сайты".takeIf { p.sitesOther },
    ).joinToString(", ")
}
