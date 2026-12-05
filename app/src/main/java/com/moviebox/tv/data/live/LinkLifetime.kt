package com.moviebox.tv.data.live

import android.content.Context
import com.moviebox.tv.App
import java.util.concurrent.ConcurrentHashMap

/**
 * How long a stream link from a server keeps working, learned from the
 * server itself.
 *
 * 2026-12-05, Chelsea v Liverpool: Peacock played 16:17:31-16:32:31 and Hub
 * Premier 1 16:33:31-16:48:34, then every playlist request answered 403.
 * The cause was ours (CapturedHeaders dropped the player page's headers 15
 * minutes after capture, mid-play), but what lost the match was the
 * handling: the proxy took the 403 for a route that hands out dead streams,
 * put the only working route aside for 20 minutes, and renewed links only
 * after 40 minutes (tuned for tokens that lived an hour).
 *
 * So a link that played for a while and is then refused counts as expired:
 * it is renewed from the same route, quietly, and its age is remembered as
 * that server's lifetime, so later links from it are renewed shortly before
 * that age. The renewed playlist continues the old one (on the cast route
 * the chunks carry no token and keep their names). Kept per server family,
 * across restarts.
 */
object LinkLifetime {
    private const val PREFS = "live_link_lifetime"

    /** A link refused younger than this was refused, not expired: it never
     *  really played. */
    const val MIN_EXPIRY_MS: Long = 5 * 60 * 1000L

    /** Renew this long before the learned lifetime is up. One renewal is a
     *  single player-page visit, and it takes 4-8 s. */
    private const val MARGIN_MS: Long = 90 * 1000L

    private val learned = ConcurrentHashMap<String, Long>()
    @Volatile private var loaded = false

    /** `4169it.7odxv0l067ka.net:8443` -> `7odxv0l067ka.net`. Every
     *  numbered server of a family hands out links with the same life. */
    fun family(host: String): String {
        val bare = host.substringBefore(':').lowercase()
        val labels = bare.split('.').filter { it.isNotEmpty() }
        return if (labels.size <= 2) bare else labels.takeLast(2).joinToString(".")
    }

    /** Age after which a link from [host] should be renewed; null when its
     *  links have never been seen to expire. */
    fun renewAfterMs(host: String): Long? {
        load()
        val life = learned[family(host)] ?: return null
        return maxOf(life - MARGIN_MS, life * 3 / 4)
    }

    /** A link from [host] that had been playing was refused at [ageMs]. */
    fun noteExpired(host: String, ageMs: Long) {
        if (ageMs < MIN_EXPIRY_MS) return
        load()
        val fam = family(host)
        // The shortest life seen wins: renewing early costs one quiet
        // lookup, renewing late drops the picture.
        val life = learned[fam]?.let { minOf(it, ageMs) } ?: ageMs
        learned[fam] = life
        runCatching {
            App.instance.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong(fam, life).apply()
        }
    }

    /** Test hook (/api/debug/linklife): set a family's lifetime, 0 forgets. */
    fun setForTest(host: String, ms: Long) {
        load()
        val fam = family(host)
        if (ms <= 0L) learned.remove(fam) else learned[fam] = ms
        runCatching {
            val e = App.instance.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            if (ms <= 0L) e.remove(fam) else e.putLong(fam, ms)
            e.apply()
        }
    }

    /** For the debug endpoint and the log. */
    fun snapshot(): Map<String, Long> {
        load()
        return learned.toMap()
    }

    private fun load() {
        if (loaded) return
        loaded = true
        runCatching {
            App.instance.getSharedPreferences(PREFS, Context.MODE_PRIVATE).all
                .forEach { (k, v) -> (v as? Long)?.let { learned[k] = it } }
        }
    }
}
