package io.github.evgeniy04.zapretdroid.engine

import android.content.Context
import io.github.evgeniy04.zapretdroid.AppLog
import io.github.evgeniy04.zapretdroid.Prefs
import io.github.evgeniy04.zapretdroid.core.dpi.HostLists
import io.github.evgeniy04.zapretdroid.core.tg.CfProxy
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import javax.net.ssl.HttpsURLConnection

/**
 * Downloads fresh lists from the upstream projects' own GitHub repositories
 * (the same sources zapret-discord-youtube / tg-ws-proxy update from). No other servers.
 */
object ListUpdater {
    private const val MAX_BYTES = 2_000_000
    const val INTERVAL_MS = 7L * 24 * 3600 * 1000

    fun isDue(prefs: Prefs) = prefs.autoUpdateLists && System.currentTimeMillis() - prefs.lastListUpdate > INTERVAL_MS

    /** Blocking. Returns true if host lists changed (byedpi needs a reload). */
    @Synchronized
    fun update(ctx: Context): Boolean {
        val prefs = Prefs(ctx)
        val files = EngineFiles(ctx)
        var changed = false
        var okCount = 0
        for (name in HostLists.UPSTREAM_FILES) {
            val text = fetch(HostLists.UPSTREAM_BASE + name) ?: continue
            if (!HostLists.looksValid(text, if (name == "list-google.txt") 3 else 5)) continue
            okCount++
            val f = File(files.listsDir, name)
            // Compared with what is in use now (the bundled copy if nothing was downloaded yet),
            // and by content: different line endings are not a change worth restarting the engine.
            val old = files.listText(name)
            if (old != text) {
                val tmp = File(files.listsDir, "$name.tmp")
                tmp.writeText(text)
                tmp.renameTo(f)
                if (HostLists.parse(old).toSet() != HostLists.parse(text).toSet()) changed = true
            }
        }
        fetch(CfProxy.DOMAINS_URL)?.let { CfProxy.parseDownloaded(it) }?.let {
            prefs.cfDomains = it
            CfProxy.setDomains(it)
            okCount++
        }
        if (okCount > 0) prefs.lastListUpdate = System.currentTimeMillis()
        AppLog.i("lists", if (okCount > 0) "списки обновлены${if (changed) " (есть изменения)" else ""}" else "не удалось обновить списки")
        return changed
    }

    private fun fetch(url: String): String? {
        var c: HttpsURLConnection? = null
        return try {
            c = URL(url).openConnection() as HttpsURLConnection
            c.connectTimeout = 15_000
            c.readTimeout = 15_000
            c.instanceFollowRedirects = false
            c.useCaches = false
            c.setRequestProperty("User-Agent", "Mozilla/5.0")
            if (c.responseCode != HttpURLConnection.HTTP_OK) return null
            val out = java.io.ByteArrayOutputStream()
            c.inputStream.use { i ->
                val buf = ByteArray(16 * 1024)
                while (true) {
                    val n = i.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) return null
                }
            }
            String(out.toByteArray(), Charsets.UTF_8)
        } catch (e: Exception) {
            null
        } finally {
            c?.disconnect()
        }
    }
}
