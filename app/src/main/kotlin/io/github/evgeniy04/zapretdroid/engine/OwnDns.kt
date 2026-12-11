package io.github.evgeniy04.zapretdroid.engine

import io.github.evgeniy04.zapretdroid.core.net.DohServer
import io.github.evgeniy04.zapretdroid.core.net.Net

/**
 * Decides who resolves host names for the app's own connections (the Cloudflare fallback
 * domains for Telegram): the encrypted resolver of the running engine, else the one of the
 * local Telegram proxy, else - while encrypted DNS is switched on - nobody: a name is never
 * handed to the system resolver behind the user's back (it would go out in clear text).
 *
 * [strict] is not remembered from the past: every caller passes what the settings say now, so
 * the answer follows the settings in both directions (a thread that is still winding down after
 * a stop finds no resolver; switching encrypted DNS off gives the system resolver back).
 */
object OwnDns {
    private var engine: DohServer? = null
    private var proxy: DohServer? = null
    private var strict = false

    /** [encrypted]: without a resolver of our own, names must not be resolved at all. */
    @Synchronized fun engineStarted(d: DohServer?, encrypted: Boolean) { engine = d; strict = encrypted; apply() }

    @Synchronized fun engineStopped(encrypted: Boolean) { engine = null; strict = encrypted; apply() }

    /** [encrypted] null: the caller does not know the settings, what was said last stays. */
    @Synchronized fun proxy(d: DohServer?, encrypted: Boolean?) { proxy = d; if (encrypted != null) strict = encrypted; apply() }

    private fun apply() {
        val e = engine
        val p = proxy
        Net.resolver = when {
            e != null -> { host -> e.lookup(host).firstOrNull() }
            p != null -> { host -> p.lookup(host).firstOrNull() }
            strict -> { _ -> null }
            else -> null
        }
    }
}
