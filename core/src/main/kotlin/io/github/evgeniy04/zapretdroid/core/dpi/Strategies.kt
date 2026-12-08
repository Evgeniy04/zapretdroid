package io.github.evgeniy04.zapretdroid.core.dpi

/**
 * TCP desync strategies for byedpi.
 *
 * zapret-discord-youtube 2.0.0 strategies (general*.bat) rely on raw packet injection
 * via WinDivert (seqovl, fakes with bad seq/ack/timestamps). Without root Android
 * cannot inject raw packets, so each profile is mapped to its closest socket-level
 * equivalent that byedpi can perform (splits, disorder via TTL, OOB, TLS record
 * splitting, low-TTL fakes). The in-app tester picks the one that works on the
 * current network, the same way service.bat "Run Tests" does on Windows.
 */
data class Strategy(
    val id: String,
    val title: String,
    /** Which zapret profile it approximates (for the UI). */
    val basedOn: String,
    val args: List<String>,
)

object Strategies {
    val all: List<Strategy> = listOf(
        Strategy(
            "disorder_sni", "Disorder по SNI", "FAKE TLS AUTO / ALT14 (multidisorder pos=1,midsld)",
            listOf("--disorder", "1", "--disorder", "0+sm"),
        ),
        Strategy(
            "split_tlsrec", "Split + TLS-запись", "general / ALT6 (multisplit pos=1 + seqovl)",
            listOf("--split", "1", "--tlsrec", "1+s"),
        ),
        Strategy(
            "fake_ttl", "Fake с низким TTL", "SIMPLE FAKE (fake tls_google)",
            listOf("--fake", "-1", "--ttl", "5", "--fake-tls-mod", "rand", "--fake-sni", "www.google.com"),
        ),
        Strategy(
            "hostfakesplit", "Fake + split по хосту", "ALT3 / ALT9 (hostfakesplit)",
            listOf("--split", "1", "--fake", "1+s", "--ttl", "6", "--fake-sni", "ya.ru", "--md5sig"),
        ),
        Strategy(
            "oob_disorder", "OOB + disorder", "ALT5 (multidisorder + syndata)",
            listOf("--oob", "1", "--disorder", "1", "--tlsrec", "1+s"),
        ),
        Strategy(
            "multi_disorder", "Множественный disorder", "ALT9 (multidisorder pos=1,sld+2,midsld+2,endhost-3)",
            listOf(
                "--disorder", "1", "--split", "0+s", "--disorder", "3+s", "--split", "6+s",
                "--disorder", "9+s", "--split", "12+s", "--disorder", "15+s", "--split", "20+s",
                "--tlsrec", "1+s",
            ),
        ),
        Strategy(
            "disoob", "Disorder OOB", "ALT11 (multisplit pos=sld,sld+3,endhost-1)",
            listOf("--disoob", "1", "--disorder", "3+s"),
        ),
        Strategy(
            "tlsrec_sni", "Только TLS-запись в SNI", "ALT7 (multisplit по SNI)",
            listOf("--tlsrec", "3+s"),
        ),
        // --- Strategies reported as working on Russian mobile operators in 2026 by users of
        // ByeDPI-based apps (see docs/RESEARCH.md for where each one comes from). ---
        Strategy(
            "oob_tlsrec_end", "OOB + TLS-запись в конце SNI", "ByeByeDPI по умолчанию",
            listOf("--oob", "1", "--tlsrec", "-5+se"),
        ),
        Strategy(
            "fake_sni_disorder", "Disorder + fake с чужим SNI", "Yota / МегаФон / Т2 / Билайн, 2026",
            listOf("--disorder", "1", "--fake-sni", "google.com", "--fake-tls-mod", "rand", "--fake", "-1"),
        ),
        Strategy(
            "fake_sni_ya", "Disorder + fake с SNI ya.ru", "вариант для Билайна",
            listOf("--disorder", "1", "--fake-sni", "ya.ru", "--fake-tls-mod", "rand", "--fake", "-1"),
        ),
        Strategy(
            "ladder", "Лесенка split/disorder", "Т2 / МТС / Билайн, 2026",
            listOf(
                "--disorder", "1", "--split", "1+s", "--disorder", "3+s", "--split", "6+s", "--disorder", "9+s",
                "--split", "12+s", "--disorder", "15+s", "--split", "20+s", "--disorder", "25+s",
                "--split", "30+s", "--disorder", "35+s",
            ),
        ),
        Strategy(
            "ladder_md5", "Лесенка + TLS-запись + md5sig", "Ростелеком и др., 2026",
            listOf(
                "--disorder", "1", "--disorder", "3+s", "--split", "6+s", "--disorder", "9+s", "--split", "12+s",
                "--disorder", "15+s", "--split", "20+s", "--disorder", "25+s", "--split", "30+s",
                "--disorder", "35+s", "--tlsrec", "1+s", "--md5sig",
            ),
        ),
        Strategy(
            "split0_oob", "Split 0 + OOB + disorder", "Т2, 2026",
            listOf("--split", "0", "--oob", "1", "--disorder", "1", "--tlsrec", "1+s"),
        ),
        Strategy(
            "fake_tlsrec", "Fake + TLS-запись", "Т2, 2026 (запасная)",
            listOf("--fake", "-1", "--tlsrec", "1+s"),
        ),
        Strategy(
            "disoob_tlsrec25", "Disorder OOB + TLS-запись 25", "Т2, 2026",
            listOf("--disoob", "1", "--tlsrec", "25+s"),
        ),
        Strategy(
            "disoob_split_oob", "Disorder OOB + split + OOB", "МегаФон, 2026",
            listOf("--disoob", "1+s", "--split", "25+s", "--oob", "5+s"),
        ),
        Strategy(
            "oob_splits", "OOB + два split", "Т2 / МегаФон, 2025",
            listOf("--oob", "1", "--split", "4", "--split", "6"),
        ),
        // --- One idea each, as few packets as possible. On mobile networks the equipment is
        // reported to allow a foreign address only a handful of packets before it looks closer,
        // and long ladders spend them before the handshake is over. ---
        Strategy(
            "split_sni_mid", "Разрез посреди имени", "простейший split",
            listOf("--split", "0+sm"),
        ),
        Strategy(
            "tlsrec_sni_mid", "TLS-запись посреди имени", "простейший tlsrec",
            listOf("--tlsrec", "0+sm"),
        ),
        Strategy(
            "oob_sni_mid", "Срочный байт посреди имени", "простейший oob",
            listOf("--oob", "0+sm"),
        ),
        // The filter on a mobile network sits two to four hops away, and so may the nearest
        // cache of the site: a fake that lives 5-8 hops reaches the real server and breaks the
        // connection. These die sooner.
        Strategy(
            "fake_ttl3", "Fake, живущий 3 узла", "SIMPLE FAKE для близкого фильтра",
            listOf("--fake", "-1", "--ttl", "3", "--fake-tls-mod", "rand", "--fake-sni", "www.google.com"),
        ),
        Strategy(
            "fake_md5_vk", "Fake с разрешённым именем + md5sig", "fake с именем из «белого» набора",
            listOf("--fake", "-1", "--fake-sni", "vk.com", "--fake-tls-mod", "rand", "--md5sig"),
        ),
    )

    /**
     * Order used before the tester has produced any result: the pair reported from the largest
     * number of mobile operators in 2026, cheap first.
     */
    val defaultChain = listOf("oob_tlsrec_end", "fake_sni_disorder")

    fun byId(id: String): Strategy? = all.firstOrNull { it.id == id }
}
