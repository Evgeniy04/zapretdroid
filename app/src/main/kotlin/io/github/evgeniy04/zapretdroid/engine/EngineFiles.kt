package io.github.evgeniy04.zapretdroid.engine

import android.content.Context
import io.github.evgeniy04.zapretdroid.Components
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.dpi.ByedpiConfig
import io.github.evgeniy04.zapretdroid.core.dpi.HostLists
import io.github.evgeniy04.zapretdroid.core.dpi.Strategies
import io.github.evgeniy04.zapretdroid.core.dpi.Strategy
import io.github.evgeniy04.zapretdroid.core.tg.TelegramNet
import java.io.File

/** Files handed to byedpi (all inside the app's private storage). */
class EngineFiles(private val ctx: Context) {
    val dir = File(ctx.filesDir, "engine").apply { mkdirs() }
    val listsDir = File(ctx.filesDir, "lists").apply { mkdirs() }
    val hosts = File(dir, "hosts.txt")
    val exclude = File(dir, "exclude.txt")
    val tgIpset = File(dir, "tg.txt")
    val quic = File(dir, "quic_initial_www_google_com.bin")
    val stun = File(dir, "stun.bin")

    /** Text of an upstream list: downloaded copy if present, otherwise the bundled asset. */
    fun listText(name: String): String {
        val f = File(listsDir, name)
        if (f.isFile && f.length() > 0) return runCatching { f.readText() }.getOrDefault("")
        return runCatching { ctx.assets.open("lists/$name").bufferedReader().use { it.readText() } }.getOrDefault("")
    }

    fun prepare(prefs: Prefs) {
        // temporary files a killed process left behind
        val old = System.currentTimeMillis() - 600_000
        dir.listFiles()?.forEach { if (it.name.endsWith(".tmp") && it.lastModified() < old) it.delete() }
        // The upstream lists, split into the groups the user switches separately: Discord
        // (wherever its domains stand), YouTube (the rest of the Google list), everything else.
        val general = HostLists.parse(listText("list-general.txt"))
        val google = HostLists.parse(listText("list-google.txt"))
        val discord = (general + google).filter { Components.isDiscord(it) }
        val youtube = google.filter { !Components.isDiscord(it) }
        val other = general.filter { !Components.isDiscord(it) }
        val own = HostLists.parse(prefs.userHosts)
        val desync = LinkedHashSet<String>()
        if (prefs.sitesDiscord) desync += discord
        if (prefs.sitesYoutube) desync += youtube
        if (prefs.sitesOther) { desync += other; desync += own }
        val excl = LinkedHashSet<String>()
        excl += HostLists.parse(listText("list-exclude.txt"))
        excl += HostLists.parse(prefs.userExclude)
        if (prefs.sitesOther) excl.removeAll(own.toSet())
        // A group that is switched off is not merely left out: with "any blocked site" the engine
        // would notice the blocking and take the site up on its own. It is named as an exception.
        if (!prefs.sitesDiscord) excl += discord
        if (!prefs.sitesYoutube) excl += youtube
        write(hosts, desync.joinToString("\n", postfix = "\n"))
        write(exclude, excl.joinToString("\n", postfix = "\n"))
        write(tgIpset, TelegramNet.RANGES.joinToString("\n", postfix = "\n"))
        copyAsset("bin/quic_initial_www_google_com.bin", quic)
        copyAsset("bin/stun.bin", stun)
    }

    private fun write(f: File, text: String) = write(f, text.toByteArray())

    /**
     * Replaces [f] in one step, so a byedpi that is just starting never reads half a file. The
     * temporary file has a name of its own every time: the engine and the strategy tester may
     * prepare the files at the same moment.
     */
    private fun write(f: File, data: ByteArray) {
        if (f.isFile && runCatching { f.readBytes() }.getOrNull()?.contentEquals(data) == true) return
        val tmp = File(f.parentFile, "${f.name}.${tmpNo.incrementAndGet()}.tmp")
        try {
            tmp.writeBytes(data)
            if (!tmp.renameTo(f)) f.writeBytes(data)
        } finally { tmp.delete() }
    }

    /** Always compared with the bundled copy, so an app update that changes a file takes effect. */
    private fun copyAsset(name: String, to: File) {
        runCatching { write(to, ctx.assets.open(name).use { it.readBytes() }) }
    }

    fun hasExclude() = exclude.isFile && exclude.length() > 1

    companion object {
        private val tmpNo = java.util.concurrent.atomic.AtomicInteger()

        /**
         * Kind of the network in use ("wifi", "cell" ...). Providers filter differently, so the
         * strategies found by the tester are remembered per kind of network.
         */
        @Volatile var netKey: String = "other"

        /** TCP strategy chain for the current settings and network. */
        fun chain(prefs: Prefs): List<Strategy> {
            val mode = prefs.strategyMode
            if (mode != "auto" && mode != "custom") {
                Strategies.byId(mode)?.let { return listOf(it) }
            }
            val tested = prefs.testedChainFor(netKey).mapNotNull { Strategies.byId(it) }
            return tested.ifEmpty { Strategies.defaultChain.mapNotNull { Strategies.byId(it) } }
        }

        /** User-entered strategy, reduced to desync options (see [ByedpiConfig.sanitizeCustomArgs]). */
        fun customArgs(prefs: Prefs): List<String>? {
            if (prefs.strategyMode != "custom") return null
            val s = ByedpiConfig.sanitizeCustomArgs(ByedpiConfig.splitArgs(prefs.customArgs))
            if (s.rejected.isNotEmpty()) {
                io.github.evgeniy04.zapretdroid.AppLog.w("engine", "свои аргументы: пропущены недопустимые параметры (${s.rejected.size})")
            }
            return s.kept.takeIf { it.isNotEmpty() }
        }

        /** Plain DNS servers from the settings (address literals only). */
        fun plainDns(prefs: Prefs): List<String> =
            prefs.dnsServers.split(',', ' ', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }

        fun describe(prefs: Prefs): String = when (prefs.strategyMode) {
            "custom" -> "свои аргументы"
            "auto" -> "авто: " + chain(prefs).joinToString(" → ") { it.title }
            else -> chain(prefs).firstOrNull()?.title ?: prefs.strategyMode
        }
    }
}
