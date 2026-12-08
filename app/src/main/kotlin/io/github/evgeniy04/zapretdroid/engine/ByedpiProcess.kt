package io.github.evgeniy04.zapretdroid.engine

import io.github.evgeniy04.zapretdroid.safely
import android.content.Context
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Mask
import java.io.File
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.ArrayDeque

/**
 * Runs the byedpi executable (shipped as libbyedpi.so in the native library dir)
 * as a child process. Output is kept only in memory, masked, last 20 lines.
 *
 * The SOCKS port has no authentication, so what matters is that the listener on it is always
 * our own child: the port is fresh for every start and is never reused after the child exits.
 */
class ByedpiProcess(
    private val ctx: Context,
    val port: Int,
    private val argsProvider: () -> List<String>,
    private val tag: String = "byedpi",
    private val env: () -> Map<String, String> = { emptyMap() },
    /**
     * Called (on a background thread) when byedpi cannot be brought back on its port. The owner
     * must stop using the port: whatever answers there now is not our process.
     */
    private val onFatal: (() -> Unit)? = null,
) {
    @Volatile private var proc: Process? = null
    @Volatile private var stopping = false
    private val lines = ArrayDeque<String>()

    val isAlive: Boolean get() = proc?.let { runCatching { it.exitValue(); false }.getOrDefault(true) } ?: false

    fun lastLines(): List<String> = synchronized(lines) { lines.toList() }

    /** Starts and waits until the port accepts connections. */
    @Synchronized
    fun start(): Boolean {
        stopping = false
        return spawn()
    }

    private fun alive(p: Process) = runCatching { p.exitValue(); false }.getOrDefault(true)

    private fun spawn(): Boolean {
        val exe = executable(ctx)
        if (!exe.exists()) {
            AppLog.e(tag, "исполняемый файл byedpi не найден")
            return false
        }
        val cmd = listOf(exe.absolutePath) + argsProvider()
        val p = try {
            ProcessBuilder(cmd).directory(ctx.filesDir).redirectErrorStream(true)
                .also { it.environment().putAll(env()) }.start()
        } catch (e: Exception) {
            AppLog.e(tag, "не удалось запустить byedpi: ${e.javaClass.simpleName}")
            return false
        }
        proc = p
        Thread({ safely("bg") {
            try {
                // The time of every line: without it the last lines cannot be matched with the
                // events in the app's journal.
                val clock = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                p.inputStream.bufferedReader().forEachLine { l ->
                    val line = clock.format(java.util.Date()) + " " + Mask.apply(l.take(300))
                    synchronized(lines) {
                        lines.addLast(line)
                        while (lines.size > 20) lines.removeFirst()
                    }
                }
            } catch (_: Exception) {}
            val code = runCatching { p.waitFor() }.getOrDefault(-1)
            if (!stopping && proc === p) onUnexpectedExit(code)
        } }, "$tag-out").apply { isDaemon = true; start() }
        if (!waitPort(port, 4000) { alive(p) }) {
            AppLog.e(tag, "byedpi не открыл порт (код ${runCatching { p.exitValue() }.getOrNull() ?: "?"})")
            if (proc === p) { stopping = true; proc = null }
            runCatching { p.destroy() }
            return false
        }
        // "Something accepts on the port" is not enough: if another app grabbed the port first,
        // byedpi fails to bind and exits, and the listener is not ours. A byedpi that is still
        // running a moment later does hold the port (nobody else can bind it then).
        try { Thread.sleep(350) } catch (e: InterruptedException) { Thread.currentThread().interrupt() }
        if (!alive(p)) {
            AppLog.e(tag, "byedpi завершился сразу после запуска (код ${runCatching { p.exitValue() }.getOrNull() ?: "?"})")
            if (proc === p) { stopping = true; proc = null }
            return false
        }
        return true
    }

    private fun onUnexpectedExit(code: Int) {
        AppLog.w(tag, "byedpi завершился (код $code)")
        // Never started again on the same port: while byedpi is gone, another app could take the
        // port, and the tunnel would then talk to that app. The owner restarts everything on a
        // fresh port instead.
        stopping = true
        onFatal?.invoke()
    }

    @Synchronized
    fun stop() {
        stopping = true
        val p = proc ?: return
        proc = null
        runCatching { p.destroy() }
        Thread({ safely("bg") {
            try { Thread.sleep(1500) } catch (_: InterruptedException) {}
            runCatching { p.exitValue() }.onFailure { runCatching { p.destroyForcibly() } }
        } }, "$tag-kill").apply { isDaemon = true; start() }
    }

    companion object {
        fun executable(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libbyedpi.so")

        fun freePort(): Int = ServerSocket().use {
            it.reuseAddress = true
            it.bind(InetSocketAddress("127.0.0.1", 0))
            it.localPort
        }

        fun portBusy(port: Int): Boolean = runCatching {
            Socket().use { s -> s.connect(InetSocketAddress("127.0.0.1", port), 200) }
            true
        }.getOrDefault(false)

        /** Waits until something accepts on [port]; gives up early when [stillRunning] says no. */
        fun waitPort(port: Int, timeoutMs: Long, stillRunning: () -> Boolean = { true }): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                if (!stillRunning()) return false
                if (portBusy(port)) return true
                Thread.sleep(80)
            }
            return false
        }

        /** Kills byedpi processes left over by a previous (killed) app process. */
        fun killStale() {
            val me = android.os.Process.myPid()
            File("/proc").listFiles()?.forEach { d ->
                val pid = d.name.toIntOrNull() ?: return@forEach
                if (pid == me) return@forEach
                val cmd = runCatching { File(d, "cmdline").readText() }.getOrNull() ?: return@forEach
                if (cmd.contains("libbyedpi.so")) {
                    AppLog.i("byedpi", "остановлен оставшийся процесс byedpi")
                    runCatching { android.os.Process.killProcess(pid) }
                }
            }
        }
    }
}
