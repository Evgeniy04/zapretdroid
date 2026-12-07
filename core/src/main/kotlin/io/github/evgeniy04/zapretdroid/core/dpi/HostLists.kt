package io.github.evgeniy04.zapretdroid.core.dpi

/** Helpers for zapret-style host lists. */
object HostLists {
    const val UPSTREAM_BASE = "https://raw.githubusercontent.com/Flowseal/zapret-discord-youtube/main/lists/"
    val UPSTREAM_FILES = listOf("list-general.txt", "list-google.txt", "list-exclude.txt")

    private val domainRe = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)+$")

    /** Normalizes one line: strips comments, zapret's '^' exact-match marker, scheme, path. */
    fun normalize(line: String): String? {
        var s = line.substringBefore('#').trim().lowercase()
        if (s.isEmpty()) return null
        s = s.removePrefix("^").removePrefix("*.").removePrefix(".")
        s = s.substringAfter("://").substringBefore('/').substringBefore(':')
        return if (domainRe.matches(s)) s else null
    }

    fun parse(text: String): List<String> = text.lineSequence().mapNotNull { normalize(it) }.distinct().toList()

    /** Accepts a downloaded list only if it looks sane (avoids wiping lists on a captive portal page). */
    fun looksValid(raw: String, minEntries: Int = 5): Boolean {
        if (raw.contains("<html", ignoreCase = true)) return false
        return parse(raw).size >= minEntries
    }
}
