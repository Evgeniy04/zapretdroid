package io.github.evgeniy04.zapretdroid.core.tg

import io.github.evgeniy04.zapretdroid.core.net.Cidr
import io.github.evgeniy04.zapretdroid.core.net.CidrSet

/** Telegram network facts (public, from Telegram's own published ranges / tg-ws-proxy). */
object TelegramNet {
    /** Address ranges announced by Telegram (AS62041, AS59930, AS62014, AS211157, AS44907). */
    val RANGES: List<String> = listOf(
        "91.105.192.0/23",
        "91.108.4.0/22",
        "91.108.8.0/22",
        "91.108.12.0/22",
        "91.108.16.0/22",
        "91.108.20.0/22",
        "91.108.56.0/22",
        "95.161.64.0/20",
        "149.154.160.0/20",
        "185.76.151.0/24",
        "2001:67c:4e8::/48",
        "2001:b28:f23c::/48",
        "2001:b28:f23d::/48",
        "2001:b28:f23f::/48",
        "2a0a:f280::/32",
    )

    val rangeSet: CidrSet by lazy { CidrSet.parse(RANGES) }

    /** Default DC addresses (same table as tg-ws-proxy utils.DC_DEFAULT_IPS). */
    val DC_DEFAULT_IPS: Map<Int, String> = mapOf(
        1 to "149.154.175.50",
        2 to "149.154.167.51",
        3 to "149.154.175.100",
        4 to "149.154.167.91",
        5 to "149.154.171.5",
        203 to "91.105.192.100",
    )

    /**
     * Exact, well known addresses -> DC. Used only when the client's handshake does
     * not carry a usable DC id. Routing a connection to the wrong DC can confuse
     * the client, so this table only contains addresses we are sure about;
     * anything else is passed through untouched.
     */
    private val EXACT: Map<String, Int> = mapOf(
        "149.154.175.50" to 1, "149.154.175.51" to 1, "149.154.175.53" to 1, "149.154.175.54" to 1,
        "149.154.175.55" to 1, "149.154.175.57" to 1, "149.154.175.58" to 1, "149.154.175.59" to 1,
        "149.154.167.50" to 2, "149.154.167.51" to 2, "149.154.167.41" to 2, "149.154.167.151" to 2,
        "149.154.167.35" to 2, "149.154.167.255" to 2,
        "149.154.175.100" to 3, "149.154.175.101" to 3, "149.154.175.102" to 3, "149.154.175.117" to 3,
        "149.154.167.91" to 4, "149.154.167.92" to 4, "149.154.166.120" to 4, "149.154.165.111" to 4,
        "149.154.164.250" to 4, "149.154.167.118" to 4,
        "149.154.171.5" to 5, "91.108.56.100" to 5, "91.108.56.130" to 5, "91.108.56.128" to 5,
        "91.108.56.180" to 5, "91.108.56.116" to 5, "91.108.56.151" to 5,
        "91.105.192.100" to 203,
    )

    fun isTelegram(ip: ByteArray) = rangeSet.contains(ip)

    /** Returns DC id for a destination address or null if unknown. */
    fun dcForAddress(ip: ByteArray): Int? {
        if (ip.size == 4) {
            val s = ip.joinToString(".") { (it.toInt() and 0xFF).toString() }
            return EXACT[s]
        }
        if (ip.size == 16) {
            // 2001:b28:f23d:f00X::a / 2001:67c:4e8:f00X::a -> DC X
            val isB28 = Cidr.parse("2001:b28:f23d::/48")!!.contains(ip) || Cidr.parse("2001:b28:f23f::/48")!!.contains(ip)
            val is4e8 = Cidr.parse("2001:67c:4e8::/48")!!.contains(ip)
            if (isB28 || is4e8) {
                val g4 = ((ip[6].toInt() and 0xFF) shl 8) or (ip[7].toInt() and 0xFF)
                if (g4 and 0xFFF0 == 0xF000) {
                    val dc = g4 and 0x000F
                    if (dc in 1..5) return dc
                }
            }
        }
        return null
    }

    fun wsDomains(dcIn: Int, isMedia: Boolean): List<String> {
        val dc = if (dcIn == 203) 2 else dcIn
        return if (!isMedia) listOf("kws$dc.web.telegram.org")
        else listOf("kws$dc-1.web.telegram.org", "kws$dc.web.telegram.org")
    }

    const val WS_PATH = "/apiws"
    const val WS_PATH_TEST = "/apiws_test"
}
