package io.github.evgeniy04.zapretdroid.core

/**
 * Minimal logging facade. By design callers never pass traffic content,
 * host names or IP addresses of user connections here — only coarse events.
 */
object Log {
    @Volatile
    var sink: (level: Char, tag: String, msg: String) -> Unit = { l, t, m -> System.err.println("$l/$t: $m") }

    @Volatile
    var debug: Boolean = false

    fun d(tag: String, msg: String) { if (debug) sink('D', tag, msg) }
    fun i(tag: String, msg: String) = sink('I', tag, msg)
    fun w(tag: String, msg: String) = sink('W', tag, msg)
    fun e(tag: String, msg: String) = sink('E', tag, msg)
}
