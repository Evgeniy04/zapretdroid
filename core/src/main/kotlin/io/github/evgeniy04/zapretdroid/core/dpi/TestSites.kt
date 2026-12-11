package io.github.evgeniy04.zapretdroid.core.dpi

import java.util.concurrent.atomic.AtomicInteger

/**
 * The sites the app tests the bypass on, grouped by kind. Every kind has several host names that
 * are served by the same servers and blocked the same way, and every check takes the next name of
 * the kind instead of the same one again.
 *
 * Only names of the very domains known to be blocked are listed (the same registered domain as
 * the well-known name of the kind): a name that is not blocked would open "with" any strategy
 * and spoil a comparison. The network lab checks every name on the user's network and says which
 * ones open without a bypass.
 *
 * Why: filtering equipment is reported to punish a series of connections to one name (more than
 * three TLS connections to the same name within a minute freeze that name for minutes). A
 * self-check, a search over two dozen strategies and a diagnostics report that all knock on
 * www.youtube.com would trip exactly that and then measure their own punishment.
 */
object TestSites {
    /**
     * [page]: for a kind that checks whether a whole page loads - the path of a page of its
     * (single) name that is much larger than [Probe.PAGE_BYTES]; null for an ordinary kind.
     */
    class Kind(val id: String, val names: List<String>, val page: String? = null) {
        private val turn = AtomicInteger()
        /** The next name of this kind (round robin over the whole app). */
        fun next(): String = names[Math.floorMod(turn.getAndIncrement(), names.size)]
    }

    val YOUTUBE = Kind("youtube", listOf(
        "m.youtube.com", "music.youtube.com", "youtu.be", "studio.youtube.com", "tv.youtube.com",
    ))
    val YTIMG = Kind("ytimg", listOf(
        "i.ytimg.com", "s.ytimg.com", "yt3.ggpht.com", "i9.ytimg.com", "yt4.ggpht.com",
    ))
    val GOOGLEVIDEO = Kind("googlevideo", listOf(
        "redirector.googlevideo.com", "manifest.googlevideo.com", "youtubei.googleapis.com",
    ))
    val DISCORD = Kind("discord", listOf(
        "discordapp.com", "ptb.discord.com", "canary.discord.com", "discord.gg", "gateway.discord.gg",
    ))
    val DISCORD_CDN = Kind("discord-cdn", listOf(
        "cdn.discordapp.com", "media.discordapp.net", "images-ext-1.discordapp.net", "dl.discordapp.net",
    ))
    // Blocked in Russia but not in the zapret lists: shows how far the "any site" mode reaches.
    val INSTAGRAM = Kind("instagram", listOf("www.instagram.com", "instagram.com", "i.instagram.com", "graph.instagram.com"))
    val X = Kind("x", listOf("x.com", "twitter.com", "api.x.com", "abs.twimg.com"))
    val RUTRACKER = Kind("rutracker", listOf("rutracker.org"))

    // Does a whole page load, not only the first bytes of an answer? One name each: there is no
    // other page of the kind known to be large. So these are asked for rarely and never twice
    // within seconds: by the self-check once in a few hours, by the search for a strategy only
    // for the strategy it is about to choose. Their names are kept out of the ordinary kinds,
    // so that no other check knocks on them.
    val YOUTUBE_PAGE = Kind("youtube-page", listOf("www.youtube.com"), "/")
    val DISCORD_PAGE = Kind("discord-page", listOf("discord.com"), "/")
    /** Not part of [ALL]: they are a different question, asked separately. */
    val PAGES = listOf(YOUTUBE_PAGE, DISCORD_PAGE)

    /** The ordinary kind whose names stand for the same site as page kind [page]. */
    fun parentOf(page: Kind): Kind = if (page === YOUTUBE_PAGE) YOUTUBE else DISCORD

    /** Everything, in the order of the report. */
    val ALL = listOf(YOUTUBE, YTIMG, GOOGLEVIDEO, DISCORD, DISCORD_CDN, INSTAGRAM, X, RUTRACKER)
    /** Kinds that are not in the bundled lists: the "listed sites only" scope does not touch them. */
    val UNLISTED = listOf(INSTAGRAM, X, RUTRACKER)
    /** The three kinds a quick check looks at. */
    val QUICK = listOf(YOUTUBE, DISCORD, YTIMG)

    /** One name per kind, the next one of each. */
    fun pick(kinds: List<Kind>): List<Pair<Kind, String>> = kinds.map { it to it.next() }

    fun targets(picks: List<Pair<Kind, String>>): List<Probe.Target> = picks.map { Probe.Target(it.second, it.first.page) }

    fun kindOf(host: String): Kind? = (ALL + PAGES).firstOrNull { host in it.names }
}
