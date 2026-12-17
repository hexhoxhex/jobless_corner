package com.moviebox.tv.net

import com.moviebox.tv.data.Dub
import com.moviebox.tv.data.PlayInfo
import com.moviebox.tv.data.Quality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

/**
 * 7Movies (7movies.ac) — TMDB-keyed HLS from several servers.
 *
 * The site hosts no video. Its player is the vidrift embed, which asks its
 * own API for streams; that API answers plain HTTP (no Cloudflare check, no
 * cookies, measured 2026-10-11):
 *
 *   GET /api/boot/{movie/<tmdb> | tv/<tmdb>/<s>/<e>}  -> meta.playbackToken
 *       (signed, per episode, ~12 h) and meta.evionUrl (a partner playlist,
 *       often ""). A title it has blocked answers 451.
 *   GET /api/source/<same>?token=…&provider=<server>   -> streams[].
 *
 * Servers:
 *   - Vela: 1080p / 720p / 480p H.264 as three separate playlists (no master,
 *     so no adaptation) through vidrift's relay. 15-29 Mbps measured. Its
 *     lookup is slow the first time an episode is asked for (~9 s) and fast
 *     after (~1.3 s), so the next episode is warmed while one plays ([warm]).
 *   - Titan: one 720p H.264 playlist, direct; films come multi-audio. Answers
 *     in 1-2 s, so it is asked alongside Vela and starts playback when Vela
 *     hasn't answered within [VELA_HEAD_START_MS].
 *   - Orion: adaptive, HEVC only, on MovieBox's own CDN — skipped on a device
 *     without an HEVC decoder.
 *   - Lyra: was 502 on 2026-10-11; kept in case it comes back.
 *   - Evion: the partner playlist from boot.
 *
 * Every link is checked with [StreamProbe] before it is offered, so a server
 * whose links don't play is skipped rather than counted as a success.
 * None of the servers carries subtitles for films; Repository attaches
 * OpenSubtitles tracks.
 *
 * The site's player code changes almost daily (a server was removed on the
 * day this was written), so expect breakage; the remote provider config can
 * switch this source off without a release.
 */
object SevenMovies {

    const val PREFIX = "7m:"

    private const val BASE = "https://embed.vidrift.net"
    private const val TAG = "SevenMovies"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    /** What vidrift's own player page sends. Its CDNs answered without them
     *  on 2026-10-11, but these are what a viewer's browser would send. */
    private val STREAM_HEADERS = mapOf("Referer" to "$BASE/", "Origin" to BASE)

    /** Mirrors MainViewModel.DEFAULT_QUALITY. */
    private const val APP_DEFAULT_QUALITY = 720

    /** How long Vela, the better stream, gets before Titan starts playback. */
    private const val VELA_HEAD_START_MS = 3_500L
    /** How long, after Vela's head start, to wait for Orion's language
     *  list (it usually answers with the others). */
    private const val ORION_LIST_WAIT_MS = 2_500L

    /** Stop trying more servers once this much time has gone, so the next
     *  source in the chain still gets its turn. */
    private const val BUDGET_MS = 22_000L

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** For [warm]: nobody waits on it, and Vela's first lookup of an
     *  episode can take longer than [client] allows. */
    private val warmClient: OkHttpClient = client.newBuilder()
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    /** For [warm]: lookups nobody waits on. */
    private val background = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val warmed = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** Tokens (per episode, valid ~12 h) and the Vela answer fetched by
     *  [warm], so the next episode skips both lookups when it starts. */
    private class Kept<T>(val value: T, val at: Long = android.os.SystemClock.elapsedRealtime()) {
        fun fresh(maxAgeMs: Long) = android.os.SystemClock.elapsedRealtime() - at < maxAgeMs
    }
    private val tokens = java.util.concurrent.ConcurrentHashMap<String, Kept<JSONObject>>()
    /** path -> (server, its answer), fetched by [warm]. */
    private val warmKept = java.util.concurrent.ConcurrentHashMap<String, Pair<String, Kept<JSONObject>>>()

    /**
     * The server that played a series' last episode ("tv/1434" -> "titan").
     *
     * The servers don't all number a season the same way: for Family Guy
     * season 13, Vela's episode 7 is Titan's (and TMDB's) episode 6 — Vela
     * counts the hour-long first episode as two (checked frame by frame,
     * 2026-10-25). Episode 6 played from Titan, episode 7 came from Vela
     * (always warmed), and the viewer got episode 6 again; switching the
     * other way skips one. Each server numbers consistently with itself, so
     * a run of episodes stays on the server it started on.
     */
    private val lastServer = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Servers to leave out, for tests (remote: POST /api/debug/7mskip). */
    @Volatile var debugSkip: Set<String> = emptySet()

    private fun titleKeyOf(path: String) = path.split('/').take(2).joinToString("/")
    private const val TOKEN_KEEP_MS = 60 * 60_000L
    private const val VELA_KEEP_MS = 10 * 60_000L

    /** Boot's meta for [path], from memory when recent. */
    private suspend fun bootMeta(path: String): JSONObject? {
        tokens[path]?.takeIf { it.fresh(TOKEN_KEEP_MS) }?.let { return it.value }
        val meta = fetchJson("$BASE/api/boot/$path")?.optJSONObject("meta") ?: return null
        if (meta.optString("playbackToken").isNotBlank()) tokens[path] = Kept(meta)
        return meta
    }

    private val hevc: Boolean by lazy {
        runCatching {
            android.media.MediaCodecList(android.media.MediaCodecList.REGULAR_CODECS)
                .codecInfos.any { info ->
                    !info.isEncoder &&
                        info.supportedTypes.any { it.equals("video/hevc", true) }
                }
        }.getOrDefault(false)
    }

    private fun pathOf(tmdbId: Int, season: Int, episode: Int) =
        if (season > 0) "tv/$tmdbId/$season/$episode" else "movie/$tmdbId"

    /** Resolve a TMDB id to a playable stream. [season]/[episode] of 0 means
     *  "movie". Null when no server has a link that plays. Subtitles are
     *  attached by the caller (Repository), which can key them by IMDb id. */
    suspend fun resolvePlay(
        tmdbId: Int,
        season: Int,
        episode: Int,
        title: String,
        resolution: String = "best",
        /** An audio language other than the original, when the viewer
         *  picked one: Orion lists a copy per language. */
        dub: String = "Original",
    ): PlayInfo? {
        val path = pathOf(tmdbId, season, episode)
        val found = findStream(path, title, season, episode, resolution, dub) ?: return null
        // The title's own language ("en"), from boot, so the player can tell
        // a dub from the original: Vela's "Original" Truman Show was Hindi
        // (2026-12-17).
        val info = bootMeta(path)?.optString("lang")?.trim()?.lowercase()
            ?.takeIf { it.length in 2..3 }
            ?.let { found.copy(originalLanguage = it) } ?: found
        // The languages it comes in, for the player's audio menu: 7Movies
        // never said, so the menu offered none and a pick asked for
        // something that wasn't there.
        val dubs = knownDubs[path].orEmpty()
        if (dubs.isEmpty() || info.dubs.isNotEmpty()) return info
        return info.copy(
            dubs = listOf(Dub("Original", "original", true)) +
                dubs.map { Dub(it, it.lowercase(), false) },
        )
    }

    /** Languages Orion listed for each episode or film, by path. */
    private val knownDubs = java.util.concurrent.ConcurrentHashMap<String, List<String>>()

    /** Ask for an episode's streams without playing it, so vidrift has
     *  them ready when the viewer gets there (the first lookup of an episode
     *  takes ~9 s, the next ~1.3 s) — from the server playing this series
     *  (see [lastServer]), Vela when there is none yet. Once per episode
     *  per run. */
    fun warm(tmdbId: Int, season: Int, episode: Int) {
        val path = pathOf(tmdbId, season, episode)
        if (!warmed.add(path)) return
        val server = lastServer[titleKeyOf(path)] ?: "vela"
        if (server == "orion" && !hevc) return
        background.launch {
            val token = bootMeta(path)?.optString("playbackToken")
                ?.takeIf { it.isNotBlank() } ?: return@launch
            // BigBang's link comes with boot: nothing more to ask for.
            if (server == "bigbang") return@launch
            val answer = fetchJson(sourceUrl(path, token, server), warmClient)
            val ok = answer?.optBoolean("success") == true
            if (ok) warmKept[path] = server to Kept(answer!!)
            android.util.Log.i(TAG, "warmed $path from $server: $ok")
        }
    }

    private fun sourceUrl(path: String, token: String, server: String) =
        "$BASE/api/source/$path?token=${enc(token)}&provider=$server" +
            "&hevc=${if (hevc) 1 else 0}"

    private suspend fun findStream(
        path: String, title: String, season: Int, episode: Int, resolution: String,
        dub: String = "Original",
    ): PlayInfo? = coroutineScope {
        val started = android.os.SystemClock.elapsedRealtime()
        fun spent() = android.os.SystemClock.elapsedRealtime() - started
        val meta = bootMeta(path) ?: return@coroutineScope null
        val token = meta.optString("playbackToken").takeIf { it.isNotBlank() } ?: run {
            android.util.Log.w(TAG, "$path: no playback token")
            return@coroutineScope null
        }
        var dubbed: PlayInfo? = null

        // A language the viewer asked for: Orion's copy in it, when it has
        // one and this TV plays Orion (HEVC). Otherwise the usual original,
        // and the player says the language isn't there.
        if (isDub(dub) && hevc) {
            val list = fetchJson(sourceUrl(path, token, "orion"))
            dubNames(list).takeIf { it.isNotEmpty() }?.let { knownDubs[path] = it }
            val streams = list?.optJSONArray("streams")
            val match = (0 until (streams?.length() ?: 0)).mapNotNull { streams?.optJSONObject(it) }
                .firstOrNull { it.optString("name").substringAfter('·').trim().equals(dub, true) }
            val raw = match?.let { it.optString("url").ifBlank { it.optString("proxyUrl") } }
            if (!raw.isNullOrBlank()) {
                val url = if (raw.startsWith("/")) BASE + raw else raw
                if (withContext(Dispatchers.IO) { StreamProbe.check(url, STREAM_HEADERS) } != null) {
                    android.util.Log.i(TAG, "$path via orion in $dub, as asked, in ${spent()} ms")
                    return@coroutineScope playInfo(
                        url, "Auto", listOf(Quality("Auto", url)), dub, title, season, episode,
                    )
                }
            }
            android.util.Log.i(TAG, "$path: no $dub copy that plays — the original instead")
        }
        val titleKey = titleKeyOf(path)

        // BigBang first: one adaptive playlist in which every language is
        // its own named audio track (English the default), with subtitles
        // in ~35 languages, H.264 up to 1080p, 8-15 Mbit/s per chunk
        // (2026-12-17). The other servers each carry ONE language and say
        // little about which: Vela's "Original" Truman Show was a Hindi
        // dub. A series already running on another server stays there,
        // since servers can number a season differently (see [lastServer]).
        val runningOn = lastServer[titleKey].takeIf { season > 0 }
        if ((runningOn == null || runningOn == "bigbang") && !isDub(dub)) {
            bigBang(meta, title, season, episode)?.let { info ->
                android.util.Log.i(TAG, "$path via bigbang in ${spent()} ms")
                lastServer[titleKey] = "bigbang"
                return@coroutineScope info
            }
        }

        /** The server's stream if it plays and isn't a dub; a dub is kept
         *  aside in [dubbed] as a last resort. */
        suspend fun consider(server: String, data: JSONObject?): PlayInfo? {
            if (server in debugSkip) return null
            if (data == null || !data.optBoolean("success")) {
                android.util.Log.i(TAG, "$path $server: nothing")
                return null
            }
            val streams = data.optJSONArray("streams") ?: return null
            val entries = (0 until streams.length()).mapNotNull { i ->
                val s = streams.optJSONObject(i) ?: return@mapNotNull null
                val raw = s.optString("url").ifBlank { s.optString("proxyUrl") }
                if (raw.isBlank()) null
                else Entry(
                    url = if (raw.startsWith("/")) BASE + raw else raw,
                    name = s.optString("name"),
                )
            }
            if (entries.isEmpty()) return null
            val info = withContext(Dispatchers.IO) {
                if (server == "vela") {
                    vela(entries, data.optInt("maxRes", 1080), resolution, title, season, episode)
                } else {
                    oneOf(server, entries, title, season, episode)
                }
            } ?: return null
            // Titan's stream is one TS with a track per language whatever it
            // calls itself (see the note below: "English" held Tamil, Telugu,
            // Hindi, English, in that order), and the player hears the first.
            // Episodes of a series came out in Hindi from it (2026-12-05).
            // Held like any dub: it plays only when nothing else does.
            val held = if (server == "titan" && !isDub(info.selectedDub)) {
                info.copy(selectedDub = "Multi-audio")
            } else info
            if (isDub(held.selectedDub)) {
                if (dubbed == null) dubbed = held
                return null
            }
            android.util.Log.i(
                TAG, "$path via $server (${info.selected}, ${info.selectedDub}) in ${spent()} ms",
            )
            lastServer[titleKeyOf(path)] = server
            return info
        }

        // Vela names no language. For most titles it is the original, but
        // a new release can come from a dubbed copy: VisionQuest S1E1
        // (2026-10-18) played in another language from Vela, while Orion
        // listed Original, Hindi, Tamil, Telugu and more. Orion's list is the
        // tell — when a title has dubs going round, Vela can't be trusted and
        // Orion's "Original" copy (one audio track) goes first.
        //
        // Not Titan, though it calls its stream "English": it is one MPEG-TS
        // with four audio tracks — Tamil, Telugu, Hindi, English, in that
        // order (ffprobe) — and in HLS the player reads only the FIRST audio
        // track of a TS, so the English preference can't reach the English
        // one. It played Tamil.
        //
        // Warmed while the previous episode played: no lookups at all —
        // unless this show is known to have dubs and it was Vela's.
        warmKept.remove(path)?.takeIf { it.second.fresh(VELA_KEEP_MS) }?.let { (server, kept) ->
            if (server != "vela" || titleKey !in dubbedTitles) {
                consider(server, kept.value)?.let { return@coroutineScope it }
            }
        }
        // The server the series has been playing from goes first: another
        // one may number the episodes differently (see [lastServer]).
        lastServer[titleKey]?.takeIf {
            it != "vela" && it != "bigbang" && (it != "orion" || hevc)
        }?.let { server ->
            consider(server, fetchJson(sourceUrl(path, token, server)))
                ?.let { return@coroutineScope it }
            android.util.Log.i(TAG, "$path: $server, which played the last episode, has nothing")
        }
        // Vela and Titan are asked together; Vela gets a head start. Orion's
        // list comes along to tell whether dubs exist.
        val vela: Deferred<JSONObject?> = async { fetchJson(sourceUrl(path, token, "vela")) }
        val titan: Deferred<JSONObject?> = async { fetchJson(sourceUrl(path, token, "titan")) }
        val orion: Deferred<JSONObject?> = async { fetchJson(sourceUrl(path, token, "orion")) }
        val velaEarly = withTimeoutOrNull(VELA_HEAD_START_MS) { vela.await() }
        val orionList = withTimeoutOrNull(ORION_LIST_WAIT_MS) { orion.await() }
        val dubs = dubNames(orionList)
        if (dubs.isNotEmpty()) {
            knownDubs[path] = dubs
            dubbedTitles.add(titleKey)
            android.util.Log.i(
                TAG, "$path: dubs exist (${dubs.joinToString()}) — " +
                    "preferring a copy labelled English or original over Vela",
            )
            if (hevc) consider("orion", orionList)?.let { vela.cancel(); return@coroutineScope it }
            android.util.Log.i(TAG, "$path: Orion's original doesn't play here — falling back to Vela")
        }
        if (velaEarly != null) {
            consider("vela", velaEarly)?.let { titan.cancel(); return@coroutineScope it }
        }
        // A series playing from Vela waits for Vela (and asks once more if
        // it failed — the API answers 502 now and then) before Titan, whose
        // numbering may differ (see [lastServer]).
        if (lastServer[titleKey] == "vela" && velaEarly == null) {
            (consider("vela", vela.await())
                ?: consider("vela", fetchJson(sourceUrl(path, token, "vela"))))
                ?.let { titan.cancel(); return@coroutineScope it }
        }
        if (dubs.isEmpty()) {
            consider("titan", titan.await())?.let { vela.cancel(); return@coroutineScope it }
        }
        if (velaEarly == null) {
            consider("vela", vela.await())?.let { return@coroutineScope it }
        }
        // Atlas (back in the site's list on 2026-12-17): one stream through
        // vidrift's relay, language unnamed, so after the others.
        for (server in listOfNotNull("orion".takeIf { hevc }, "atlas", "lyra")) {
            if (spent() > BUDGET_MS) break
            val data = if (server == "orion" && orionList != null) orionList
                else fetchJson(sourceUrl(path, token, server))
            consider(server, data)?.let { return@coroutineScope it }
        }
        // Ready-made links boot can name: the partner libraries (Evion for
        // series, Vexon for films) and the site's own copy ("selfhost", an
        // MP4 file or a playlist as selfhostKind says). Empty for most
        // titles on 2026-12-17.
        for (field in listOf("evionUrl", "vexonUrl", "selfhostUrl")) {
            val url = meta.optString(field).trim().takeIf { it.startsWith("http") } ?: continue
            if (spent() > BUDGET_MS) break
            val kind = withContext(Dispatchers.IO) { StreamProbe.check(url, STREAM_HEADERS) }
                ?: continue
            val name = field.removeSuffix("Url")
            android.util.Log.i(TAG, "$path via $name ($kind) in ${spent()} ms")
            return@coroutineScope playInfo(
                url, "Auto", listOf(Quality("Auto", url)), "Original", title, season, episode,
            ).copy(hls = kind == "hls")
        }
        dubbed?.let { android.util.Log.i(TAG, "$path: only a dub (${it.selectedDub})") }
        dubbed
    }

    private data class Entry(val url: String, val name: String)

    /**
     * BigBang, named in boot (`bigbangUrl`, `bigbangFallback`, `bigbangCodec`,
     * `bigbangSubtitles`), new on 2026-12-17. Its master playlist lists the
     * audio as EXT-X-MEDIA tracks with a NAME and no LANGUAGE ("English"
     * DEFAULT=YES, "Hindi", "Spanish", ...), so the player starts on the
     * default and the audio menu offers the rest by name. Its chunks are
     * fMP4 served as image/jpeg; the player sniffs them fine.
     */
    private suspend fun bigBang(
        meta: JSONObject, title: String, season: Int, episode: Int,
    ): PlayInfo? {
        if ("bigbang" in debugSkip) return null
        val codec = meta.optString("bigbangCodec").lowercase()
        if ((codec.contains("hevc") || codec.contains("265")) && !hevc) return null
        val urls = listOf(meta.optString("bigbangUrl"), meta.optString("bigbangFallback"))
            .map { it.trim() }.filter { it.startsWith("http") }.distinct()
        for (url in urls) {
            if (withContext(Dispatchers.IO) { StreamProbe.check(url, STREAM_HEADERS) } == null) {
                android.util.Log.w(TAG, "bigbang: the stream refused us (${url.substringAfterLast('?')})")
                continue
            }
            return playInfo(url, "Auto", listOf(Quality("Auto", url)), "Original",
                title, season, episode)
                .copy(captions = bigBangSubtitles(meta.optJSONArray("bigbangSubtitles")))
        }
        return null
    }

    /** BigBang's subtitle files (WebVTT), timed for its own video. Labels
     *  come as "English [CC] · BigBang", sometimes with the dot mis-encoded. */
    private fun bigBangSubtitles(list: org.json.JSONArray?): List<com.moviebox.tv.data.CaptionTrack> {
        if (list == null) return emptyList()
        return (0 until list.length()).mapNotNull { i ->
            val o = list.optJSONObject(i) ?: return@mapNotNull null
            val url = o.optString("url").takeIf { it.startsWith("http") } ?: return@mapNotNull null
            val lang = o.optString("lang").trim().ifBlank { return@mapNotNull null }
            val name = o.optString("label").substringBefore('·').replace("Â", "")
                .replace("BigBang", "").trim().ifBlank { lang.uppercase() }
            com.moviebox.tv.data.CaptionTrack(code = lang, name = name, url = url)
        }.distinctBy { it.code }
    }

    /** Dubbed languages a server's answer lists ("Orion · Hindi" -> Hindi). */
    private fun dubNames(data: JSONObject?): List<String> {
        val streams = data?.optJSONArray("streams") ?: return emptyList()
        return (0 until streams.length()).mapNotNull { i ->
            streams.optJSONObject(i)?.optString("name")
                ?.takeIf { isDub(it) }
                ?.substringAfter('·')?.trim()
                ?.ifBlank { null }
        }.distinct()
    }

    /** Titles ("tv/213375") seen with dubs, so a warmed Vela stream for
     *  their next episode isn't used without the check. */
    private val dubbedTitles: MutableSet<String> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Vela's renditions come highest first (verified from the init
     *  segments on 2026-10-11: 1920x1080, 1280x720, 852x480). There is no
     *  master playlist, so the player can't adapt: start at the app's
     *  default quality unless the viewer picked one; a stall drops to the
     *  next lower one through the player's quality fallback. */
    private fun vela(
        entries: List<Entry>, maxRes: Int, resolution: String,
        title: String, season: Int, episode: Int,
    ): PlayInfo? {
        val ladder = listOf(2160, 1080, 720, 480, 360, 240)
            .filter { it <= (if (maxRes > 0) maxRes else 1080) }
        val qualities = entries.take(ladder.size).mapIndexed { i, e ->
            Quality("${ladder[i]}P", e.url)
        }
        if (qualities.isEmpty()) return null
        val want = when {
            resolution.equals("best", true) -> Int.MAX_VALUE
            else -> resolution.filter(Char::isDigit).toIntOrNull() ?: APP_DEFAULT_QUALITY
        }
        fun height(q: Quality) = q.label.filter(Char::isDigit).toIntOrNull() ?: 0
        val first = qualities.filter { height(it) <= want }.maxByOrNull(::height)
            ?: qualities.minByOrNull(::height)!!
        // The chosen rendition first, then the others, nearest first.
        val order = listOf(first) + qualities.filter { it != first }
            .sortedBy { kotlin.math.abs(height(it) - height(first)) }
        for (q in order) {
            val url = q.mediaUrl ?: continue
            if (StreamProbe.check(url, STREAM_HEADERS) == null) {
                android.util.Log.w(TAG, "vela ${q.label}: the stream refused us")
                continue
            }
            return playInfo(url, q.label, qualities, "Original", title, season, episode)
        }
        return null
    }

    /** Servers that answer with one stream per audio language: the original
     *  or English one, else the first that plays (held as a dub). */
    private fun oneOf(
        server: String, entries: List<Entry>, title: String, season: Int, episode: Int,
    ): PlayInfo? {
        val ordered = entries.sortedBy { if (isDub(it.name)) 1 else 0 }
        for (e in ordered) {
            if (StreamProbe.check(e.url, STREAM_HEADERS) == null) {
                android.util.Log.w(TAG, "$server ${e.name}: the stream refused us")
                continue
            }
            val language = e.name.substringAfter('·').trim().ifBlank { "Original" }
            return playInfo(e.url, "Auto", listOf(Quality("Auto", e.url)), language,
                title, season, episode)
        }
        return null
    }

    /** A named language other than the original/English one — or several
     *  languages in one stream ("Multi-audio"), held back the same way: it is
     *  one MPEG-TS with an audio track per language and the player hears only
     *  the first, which is often a dub. Tulsa King S1E1 came from Titan's
     *  "Multi-audio" in Hindi (2026-10-17) when Vela was a few seconds slow.
     *  A held stream still plays when nothing else does. */
    private fun isDub(name: String): Boolean {
        val n = name.lowercase()
        if (n.isBlank()) return false
        if (n.contains("multi")) return true
        return !(n.contains("original") || n.contains("english"))
    }

    private fun playInfo(
        url: String, selected: String, qualities: List<Quality>, language: String,
        title: String, season: Int, episode: Int,
    ) = PlayInfo(
        title = title,
        mediaUrl = url,
        selected = selected,
        qualities = qualities,
        captions = emptyList(),
        dubs = emptyList(),
        selectedDub = language,
        season = season,
        episode = episode,
        episodeTitle = title,
        durationSec = 0,
        headers = STREAM_HEADERS,
        hls = true,
    )

    /**
     * Who the API calls say they are, tried in turn. The site's firewall
     * turns away requests that claim to be a browser without being one:
     * on 2026-11-14 every boot call sent as Chrome 131 (and Chrome 142,
     * WebView, Firefox) got its 403 block page, while OkHttp's own name got
     * through — 7Movies had failed every title since the morning. A block
     * page moves on to the next identity, and the one that got through is
     * kept, so a later change of mind on the site's side heals the same way.
     * The streams themselves are not behind that rule.
     */
    private val IDENTITIES = listOf<String?>(null /* OkHttp's own */, UA)
    @Volatile private var identity = 0

    /** GET JSON; cancelling the coroutine cancels the request, so a server
     *  that loses the race doesn't keep the caller waiting. */
    private suspend fun fetchJson(url: String, via: OkHttpClient = client): JSONObject? {
        val start = identity
        for (step in IDENTITIES.indices) {
            val i = (start + step) % IDENTITIES.size
            val (json, blocked) = fetchJsonAs(url, via, IDENTITIES[i])
            if (blocked) continue
            if (i != identity) {
                identity = i
                android.util.Log.i(
                    TAG,
                    "the site lets us in as ${IDENTITIES[i] ?: "the app itself"} now — keeping that",
                )
            }
            return json
        }
        return null
    }

    /** One GET as [ua] (null: OkHttp's own name). The flag is true when the
     *  answer was the site firewall's block page rather than the API's. */
    private suspend fun fetchJsonAs(url: String, via: OkHttpClient, ua: String?): Pair<JSONObject?, Boolean> =
        suspendCancellableCoroutine { cont ->
            val call = via.newCall(
                Request.Builder().url(url)
                    .apply { if (ua != null) header("User-Agent", ua) }
                    .header("Referer", "$BASE/embed2/play")
                    .header("Accept", "application/json")
                    .get().build(),
            )
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) cont.resume(null to false)
                }

                override fun onResponse(call: Call, response: Response) {
                    val answer = response.use { r ->
                        if (!r.isSuccessful) {
                            // 451 "Playback is not available for this title"
                            // is how it refuses a title it has blocked
                            // (Breaking Bad, 2026-10-11).
                            val peek = runCatching { r.peekBody(200).string() }.getOrDefault("")
                            android.util.Log.i(
                                TAG,
                                "${url.substringAfter("/api/").substringBefore('?')}: " +
                                    "HTTP ${r.code} ${peek.take(120)}",
                            )
                            null to (r.code == 403 && peek.trimStart().startsWith("<"))
                        } else {
                            runCatching { JSONObject(r.body?.string().orEmpty()) }.getOrNull() to false
                        }
                    }
                    if (cont.isActive) cont.resume(answer)
                }
            })
        }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}
