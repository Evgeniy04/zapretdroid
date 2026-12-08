package io.github.evgeniy04.zapretdroid

import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale

/**
 * In-memory event log (never written to disk). Only coarse events are recorded:
 * no host names, IP addresses or traffic content.
 */
object AppLog {
    private const val MAX = 300
    private val buf = ArrayDeque<String>()
    private val fmt = SimpleDateFormat("HH:mm:ss", Locale.US)
    @Volatile var debuggable = false

    @Synchronized
    fun add(level: Char, tag: String, msg: String) {
        val line = "${fmt.format(Date())} $level/$tag: ${Mask.apply(msg)}"
        buf.addLast(line)
        while (buf.size > MAX) buf.removeFirst()
        if (debuggable && (level == 'W' || level == 'E')) android.util.Log.println(
            if (level == 'E') android.util.Log.ERROR else android.util.Log.WARN, "ZD-$tag", line
        )
    }

    fun i(tag: String, msg: String) = add('I', tag, msg)
    fun w(tag: String, msg: String) = add('W', tag, msg)
    fun e(tag: String, msg: String) = add('E', tag, msg)

    @Synchronized
    fun dump(): String = buf.joinToString("\n")

    @Synchronized
    fun clear() = buf.clear()
}

/** Masks anything that looks like an IP address or a host name. */
object Mask {
    private val ipv4 = Regex("\\b\\d{1,3}(\\.\\d{1,3}){3}(:\\d+)?\\b")
    private val ipv6 = Regex("\\b[0-9a-fA-F]{1,4}(:[0-9a-fA-F]{0,4}){2,7}\\b")
    private val host = Regex("\\b([a-zA-Z0-9-]+\\.)+[a-zA-Z]{2,}\\b")
    private val FILE_NAMES = setOf(
        "libbyedpi.so", "hosts.txt", "exclude.txt", "tg.txt", "stun.bin",
        "list-general.txt", "list-google.txt", "list-exclude.txt",
    )

    fun apply(s: String): String =
        host.replace(ipv6.replace(ipv4.replace(s, "<ip>"), "<ip6>")) { m ->
            // keep the app's own file names; everything else that looks like a host is hidden
            if (m.value in FILE_NAMES) m.value else "<host>"
        }
}

/**
 * Runs a background task so that nothing escapes the thread: on Android an uncaught
 * exception in any thread (even an interrupted sleep in a pool worker) kills the whole app.
 */
inline fun safely(tag: String, block: () -> Unit) {
    try {
        block()
    } catch (t: Throwable) {
        if (t !is InterruptedException) AppLog.w(tag, "сбой фоновой задачи: ${t.javaClass.simpleName}")
    }
}
