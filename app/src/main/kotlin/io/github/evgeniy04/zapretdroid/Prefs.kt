package io.github.evgeniy04.zapretdroid

import android.content.Context
import android.content.SharedPreferences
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
    var testedChain: List<String>
        get() = s("testedChain", "").split(',').filter { it.isNotBlank() }
        set(v) = put { putString("testedChain", v.joinToString(",")) }
    /** Strategies found by the tester for a kind of network ("wifi", "cell" ...). */
    fun testedChainFor(netKey: String): List<String> =
        s("testedChain_$netKey", "").split(',').filter { it.isNotBlank() }
    fun setTestedChainFor(netKey: String, v: List<String>) = put { putString("testedChain_$netKey", v.joinToString(",")) }
    var lastTestAt: Long get() = p.getLong("lastTestAt", 0); set(v) = put { putLong("lastTestAt", v) }
    var lastTestSummary: String get() = s("lastTestSummary", ""); set(v) = put { putString("lastTestSummary", v) }
    fun lastAutoTestAt(netKey: String) = p.getLong("autoTest_$netKey", 0)
    fun setLastAutoTestAt(netKey: String, t: Long) = put { putLong("autoTest_$netKey", t) }

    var quicFake: Boolean get() = b("quicFake", true); set(v) = put { putBoolean("quicFake", v) }
    var discordVoice: Boolean get() = b("discordVoice", true); set(v) = put { putBoolean("discordVoice", v) }
    var allHosts: Boolean get() = b("allHosts", false); set(v) = put { putBoolean("allHosts", v) }

    var dnsServers: String get() = s("dns", "8.8.8.8, 8.8.4.4"); set(v) = put { putString("dns", v) }
    var dohEnabled: Boolean get() = b("doh", true); set(v) = put { putBoolean("doh", v) }
    /** When every DoH endpoint is unreachable, fall back to plain DNS instead of failing. */
    var dnsPlainFallback: Boolean get() = b("dnsPlainFallback", true); set(v) = put { putBoolean("dnsPlainFallback", v) }
    var dohEndpoints: String
        get() = s("dohUrls", io.github.evgeniy04.zapretdroid.core.net.DohServer.DEFAULT_ENDPOINTS.joinToString(", "))
        set(v) = put { putString("dohUrls", v) }
    /** "auto" or "off". */
    var ipv6Mode: String get() = s("ipv6", "auto"); set(v) = put { putString("ipv6", v) }

    var tgEnabled: Boolean get() = b("tgEnabled", true); set(v) = put { putBoolean("tgEnabled", v) }
    var tgDcRedirects: String get() = s("tgDc", DEFAULT_DC); set(v) = put { putString("tgDc", v) }
    var cfProxy: Boolean get() = b("cfProxy", true); set(v) = put { putBoolean("cfProxy", v) }
    var mtprotoEnabled: Boolean get() = b("mtproto", false); set(v) = put { putBoolean("mtproto", v) }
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
