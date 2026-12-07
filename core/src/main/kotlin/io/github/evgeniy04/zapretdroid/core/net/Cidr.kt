package io.github.evgeniy04.zapretdroid.core.net

import java.net.InetAddress

/** IPv4/IPv6 CIDR block. */
class Cidr(val address: ByteArray, val prefix: Int) {
    init {
        require(address.size == 4 || address.size == 16) { "bad address" }
        require(prefix in 0..address.size * 8) { "bad prefix" }
    }

    fun contains(ip: ByteArray): Boolean {
        if (ip.size != address.size) return false
        var bits = prefix
        var i = 0
        while (bits > 0) {
            val mask = if (bits >= 8) 0xFF else (0xFF shl (8 - bits)) and 0xFF
            if ((ip[i].toInt() and mask) != (address[i].toInt() and mask)) return false
            bits -= 8
            i++
        }
        return true
    }

    fun contains(ip: InetAddress): Boolean = contains(ip.address)

    override fun toString(): String = InetAddress.getByAddress(address).hostAddress + "/" + prefix

    companion object {
        /** Parses "a.b.c.d/n", "x::y/n" or a bare address. Never performs DNS lookups. */
        fun parse(s: String): Cidr? {
            val t = s.trim()
            if (t.isEmpty() || t.startsWith("#")) return null
            val slash = t.indexOf('/')
            val host = if (slash >= 0) t.substring(0, slash) else t
            val bytes = parseLiteral(host) ?: return null
            val p = if (slash >= 0) t.substring(slash + 1).toIntOrNull() ?: return null else bytes.size * 8
            if (p < 0 || p > bytes.size * 8) return null
            return Cidr(bytes, p)
        }

        /** Parses an IP literal without touching DNS. */
        fun parseLiteral(host: String): ByteArray? {
            if (host.isEmpty()) return null
            if (host.contains(':')) {
                if (!host.all { it.isLetterOrDigit() || it == ':' || it == '.' }) return null
                if (!host.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }) return null
                return try { InetAddress.getByName(host).address.takeIf { it.size == 16 } } catch (e: Exception) { null }
            }
            val parts = host.split('.')
            if (parts.size != 4) return null
            val out = ByteArray(4)
            for (i in 0 until 4) {
                val v = parts[i].toIntOrNull() ?: return null
                if (v !in 0..255 || parts[i].isEmpty() || parts[i].length > 3) return null
                out[i] = v.toByte()
            }
            return out
        }
    }
}

class CidrSet(cidrs: Collection<Cidr>) {
    private val list = cidrs.toList()
    fun contains(ip: ByteArray) = list.any { it.contains(ip) }
    fun contains(ip: InetAddress) = contains(ip.address)
    val size get() = list.size

    companion object {
        fun parse(lines: Iterable<String>) = CidrSet(lines.mapNotNull { Cidr.parse(it) })
    }
}
