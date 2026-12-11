package io.github.evgeniy04.zapretdroid.core.dpi

/**
 * Builds the byedpi command line. Group layout mirrors zapret-discord-youtube's
 * general.bat profiles:
 *
 *  0. TCP to the tunnel's virtual DNS address -> refused (DNS-over-TLS probes must not leave
 *     the device; plain UDP DNS to that address is served by the in-app DoH resolver).
 *  1. Telegram address ranges -> handed to the in-app tg-ws-proxy port (SOCKS5).
 *  2. Excluded hosts (list-exclude.txt + user) -> untouched.
 *  3. "Domain Quic"     UDP/443  -> low-TTL fake QUIC Initial (quic_initial_www_google_com.bin)
 *  4. "Discord Voice"   UDP 19294-19344, 50000-50100 -> low-TTL fake STUN.
 *  5. "Domain TLS/HTTP" hosts from list-general/list-google/user -> TCP desync strategy,
 *     with automatic fallback to the next strategies when a connection is reset,
 *     times out or the TLS handshake fails (byedpi --auto=torst,ssl_err).
 *  6. In the "smart" scope: any other TLS/HTTP host goes out untouched first and gets the
 *     same strategies as soon as it shows the same signs of blocking.
 *  7. Everything else -> untouched.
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
    /**
     * Which hosts get the desync:
     *  - [SCOPE_LIST]: only the listed ones;
     *  - [SCOPE_SMART]: listed ones at once, any other host as soon as a plain connection to it
     *    fails the way blocking looks (timeout, reset, broken TLS answer);
     *  - [SCOPE_ALL]: every host at once (zapret's "IPSet Filter: any").
     */
    val scope: String = SCOPE_LIST,
    val maxConn: Int = 1024,
    /** Refuse IPv6 destinations (apps then fall back to IPv4 inside the tunnel). */
    val ipv4Only: Boolean = false,
    /** The tunnel's virtual DNS address (served over UDP by the in-app resolver), if any. */
    val virtualDns: String? = null,
    /** Seconds without an acknowledgement from the server after which a connection counts as blocked. */
    val tcpTimeoutSec: Int = 5,
    /**
     * False: no site gets any desync (every site component is switched off); byedpi then only
     * passes traffic through, serves the virtual DNS and hands Telegram to the bridge.
     */
    val desync: Boolean = true,
    /**
     * byedpi's --tls-timeout "<seconds>:<count>:<bytes>", or null for none: a TLS connection
     * whose server stays silent after the greeting, or stops in the middle of a TLS record
     * within the first <bytes> of its answer, counts as blocked - the next strategy is taken for
     * that address. See [ByedpiConfig.TLS_TIMEOUT].
     */
    val tlsTimeout: String? = null,
)

const val SCOPE_LIST = "list"
const val SCOPE_SMART = "smart"
const val SCOPE_ALL = "all"

object ByedpiConfig {
    fun build(o: ByedpiOptions): List<String> {
        val a = ArrayList<String>()
        a += listOf("--ip", "127.0.0.1", "--port", o.listenPort.toString())
        a += listOf("--max-conn", o.maxConn.toString())
        a += listOf("--buf-size", "16384")
        // Global switch (byedpi's --conn-ip is per group and would only cover the first one).
        if (o.ipv4Only) a += "--no-ipv6"
        a += listOf("--debug", "0")
        // TCP timeout used by the "torst" trigger to detect blocking: sent data that stays
        // unacknowledged this long (packets silently dropped). ":1" lifts it as soon as the
        // server has sent something, so a short radio outage does not kill established connections
        // (together with the build-time edit that keeps byedpi from re-arming it, see UPDATING.md).
        a += listOf("--tcp-timeout", "${o.tcpTimeoutSec}:1")
        // Blocking that the timeout above cannot see: the greeting is acknowledged but never
        // answered, or the answer stops half-way (the first kilobytes pass, the rest is dropped).
        if (o.tlsTimeout != null && o.desync) a += listOf("--tls-timeout", o.tlsTimeout)

        var first = true
        fun group(detect: String = "none") {
            if (first) first = false else a += listOf("--auto", detect)
        }

        if (o.virtualDns != null) {
            group()
            a += listOf("--ipset", ":" + o.virtualDns, "--rst")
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
        if (o.quicFake && o.desync) {
            group()
            a += listOf("--proto", "udp", "--pf", "443", "--udp-fake", "6")
            if (o.quicFakeFile != null) a += listOf("--fake-data", o.quicFakeFile)
        }
        if (o.discordVoice && o.desync) {
            for (range in listOf("19294-19344", "50000-50100")) {
                group()
                a += listOf("--proto", "udp", "--pf", range, "--udp-fake", "6")
                if (o.stunFakeFile != null) a += listOf("--fake-data", o.stunFakeFile)
            }
        }

        val tcpGroups: List<List<String>> = when {
            !o.desync -> emptyList()
            o.customTcpArgs != null -> listOf(o.customTcpArgs)
            else -> o.chain.map { it.args }
        }
        // How byedpi walks the groups: a connection takes the first unconditional group whose
        // filters match; when blocking is detected, only *conditional* (--auto) groups after it
        // are tried. So every unconditional group is followed directly by its own fallbacks.
        fun tcpGroup(args: List<String>, detect: String, hosts: Boolean, cacheTtl: Int) {
            group(detect)
            a += listOf("--proto", "tls,http")
            if (hosts) a += listOf("--hosts", o.hostsFile)
            // How long byedpi remembers which group worked for an address (per-group option).
            a += listOf("--cache-ttl", cacheTtl.toString())
            a += args
        }
        val listed = o.scope != SCOPE_ALL
        // 1) hosts from the lists (or every host in SCOPE_ALL): desync at once, with fallbacks.
        tcpGroups.forEachIndexed { i, args -> tcpGroup(args, if (i == 0) "none" else DETECT, hosts = listed, cacheTtl = TTL_LISTED) }
        if (o.scope == SCOPE_SMART && tcpGroups.isNotEmpty()) {
            // 2) any other host: plain first ...
            group()
            a += listOf("--proto", "tls,http")
            // ... and the same strategies as soon as it looks blocked.
            // byedpi remembers the choice per address, not per site, and an address may be shared
            // with sites that need no bypass (or are excluded): keep that memory short here.
            for (args in tcpGroups) tcpGroup(args, DETECT, hosts = false, cacheTtl = TTL_SMART)
        }
        // default group: no desync
        group()
        return a
    }

    /** Signs of blocking that make byedpi try the next group: timeout/reset and a broken TLS answer. */
    private const val DETECT = "torst,ssl_err"
    /**
     * The stall watch (byedpi --tls-timeout <seconds>:<count>:<bytes>, see UPDATING.md): a TLS
     * connection whose server is silent for [TLS_TIMEOUT_SEC] after the greeting, or - once it
     * has spoken - for two such periods in the middle of a TLS record (byedpi counts from -1
     * after the --tcp-timeout is lifted), counts as blocked. Watched only within the first
     * [TLS_WATCH_BYTES] the server sends (handshake included), so a long download on a bad link
     * is never cut for a pause, and (a build-time edit) only in a group directly followed by one
     * that takes over: the last strategy of a chain is not watched.
     */
    const val TLS_TIMEOUT_SEC = 5
    const val TLS_WATCH_BYTES = 65536
    const val TLS_TIMEOUT = "$TLS_TIMEOUT_SEC:1:$TLS_WATCH_BYTES"
    /** How long a check must wait in the middle of an answer to see byedpi act first. */
    const val STALL_SEEN_MS = (2 * TLS_TIMEOUT_SEC + 2) * 1000
    /**
     * A connection that was ended from the other side after at least this much silence was, as
     * far as a check can tell, ended by byedpi's stall watch - not by a link that dropped.
     */
    const val STALL_ACTED_MS = (2 * TLS_TIMEOUT_SEC - 1) * 1000
    /** 28 h for sites from the lists, 1 h for sites found blocked on the fly. */
    const val TTL_LISTED = 100800
    const val TTL_SMART = 3600

    class Sanitized(val kept: List<String>, val rejected: List<String>)

    // Desync options a user-entered strategy may contain: long name -> short name.
    // (--tls-timeout is not among them: it is global and belongs to the app, see TLS_TIMEOUT.)
    private val VALUE_OPTS = mapOf(
        "split" to 's', "disorder" to 'd', "oob" to 'o', "disoob" to 'q', "fake" to 'f',
        "fake-sni" to 'n', "ttl" to 't', "fake-offset" to 'O', "fake-tls-mod" to 'Q',
        "oob-data" to 'e', "mod-http" to 'M', "tlsrec" to 'r', "tlsminor" to 'm',
        "udp-fake" to 'a', "def-ttl" to 'g', "round" to 'R', "auto" to 'A', "auto-mode" to 'L',
        "await-int" to 'z', "proto" to 'K', "pf" to 'V', "fake-data" to 'l',
    )
    private val FLAG_OPTS = mapOf("md5sig" to 'S', "drop-sack" to 'Y', "wait-send" to 'Z', "tfo" to 'F')

    /**
     * Keeps only desync options in a user-entered strategy. Everything that would change where
     * byedpi listens or connects, or make it read/write files (--ip, --port, --connect-to,
     * --cache-file, --hosts <file>, --fake-data <file> ...), is dropped and reported.
     */
    fun sanitizeCustomArgs(args: List<String>): Sanitized {
        val kept = ArrayList<String>()
        val rejected = ArrayList<String>()
        val shortValue = VALUE_OPTS.values.toSet()
        val shortFlag = FLAG_OPTS.values.toSet()
        fun valueOk(long: String, v: String) = long != "fake-data" || v.startsWith(":")
        var i = 0
        while (i < args.size) {
            val t = args[i++]
            if (t.startsWith("--") && t.length > 2) {
                val name = t.substring(2).substringBefore('=')
                when {
                    name in FLAG_OPTS && !t.contains('=') -> kept += "--$name"
                    name in VALUE_OPTS -> {
                        val v = if (t.contains('=')) t.substringAfter('=') else if (i < args.size) args[i++] else null
                        if (v != null && valueOk(name, v)) { kept += "--$name"; kept += v } else rejected += "--$name"
                    }
                    else -> rejected += "--$name"
                }
            } else if (t.startsWith("-") && t.length > 1 && t != "--") {
                var j = 1
                while (j < t.length) {
                    val c = t[j++]
                    if (c in shortFlag) {
                        kept += "--" + FLAG_OPTS.entries.first { it.value == c }.key
                    } else if (c in shortValue) {
                        val long = VALUE_OPTS.entries.first { it.value == c }.key
                        val v = if (j < t.length) t.substring(j) else if (i < args.size) args[i++] else null
                        if (v != null && valueOk(long, v)) { kept += "--$long"; kept += v } else rejected += "-$c"
                        break
                    } else {
                        rejected += "-$c"
                        break
                    }
                }
            } else {
                rejected += t.take(24)
            }
        }
        return Sanitized(kept, rejected.distinct())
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
