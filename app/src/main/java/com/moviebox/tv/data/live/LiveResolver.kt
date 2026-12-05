package com.moviebox.tv.data.live

import android.content.Context
import android.util.Base64
import com.moviebox.tv.App
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * Device-side stream URL resolver. Calls donis directly at playback time so
 * the signed-URL token is bound to *this device's* WAN egress IP — fixes the
 * IP-binding 403 the static catalog hits when the scraper and the playback
 * device sit on different IPs. See `LIVE_TV_NOTES.md` and the IP-binding
 * confirmation thread in `LIVE_TV_BUG_REPORT.md` §0.
 *
 * Notes from the data agent (do not change without consulting):
 *  - `daddy.php` is the canonical endpoint; `daddy2..daddy5.php` are CDN
 *    alternates that sometimes route to dead pontos siblings. We rotate
 *    through them on 500-class responses.
 *  - The `Referer` header is mandatory — without it Cloudflare in front
 *    of donis serves a 403 instead of the player HTML. Must be
 *    `https://dlhd.pk/stream/stream-{id}.php` (channel-specific, not a
 *    generic root).
 *  - The base64 blob is the first `window.atob('...')` in the page. Other
 *    `atob()` calls (ad-related) come later; always take the first.
 *  - ExoPlayer's default UA gets 403'd; use a real Chrome UA. The resolver
 *    therefore needs its own OkHttp client, separate from ExoPlayer's
 *    DataSource.
 *  - Use only the `stream` wrapper path for the direct resolver. `cast`,
 *    `watch`, `plus`, `casting`, `player` (the other entries in
 *    `Channel.players`) all route to anti-bot inner backends; those are
 *    reserved for the WebView fallback.
 */
class LiveResolver(
    private val client: OkHttpClient = defaultClient(),
) {

    /** Per-channel × per-CDN 4xx counter. When a specific CDN keeps
     *  handing back tokens that die on the very-next-hop request
     *  (typical for xameleon.phantemlis.top on some East African ISPs +
     *  some channels — the master m3u8 is 200 but the inner playlist is
     *  403), we bias future [resolveStream] calls for THAT channel to
     *  reject probes returning that CDN. Self-healing: after
     *  [FAILURE_TTL_MS] with no fresh failures, the count is cleared and
     *  the channel goes back to racing all CDNs equally. */
    private val cdnFailures =
        java.util.concurrent.ConcurrentHashMap<String, ChannelHealth>()

    /** Which wrapper path ("stream", "watch", ...) produced each channel's
     *  current stream; absent when a daddy endpoint won. */
    private val lastRoute = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** channelId -> (path -> skip-until ms). See [reportDeadRoute]. */
    private val deadRoutes =
        java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<String, Long>>()

    /**
     * The stream this channel's last route handed out does not exist on its
     * CDN (master 404/410: "unknown channel"). Skip that route for this
     * channel for a while.
     *
     * Reported 2026-10-07 on AHC (206), while dlive.sx itself played it:
     * /stream resolved in 1.5-2.7 s to edge.cowedd4855ws.sbs, whose master
     * answered `404 unknown channel`. Every recovery re-resolved, the leading
     * route won again with the same dead URL, and after 8 rounds the proxy
     * declared the source down — the other five player pages were never
     * asked. The CDN-avoid list could not help: this route only ever names
     * that one CDN.
     */
    fun reportDeadRoute(channelId: String) {
        val path = lastRoute[channelId] ?: return
        deadRoutes.getOrPut(channelId) { java.util.concurrent.ConcurrentHashMap() }[path] =
            System.currentTimeMillis() + DEAD_ROUTE_TTL_MS
        android.util.Log.w(
            "LiveDiag",
            "RESOLVER ch=$channelId route $path handed out a stream its CDN " +
                "does not know — skipping it for ${DEAD_ROUTE_TTL_MS / 60_000} min",
        )
    }

    /**
     * The stream from this channel's last route played (its master parsed),
     * so that route may lead for every channel.
     *
     * This used to happen as soon as a page yielded ANY URL. A route that
     * hands out a dead server still "resolves", so one bad channel could make
     * it the first route tried for all of them (seen 2026-10-07: AHC walked
     * to /hub, which named the dead phantemlis family, and /hub became the
     * leader).
     */
    fun reportRouteWorked(channelId: String) {
        // A backup that rescued one channel says nothing about where every
        // channel should start (the first test made /plus, a slow server,
        // the route tried first for all of them).
        if (channelId in onBackup) return
        lastRoute[channelId]?.let { noteWinningPath(it) }
    }

    /** Channels currently playing from a backup route (see [fromBackup]). */
    private val onBackup: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    // ---- Backup routes ----------------------------------------------------
    //
    // A channel's wrapper routes do not all lead to the same video server.
    // Surveyed 2026-10-15 (TNT Sports 1/2/3): /stream, /watch and /hub all
    // name edge.cowedd4855ws.sbs, /player names ds169.bluetier.top, /plus
    // sometimes a third. When edge.cowedd4855ws.sbs stopped accepting the
    // TV's connections for a minute (12:15, TNT Sports 3) the proxy retried
    // it nine times and the picture froze ~70 s, with a working server one
    // route away. So, while a channel plays, its backups are looked up
    // quietly, and when its server stops answering, playback moves to one.

    /** A route that leads to a different server than the one playing, and
     *  whose playlist answered when it was checked. */
    data class Backup(
        val path: String,
        val host: String,
        val foundAtMs: Long,
        /** Download speed over what the stream needs, when it was found. */
        val headroom: Double,
    )

    private val backups =
        java.util.concurrent.ConcurrentHashMap<String, List<Backup>>()
    private val backupsAskedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private val surveying: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** "channelId|host" -> until when that server is treated as gone for
     *  that channel. */
    private val unreachable = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** True when [channelId] has backups found within [BACKUP_TTL_MS]. */
    fun hasBackups(channelId: String): Boolean {
        val asked = backupsAskedAt[channelId] ?: return false
        return System.currentTimeMillis() - asked < BACKUP_TTL_MS &&
            backups[channelId].orEmpty().isNotEmpty()
    }

    /** Whether backups for [channelId] should be looked up (again) now. */
    fun wantsBackupSurvey(channelId: String): Boolean {
        val asked = backupsAskedAt[channelId] ?: return channelId !in surveying
        return channelId !in surveying &&
            System.currentTimeMillis() - asked >= BACKUP_TTL_MS
    }

    /** The server playing [channelId] has stopped accepting connections. */
    fun reportUnreachable(channelId: String, host: String) {
        if (host.isBlank()) return
        unreachable["$channelId|$host"] = System.currentTimeMillis() + UNREACHABLE_AVOID_MS
        android.util.Log.w(
            "LiveDiag",
            "RESOLVER ch=$channelId $host stopped answering — avoiding it for " +
                "${UNREACHABLE_AVOID_MS / 60_000} min while a backup serves",
        )
    }

    /** The internet itself was down from [sinceMs]: servers marked as gone
     *  since then only looked gone because nothing could be reached. */
    fun forgetOutage(sinceMs: Long) {
        val cutoff = sinceMs - 30_000L
        val dropped = unreachable.entries
            .filter { it.value - UNREACHABLE_AVOID_MS >= cutoff }
            .map { it.key }
        dropped.forEach { unreachable.remove(it) }
        if (dropped.isNotEmpty()) {
            android.util.Log.i(
                "LiveDiag",
                "RESOLVER forgot ${dropped.size} server(s) marked gone during the outage",
            )
        }
    }

    fun isUnreachable(channelId: String, host: String): Boolean {
        val until = unreachable["$channelId|$host"] ?: return false
        if (until > System.currentTimeMillis()) return true
        unreachable.remove("$channelId|$host")
        return false
    }

    /**
     * Look up [channelId]'s other routes while it plays from [currentHost]:
     * ONE AT A TIME with a pause, wrapper pages only (no WebView — this runs
     * during playback, on a TV), keeping up to [MAX_BACKUPS] that lead to a
     * different server and download fast enough to play: [measure] gives
     * download speed over what the stream needs (null: it didn't answer).
     * A route that answers but downloads too slowly is no rescue (seen on
     * the first test: a backup that played, then bled its buffer dry).
     */
    suspend fun findBackups(
        channelId: String,
        currentHost: String,
        measure: (String) -> Double?,
    ) = withContext(Dispatchers.IO) {
        if (!surveying.add(channelId)) return@withContext
        try {
            backupsAskedAt[channelId] = System.currentTimeMillis()
            val found = mutableListOf<Backup>()
            val current = lastRoute[channelId]
            val dead = deadRoutesFor(channelId)
            for (path in pathOrder()) {
                if (path == current || path in dead) continue
                if (path == "hub" && LiveEventFeeds.isEvent(channelId)) continue
                kotlinx.coroutines.delay(BACKUP_PAUSE_MS)
                val url = runCatching {
                    tryPlayerPath(channelId, path, allowJs = false)
                }.getOrNull() ?: continue
                val host = hostFromUrl(url) ?: continue
                if (host == currentHost || found.any { it.host == host }) continue
                val headroom = runCatching { measure(url) }.getOrNull() ?: continue
                if (headroom < MIN_BACKUP_HEADROOM) {
                    android.util.Log.i(
                        "LiveDiag",
                        "RESOLVER ch=$channelId /$path -> $host not kept as a backup: " +
                            "downloads at ${"%.1f".format(headroom)}x what it needs " +
                            "(0 = couldn't tell)",
                    )
                    continue
                }
                found += Backup(path, host, System.currentTimeMillis(), headroom)
                if (found.size >= MAX_BACKUPS) break
            }
            found.sortByDescending { it.headroom }
            backups[channelId] = found
            android.util.Log.i(
                "LiveDiag",
                "RESOLVER ch=$channelId backups: " +
                    (if (found.isEmpty()) "none — every route leads to $currentHost or is down"
                    else found.joinToString {
                        "/${it.path} -> ${it.host} (${"%.1f".format(it.headroom)}x)"
                    }),
            )
        } finally {
            surveying.remove(channelId)
        }
    }

    /** A fresh stream from one of [channelId]'s backups whose server is not
     *  [unreachable], or null. Re-asks the backup's route for a fresh
     *  signed URL; a couple of seconds. */
    private suspend fun fromBackup(channelId: String): String? {
        for (b in backups[channelId].orEmpty()) {
            if (isUnreachable(channelId, b.host)) continue
            val url = runCatching {
                tryPlayerPath(channelId, b.path, allowJs = false)
            }.getOrNull() ?: continue
            val host = hostFromUrl(url) ?: continue
            if (isUnreachable(channelId, host)) continue
            lastRoute[channelId] = b.path
            onBackup += channelId
            android.util.Log.w(
                "LiveDiag",
                "RESOLVER ch=$channelId won=dlhd:${b.path} (backup) cdn=$host",
            )
            return url
        }
        return null
    }

    private fun deadRoutesFor(channelId: String): Set<String> {
        val m = deadRoutes[channelId] ?: return emptySet()
        val now = System.currentTimeMillis()
        m.entries.removeIf { it.value <= now }
        return m.keys.toSet()
    }

    /** Channels for which the systemic-dead avoid recently filtered out
     *  EVERY candidate and no alternate CDN resolved — i.e. the channel is
     *  reachable ONLY via the dead family (Sky Cinema Premiere UK is one:
     *  xameleon-only upstream). For these, [avoidCdnsFor] stops applying the
     *  global systemic-dead avoid, because doing so just burns a guaranteed-
     *  to-fail first pass (~3-5 s) before the dead-end escape falls back to
     *  the dead family anyway. During a 403 churn on such a channel that
     *  wasted pass repeats on every rotation and stretches the buffering the
     *  user sees; skipping it lets each re-resolve go straight to racing
     *  everything. Keyed channelId → expiry ms; re-learned after the TTL in
     *  case an alternate appears upstream. */
    private val alternatelessUntil =
        java.util.concurrent.ConcurrentHashMap<String, Long>()

    init {
        // Seed the systemic-dead cooldown from persisted evidence so the
        // FIRST channel played after an app restart also skips the dead
        // family. Without this, cold start re-pays the discovery cost: the
        // proxy tries the dead CDN, streams 503s at ExoPlayer for ~7-10 s
        // while it rotates to a working CDN, and that startup 503 storm can
        // exhaust the player's retry budget (→ WebView bounce / stuck
        // "loading") before the good stream is ready. If the family has
        // genuinely healed (no failures for [SYSTEMIC_DEAD_MEMORY_MS]) the
        // seed lapses and it gets raced normally again.
        runCatching {
            val prefs = App.instance
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val lastDead = prefs.getLong(KEY_PHANTEMLIS_DEAD, 0L)
            val now = System.currentTimeMillis()
            val seeded = lastDead > 0 &&
                now - lastDead < SYSTEMIC_DEAD_MEMORY_MS &&
                now >= systemicDeadUntilMs
            if (seeded) {
                systemicDeadUntilMs = now + SYSTEMIC_DEAD_COOLDOWN_MS
            }
            android.util.Log.w(
                "LiveDiag",
                "RESOLVER init seed: lastDead=$lastDead ageMs=" +
                    "${if (lastDead > 0) now - lastDead else -1} seeded=$seeded",
            )
        }.onFailure {
            android.util.Log.w("LiveDiag", "RESOLVER init seed FAILED: ${it.message}")
        }

        // Seed the alternateless set too.
        //
        // Without this, cold start re-pays a pass that CANNOT succeed. The
        // systemic-dead cooldown above IS restored, so we again avoid
        // phantemlis — but we have forgotten which channels live only there,
        // so those burn a guaranteed-to-fail first pass before the dead-end
        // escape falls back to phantemlis anyway. Measured on Nicktoons
        // (xameleon-only) from a force-stopped app: avoid pass fails at 3 s,
        // then three re-resolves (6.3 s + 4.2 s + 3.4 s) and 24.9 s to first
        // frame — against 8.5 s once the map is warm.
        //
        // Which CDN family carries a channel is a property of the upstream
        // catalog, not of this session, so it is worth remembering across
        // restarts. Re-learned after [ALTERNATELESS_MEMORY_MS] in case an
        // alternate appears.
        runCatching {
            val prefs = App.instance
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val raw = prefs.getString(KEY_ALTERNATELESS, "").orEmpty()
            val now = System.currentTimeMillis()
            var seeded = 0
            raw.split(',').forEach { entry ->
                val parts = entry.split(':')
                if (parts.size != 2) return@forEach
                val ch = parts[0]
                val seenAt = parts[1].toLongOrNull() ?: return@forEach
                if (ch.isBlank()) return@forEach
                if (now - seenAt < ALTERNATELESS_MEMORY_MS) {
                    alternatelessUntil[ch] = now + ALTERNATELESS_TTL_MS
                    seeded++
                }
            }
            if (seeded > 0) {
                android.util.Log.w(
                    "LiveDiag",
                    "RESOLVER init: seeded $seeded alternateless channel(s) — " +
                        "they skip the doomed avoid pass",
                )
            }
        }.onFailure {
            android.util.Log.w(
                "LiveDiag", "RESOLVER alternateless seed FAILED: ${it.message}",
            )
        }
    }

    private fun persistSystemicDead(now: Long) {
        runCatching {
            App.instance.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putLong(KEY_PHANTEMLIS_DEAD, now).commit()
            android.util.Log.w("LiveDiag", "RESOLVER persisted systemic-dead now=$now")
        }.onFailure {
            android.util.Log.w("LiveDiag", "RESOLVER persist FAILED: ${it.message}")
        }
    }

    private data class ChannelHealth(
        val host: String,
        var count: Int,
        var lastFailAtMs: Long,
    )

    /** LiveStreamProxy calls this when it observes a 401/403/410 on an
     *  inner-playlist or segment fetch. Recording the failing CDN host
     *  lets us avoid handing the same channel the same doomed CDN on
     *  the next resolve. */
    fun reportAuthFailure(channelId: String, cdnHost: String) {
        val now = System.currentTimeMillis()
        cdnFailures.compute("$channelId|$cdnHost") { _, prev ->
            val stale = prev != null && now - prev.lastFailAtMs > FAILURE_TTL_MS
            if (prev == null || stale) ChannelHealth(cdnHost, 1, now)
            else prev.also { it.count += 1; it.lastFailAtMs = now }
        }
        // A 403 from the systemically-dead family arms a short GLOBAL
        // cooldown so every other channel skips it on the next resolve,
        // instead of each channel independently re-learning it's dead.
        if (cdnHost.endsWith(SYSTEMIC_DEAD_SUFFIX)) {
            val wasArmed = now < systemicDeadUntilMs
            systemicDeadUntilMs = now + SYSTEMIC_DEAD_COOLDOWN_MS
            // Persist only on a fresh arm (throttles writes to ~once per
            // cooldown window) so the next cold start can seed from it.
            if (!wasArmed) persistSystemicDead(now)
        }
    }

    /** LiveStreamProxy calls this when a channel plays cleanly for more
     *  than a segment — resets the per-channel bad-CDN memory. */
    fun reportSuccess(channelId: String) {
        cdnFailures.keys.removeAll { it.startsWith("$channelId|") }
    }

    /** CDN hosts to avoid for this channel because they've handed us
     *  dead tokens recently. Returns empty if the channel has no fresh
     *  failures on record. */
    private fun avoidCdnsFor(channelId: String): Set<String> {
        val now = System.currentTimeMillis()
        // Dead-family-only channel (e.g. Sky Cinema Premiere UK, xameleon-
        // only): avoid NOTHING. Both the per-channel strike list AND the
        // global systemic-dead cooldown would otherwise filter out its only
        // reachable CDN, forcing a doomed first pass on every resolve — the
        // exact ~3-5 s waste that stretches the buffering during a 403 churn.
        if ((alternatelessUntil[channelId] ?: 0L) > now) return emptySet()
        val prefix = "$channelId|"
        val perChannel = cdnFailures.entries
            .asSequence()
            .filter { (k, v) ->
                k.startsWith(prefix) &&
                    v.count >= AVOID_AFTER_FAILURES &&
                    now - v.lastFailAtMs <= FAILURE_TTL_MS
            }
            .map { it.value.host }
            .toSet()
        // While the global cooldown is armed, avoid the systemic-dead
        // family for THIS channel too — even with no per-channel strikes
        // yet — so the first play after any channel hit the dead family
        // goes straight to a working alternate. (Dead-family-only channels
        // already returned emptySet() above.)
        return if (now < systemicDeadUntilMs) perChannel + SYSTEMIC_DEAD_SUFFIX
        else perChannel
    }

    /**
     * Resolve a fresh, IP-signed master `.m3u8` URL for [channelId]. Tries
     * each daddy CDN endpoint in [DADDY_ENDPOINTS] in order, returning the
     * first one that yields a base64 blob decoding to a `.m3u8` URL.
     *
     * Returns null if every endpoint fails — caller should fall back to the
     * catalog's `stream_url` (which may itself 403 if the IP-bind hypothesis
     * holds, but it's still the right next step before giving up).
     */
    /**
     * Resolve with a deadline.
     *
     * The wrapper pages have grown slow — measured 8 s, 10.9 s and 11.5 s on
     * one channel, with one attempt dying on the client's own 14 s ceiling.
     * Every recovery pays that twice (once here, once when the player
     * retries), so a viewer whose stream hiccups waits half a minute before
     * anything can help them. Past this budget the answer is worth less than
     * the delay: give up and let the caller fail over to a sibling feed.
     */
    suspend fun resolveStream(
        channelId: String,
        budgetMs: Long = RESOLVE_BUDGET_MS,
        /** Tell the viewer ("Fetching streams…"). False for background
         *  work - feed probes, the health sweep - which used to put that
         *  note over a match that was playing fine (2026-10-24). */
        announce: Boolean = true,
    ): String? {
        val started = System.currentTimeMillis()
        // No internet: every route would "fail" in milliseconds and each
        // failure reads as a dead channel (2026-12-05: seven feeds raced and
        // written off during a six-minute home outage). Nothing to learn.
        if (com.moviebox.tv.debug.NetworkMonitor.isOffline()) {
            android.util.Log.i("LiveDiag", "RESOLVER ch=$channelId skipped — no internet")
            return null
        }
        return kotlinx.coroutines.withTimeoutOrNull(budgetMs) {
            resolveStreamUnbounded(channelId, announce)
        } ?: run {
            android.util.Log.w(
                "LiveDiag",
                "RESOLVER ch=$channelId gave up after " +
                    "${System.currentTimeMillis() - started}ms (budget " +
                    "${budgetMs}ms) — caller should try another feed",
            )
            null
        }
    }

    private suspend fun resolveStreamUnbounded(
        channelId: String,
        announce: Boolean,
    ): String? = withContext(Dispatchers.IO) {
        val t0 = System.currentTimeMillis()
        // The server this channel was playing from stopped answering and a
        // backup is known: go straight to it, before the usual race (which
        // would hand back the same dead server).
        if (unreachable.keys.any { it.startsWith("$channelId|") }) {
            if (announce) LiveStatus.note("Switching to a backup server…")
            fromBackup(channelId)?.let { return@withContext it }
        }
        if (announce) LiveStatus.note("Fetching streams…")
        // Race every known resolver strategy IN PARALLEL and take the FIRST
        // one that hands back a validated master manifest — the health check
        // inside each probe (GET + `#EXTM3U` prefix) means only URLs the
        // device can actually stream from win the race. Two strategies:
        //   (A) daddy1..5.php on hamis (historically primary), and
        //   (B) the 6 PLAYER paths on dlhd.st (/stream, /cast, /watch,
        //       /plus, /casting, /player).
        // In practice most (A) attempts route to xameleon.phantemlis.top,
        // which during peak load returns 5xx on the very-next-hop manifest
        // fetch even though the initial validation passed. Meanwhile (B)
        // covers the CDN diversity DADDY LIVE actually exposes — most
        // importantly PLAYER 4 (/plus/) which routes via ritzembeds ->
        // vinix.inproviszon.st on Cloudflare's Nairobi PoP (~5 ms from Kenyan
        // ISPs). "First validated wins" means: users on a fast well-provisioned
        // route to xameleon get that (its probe finishes first); Kenya users
        // whose xameleon path is slow/5xx get the vinix probe finishing first
        // — automatically, without a region hint.
        val winner = coroutineScope {
            val probes = mutableListOf<Deferred<Pair<String, String>?>>()
            for (host in resolverHosts(channelId)) {
                for (suffix in DADDY_ENDPOINTS) {
                    probes += async {
                        runCatching { tryEndpoint(host, channelId, suffix) }.getOrNull()
                            ?.let { it to "donis@$host" }
                    }
                }
            }
            for (path in playerPathsFor(channelId)) {
                probes += async {
                    runCatching { tryPlayerPath(channelId, path) }.getOrNull()
                        ?.let { it to "dlhd:$path" }
                }
            }
            // Per-channel CDN blacklist: any CDN host that's returned 401/403/410
            // for this channel N times in the last few minutes gets filtered
            // out of this race. Runs BEFORE the vinix-preference step so a
            // channel with recent xameleon failures skips the xameleon
            // answers entirely, waiting for a vinix / other alternate to
            // succeed instead of immediately handing back a token that will
            // 403 on the very next hop.
            // Plus any server refusing every channel right now (see
            // [noteRefused]): its answer would only be refused again.
            val avoid = avoidCdnsFor(channelId) + refusingHosts()
            if (avoid.isNotEmpty()) {
                android.util.Log.w(
                    "LiveDiag",
                    "RESOLVER ch=$channelId avoid-cdns=$avoid (past 4xx failures)",
                )
            }
            // Prefer any non-xameleon winner if one arrives within
            // PREFER_ALTERNATE_WINDOW_MS. xameleon.phantemlis.top is the
            // fast-but-flaky CDN; any alternate (vinix on Cloudflare
            // Nairobi, api.cdnlivetv.tv captured by JsIframeResolver,
            // welovetocare, etc.) is more reliable EVEN IF slower to
            // resolve. Under the per-channel blacklist, acceptFallback
            // also rejects the xameleon URL as a fallback — so on
            // blacklisted channels we keep waiting indefinitely for a
            // non-xameleon probe to succeed instead of returning null.
            fun notAvoided(host: String): Boolean =
                avoid.none { bad -> host.endsWith(bad) }
            val first = awaitPreferredThenAny(
                deferreds = probes,
                preferWindowMs = PREFER_ALTERNATE_WINDOW_MS,
                cdnHostOf = { pair -> pair.first.let(::hostFromUrl) },
                isPreferred = { host ->
                    // Preferred = anything that ISN'T the xameleon family.
                    // Includes vinix, api.cdnlivetv.tv, welovetocare,
                    // ksohls, ritzembeds — whatever WebView captures from
                    // the various JS players.
                    host.isNotEmpty() && !host.endsWith("phantemlis.top")
                },
                acceptFallback = { pair ->
                    val host = pair.first.let(::hostFromUrl).orEmpty()
                    host.isNotEmpty() && notAvoided(host)
                },
            )
            probes.forEach { if (it.isActive) it.cancel() }
            if (first != null) {
                first
            } else if (avoid.isEmpty()) {
                // The first pass failed and there is no blacklist — which
                // used to mean "return null": the wide pass below only ever
                // ran for channels WITH a blacklist. With the first pass
                // narrowed to the leading path (to stop parallel fetches
                // getting the IP blocked), an ordinary channel was therefore
                // tried on exactly ONE route. That held while /plus was the
                // route that worked; on 2026-10-06 /plus started landing on
                // a parked page ("For business, promotional, or legal
                // inquiries…") for most channels, and every one of them
                // became unplayable — USA Network included — while /stream
                // resolved them all in 4-11 s. Walk the rest, one at a time.
                walkRemainingPaths(channelId)
            } else {
                // 2026-11-24: the main server (edge) refuses every channel
                // since 2026-11-14, so for most channels its routes were the
                // only ones avoided, the first pass (one route) failed, and
                // the race below fetched all seven of the site's pages at
                // once, which is what gets this address refused by the site
                // (see PATHS_PER_FIRST_PASS). Walk the other routes one at a
                // time first, skipping answers from avoided servers; the
                // race stays as the last resort.
                walkRemainingPaths(channelId, avoid) ?: run {
                // Blacklist-hit dead end: we filtered every candidate and
                // ended up with nothing. Without this escape hatch the
                // channel stays stuck for the full FAILURE_TTL_MS window
                // (5 min) even though a xameleon URL — flawed as it may be
                // — would at least give ExoPlayer something to try. Clear
                // the per-channel blacklist and race one more time with
                // everything on the table. LiveStreamProxy's own auth-fail
                // detection will re-populate the blacklist on the next
                // real 403 if the CDN is genuinely broken, but at least
                // we get out of the "resolver returns null forever" loop.
                android.util.Log.w(
                    "LiveDiag",
                    "RESOLVER ch=$channelId first pass FAILED with avoid=$avoid " +
                        "— clearing blacklist and racing everything as last resort",
                )
                // Remember this channel is (currently) reachable only via the
                // avoided family, so the next resolve skips the doomed avoid
                // pass entirely. See [alternatelessUntil].
                alternatelessUntil[channelId] =
                    System.currentTimeMillis() + ALTERNATELESS_TTL_MS
                persistAlternateless(channelId)
                reportSuccess(channelId)  // clears the per-channel blacklist
                val second = coroutineScope {
                    val fallbackProbes = mutableListOf<Deferred<Pair<String, String>?>>()
                    for (host in resolverHosts(channelId)) {
                        for (suffix in DADDY_ENDPOINTS) {
                            fallbackProbes += async {
                                runCatching { tryEndpoint(host, channelId, suffix) }
                                    .getOrNull()?.let { it to "donis@$host" }
                            }
                        }
                    }
                    val refusing = refusingHosts()
                    for (path in playerPathsFor(channelId, wide = true)) {
                        fallbackProbes += async {
                            runCatching { tryPlayerPath(channelId, path) }
                                .getOrNull()
                                ?.takeIf { hostFromUrl(it) !in refusing }
                                ?.let { it to "dlhd:$path" }
                        }
                    }
                    val r = awaitFirstNonNull(fallbackProbes)
                    fallbackProbes.forEach { if (it.isActive) it.cancel() }
                    r
                }
                second
                }
            }
        }
        if (winner != null) {
            onBackup -= channelId
            com.moviebox.tv.debug.ProviderHealth.success(winner.second)
            // Log the winner so we can tell in logcat WHICH strategy won —
            // essential when debugging why a specific ISP still sees the
            // "wrong" CDN. Format: strategy → cdn-host. `dt` measures how
            // long the race took start-to-finish; tap-to-picture latency
            // has three big chunks — resolver dt (this) + parseMaster (in
            // LiveStreamProxy) + first-segment fetch + codec init.
            val cdn = runCatching {
                java.net.URI(winner.first).host
            }.getOrNull() ?: "?"
            android.util.Log.w(
                "LiveDiag",
                "RESOLVER ch=$channelId won=${winner.second} cdn=$cdn " +
                    "dt=${System.currentTimeMillis() - t0}ms",
            )
            LiveStatus.note("Preparing player…")
            if (winner.second.startsWith("dlhd:")) {
                lastRoute[channelId] = winner.second.removePrefix("dlhd:")
            } else {
                lastRoute.remove(channelId)
            }
            if (winner.second.startsWith("donis@")) {
                rememberWorkingHost(winner.second.removePrefix("donis@"))
            }
            return@withContext winner.first
        }
        android.util.Log.w(
            "LiveDiag",
            "RESOLVER ch=$channelId FAILED — all daddy × all player paths",
        )
        LiveStatus.note("All streams offline — try another channel")
        com.moviebox.tv.debug.ProviderHealth.failure(
            "donis", "resolve failed (all daddy endpoints × all player paths)")
        null
    }

    /**
     * Record that [channelId] is reachable only via the avoided family, so
     * the next cold start skips the doomed pass. Bounded to
     * [MAX_ALTERNATELESS] entries, newest wins, so this can never grow into
     * an unbounded preference blob.
     */
    private fun persistAlternateless(channelId: String) {
        runCatching {
            val prefs = App.instance
                .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val entries = LinkedHashMap<String, Long>()
            prefs.getString(KEY_ALTERNATELESS, "").orEmpty()
                .split(',')
                .forEach { e ->
                    val p = e.split(':')
                    if (p.size == 2 && p[0].isNotBlank()) {
                        p[1].toLongOrNull()?.let { t ->
                            if (now - t < ALTERNATELESS_MEMORY_MS) entries[p[0]] = t
                        }
                    }
                }
            entries.remove(channelId)
            entries[channelId] = now
            while (entries.size > MAX_ALTERNATELESS) {
                val oldest = entries.keys.firstOrNull() ?: break
                entries.remove(oldest)
            }
            prefs.edit()
                .putString(
                    KEY_ALTERNATELESS,
                    entries.entries.joinToString(",") { "${it.key}:${it.value}" },
                )
                .apply()
        }
    }

    /** Await the first [Deferred] whose result is non-null. Returns null if
     *  every deferred resolves to null. Semantically the "any non-null" of
     *  a parallel probe race — cheaper and more robust than [select] since
     *  we don't need to identify which specific probe won.
     *
     *  Implementation: each probe drops its result onto a shared channel;
     *  we consume until we see a non-null or the channel empties. Cheap
     *  and doesn't hit the [select]-in-a-loop closure-binding gotcha. */
    private suspend fun <T> awaitFirstNonNull(deferreds: List<Deferred<T?>>): T? =
        kotlinx.coroutines.coroutineScope {
            if (deferreds.isEmpty()) return@coroutineScope null
            val channel =
                kotlinx.coroutines.channels.Channel<T?>(deferreds.size)
            val relays = deferreds.map { d ->
                launch { channel.send(d.await()) }
            }
            try {
                repeat(deferreds.size) {
                    val r = channel.receive()
                    if (r != null) return@coroutineScope r
                }
                null
            } finally {
                relays.forEach { it.cancel() }
                channel.close()
            }
        }

    /** Race the deferreds. Take the first probe whose CDN is "preferred"
     *  (per [isPreferred]) if one arrives within [preferWindowMs]. Otherwise
     *  fall back to the first non-preferred probe (usually the fast daddyN
     *  → xameleon answer). Rationale: xameleon.phantemlis.top has been
     *  observed to intermittently 403 or connection-fail on Kenyan ISPs
     *  (per-channel and per-edge basis). Every OTHER CDN we see (vinix,
     *  api.cdnlivetv.tv captured by JsIframeResolver, welovetocare, etc.)
     *  is considered preferred so a slower-but-working alternate can beat
     *  a fast-but-dying xameleon. Waiting up to a few seconds for the
     *  alternate is cheaper than the multi-second recovery loop that
     *  fires when xameleon 403s mid-stream. */
    private suspend fun <T> awaitPreferredThenAny(
        deferreds: List<Deferred<T?>>,
        preferWindowMs: Long,
        cdnHostOf: (T) -> String?,
        /** Predicate: does this CDN host count as preferred? Return true
         *  to immediately win the race; false to be considered a fallback. */
        isPreferred: (String) -> Boolean,
        /** Optional filter: only save a probe as fallback if this returns
         *  true. Defaults to accept-everything. Used to reject probes that
         *  target a CDN we've blacklisted for this channel — so we don't
         *  hand back a URL we already know will 403. When [acceptFallback]
         *  rejects all incoming probes, the loop keeps waiting past
         *  [preferWindowMs] until a preferred probe DOES arrive — which
         *  is exactly what we want for channels stuck on xameleon 403s:
         *  wait for a slower JS-captured alternate rather than returning
         *  null and forcing a retry. */
        acceptFallback: (T) -> Boolean = { true },
    ): T? = kotlinx.coroutines.coroutineScope {
        if (deferreds.isEmpty()) return@coroutineScope null
        val channel = kotlinx.coroutines.channels.Channel<T?>(deferreds.size)
        val relays = deferreds.map { d ->
            launch { channel.send(d.await()) }
        }
        try {
            val started = System.currentTimeMillis()
            var fallback: T? = null
            var received = 0
            while (received < deferreds.size) {
                val timeLeft = preferWindowMs - (System.currentTimeMillis() - started)
                // Wrap the receive in a "did we time out?" wrapper so we
                // can distinguish window-expiry (stop waiting for a
                // preferred winner) from a probe that returned null (keep
                // waiting for the next probe). This bug caused RESOLVER
                // FAILED — a probe returning null on channel was being
                // read as "window expired, give up" and we bailed with
                // fallback=null before any successful probe was seen.
                val timedOut = kotlinx.coroutines.Job()
                val r: T? = if (fallback != null && timeLeft > 0) {
                    kotlinx.coroutines.withTimeoutOrNull(timeLeft) {
                        channel.receive()
                    }.also { if (it == null) timedOut.complete() }
                } else {
                    channel.receive()
                }
                if (timedOut.isCompleted) break  // window expired
                received++  // counts a probe result, even if null
                if (r != null) {
                    val host = cdnHostOf(r).orEmpty()
                    when {
                        isPreferred(host) -> return@coroutineScope r
                        fallback == null && acceptFallback(r) -> fallback = r
                    }
                }
            }
            fallback
        } finally {
            relays.forEach { it.cancel() }
            channel.close()
        }
    }

    /** Ordered list of resolver hosts to try for [channelId]. Cached host
     *  first (free), known-good hardcodes next, then a one-shot dynamic
     *  discovery scrape of dlhd.pk as the safety net. Dynamic discovery
     *  is what makes this resolver self-healing across infrastructure
     *  changes — when dlhd rotates from donis → hamis → next, the app
     *  finds the new host on its own without a code change. */
    private fun resolverHosts(channelId: String): List<String> {
        val out = LinkedHashSet<String>()
        cachedHost?.let { out.add(it) }
        out.addAll(KNOWN_HOSTS)
        // The dynamic dlhd.pk scrape (discoverHostFromDlhd) used to run
        // here as a fallback "self-heal on host rotation" safety net.
        // Problem: it's a SYNCHRONOUS HTTP GET that takes up to 3 s
        // (matching the client callTimeout) BEFORE any async probes are
        // launched. Combined with the 3 s parallel race that followed,
        // resolveStream was routinely taking 6+ seconds even when the
        // very-first known host answered in < 1 s — the scrape was pure
        // startup latency.
        //
        // Removed here because [tryPlayerPath] already scrapes dlhd.st
        // ON EVERY CALL as part of its wrapper walk — the diverse player
        // paths cover the same "which resolver-host is dlhd advertising
        // today" question WITHOUT costing an extra synchronous roundtrip.
        // If both KNOWN_HOSTS AND every player path fail, the race
        // returns null, LiveStreamProxy propagates 503, ExoPlayer
        // retries, and the same code re-runs — self-healing without the
        // upfront cost.
        return out.toList()
    }

    /** Fetch `https://dlhd.pk/stream/stream-{id}.php` and pull the
     *  current resolver host out of the embedded
     *  `…/premiumtv/daddyN.php?id=…` URL that always appears in the
     *  page's HTML. dlhd writes this in plaintext (it's just the link
     *  to the page's own backend), so no JS decoding required.
     *  Returns null if scrape failed or no URL matched. */
    private fun discoverHostFromDlhd(channelId: String): String? {
        val req = Request.Builder()
            .url("https://dlhd.pk/stream/stream-$channelId.php")
            .header("User-Agent", CHROME_ANDROID_UA)
            .header("Referer", "https://dlhd.pk/watch.php?id=$channelId")
            .build()
        return runCatching {
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@use null
                val body = r.body?.string() ?: return@use null
                HOST_DISCOVERY_RE.find(body)?.groupValues?.get(1)
            }
        }.getOrNull()
    }

    private fun rememberWorkingHost(host: String) { cachedHost = host }

    /**
     * Drop the remembered "last-good" host so the next [resolveStream]
     * call has to re-discover via [discoverHostFromDlhd]. Called by
     * [LiveStreamProxy.invalidate] when the player requested a re-resolve —
     * the previously-good host may itself have died, and we don't want
     * to loop on it. Cheap: the discovery scrape adds ~300 ms one-shot.
     */
    fun resetCachedHost() { cachedHost = null }

    /** Walk a specific PLAYER path on dlhd.st, follow its iframe, and pull
     *  out an m3u8 URL if one is embedded. Two resolver shapes exist inside
     *  the iframe body:
     *    - atob-encoded (PLAYER 1/3 → hamis): `window.atob('<base64>')`.
     *    - literal (PLAYER 4 → ritzembeds): the m3u8 URL sits as a plain
     *      https://<cdn>/... string in the page HTML.
     *  Only the atob shape has been seen for PLAYER 2/5/6 in most channels,
     *  but their iframe hosts (merithotdog, wikisport, ksohls) sometimes
     *  serve JS-heavy players we can't decode headlessly — those return
     *  null and get skipped. The primary win is the /plus/ path, which
     *  routes Kenya-reachable via vinix.inproviszon.st. */
    private suspend fun tryPlayerPath(
        channelId: String,
        path: String,
        allowJs: Boolean = true,
    ): String? = tryPlayerPathOnce(channelId, path, allowJs)?.also { notePathHost(path, it) }

    private suspend fun tryPlayerPathOnce(
        channelId: String,
        path: String,
        /** False skips the WebView step (JS-only players): for lookups that
         *  run while something is playing. */
        allowJs: Boolean = true,
    ): String? {
        val t0 = System.currentTimeMillis()
        val base = wrapperBase()
        val wrapper = "$base/$path/stream-$channelId.php"
        val referer = "$base/watch.php?id=$channelId"
        var finalWrapper = wrapper
        val iframeUrl = runCatching {
            val req = Request.Builder().url(wrapper)
                .header("Referer", referer)
                .header("User-Agent", CHROME_ANDROID_UA)
                .build()
            pageClient.newCall(req).execute().use { r ->
                if (!r.isSuccessful) {
                    logPath(channelId, path, t0, "wrapper HTTP ${r.code}")
                    return@use null
                }
                finalWrapper = r.request.url.toString()
                val body = r.body?.string().orEmpty()
                IFRAME_RE.find(body)?.groupValues?.get(1)
                    ?.takeIf { "dlhd." !in it && "dlive." !in it }
                    ?.let(::withCdnLiveAccess)
            }
        }.getOrElse {
            logPath(channelId, path, t0, "wrapper ${it.javaClass.simpleName}")
            com.moviebox.tv.debug.NetworkMonitor.noteNetworkError(it)
            null
        } ?: return null

        // Walk the embed chain headlessly first. epiembeds (and whatever
        // else adopts the same scheme) hides the stream behind an XOR-
        // decoded array and sits one iframe BELOW the host the wrapper
        // names (flyembed.click -> epiembeds.online). Decoding that here
        // costs a couple of plain GETs instead of a ~10 MB WebView that
        // routinely lost the race to the fast-but-dead phantemlis answer.
        walkEmbed(iframeUrl, finalWrapper, depth = 0)?.let { (url, how) ->
            logPath(channelId, path, t0, "OK via $how -> ${hostFromUrl(url)}")
            return url
        }

        // Extract the m3u8 URL from the iframe body. Three resolver shapes:
        //   - atob-encoded (hamis on PLAYER 1/3): `window.atob('<b64>')`
        //   - literal (ritzembeds on PLAYER 4): the m3u8 URL sits as a plain
        //     https://<cdn>/... string somewhere in the page HTML
        //   - JS-obfuscated (welovetocare, cdnlivetv, ksohls on PLAYER 2/5/6):
        //     the m3u8 URL only exists in a Clappr/hls.js runtime call, not
        //     in the source HTML — fall through to [JsIframeResolver] which
        //     loads the page in a headless WebView and captures the first
        //     `.m3u8` network request. Costs ~1-3s and ~10MB memory per hit
        //     so we only take this path when both regex extractors miss.
        //
        // Note: we DELIBERATELY skip the streaming-side validation probe here
        // (an earlier version did a full GET + `#EXTM3U` check on the extracted
        // URL). That probe added ~10s worst-case per candidate; with 11 candidates
        // racing in parallel it pushed resolveStream past ExoPlayer's socket
        // timeout on the localhost proxy — playback died before the winner even
        // returned. LiveStreamProxy will fetch + parse the master manifest itself
        // in parseMaster(), and its 5xx handling will trigger [invalidate] +
        // re-resolve on failure. Trusting the atob is safe: hamis/ritzembeds only
        // emit valid signed URLs; a bad one gets caught within seconds by the
        // proxy's own probe, then the resolver runs again.
        val fromRegex = runCatching {
            val req = Request.Builder().url(iframeUrl)
                .header("Referer", wrapper)
                .header("User-Agent", CHROME_ANDROID_UA)
                .build()
            client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@use null
                val body = r.body?.string().orEmpty()
                B64_RE.find(body)?.groupValues?.get(1)
                    ?.let {
                        runCatching {
                            Base64.decode(it, Base64.DEFAULT)
                                .toString(Charsets.UTF_8)
                                .takeIf { url -> ".m3u8" in url }
                        }.getOrNull()
                    }
                    ?: M3U8_DIRECT_RE.find(body)?.value
            }
        }.getOrNull()
        if (fromRegex != null) return fromRegex

        // Regex path missed — this iframe is JS-obfuscated. Fall back to
        // the WebView resolver. Only fires for the ~4 known JS-heavy
        // iframe hosts, and only when they're actually raced (i.e. this
        // channel's other player paths didn't win first). The WebView
        // has its own 6 s timeout so this can't exceed the resolver's
        // 3 s callTimeout by much — the awaitFirstNonNull race just
        // means we might see a slower answer arrive from JS iframes
        // after a faster daddyN answer has already resolved.
        if (!allowJs) return null
        return JsIframeResolver.resolve(iframeUrl, wrapper)
            ?.also { notePlayerPage(it, iframeUrl, wrapper) }
    }

    private val pageClient: OkHttpClient by lazy { playerClient() }

    /** cdnlivetv's player now answers 401 without the account its public
     *  directory names (`api.cdnlivetv.tv/api/v1/channels/?user=cdnlivetv&plan=free`
     *  lists every player URL with them); the wrapper pages still link it
     *  bare. Measured 2026-11-07: USA Network 401 bare, playable with. */
    private fun withCdnLiveAccess(url: String): String {
        val host = hostFromUrl(url).orEmpty()
        if (!host.endsWith("cdnlivetv.tv") || "/channels/player" !in url || "user=" in url) return url
        return url + (if ('?' in url) "&" else "?") + "user=cdnlivetv&plan=free"
    }

    /**
     * Where every route for [channelId] leads right now, for the route
     * survey (/api/debug/routes): each wrapper path, then each known daddy
     * host, ONE AT A TIME with a pause — the source blocks addresses that
     * fetch too much. [check] tests the playlist a route hands back. Changes
     * no resolver state.
     */
    suspend fun surveyRoutes(
        channelId: String,
        check: (String) -> String,
    ): List<org.json.JSONObject> = withContext(Dispatchers.IO) {
        val out = mutableListOf<org.json.JSONObject>()
        fun row(route: String, t0: Long, url: String?) = org.json.JSONObject()
            .put("route", route)
            .put("ms", System.currentTimeMillis() - t0)
            .put("host", url?.let { hostFromUrl(it) } ?: "")
            .put("playlist", url?.let { runCatching { check(it) }.getOrDefault("check failed") } ?: "no stream")
        for (path in PLAYER_PATHS) {
            val t0 = System.currentTimeMillis()
            val url = runCatching { tryPlayerPath(channelId, path) }.getOrNull()
            out += row("dlhd:$path", t0, url)
            kotlinx.coroutines.delay(SURVEY_PAUSE_MS)
        }
        for (host in KNOWN_HOSTS) {
            val t0 = System.currentTimeMillis()
            val url = runCatching { tryEndpoint(host, channelId, "") }.getOrNull()
            out += row("donis@$host", t0, url)
            kotlinx.coroutines.delay(SURVEY_PAUSE_MS)
        }
        out
    }

    /** Try the wrapper paths the first pass did not, in learned order, ONE
     *  AT A TIME — sequential on purpose: these pages share the source's
     *  trickle, so racing them starves all of them. Stops at the first that
     *  resolves; the caller's budget bounds the whole walk. */
    private suspend fun walkRemainingPaths(
        channelId: String,
        avoid: Set<String> = emptySet(),
    ): Pair<String, String>? {
        val tried = playerPathsFor(channelId).toSet()
        for (path in playerPathsFor(channelId, wide = true)) {
            if (path in tried) continue
            val url = runCatching { tryPlayerPath(channelId, path) }.getOrNull() ?: continue
            val host = hostFromUrl(url).orEmpty()
            if (avoid.any { bad -> host.endsWith(bad) }) continue
            return url to "dlhd:$path"
        }
        return null
    }

    /** /hub/ maps an EVENT feed to a generic channel (8042 -> tntsports1-uk:
     *  a working stream of the wrong content), so event feeds never race it.
     *  24/7 channels keep it — there it returns the matching feed.
     *
     *  [wide] opens up the full list. The first pass deliberately does not.
     *  Each wrapper page is ~644 KB (168 KB gzipped) and the <iframe> we came
     *  for sits at the very END of it (measured: byte 644146 of 644578), so
     *  there is nothing to abort early — racing all six paths costs ~3.9 MB,
     *  and the resolver runs two passes, so ~7.7 MB for ONE channel start,
     *  repeated for every sibling the feed prober measures.
     *
     *  Measured 2026-09-26, and this is the honest cause of "it plays, then
     *  fails, reconnects, then stops": after sustained fetching at that rate
     *  the host stopped accepting TCP on 443 from this address altogether —
     *  ICMP still 0% loss, every other site fine, so it reads as our bug from
     *  the sofa. Two paths first, widening only when they fail, costs ~1.3 MB
     *  in the common case. */
    private fun playerPathsFor(
        channelId: String, wide: Boolean = false,
    ): List<String> {
        val ordered = pathOrder()
        val all = if (LiveEventFeeds.isEvent(channelId)) {
            ordered.filter { it != "hub" }
        } else {
            ordered
        }
        // Routes that handed this channel a stream its CDN does not carry go
        // to the back of the queue (see reportDeadRoute). If every route has
        // failed, try them all again rather than none.
        val dead = deadRoutesFor(channelId)
        val live = all.filter { it !in dead }
        // And paths that lead to a server refusing every channel go behind
        // the rest (2026-11-14: the main stream server put its token behind
        // a bot check; /watch, /stream and /hub all lead there, and a
        // channel also carried elsewhere — ESPN on hdm1 via /player — was
        // only reached after a minute of being refused there first).
        val refusing = refusingHosts()
        val usable = (if (live.isEmpty()) all else live)
            .sortedBy { path -> if (pathHost[path]?.let { it in refusing } == true) 1 else 0 }
        return if (wide) usable else usable.take(PATHS_PER_FIRST_PASS)
    }

    private fun logPath(channelId: String, path: String, t0: Long, outcome: String) {
        android.util.Log.i(
            "LiveDiag",
            "RESOLVER ch=$channelId dlhd:$path ${System.currentTimeMillis() - t0}ms $outcome",
        )
    }

    /**
     * Follow an embed page down to a stream URL. Tries, in order: atob'd
     * URL, literal m3u8, XOR-array obfuscation, then one nested iframe
     * (recursing, max depth 2). Returns the URL and how it was found.
     */
    private fun walkEmbed(
        pageUrl: String,
        referer: String,
        depth: Int,
    ): Pair<String, String>? {
        val raw = runCatching {
            val req = Request.Builder().url(pageUrl)
                .header("Referer", referer)
                .header("User-Agent", CHROME_ANDROID_UA)
                .build()
            pageClient.newCall(req).execute().use { r ->
                if (!r.isSuccessful) null else r.body?.string()
            }
        }.getOrNull() ?: return null
        // getembed.live writes its stream as a JSON string literal —
        // `["https:\/\/cdn1.obstreamx.click\/live\/<key>.m3u8"]` — and
        // M3U8_DIRECT_RE needs literal slashes, so the real Manchester
        // United feed was invisible to us even though it sat in plain text.
        val body = raw.replace("\\/", "/")

        // The CDN token is bound to the page that embedded it:
        // cdn1.obstreamx.click answers 200 with `Origin: getembed.live` and
        // 403 without. The proxy's hard-coded origin map only knew the old
        // families, so record the origin of the page we actually pulled the
        // URL from; buildCdnRequest overlays it for that host.
        fun found(url: String, how: String): Pair<String, String> {
            val origin = runCatching {
                val u = java.net.URI(pageUrl)
                "${u.scheme}://${u.host}"
            }.getOrNull()
            val host = hostFromUrl(url)
            if (origin != null && host != null) {
                CapturedHeaders.record(
                    host,
                    mapOf("Origin" to origin, "Referer" to "$origin/"),
                )
            }
            notePlayerPage(url, pageUrl, referer)
            return url to how
        }

        B64_RE.find(body)?.groupValues?.get(1)?.let { b64 ->
            runCatching {
                Base64.decode(b64, Base64.DEFAULT).toString(Charsets.UTF_8)
            }.getOrNull()?.takeIf { ".m3u8" in it }?.let { return found(it, "atob") }
        }
        M3U8_DIRECT_RE.find(body)?.value?.let { return found(it, "direct") }
        decodeXorArray(body)?.let { return found(it, "xor") }

        if (depth < 2) {
            val nested = ANY_IFRAME_RE.find(body)?.groupValues?.get(1)
                ?.let { absolutize(it, pageUrl) }
                ?.takeIf { "dlhd." !in it && "dlive." !in it }
            if (nested != null) {
                walkEmbed(nested, pageUrl, depth + 1)?.let { (u, how) ->
                    return u to "nested/$how"
                }
            }
        }
        return null
    }

    /** `((n ^ k) - s + 256) & 255` over the embedded array, then look for
     *  an m3u8 in the decoded source. */
    private fun decodeXorArray(body: String): String? {
        val m = XOR_ARRAY_RE.find(body) ?: return null
        val nums = m.groupValues[1].split(',').mapNotNull { it.trim().toIntOrNull() }
        val k = m.groupValues[2].toIntOrNull() ?: return null
        val sub = m.groupValues[3].toIntOrNull() ?: return null
        val sb = StringBuilder(nums.size)
        for (n in nums) sb.append((((n xor k) - sub + 256) and 255).toChar())
        return M3U8_DIRECT_RE.find(sb)?.value
    }

    private fun absolutize(src: String, base: String): String? = runCatching {
        java.net.URI(base).resolve(src.trim()).toString()
    }.getOrNull()

    private fun tryEndpoint(
        host: String, channelId: String, daddySuffix: String,
    ): String? {
        val url = "https://$host/premiumtv/daddy$daddySuffix.php?id=$channelId"
        val referer = "https://dlhd.pk/stream/stream-$channelId.php"
        val req = Request.Builder()
            .url(url)
            .header("Referer", referer)
            .header("User-Agent", CHROME_ANDROID_UA)
            .header("Accept",
                "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", "en-US,en;q=0.5")
            .build()
        // Skip validation probe — see comment in tryPlayerPath. Even one extra
        // GET here, multiplied by 5 daddyN suffixes × 6 player paths, exceeded
        // ExoPlayer's socket timeout on the localhost proxy and caused the
        // very-first /master fetch to fail with SocketTimeoutException before
        // any URL could be returned. LiveStreamProxy validates + re-resolves
        // on parse failure, which is the correct place for the check.
        return client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            val body = r.body?.string() ?: return null
            val b64 = B64_RE.find(body)?.groupValues?.get(1) ?: return null
            runCatching {
                Base64.decode(b64, Base64.DEFAULT)
                    .toString(Charsets.UTF_8)
                    .takeIf { ".m3u8" in it }
            }.getOrNull()
        }
    }

    /** Discovered-good resolver host across the resolveStream() call.
     *  Promoted to the head of [resolverHosts] for subsequent calls so
     *  we don't pay the discovery cost more than once per
     *  infrastructure rotation. Process-local; lost on app restart and
     *  re-discovered cheaply on first play. */
    @Volatile private var cachedHost: String? = null

    companion object {
        /** Daddy CDN endpoint suffixes, canonical first. Empty = `daddy.php`. */
        private val DADDY_ENDPOINTS = listOf("", "2", "3", "4", "5")

        /** Pause between routes in [surveyRoutes]. */
        private const val SURVEY_PAUSE_MS = 2_000L

        /** Backup lookup: pause between routes, how many to keep, how long
         *  they count as known, and how long a server that stopped
         *  answering is passed over for that channel. */
        private const val BACKUP_PAUSE_MS = 3_000L
        private const val MAX_BACKUPS = 2
        /** Same margin the feed ranker asks of a feed (see FeedRanker). */
        private const val MIN_BACKUP_HEADROOM = 1.3
        private const val BACKUP_TTL_MS = 30 * 60_000L
        private const val UNREACHABLE_AVOID_MS = 10 * 60_000L

        /** After this many 4xx failures on a given (channel, cdn) pair,
         *  future [resolveStream] calls for that channel filter that CDN
         *  out of the race. Was 2 (too aggressive — FOX USA hit 2 real
         *  403s on a channel where the ONLY working path IS xameleon and
         *  got permanently blacklisted for the full 5-min TTL, stalling
         *  every retry). At 3 a transient burst of 403s doesn't push us
         *  into a dead end while a sustained problem still routes to the
         *  ritzembeds/vinix alternates when available. Combined with the
         *  clear-blacklist-on-empty-race safety net inside resolveStream,
         *  a channel with no usable alternate degrades to "just keep
         *  trying xameleon" instead of "return null forever." */
        private const val AVOID_AFTER_FAILURES: Int = 3

        /** CDN family that is systemically auth-dead for OUR proxy: the
         *  master m3u8 200s but every inner-playlist / segment fetch comes
         *  back as a bare origin 403 (no cf-ray — the block is at the
         *  origin, not Cloudflare), on EVERY channel, in EVERY session.
         *  The JS player inside the WebView plays it, but our OkHttp path
         *  can't reproduce whatever per-session state the origin binds the
         *  token to. Because the failure is proxy-wide rather than
         *  channel-specific, a 403 from this family on ANY channel arms a
         *  short GLOBAL cooldown (below) so cold starts on OTHER channels
         *  skip it immediately instead of re-paying the 3-strike
         *  per-channel discovery cost (~15 s of "trying to connect") every
         *  time. Channels whose ONLY resolvable CDN is this family still
         *  play via resolveStream's clear-blacklist-and-race-everything
         *  dead-end escape. */
        private const val SYSTEMIC_DEAD_SUFFIX: String = "phantemlis.top"

        /** How long one systemic-dead 403 suppresses that family across all
         *  channels. 2 min comfortably covers a channel-surfing session
         *  without permanently blacklisting a family that might heal. */
        private const val SYSTEMIC_DEAD_COOLDOWN_MS: Long = 2L * 60 * 1000

        /** How long a "reachable only via the dead family" observation stops
         *  us from applying the systemic-dead avoid to that channel. Short
         *  enough to re-check for a fresh alternate now and then; long enough
         *  to smooth a whole watch session on a dead-family-only channel. */
        private const val ALTERNATELESS_TTL_MS: Long = 3L * 60 * 1000

        /** How long a persisted systemic-dead observation keeps seeding the
         *  startup cooldown. 7 days: the family is dead for our proxy every
         *  session in practice, but if it ever heals for a full week we
         *  stop pre-avoiding it and let it race normally again. */
        private const val SYSTEMIC_DEAD_MEMORY_MS: Long = 7L * 24 * 60 * 60 * 1000

        private const val PREFS: String = "live_resolver"
        private const val KEY_PHANTEMLIS_DEAD: String = "phantemlis_dead_ms"
        private const val KEY_ALTERNATELESS: String = "alternateless_channels"

        /** How long a channel is remembered as single-CDN across restarts.
         *  Upstream CDN topology changes on the order of days, not minutes,
         *  so a day of memory is safe and re-learned after it lapses. */
        private const val ALTERNATELESS_MEMORY_MS: Long = 24L * 60 * 60 * 1000

        /** Cap on remembered channels — keeps the pref a fixed small size. */
        private const val MAX_ALTERNATELESS: Int = 64

        /** Wall-clock until which [SYSTEMIC_DEAD_SUFFIX] is globally avoided.
         *  Process-global + volatile: shared across channels, and (unlike
         *  the per-channel [cdnFailures] map) NOT cleared by
         *  [reportSuccess] — a different CDN playing cleanly says nothing
         *  about whether the dead family has healed. */
        @Volatile
        private var systemicDeadUntilMs: Long = 0L

        /** Per-channel failure records age out after this window. Prevents
         *  stale blacklist entries from following a channel around after
         *  the underlying CDN edge has healed. 5 minutes is short enough
         *  to notice recovery but long enough to bridge a typical burst
         *  of failures during a live event's peak traffic. */
        private const val FAILURE_TTL_MS: Long = 5L * 60 * 1000

        /** How long [resolveStream] will wait for a non-xameleon alternate
         *  probe to win before falling back to whichever xameleon result
         *  arrived first. Bumped from 1.2 s to 3 s so JS-captured URLs
         *  (via [JsIframeResolver], typically 2-6 s wall-clock) have a
         *  real chance to beat the fast daddyN → xameleon answer. On
         *  channels where xameleon is blacklisted this window is
         *  effectively unbounded — we keep waiting for any non-xameleon
         *  probe (see acceptFallback + notAvoided in [resolveStream]).
         *  Users where xameleon is healthy see a 3 s ceiling on cold-
         *  start latency but usually much less because vinix (when
         *  available) beats xameleon by ~1 s. */
        private const val PREFER_ALTERNATE_WINDOW_MS: Long = 3_000L

        /** Extract the host from a URL using string parsing — matches
         *  [LiveStreamProxy.hostOf]'s approach and avoids `java.net.URI`'s
         *  known-quirky `.host` behavior on some URL patterns. */
        /** Stream (without its query) -> the page its player runs in and
         *  the page that embeds that one; for [SourceTeacher]. */
        private val playerPages = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

        fun notePlayerPage(stream: String, page: String, referer: String) {
            if (playerPages.size > 200) playerPages.clear()
            playerPages[stream.substringBefore('?')] = page to referer
        }

        /** The player page [stream] was found on; failing that, the last one
         *  found for a stream on the same host (the same source's player). */
        fun playerPageFor(stream: String): Pair<String, String>? =
            playerPages[stream.substringBefore('?')]
                ?: playerPages.entries.lastOrNull { hostFromUrl(it.key) == hostFromUrl(stream) }?.value

        private fun hostFromUrl(url: String): String? =
            url.substringAfter("//", "").substringBefore('/')
                .substringBefore(':').lowercase().takeIf { it.isNotEmpty() }

        /** The 6 alternate PLAYER wrapper paths dlhd.st exposes per channel
         *  (dlhd.st/{path}/stream-{id}.php). Each routes to a different iframe
         *  host and — critically — a different upstream CDN. `stream` and
         *  `watch` share the hamis→xameleon chain, matching daddyN. `plus`
         *  routes via ritzembeds → vinix.inproviszon.st (Cloudflare Nairobi
         *  PoP, ~5 ms from Kenyan ISPs), which is the escape hatch when
         *  xameleon is IP-blocked. The others (`cast`, `casting`, `player`)
         *  use JS-heavy players we can't decode headlessly today but their
         *  target hosts are recorded so a future resolver upgrade can cover
         *  more CDN diversity without touching this file. */
        // 2026-09-13: the wrapper page (now dlive.sx, which dlhd.st
        // redirects to) offers SEVEN players. Measured on channel 8042
        // (Manchester United) while every donis answer pointed at a
        // phantemlis origin returning 503:
        //   /hub/     -> flyembed.click -> epiembeds.online
        //                -> epidd.hundxvision.co.uk   HTTP 200  (WORKS)
        //   /stream/  -> getembed.live (different obfuscation, not decoded)
        //   /cast/ /watch/ /plus/ /casting/ -> just wrap /stream/
        //   /player/  -> HTTP 404 (gone)
        // /hub/ goes first: it is the route that is actually serving.
        /** Starting order, best-first as measured on 2026-10-06: /stream
         *  resolved every channel tested (343, 51, 608, via dembed.top), /watch
         *  some, /plus only some — it now lands on a parked page for most.
         *  It is only a starting point: [pathOrder] puts whichever path last
         *  actually resolved in front, so when the source moves its working
         *  route again — it has twice in a month — one success re-teaches the
         *  order instead of needing an app update. */
        private val PLAYER_PATHS = listOf(
            // dlive.sx's own Player 1-6 order as of 2026-10-07 (/player is
            // back; it 404'd on 10-06). /hub is no longer offered by the site
            // and, for the channels checked, names the dead phantemlis family
            // — kept only as a last resort.
            "stream", "cast", "watch", "plus", "casting", "player", "hub",
        )

        private const val LEADER_KEY = "path_leader"
        @Volatile private var pathLeader: String? = null

        private fun leader(): String? = pathLeader ?: runCatching {
            com.moviebox.tv.App.instance
                .getSharedPreferences(WRAPPER_PREFS, android.content.Context.MODE_PRIVATE)
                .getString(LEADER_KEY, null)
                ?.takeIf { it in PLAYER_PATHS }
                ?.also { pathLeader = it }
        }.getOrNull()

        /** The starting order with the last path that worked moved to the front. */
        fun pathOrder(): List<String> {
            val lead = leader() ?: return PLAYER_PATHS
            return listOf(lead) + PLAYER_PATHS.filter { it != lead }
        }

        /** Called on every successful wrapper resolve. */
        fun noteWinningPath(path: String) {
            if (path == pathLeader || path !in PLAYER_PATHS) return
            pathLeader = path
            android.util.Log.i("LiveDiag", "RESOLVER path leader -> /$path")
            runCatching {
                com.moviebox.tv.App.instance
                    .getSharedPreferences(WRAPPER_PREFS, android.content.Context.MODE_PRIVATE)
                    .edit().putString(LEADER_KEY, path).apply()
            }
        }

        /** Which stream server each wrapper path last led to; kept across
         *  restarts, so a fresh start already knows which paths to put last. */
        private val pathHost = java.util.concurrent.ConcurrentHashMap<String, String>().also { m ->
            runCatching {
                com.moviebox.tv.App.instance
                    .getSharedPreferences(WRAPPER_PREFS, android.content.Context.MODE_PRIVATE)
                    .getString(PATH_HOSTS_KEY, null)?.let { org.json.JSONObject(it) }
                    ?.let { o -> o.keys().forEach { k -> m[k] = o.getString(k) } }
            }
        }
        private const val PATH_HOSTS_KEY = "path_hosts"

        private fun notePathHost(path: String, stream: String) {
            val host = hostFromUrl(stream) ?: return
            if (pathHost.put(path, host) == host) return
            runCatching {
                com.moviebox.tv.App.instance
                    .getSharedPreferences(WRAPPER_PREFS, android.content.Context.MODE_PRIVATE)
                    .edit().putString(PATH_HOSTS_KEY, org.json.JSONObject(pathHost as Map<*, *>).toString()).apply()
            }
        }

        /** True when every path we know of leads to a server that is refusing
         *  us or has us waiting: then no other route can help, and waiting is
         *  all that is left. While one path still leads elsewhere (ESPN on
         *  hdm1 when the main server refused, 2026-11-14), it is worth trying. */
        fun allRoutesRefused(): Boolean {
            // Most paths must be known first: a fresh start that has only
            // been to the refusing server would otherwise call that "every
            // route" (Cinemax was paused that way, 2026-11-18).
            val known = PLAYER_PATHS.mapNotNull { pathHost[it] }
            if (known.size < PLAYER_PATHS.size - 2) return false
            val refusing = refusingHosts()
            return known.all { it in refusing }
        }

        /** Server -> channel -> when it refused that channel's playlist. */
        private val refusals =
            java.util.concurrent.ConcurrentHashMap<String, java.util.concurrent.ConcurrentHashMap<String, Long>>()
        /** Servers refusing every channel, until when. */
        private val refusingUntil = java.util.concurrent.ConcurrentHashMap<String, Long>()
        /** How many times in a row each server was found refusing: the hold
         *  doubles each time (30 min, 1 h, 2 h, 4 h, 8 h). */
        private val refusingStreak = java.util.concurrent.ConcurrentHashMap<String, Int>()
        private const val KEY_REFUSING = "refusing_hosts"
        private const val REFUSING_MAX_MS = 8 * 3600_000L

        /** Kept across restarts: the TV is switched off and on all day, and
         *  each start learned again, by being refused on two channels, that
         *  the main server refuses everything (it has since 2026-11-14). */
        private val refusingLoaded = java.util.concurrent.atomic.AtomicBoolean(false)

        private fun loadRefusing() {
            if (!refusingLoaded.compareAndSet(false, true)) return
            runCatching {
                val now = System.currentTimeMillis()
                App.instance.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .getString(KEY_REFUSING, "").orEmpty()
                    .split(';').forEach { e ->
                        val f = e.split('|')
                        if (f.size == 3 && f[0].isNotBlank()) {
                            val until = f[1].toLongOrNull() ?: return@forEach
                            f[2].toIntOrNull()?.let { refusingStreak[f[0]] = it }
                            if (until > now) refusingUntil[f[0]] = until
                        }
                    }
            }
        }

        private fun saveRefusing() {
            runCatching {
                val hosts = refusingStreak.keys + refusingUntil.keys
                val value = hosts.joinToString(";") { h ->
                    "$h|${refusingUntil[h] ?: 0L}|${refusingStreak[h] ?: 0}"
                }
                App.instance.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                    .edit().putString(KEY_REFUSING, value).apply()
            }
        }
        private const val REFUSALS_WINDOW_MS = 10 * 60_000L
        private const val REFUSING_FOR_MS = 30 * 60_000L

        /** [host] refused [channelId]'s playlist (401/403, not a "wait"). Two
         *  different channels within [REFUSALS_WINDOW_MS] and the server is
         *  taken to be refusing us as a whole: its paths go last for
         *  [REFUSING_FOR_MS] (see [playerPathsFor]). */
        fun noteRefused(host: String, channelId: String) {
            val now = System.currentTimeMillis()
            val seen = refusals.getOrPut(host) { java.util.concurrent.ConcurrentHashMap() }
            seen[channelId] = now
            seen.values.removeIf { now - it > REFUSALS_WINDOW_MS }
            loadRefusing()
            if (seen.size >= 2 && (refusingUntil[host] ?: 0L) < now) {
                val streak = (refusingStreak[host] ?: 0) + 1
                refusingStreak[host] = streak
                val forMs = (REFUSING_FOR_MS shl (streak - 1).coerceAtMost(4)).coerceAtMost(REFUSING_MAX_MS)
                refusingUntil[host] = now + forMs
                saveRefusing()
                android.util.Log.w(
                    "LiveDiag",
                    "RESOLVER $host refuses every channel — routes to it go last for " +
                        "${forMs / 60_000} min (refusing $streak time(s) in a row)",
                )
            }
        }

        /** [host] served a playlist: whatever it was refusing, it isn't now. */
        fun noteServed(host: String) {
            loadRefusing()
            refusals.remove(host)
            val was = refusingUntil.remove(host) != null
            if (refusingStreak.remove(host) != null || was) saveRefusing()
            if (was) android.util.Log.i("LiveDiag", "RESOLVER $host serves again")
        }

        /** Servers refusing every channel, or having us wait: routes to them
         *  go last and their answers are skipped while another can answer. */
        fun refusingHosts(): Set<String> {
            loadRefusing()
            val now = System.currentTimeMillis()
            refusingUntil.entries.removeIf { it.value < now }
            return refusingUntil.keys.toSet() + HostGate.heldHosts()
        }

        /** How many wrapper paths the first pass may fetch. ONE.
         *
         *  The host trickles these pages at ~13 KB/s and that rate is shared,
         *  so parallelism is self-defeating: measured on the TV, two paths at
         *  once each ran past a 30 s ceiling and BOTH failed
         *  ("dlhd:plus 30003ms wrapper InterruptedIOException"), while the
         *  same page alone completes in ~15 s. Racing six, as before, gave
         *  each ~2 KB/s and nothing ever finished — six simultaneous failures,
         *  then "source DOWN", then a channel that will not start. Fetch one,
         *  finish it, only then try another. The last-resort pass still opens
         *  up. */
        private const val PATHS_PER_FIRST_PASS = 1

        /** How long a route that served a non-existent stream is skipped
         *  for that channel. Long enough to cover a viewing session, short
         *  enough that a fixed route is picked up again the same evening. */
        private const val DEAD_ROUTE_TTL_MS = 20 * 60_000L

        /** epiembeds-style obfuscation: `var _x=[n,n,...],_k=63,_s=225;`
         *  decoded as `((n ^ k) - s + 256) & 255` and eval'd. The decoded
         *  source contains the m3u8 URL literally. */
        private val XOR_ARRAY_RE = Regex(
            """=\[([0-9,\s]{40,})\],\s*_?\w+=(\d+),\s*_?\w+=(\d+)""",
        )

        /** Any iframe src, absolute or relative. [IFRAME_RE] only matches
         *  absolute URLs, which is why players that iframe a relative
         *  `/stream/stream-N.php` were silently skipped. */
        private val ANY_IFRAME_RE = Regex(
            """<iframe[^>]+src=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE,
        )

        /** `<iframe src="...">` src attribute — first match only. Used both
         *  to pull the resolver iframe out of a dlhd.st player wrapper AND
         *  as a sanity guard: an iframe pointing back at dlhd.st itself is
         *  a placeholder, not a real backend. */
        private val IFRAME_RE = Regex(
            """<iframe[^>]+src="(https?://[^"]+)"""",
            RegexOption.IGNORE_CASE,
        )

        /** Literal `.m3u8` URL in an iframe body. Some resolvers (notably
         *  ritzembeds.pages.dev serving the /plus/ path) embed the master
         *  manifest URL as a plain https string instead of base64-encoding
         *  it, so the atob path misses them. Regex is deliberately greedy
         *  to capture the whole URL including its query string / signed
         *  token. */
        private val M3U8_DIRECT_RE = Regex(
            """https?://[a-z0-9.-]+/[^\s"']*\.m3u8[^\s"']*""",
            RegexOption.IGNORE_CASE,
        )

        /** Hardcoded fallback list, most-recently-confirmed first. dlhd
         *  rotates this domain periodically (each entry was the
         *  authoritative resolver until it was replaced):
         *    - hamis.romponalis.st            (current, captured 2026-06-23)
         *    - donis.jimpenopisonline.online  (NXDOMAIN since 2026-06)
         *  Older entries kept as last-ditch fallbacks. The dynamic
         *  scrape in discoverHostFromDlhd() is what handles future
         *  rotations without a code change. */
        private val KNOWN_HOSTS = listOf(
            "hamis.romponalis.st",
            "donis.jimpenopisonline.online",
        )

        /** Captures the resolver host from the daddyN URL dlhd writes
         *  into stream-X.php's HTML. Expects a hostname (letters,
         *  digits, dots, hyphens) followed by /premiumtv/daddyN.php. */
        private val HOST_DISCOVERY_RE = Regex(
            """https?://([a-z0-9.-]+)/premiumtv/daddy\d*\.php""",
            RegexOption.IGNORE_CASE,
        )

        /** First `window.atob('...')` in the donis player HTML. Multiple
         *  atob() calls exist (ad-related); always take the first one. */
        private val B64_RE =
            Regex("""window\.atob\(\s*['"]([A-Za-z0-9+/=]+)['"]\s*\)""")

        /** Real Chrome-Android UA. ExoPlayer's default UA gets 403'd; donis
         *  is sensitive to this even though the catalog CDN isn't. */
        private const val CHROME_ANDROID_UA =
            "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

        /**
         * Client for the player-wrapper and embed PAGE fetches only.
         *
         * [defaultClient]'s 3 s call ceiling was set when these pages were
         * small ("/plus paths in ~1.5-2 s"). The wrappers now weigh ~640 KB
         * (chat + ad payload) and took 3-8 s to fetch, so every player route
         * died at the ceiling before its iframe was even read — the resolver
         * never reached a working CDN and fell back to the dead one. The
         * donis endpoint keeps the tight client; only these page walks get
         * room. 8 s still fits inside the proxy's 10 s resolve budget with
         * ~2 s left for the master fetch.
         */
        /** Where the wrapper pages live today. Treat it as a hint.
         *
         *  Measured 2026-09-26, and it explains "the stream just stops":
         *  `dlhd.st/plus/stream-343.php` now 301s TWICE before landing on
         *  dlive.sx, and the page is 644 KB (168 KB gzipped) that the site
         *  trickles out — ttfb 4.1 s, complete at 15.7 s — with the <iframe>
         *  deliberately at the very END (byte 644146 of 644578), so there is
         *  nothing to abort early on. Against an 8 s call ceiling and 3 s per
         *  connect, all six paths died with SocketTimeoutException at ~3 s:
         *  "RESOLVER ch=343 FAILED — all daddy x all player paths", then
         *  "source DOWN after 5 consecutive failures", and the channel never
         *  started. Learning the final host once removes two connects per
         *  attempt, six attempts per channel. */
        private const val WRAPPER_SEED = "https://dlhd.st"
        private const val WRAPPER_PREFS = "live_host"
        private const val WRAPPER_KEY = "wrapper_base"

        @Volatile private var wrapperBase: String? = null

        fun wrapperBase(): String = wrapperBase
            ?: runCatching {
                com.moviebox.tv.App.instance
                    .getSharedPreferences(
                        WRAPPER_PREFS, android.content.Context.MODE_PRIVATE,
                    )
                    .getString(WRAPPER_KEY, null)
                    ?.takeIf { it.startsWith("https://") }
                    ?.also { wrapperBase = it }
            }.getOrNull()
            ?: WRAPPER_SEED

        /** Follow the wrapper host's redirects once and remember where they
         *  land. Blocking — call from IO, never the main thread. */
        fun refreshWrapperBase() {
            runCatching {
                val req = Request.Builder().url(wrapperBase() + "/")
                    .header("User-Agent", CHROME_ANDROID_UA)
                    .get().build()
                // The body is not read: closing the response aborts the
                // transfer, which matters when the page is this big.
                playerClient().newCall(req).execute().use { r ->
                    val landed = "https://" + r.request.url.host
                    if (landed != wrapperBase) {
                        wrapperBase = landed
                        android.util.Log.i("LiveDiag", "wrapper base -> $landed")
                        com.moviebox.tv.App.instance
                            .getSharedPreferences(
                                WRAPPER_PREFS, android.content.Context.MODE_PRIVATE,
                            )
                            .edit().putString(WRAPPER_KEY, landed).apply()
                    }
                }
            }
        }

        /** Budget for a resolve nobody is waiting on — the pre-resolve that
         *  runs before the player exists.
         *
         *  The 9 s playback budget is about not making a viewer wait, and it
         *  is right for the serving path: ExoPlayer is on the other end of
         *  the proxy socket. But applying it to the PRE-resolve made it
         *  useless the moment the source slowed down: a page walk that
         *  genuinely needs ~16 s can never finish in 9 s, so the cache stayed
         *  empty, the player started cold, and the channel failed. Nothing is
         *  waiting here, so wait properly. */
        const val PATIENT_RESOLVE_BUDGET_MS = 60_000L

        /** Longest a single resolve may run before the caller moves on.
         *  Sits under LiveStreamProxy.ENSURE_CACHED_TIMEOUT_MS (14 s) so the
         *  master + inner fetches still have room inside that ceiling. */
        private const val RESOLVE_BUDGET_MS = 9_000L

        /** The playback-path budget, for callers that need to name it. */
        const val RESOLVE_BUDGET_MS_DEFAULT = RESOLVE_BUDGET_MS

        /**
         * Probing gets longer than playback does.
         *
         * The 9 s playback budget is about not making a stalled viewer wait.
         * Applying it to PROBES was a mistake that defeated the feature it
         * feeds: measured on a congested match, every sibling aborted on it
         * (8.0 s, 9.4 s, 9.8 s, 8.0 s), so not one of 54 feeds could be
         * measured, auto-switch concluded "nothing clears headroom 1.3 among
         * 54" and rested — while the viewer stalled 37% of the time. A probe
         * runs in the background; it can afford to wait for an answer.
         */
        const val PROBE_RESOLVE_BUDGET_MS = 20_000L

        private fun playerClient(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(HostGate)
            // Measured against the live source on 2026-09-26: two redirects,
            // ttfb 4.1 s, body complete at 15.7 s (168 KB gzipped, 644 KB
            // raw), iframe at the very end so the whole body is required.
            // The old 3 s/7 s/8 s ceilings could not fit that under any
            // conditions — every path timed out at ~3 s and the channel
            // reported "source DOWN". These ceilings are what the request is
            // ALLOWED to take, not what it usually takes; a healthy source
            // still answers in ~1.5-2 s and the resolve budget, not this,
            // decides when we stop waiting.
            .connectTimeout(8, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(40, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(45, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .followSslRedirects(true)
            .build()

        private fun defaultClient(): OkHttpClient = OkHttpClient.Builder()
            .addInterceptor(HostGate)
            // Tight timeouts: the resolver now races 11 candidates (5 daddyN
            // + 6 PLAYER paths) via [awaitFirstNonNull], so total resolve time
            // is bounded by the FASTEST successful probe — not the slowest.
            // ExoPlayer's socket timeout on the localhost proxy is ~10 s, so
            // resolveStream must finish well inside that. Previously the 14 s
            // callTimeout meant a single stuck endpoint could hold up the
            // whole race, and playback died before any URL was returned. A
            // 5 s call timeout leaves plenty of headroom for legitimate
            // signed-URL fetches (~1-3 s) while cutting off dead branches
            // fast; if all 11 probes hang for 5 s, we still return null in
            // time for ExoPlayer's own retry to kick in.
            // 3 s call ceiling per probe — dropped from 5 s because
            // the LiveStreamProxy's [ENSURE_CACHED_TIMEOUT_MS] is 7 s AND
            // has to also cover parseMaster (~0.5-1.5 s). With 5 s per
            // probe, a resolver race that had to fall through to a slow
            // player-path (6-7 s wall clock) would leave < 1 s for
            // parseMaster and the proxy would return 503 to ExoPlayer
            // before the cache was actually populated. 3 s is enough for
            // any HEALTHY probe (hamis daddyN responds in ~800 ms, /plus
            // paths in ~1.5-2 s); a probe that hasn't completed in 3 s
            // was going to fail anyway.
            .connectTimeout(2, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
            // Follow donis -> Cloudflare redirects but not endlessly.
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
    }
}
