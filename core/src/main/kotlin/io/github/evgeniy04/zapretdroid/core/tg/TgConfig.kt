package io.github.evgeniy04.zapretdroid.core.tg

/** Settings of the Telegram WebSocket bridge (defaults mirror tg-ws-proxy v1.12.0). */
data class TgConfig(
    /** DC -> IP used for direct WebSocket connections (tg-ws-proxy default: DC2 and DC4). */
    val dcRedirects: Map<Int, String> = mapOf(2 to "149.154.167.220", 4 to "149.154.167.220"),
    val poolSize: Int = 4,
    /** Fall back to community Cloudflare-proxied domains (same list as tg-ws-proxy). */
    val cfProxyEnabled: Boolean = true,
    /** Domains from the user; when non-empty they replace the built-in pool. */
    val cfProxyUserDomains: List<String> = emptyList(),
    /** Let the Cloudflare fallback also use plain WebSocket on port 80 when TLS does not get through. */
    val cfAllowPlain: Boolean = true,
    /** Use only port 80 for the Cloudflare fallback. */
    val cfNoTls: Boolean = false,
) {
    companion object {
        fun parseDcRedirects(s: String): Map<Int, String> {
            val out = LinkedHashMap<Int, String>()
            for (item in s.split(',', ';', ' ', '\n').map { it.trim() }.filter { it.isNotEmpty() }) {
                val i = item.indexOf(':')
                if (i <= 0) continue
                val dc = item.substring(0, i).toIntOrNull() ?: continue
                val ip = item.substring(i + 1)
                if (io.github.evgeniy04.zapretdroid.core.net.Cidr.parseLiteral(ip)?.size == 4) out[dc] = ip
            }
            return out
        }
    }
}
