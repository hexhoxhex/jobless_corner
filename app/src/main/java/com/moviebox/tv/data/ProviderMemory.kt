package com.moviebox.tv.data

import android.content.Context

/**
 * Remembers which provider actually served a given title.
 *
 * The failover chain tries sources in order, which is right the first time but
 * wasteful forever after: Malcolm in the Middle misses on MovieBox AND VidNest
 * (~5 s each) before VixSrc answers, so EVERY episode change paid ~6 s of dead
 * lookups — visible as the player sitting on a black screen "changing streams"
 * between episodes.
 *
 * Keyed by the title's own subjectId (not per-episode), so episode 2 of a
 * series benefits from what episode 1 learned.
 *
 * Purely an optimisation: a remembered provider is only moved to the FRONT of
 * the chain, never made exclusive. If it stops working the rest of the chain
 * still runs, and the next success overwrites the memory.
 */
object ProviderMemory {

    // "_v2" since v0.1.292: 7Movies became the first source, and every
    // title already watched remembered its old one (MovieBox, mostly), so
    // the new order would only ever have applied to titles never played.
    // Starting fresh lets each title learn again.
    private const val PREFS = "provider_memory_v2"
    private const val MAX = 300

    /** Provider label that last served [subjectId], or null. */
    fun preferredFor(ctx: Context, subjectId: String): String? =
        runCatching {
            prefs(ctx).getString(key(subjectId), null)?.takeIf { it.isNotBlank() }
        }.getOrNull()

    /** Record that [provider] served [subjectId]. */
    fun remember(ctx: Context, subjectId: String, provider: String) {
        if (subjectId.isBlank() || provider.isBlank()) return
        runCatching {
            val p = prefs(ctx)
            // Cheap bound: this is a hint store, not a database. Clearing it
            // wholesale just means the next play re-learns in one round.
            if (p.all.size >= MAX) p.edit().clear().apply()
            p.edit().putString(key(subjectId), provider).apply()
        }
    }

    /** Forget a title's provider — used when the remembered one fails, so a
     *  source that dies doesn't keep getting first refusal forever. */
    fun forget(ctx: Context, subjectId: String) {
        runCatching { prefs(ctx).edit().remove(key(subjectId)).apply() }
    }

    /** Strip provider prefixes so every id for the same title shares one slot
     *  (`vn:tv:2004`, `vix:tv:2004` and the catalogue id all key together
     *  only insofar as the caller passes a stable id — we normalise the
     *  prefix so a remembered pick survives the chain rewriting the id). */
    private fun key(subjectId: String): String =
        subjectId.substringAfterLast(':').ifBlank { subjectId }

    private fun prefs(ctx: Context) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}

/**
 * Sources whose stream broke on a title lately, so the title's next episodes
 * ask them last instead of breaking again a few minutes in. "Prisoner"
 * (2026-10-17): each episode started on 7Movies, broke one to three minutes
 * in (a 502 from its server) and moved to VixSrc, which then played it
 * through — the same interruption every episode, all evening.
 *
 * Only reordered, never excluded: a title no other source has still plays
 * from it. Kept for [FOR_MS] in memory; a restart starts fresh.
 */
object SourceTrouble {
    private const val FOR_MS = 3 * 60 * 60 * 1000L
    private val until = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private fun key(subjectId: String, provider: String) =
        subjectId.substringAfterLast(':').ifBlank { subjectId } + "|" + provider

    /** [provider]'s stream for [subjectId] failed. */
    fun note(subjectId: String, provider: String) {
        if (subjectId.isBlank() || provider.isBlank()) return
        until[key(subjectId, provider)] = android.os.SystemClock.elapsedRealtime() + FOR_MS
    }

    fun troubled(subjectId: String, provider: String): Boolean =
        (until[key(subjectId, provider)] ?: 0L) > android.os.SystemClock.elapsedRealtime()
}

/**
 * Sources that ran out of time lately, on any title.
 *
 * When a source's own servers are down it can take minutes to say so:
 * VidNest's seven upstreams all answered Cloudflare 522 after long waits
 * (2026-12-17), held the search for ~112 s, and the search gave up before
 * VixSrc was asked ("No source has this title"). Such a source goes after
 * the others for [FOR_MS]; it is still asked, last, so it can come back.
 */
object SlowSources {
    private const val FOR_MS = 20 * 60 * 1000L
    private val until = java.util.concurrent.ConcurrentHashMap<String, Long>()

    fun note(provider: String) {
        if (provider.isBlank()) return
        until[provider] = android.os.SystemClock.elapsedRealtime() + FOR_MS
        android.util.Log.i("Failover", "$provider ran out of time — asked last for the next 20 min")
    }

    fun slow(provider: String): Boolean =
        (until[provider] ?: 0L) > android.os.SystemClock.elapsedRealtime()
}
