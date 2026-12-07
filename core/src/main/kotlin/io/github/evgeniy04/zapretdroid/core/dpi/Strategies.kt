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
    )

    /** Order used before the tester has produced any result. */
    val defaultChain = listOf("disorder_sni", "fake_ttl", "split_tlsrec")

    fun byId(id: String): Strategy? = all.firstOrNull { it.id == id }
}
