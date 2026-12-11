package io.github.evgeniy04.zapretdroid

import android.content.Context
import android.content.SharedPreferences
import io.github.evgeniy04.zapretdroid.core.dpi.SCOPE_ALL
import io.github.evgeniy04.zapretdroid.core.dpi.SCOPE_LIST
import io.github.evgeniy04.zapretdroid.core.dpi.SCOPE_SMART
import io.github.evgeniy04.zapretdroid.core.net.DohServer
import io.github.evgeniy04.zapretdroid.core.tg.MtProtoProxyServer

/** All persistent settings. Stored only in the app's private SharedPreferences. */
class Prefs(ctx: Context) {
    private val p: SharedPreferences = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    private fun b(k: String, d: Boolean) = p.getBoolean(k, d)
    private fun s(k: String, d: String) = p.getString(k, d) ?: d
    private fun put(f: SharedPreferences.Editor.() -> Unit) = p.edit().apply(f).apply()

    var enabled: Boolean get() = b("enabled", false); set(v) = put { putBoolean("enabled", v) }
    /** The system disconnected our VPN and no other VPN took over: wait for the user to resume. */
    var revokedHold: Boolean get() = b("revokedHold", false); set(v) = put { putBoolean("revokedHold", v) }
    /**
     * Pause only for a VPN that this app's own traffic goes through. A VPN that is merely present
     * on the device (work profile, or one that excludes this app) is then ignored.
     */
    var ignoreHiddenVpn: Boolean get() = b("ignoreHiddenVpn", false); set(v) = put { putBoolean("ignoreHiddenVpn", v) }
    var firstRunDone: Boolean get() = b("firstRunDone", false); set(v) = put { putBoolean("firstRunDone", v) }

    /** "auto", a strategy id, or "custom". */
    var strategyMode: String get() = s("strategyMode", "auto"); set(v) = put { putString("strategyMode", v) }
    var customArgs: String get() = s("customArgs", ""); set(v) = put { putString("customArgs", v) }
    /** Strategies found by the tester for a kind of network ("wifi", "cell" ...). */
    fun testedChainFor(netKey: String): List<String> =
        s("testedChain_$netKey", "").split(',').filter { it.isNotBlank() }
    fun setTestedChainFor(netKey: String, v: List<String>) = put { putString("testedChain_$netKey", v.joinToString(",")) }
    var lastTestAt: Long get() = p.getLong("lastTestAt", 0); set(v) = put { putLong("lastTestAt", v) }
    var lastTestSummary: String get() = s("lastTestSummary", ""); set(v) = put { putString("lastTestSummary", v) }
    /** What the last automatic search found on a kind of network, strategy by strategy (for the diagnostics report). */
    /** Where the search for a strategy that gets a whole page through goes on next time (see StrategyTester). */
    fun pageTryIndexFor(netKey: String): Int = p.getInt("pageTry_$netKey", 0)
    fun setPageTryIndexFor(netKey: String, v: Int) = put { putInt("pageTry_$netKey", v) }
    /** The strategy a search found to get a whole page through on this kind of network; "" = none. */
    fun pageStrategyFor(netKey: String): String = s("pageStrategy_$netKey", "")
    fun setPageStrategyFor(netKey: String, v: String) = put { putString("pageStrategy_$netKey", v) }
    fun testDetailFor(netKey: String): String = s("testDetail_$netKey", "")
    fun setTestDetailFor(netKey: String, v: String) = put { putString("testDetail_$netKey", v) }
    fun lastAutoTestAt(netKey: String) = p.getLong("autoTest_$netKey", 0)
    fun setLastAutoTestAt(netKey: String, t: Long) = put { putLong("autoTest_$netKey", t) }

    /**
     * Components: which kinds of sites get the bypass. "Other" = the rest of the lists, the
     * user's own sites and sites found blocked on the fly (see [scope]).
     */
    var sitesYoutube: Boolean get() = b("sitesYoutube", true); set(v) = put { putBoolean("sitesYoutube", v) }
    var sitesDiscord: Boolean get() = b("sitesDiscord", true); set(v) = put { putBoolean("sitesDiscord", v) }
    var sitesOther: Boolean get() = b("sitesOther", true); set(v) = put { putBoolean("sitesOther", v) }
    /** The user said the "allow background work" notice is not needed (some phones report the permission wrongly). */
    var batteryNoticeOff: Boolean get() = b("batteryNoticeOff", false); set(v) = put { putBoolean("batteryNoticeOff", v) }

    var quicFake: Boolean get() = b("quicFake", true); set(v) = put { putBoolean("quicFake", v) }
    /** The engine treats a stalled TLS connection as blocked and moves on to the next strategy (byedpi --tls-timeout). */
    var stallDetect: Boolean get() = b("stallDetect", true); set(v) = put { putBoolean("stallDetect", v) }
    var discordVoice: Boolean get() = b("discordVoice", true); set(v) = put { putBoolean("discordVoice", v) }
    /**
     * Which sites get the bypass: "smart" (the lists at once, any other site as soon as it turns
     * out to be blocked), "list" (only the lists) or "all" (every site at once).
     */
    var scope: String
        get() = s("scope", if (b("allHosts", false)) SCOPE_ALL else SCOPE_SMART)
            .let { if (it == SCOPE_LIST || it == SCOPE_ALL) it else SCOPE_SMART }
        set(v) = put { putString("scope", v) }

    var dnsServers: String get() = s("dns", "8.8.8.8, 8.8.4.4"); set(v) = put { putString("dns", v) }
    var dohEnabled: Boolean get() = b("doh", true); set(v) = put { putBoolean("doh", v) }
    /** When every DoH endpoint is unreachable, fall back to plain DNS instead of failing. */
    var dnsPlainFallback: Boolean get() = b("dnsPlainFallback", true); set(v) = put { putBoolean("dnsPlainFallback", v) }
    var dohEndpoints: String
        get() {
            val def = DohServer.DEFAULT_ENDPOINTS.joinToString(", ")
            // A saved copy of an older default list is not the user's choice: follow the new defaults.
            return s("dohUrls", def).let { if (it.isBlank() || it in DohServer.LEGACY_DEFAULTS) def else it }
        }
        set(v) = put { putString("dohUrls", v) }
    /**
     * "auto" (use IPv6 when the network has it) or "off". Off by default, like the tools this app
     * is built on: blocking equipment handles IPv6 differently and bypass over it is unreliable.
     */
    var ipv6Mode: String get() = s("ipv6v2", "off"); set(v) = put { putString("ipv6v2", v) }

    /** Telegram is picked up inside the VPN interface, with nothing to set up in Telegram itself. */
    var tgEnabled: Boolean get() = b("tgEnabled", true); set(v) = put { putBoolean("tgEnabled", v) }
    var tgDcRedirects: String get() = s("tgDc", DEFAULT_DC); set(v) = put { putString("tgDc", v) }
    var cfProxy: Boolean get() = b("cfProxy", true); set(v) = put { putBoolean("cfProxy", v) }
    /** The Cloudflare fallback may use plain WebSocket (port 80) when TLS does not get through. */
    var cfAllowPlain: Boolean get() = b("cfAllowPlain", true); set(v) = put { putBoolean("cfAllowPlain", v) }
    /**
     * Telegram through the built-in local proxy (127.0.0.1): it does not need the VPN interface,
     * so it keeps working while another app's VPN is on. Telegram has to be pointed at it once.
     */
    var mtprotoEnabled: Boolean get() = b("mtproto", false); set(v) = put { putBoolean("mtproto", v) }
    /** Telegram has connected to the local proxy at least once: no need to ask the user to link it. */
    var tgProxyLinked: Boolean get() = b("tgProxyLinked", false); set(v) = put { putBoolean("tgProxyLinked", v) }
    var mtprotoPort: Int get() = p.getInt("mtprotoPort", 1443); set(v) = put { putInt("mtprotoPort", v) }
    val mtprotoSecret: String
        get() {
            val cur = p.getString("mtprotoSecret", null)
            if (cur != null && MtProtoProxyServer.parseSecret(cur) != null) return cur
            val n = MtProtoProxyServer.newSecret()
            p.edit().putString("mtprotoSecret", n).apply()
            return n
        }
    var cfDomains: List<String>
        get() = s("cfDomains", "").split(',').filter { it.isNotBlank() }
        set(v) = put { putString("cfDomains", v.joinToString(",")) }

    /** "all", "exclude" or "only". */
    var appMode: String get() = s("appMode", "all"); set(v) = put { putString("appMode", v) }
    var appPackages: Set<String>
        get() = p.getStringSet("appPackages", emptySet())?.toSet() ?: emptySet()
        set(v) = put { putStringSet("appPackages", v) }

    var userHosts: String get() = s("userHosts", ""); set(v) = put { putString("userHosts", v) }
    var userExclude: String get() = s("userExclude", ""); set(v) = put { putString("userExclude", v) }

    var autoUpdateLists: Boolean get() = b("autoUpdateLists", true); set(v) = put { putBoolean("autoUpdateLists", v) }
    var lastListUpdate: Long get() = p.getLong("lastListUpdate", 0); set(v) = put { putLong("lastListUpdate", v) }
    var healthChecks: Boolean get() = b("healthChecks", true); set(v) = put { putBoolean("healthChecks", v) }

    companion object {
        const val DEFAULT_DC = "2:149.154.167.220,4:149.154.167.220"
    }
}
