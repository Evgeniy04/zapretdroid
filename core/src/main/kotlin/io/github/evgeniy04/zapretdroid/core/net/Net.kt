package io.github.evgeniy04.zapretdroid.core.net

import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import javax.net.ssl.SNIHostName
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/** How the app opens outbound sockets (Android may override to bind to a network). */
object Net {
    @Volatile
    var socketFactory: () -> Socket = { Socket() }

    @Volatile
    var sslFactory: SSLSocketFactory = SSLSocketFactory.getDefault() as SSLSocketFactory

    /**
     * Resolves host names for the app's own connections (the Cloudflare fallback domains).
     * When set (encrypted DNS is on), names are never looked up through the system resolver.
     */
    @Volatile
    var resolver: ((String) -> InetAddress?)? = null

    /**
     * Monotonic milliseconds for cool-downs and time-outs. The JVM's nanoTime stands still while
     * an Android device is in deep sleep, so the app replaces this with a clock that keeps going.
     */
    @Volatile
    var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    fun now(): Long = clock()

    fun resolve(host: String): InetAddress {
        Cidr.parseLiteral(host)?.let { return InetAddress.getByAddress(it) }
        val r = resolver ?: return InetAddress.getByName(host)
        return r(host) ?: throw java.net.UnknownHostException("no address")
    }

    fun connect(addr: InetSocketAddress, timeoutMs: Int): Socket {
        val s = socketFactory()
        try {
            s.tcpNoDelay = true
            s.connect(addr, timeoutMs)
            return s
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
    }

    /**
     * TLS on top of [raw]. If [verifyHost] is true the certificate must match [sni]
     * (standard HTTPS rules). Domain fronting passes false: the certificate chain is
     * still validated against system CAs.
     */
    fun tls(raw: Socket, sni: String, port: Int, verifyHost: Boolean, timeoutMs: Int): SSLSocket {
        val s = sslFactory.createSocket(raw, sni, port, true) as SSLSocket
        try {
            val p = s.sslParameters
            if (Cidr.parseLiteral(sni) == null) p.serverNames = listOf(SNIHostName(sni))
            if (verifyHost) p.endpointIdentificationAlgorithm = "HTTPS"
            s.sslParameters = p
            s.soTimeout = timeoutMs
            s.startHandshake()
            return s
        } catch (e: Exception) {
            runCatching { s.close() }
            throw e
        }
    }
}

fun InputStream.readFully(buf: ByteArray, off: Int = 0, len: Int = buf.size - off) {
    var p = off
    val end = off + len
    while (p < end) {
        val n = read(buf, p, end - p)
        if (n < 0) throw java.io.EOFException()
        p += n
    }
}

fun closeQuietly(vararg c: java.io.Closeable?) { c.forEach { runCatching { it?.close() } } }

/** Copies until EOF. Returns bytes copied. */
fun pump(input: InputStream, output: OutputStream, onChunk: ((Int) -> Unit)? = null): Long {
    val buf = ByteArray(32 * 1024)
    var total = 0L
    while (true) {
        val n = try { input.read(buf) } catch (e: Exception) { -1 }
        if (n < 0) break
        try { output.write(buf, 0, n); output.flush() } catch (e: Exception) { break }
        total += n
        onChunk?.invoke(n)
    }
    return total
}
