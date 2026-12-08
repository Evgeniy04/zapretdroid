package io.github.evgeniy04.zapretdroid.engine

import android.os.Build
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import io.github.evgeniy04.zapretdroid.core.dpi.RawTls
import java.io.FileDescriptor
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap

/**
 * Socket options Java has no API for (time-to-live, segment size), set through the system call
 * interface on the socket's own descriptor. Used by the network lab only.
 */
object SockTuner : RawTls.Tuner {
    private const val TCP_MAXSEG = 2

    /**
     * Before Android 10 the descriptor object handed out for a socket is the socket's own, not a
     * duplicate: closing it would close the socket, and so would its finalizer. There it is kept
     * here, untouched, until the socket itself has been closed ([release]).
     */
    private val kept = ConcurrentHashMap<Socket, ParcelFileDescriptor>()

    private fun <T> withFd(s: Socket, f: (FileDescriptor) -> T): T? = try {
        if (Build.VERSION.SDK_INT >= 29) {
            // A duplicate of the descriptor: it names the same socket, and closing it leaves the socket open.
            ParcelFileDescriptor.fromSocket(s).use { f(it.fileDescriptor) }
        } else {
            val pfd = kept[s] ?: ParcelFileDescriptor.fromSocket(s).also { kept[s] = it }
            f(pfd.fileDescriptor)
        }
    } catch (e: Throwable) { null }

    /** Called once the socket is closed: its descriptor is invalid by now, so this closes nothing. */
    override fun release(s: Socket) {
        val pfd = kept.remove(s) ?: return
        runCatching { pfd.close() }
    }

    /**
     * Java's sockets are IPv6 sockets that also speak IPv4, so both limits are set; the call
     * succeeds if the system took at least one (the same way byedpi does it).
     */
    override fun ttl(s: Socket, ttl: Int): Boolean = withFd(s) { fd ->
        val v4 = runCatching { Os.setsockoptInt(fd, OsConstants.IPPROTO_IP, OsConstants.IP_TTL, ttl) }.isSuccess
        val v6 = runCatching { Os.setsockoptInt(fd, OsConstants.IPPROTO_IPV6, OsConstants.IPV6_UNICAST_HOPS, ttl) }.isSuccess
        v4 || v6
    } ?: false

    /** Android's default; reading the real value needs an interface that is not public. */
    override fun defaultTtl(s: Socket): Int = 64

    override fun mss(s: Socket, mss: Int): Boolean =
        withFd(s) { Os.setsockoptInt(it, OsConstants.IPPROTO_TCP, TCP_MAXSEG, mss); true } ?: false
}
