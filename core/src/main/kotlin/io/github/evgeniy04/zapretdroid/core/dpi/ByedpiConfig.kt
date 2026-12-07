package io.github.evgeniy04.zapretdroid.core.dpi

/**
 * Builds the byedpi command line. Group layout mirrors zapret-discord-youtube's
 * general.bat profiles:
 *
 *  1. Telegram address ranges -> handed to the in-app tg-ws-proxy port (SOCKS5).
 *  2. Excluded hosts (list-exclude.txt + user) -> untouched.
 *  3. "Domain Quic"     UDP/443  -> low-TTL fake QUIC Initial (quic_initial_www_google_com.bin)
 *  4. "Discord Voice"   UDP 19294-19344, 50000-50100 -> low-TTL fake STUN.
 *  5. "Domain TLS/HTTP" hosts from list-general/list-google/user -> TCP desync strategy,
 *     with automatic fallback to the next strategies when a connection is reset,
 *     times out or the TLS handshake fails (byedpi --auto=torst,ssl_err).
 *  6. Everything else -> untouched.
 */
data class ByedpiOptions(
    val listenPort: Int,
    val hostsFile: String,
    val excludeFile: String?,
    /** Strategies in priority order; the first one is used, the rest are fallbacks. */
    val chain: List<Strategy>,
    val tgSocksPort: Int? = null,
    val tgIpsetFile: String? = null,
    val quicFake: Boolean = true,
    val quicFakeFile: String? = null,
    val discordVoice: Boolean = true,
    val stunFakeFile: String? = null,
    /** Free-form args from advanced settings; replace the TCP strategy entirely. */
    val customTcpArgs: List<String>? = null,
    /** Desync everything (not only listed hosts), like zapret's "IPSet Filter: any". */
    val allHosts: Boolean = false,
    val maxConn: Int = 1024,
    /** Refuse IPv6 destinations (apps then fall back to IPv4 inside the tunnel). */
    val ipv4Only: Boolean = false,
)

object ByedpiConfig {
    fun build(o: ByedpiOptions): List<String> {
        val a = ArrayList<String>()
        a += listOf("--ip", "127.0.0.1", "--port", o.listenPort.toString())
        a += listOf("--max-conn", o.maxConn.toString())
        a += listOf("--buf-size", "16384")
        if (o.ipv4Only) a += listOf("--conn-ip", "0.0.0.0")
        a += listOf("--debug", "0")
        // TCP timeout used by the "torst" trigger to detect blocking.
        a += listOf("--tcp-timeout", "5")
        // Remember which group worked for an IP (28 h, byedpi default).
        a += listOf("--cache-ttl", "100800")

        var first = true
        fun group(detect: String = "none") {
            if (first) first = false else a += listOf("--auto", detect)
        }

        if (o.tgSocksPort != null && o.tgIpsetFile != null) {
            group()
            a += listOf("--ipset", o.tgIpsetFile, "--connect-to", "socks5://127.0.0.1:${o.tgSocksPort}")
        }
        if (o.excludeFile != null) {
            group()
            // TCP-only on purpose: byedpi picks the first group whose L3/L4 filter matches for UDP
            // (hosts are not checked there), so a protocol-less group would swallow all UDP.
            a += listOf("--proto", "tls,http", "--hosts", o.excludeFile)
        }
        if (o.quicFake) {
            group()
            a += listOf("--proto", "udp", "--pf", "443", "--udp-fake", "6")
            if (o.quicFakeFile != null) a += listOf("--fake-data", o.quicFakeFile)
        }
        if (o.discordVoice) {
            for (range in listOf("19294-19344", "50000-50100")) {
                group()
                a += listOf("--proto", "udp", "--pf", range, "--udp-fake", "6")
                if (o.stunFakeFile != null) a += listOf("--fake-data", o.stunFakeFile)
            }
        }

        val tcpGroups: List<List<String>> = if (o.customTcpArgs != null) listOf(o.customTcpArgs) else o.chain.map { it.args }
        tcpGroups.forEachIndexed { i, args ->
            group(if (i == 0) "none" else "torst,ssl_err")
            a += listOf("--proto", "tls,http")
            if (!o.allHosts) a += listOf("--hosts", o.hostsFile)
            a += args
        }
        // default group: no desync
        group()
        return a
    }

    /** Splits a user-entered argument string (supports simple quotes). */
    fun splitArgs(s: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        var has = false
        for (c in s) {
            when {
                quote != null -> if (c == quote) quote = null else cur.append(c)
                c == '"' || c == '\'' -> { quote = c; has = true }
                c.isWhitespace() -> { if (cur.isNotEmpty() || has) { out += cur.toString(); cur.clear(); has = false } }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty() || has) out += cur.toString()
        return out
    }
}
