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
 */
class ByedpiProcess(
    private val ctx: Context,
    val port: Int,
    private val argsProvider: () -> List<String>,
    private val autoRestart: Boolean = true,
    private val tag: String = "byedpi",
    private val env: () -> Map<String, String> = { emptyMap() },
) {
    @Volatile private var proc: Process? = null
    @Volatile private var stopping = false
    private val lines = ArrayDeque<String>()
    private var crashes = 0
    private var firstCrashAt = 0L

    val isAlive: Boolean get() = proc?.let { runCatching { it.exitValue(); false }.getOrDefault(true) } ?: false

    fun lastLines(): List<String> = synchronized(lines) { lines.toList() }

    /** Starts and waits until the port accepts connections. */
    fun start(): Boolean {
        stopping = false
        return spawn()
    }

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
                p.inputStream.bufferedReader().forEachLine { l ->
                    synchronized(lines) {
                        lines.addLast(Mask.apply(l.take(300)))
                        while (lines.size > 20) lines.removeFirst()
                    }
                }
            } catch (_: Exception) {}
            val code = runCatching { p.waitFor() }.getOrDefault(-1)
            if (!stopping && proc === p) onUnexpectedExit(code)
        } }, "$tag-out").apply { isDaemon = true; start() }
        if (!waitPort(port, 4000)) {
            AppLog.e(tag, "byedpi не открыл порт (код ${runCatching { p.exitValue() }.getOrNull() ?: "?"})")
            return false
        }
        return true
    }

    private fun onUnexpectedExit(code: Int) {
        AppLog.w(tag, "byedpi завершился (код $code)")
        if (!autoRestart) return
        val now = System.currentTimeMillis()
        if (now - firstCrashAt > 120_000) { firstCrashAt = now; crashes = 0 }
        crashes++
        val delay = minOf(1000L shl minOf(crashes - 1, 6), 60_000L)
        Thread({ safely("bg") {
            try { Thread.sleep(delay) } catch (_: InterruptedException) { return@Thread }
            if (!stopping) {
                AppLog.i(tag, "перезапуск byedpi (попытка $crashes)")
                spawn()
            }
        } }, "$tag-restart").apply { isDaemon = true; start() }
    }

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

    /** Restarts with fresh arguments on the same port. */
    fun restart(): Boolean {
        stop()
        val deadline = System.currentTimeMillis() + 3000
        while (System.currentTimeMillis() < deadline && portBusy(port)) Thread.sleep(100)
        return start()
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

        fun waitPort(port: Int, timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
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
