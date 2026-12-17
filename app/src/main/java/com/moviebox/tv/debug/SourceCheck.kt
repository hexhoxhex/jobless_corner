package com.moviebox.tv.debug

import com.moviebox.tv.data.PlayInfo
import com.moviebox.tv.data.Repository
import com.moviebox.tv.net.Constants
import com.moviebox.tv.ui.AudioTracks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * Asks every source for a fixed set of titles and records what each one
 * really delivers: a stream that answers, how fast its data comes, and which
 * audio languages it carries.
 *
 * Why (2026-12-17): MovieBox moved its player to an encrypted "play v2" call
 * and 4KHDHub moved its links behind a new redirect on the same day. Both
 * failed for every title they serve, and nothing noticed: the chain fell
 * through to whatever was left, and a viewer asking for an English film got
 * a Hindi copy. Fixing what one viewer happened to see doesn't find that.
 * This does, in one table, without touching what is playing.
 *
 * Run from the remote: POST /api/debug/sourcecheck, then GET it for the
 * table. Runs on its own scope; one run at a time.
 */
object SourceCheck {

    data class Title(
        val title: String,
        val year: Int?,
        val tmdbId: Int,
        val tv: Boolean = false,
        val season: Int? = null,
        val episode: Int? = null,
        /** The title's own language, for reading the audio column. */
        val original: String = "en",
        /** A catalogue id (a title as the app lists it) instead of a TMDB key. */
        val catalogueId: String? = null,
    ) {
        val label get() = if (tv) "$title S${season}E$episode" else "$title (${year ?: "?"})"
        val subjectId get() = catalogueId ?: "tmdb:${if (tv) "tv" else "movie"}:$tmdbId"
    }

    /** Mainstream films and shows across the years, plus originals that
     *  aren't English (where a wrong-language copy is most likely). */
    val TITLES = listOf(
        Title("The Truman Show", 1998, 37165),
        Title("Kung Fu Hustle", 2004, 9470, original = "cn"),
        Title("First Blood", 1982, 1368),
        Title("Home Alone", 1990, 771),
        Title("Forrest Gump", 1994, 13),
        Title("Titanic", 1997, 597),
        Title("The Matrix", 1999, 603),
        Title("Gladiator", 2000, 98),
        Title("Spider-Man", 2002, 557),
        Title("The Dark Knight", 2008, 155),
        Title("Inception", 2010, 27205),
        Title("Oppenheimer", 2023, 872585),
        Title("Inside Out 2", 2024, 1022789),
        Title("Deadpool & Wolverine", 2024, 533535),
        Title("Dune: Part Two", 2024, 693134),
        Title("Spirited Away", 2001, 129, original = "ja"),
        Title("Crouching Tiger, Hidden Dragon", 2000, 146, original = "zh"),
        Title("Parasite", 2019, 496243, original = "ko"),
        Title("RRR", 2022, 579974, original = "te"),
        Title("Breaking Bad", 2008, 1396, tv = true, season = 1, episode = 1),
        Title("Game of Thrones", 2011, 1399, tv = true, season = 1, episode = 1),
        Title("The Office", 2005, 2316, tv = true, season = 2, episode = 1),
        Title("The Big Bang Theory", 2007, 1418, tv = true, season = 2, episode = 3),
        Title("Family Guy", 1999, 1434, tv = true, season = 13, episode = 5),
        Title("Rick and Morty", 2013, 60625, tv = true, season = 1, episode = 1),
        Title("Squid Game", 2021, 93405, tv = true, season = 1, episode = 1, original = "ko"),
        Title("Money Heist", 2017, 71446, tv = true, season = 1, episode = 1, original = "es"),
    )

    data class Row(
        val title: String,
        val source: String,
        val ok: Boolean,
        /** "hls", "file", or empty when nothing came back. */
        val kind: String = "",
        val host: String = "",
        val resolveMs: Long = 0,
        /** Measured over the first ~1 MB of media; 0 when not measured. */
        val mbps: Double = 0.0,
        /** Audio tracks the stream lists ("English", "Hindi"…), or what the
         *  source says it is when the stream doesn't list any. */
        val audio: List<String> = emptyList(),
        val error: String = "",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var job: Job? = null
    @Volatile var startedAt = 0L; private set
    @Volatile var finishedAt = 0L; private set
    @Volatile var total = 0; private set
    private val rows = java.util.Collections.synchronizedList(mutableListOf<Row>())

    val running: Boolean get() = job?.isActive == true

    /**
     * Start a run over [titles] (all when null) and [sources] (all when
     * empty). MovieBox rations free plays, so it is asked only when
     * [withMovieBox]. False when a run is already going.
     */
    fun start(
        titles: List<Title>? = null,
        sources: Set<String> = emptySet(),
        withMovieBox: Boolean = false,
    ): Boolean {
        if (running || judging) return false
        val list = titles ?: TITLES
        val providers = Repository.Provider.entries.filter { p ->
            (sources.isEmpty() || sources.any { it.equals(p.label, true) }) &&
                (withMovieBox || p != Repository.Provider.AONEROOM)
        }
        rows.clear()
        total = list.size * providers.size
        startedAt = System.currentTimeMillis()
        finishedAt = 0L
        job = scope.launch {
            val repo = Repository()
            for (t in list) {
                // The sources of one title side by side: a slow one costs its
                // own time, not everyone's. Titles one after another, so the
                // home connection never carries more than one title's probes.
                coroutineScope {
                    providers.map { p -> async { checkOne(repo, t, p) } }.awaitAll()
                }.forEach { rows.add(it) }
            }
            finishedAt = System.currentTimeMillis()
            android.util.Log.i(TAG, "done: ${rows.count { it.ok }} of ${rows.size} answered")
        }
        return true
    }

    fun stop() { job?.cancel() }

    fun stopVerdicts() { verdictJob?.cancel() }

    private suspend fun checkOne(repo: Repository, t: Title, p: Repository.Provider): Row {
        val t0 = System.currentTimeMillis()
        val info: PlayInfo = try {
            repo.askSource(
                p, t.subjectId, t.title, t.year, t.tv, t.season, t.episode,
            )
        } catch (e: Throwable) {
            if (e is kotlinx.coroutines.CancellationException && !running) throw e
            return Row(
                t.label, p.label, ok = false, resolveMs = System.currentTimeMillis() - t0,
                error = (e.message ?: e.javaClass.simpleName).take(160),
            )
        }
        val resolveMs = System.currentTimeMillis() - t0
        val probe = runCatching { probe(info) }.getOrElse { Probe(error = it.message ?: "probe failed") }
        val audio = probe.audio.ifEmpty {
            buildList {
                if (info.dubs.size > 1) addAll(info.dubs.map { it.name })
                else if (info.selectedDub.isNotBlank()) add(info.selectedDub)
            }
        }
        val row = Row(
            title = t.label, source = p.label,
            ok = probe.kind.isNotEmpty() && probe.error.isEmpty(),
            kind = probe.kind,
            host = info.mediaUrl.toHttpUrlOrNull()?.host.orEmpty(),
            resolveMs = resolveMs, mbps = probe.mbps, audio = audio,
            error = probe.error,
        )
        android.util.Log.i(
            TAG,
            "${row.title} | ${row.source} | ${if (row.ok) "OK" else "FAIL"} ${row.kind} " +
                "${row.host} ${row.resolveMs} ms ${"%.1f".format(row.mbps)} Mbit/s " +
                "audio=${row.audio} ${row.error}",
        )
        return row
    }

    private data class Probe(
        val kind: String = "",
        val mbps: Double = 0.0,
        val audio: List<String> = emptyList(),
        val error: String = "",
    )

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** Fetch the stream the way the player would (same headers) down to the
     *  first piece of media, and time ~1 MB of it. */
    private fun probe(info: PlayInfo): Probe {
        val headers = Constants.mediaHeadersFor(info.headers)
        fun req(u: String) = Request.Builder().url(u).apply {
            headers.forEach { (k, v) -> header(k, v) }
        }
        fun text(u: String): String? = client.newCall(req(u).get().build()).execute().use { r ->
            if (!r.isSuccessful) return@use null
            r.peekBody(512L * 1024).string()
        }
        fun resolve(base: String, ref: String) = base.toHttpUrlOrNull()?.resolve(ref)?.toString()

        var url = info.mediaUrl
        var body = text(url) ?: return Probe(error = "stream refused")
        val trimmed = body.trimStart('﻿', ' ', '\r', '\n', '\t')
        if (trimmed.startsWith("<")) return Probe(error = "stream is a web page")
        val audio = mutableListOf<String>()
        var media = url
        var kind = "file"
        if (trimmed.startsWith("#EXTM3U")) {
            kind = "hls"
            if (trimmed.contains("#EXT-X-STREAM-INF")) {
                for (line in trimmed.lineSequence()) {
                    if (!line.startsWith("#EXT-X-MEDIA:") || !line.contains("TYPE=AUDIO")) continue
                    val name = Regex("NAME=\"([^\"]*)\"").find(line)?.groupValues?.get(1)
                    val lang = Regex("LANGUAGE=\"([^\"]*)\"").find(line)?.groupValues?.get(1)
                    audio.add(listOfNotNull(name, lang?.let { "[$it]" }).joinToString(" "))
                }
                val variant = trimmed.lineSequence().map { it.trim() }
                    .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                    ?.let { resolve(url, it) } ?: return Probe(kind, error = "no variant")
                url = variant
                body = text(url) ?: return Probe(kind, audio = audio, error = "variant refused")
            }
            // A few segments in, not the first: an intro card is often a
            // tiny file on a different host.
            val segs = body.lineSequence().map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }.toList()
            if (segs.isEmpty()) return Probe(kind, audio = audio, error = "empty playlist")
            media = resolve(url, segs[minOf(5, segs.size - 1)])
                ?: return Probe(kind, audio = audio, error = "bad segment link")
        }
        val t0 = System.nanoTime()
        var got = 0L
        val ok = client.newCall(req(media).header("Range", "bytes=0-1048575").get().build())
            .execute().use { r ->
                if (!r.isSuccessful) return@use false
                val src = r.body?.source() ?: return@use false
                val buf = okio.Buffer()
                while (got < 1_048_576) {
                    val n = src.read(buf, 65_536)
                    if (n < 0) break
                    got += n
                    buf.clear()
                }
                true
            }
        val secs = (System.nanoTime() - t0) / 1e9
        if (!ok) return Probe(kind, audio = audio, error = "media refused")
        if (got < 4096) return Probe(kind, audio = audio, error = "media only $got bytes")
        return Probe(kind, mbps = got * 8 / 1e6 / secs, audio = audio)
    }

    // ---- Verdicts: what a viewer of each title actually ends up hearing ----

    /**
     * One title, played the way the app plays it: the real source chain, the
     * stream's audio tracks read the way the player reads them, and the
     * language check ([AudioTracks.decide]) followed through every move it
     * makes (another track, the source's own dub, another source). [heard]
     * is the language the viewer ends up with; null when nothing played or
     * there was no telling.
     */
    data class Verdict(
        val title: String,
        val heard: String?,
        val source: String,
        val wanted: List<String>,
        val ms: Long,
        val steps: List<String>,
    ) {
        /** In a wanted language at all. */
        val ok get() = heard != null && heard in wanted
        /** In the most wanted one (English unless the title asks otherwise). */
        val best get() = heard != null && heard == wanted.firstOrNull()
    }

    private val verdicts = java.util.Collections.synchronizedList(mutableListOf<Verdict>())
    @Volatile private var verdictJob: Job? = null
    @Volatile var verdictTotal = 0; private set
    val judging: Boolean get() = verdictJob?.isActive == true

    /**
     * Judge [titles] (all when null) plus [trending] titles from the app's
     * own Trending row, as a viewer would get them. Uses the real chain, so
     * it can spend MovieBox free plays and puts "Finding a source" in the
     * status line: refused while something is playing.
     */
    fun startVerdicts(ctx: android.content.Context, titles: List<Title>? = null, trending: Int = 0): Boolean {
        if (judging || running) return false
        if (com.moviebox.tv.remote.RemoteController.isPlaying) return false
        verdicts.clear()
        verdictJob = scope.launch {
            val list = (titles ?: TITLES).toMutableList()
            if (trending > 0) {
                runCatching { com.moviebox.tv.net.H5Api.trending(trending) }.getOrDefault(emptyList())
                    .take(trending).forEach { item ->
                        list += Title(
                            title = item.title, year = item.year, tmdbId = 0,
                            tv = item.type.isSeries,
                            season = if (item.type.isSeries) 1 else null,
                            episode = if (item.type.isSeries) 1 else null,
                            catalogueId = item.subjectId,
                        )
                    }
            }
            verdictTotal = list.size
            val repo = Repository()
            for (t in list) {
                if (com.moviebox.tv.remote.RemoteController.isPlaying) {
                    android.util.Log.i(TAG, "verdicts paused: something started playing")
                    break
                }
                verdicts += runCatching { judge(ctx, repo, t) }.getOrElse {
                    Verdict(t.label, null, "", emptyList(), 0, listOf("check failed: ${it.message}"))
                }
                val v = verdicts.last()
                android.util.Log.i(
                    TAG,
                    "VERDICT ${v.title} | ${v.heard ?: "-"} via ${v.source.ifBlank { "-" }} | " +
                        "${if (v.ok) "OK" else "WRONG"} | ${v.steps.joinToString(" > ")}",
                )
            }
            com.moviebox.tv.data.live.LiveStatus.note("")
        }
        return true
    }

    private suspend fun judge(
        ctx: android.content.Context, repo: Repository, t: Title,
    ): Verdict {
        val t0 = System.currentTimeMillis()
        val steps = mutableListOf<String>()
        val tagged = AudioTracks.taggedLanguage(t.title)
        var exclude = emptySet<Repository.Provider>()
        var prefer: Repository.Provider? = null
        var dub = "Original"
        var wanted = AudioTracks.wantedLanguages(null, tagged)
        // What plays so far: when a move finds nothing, the player keeps it.
        var kept: Pair<String?, String>? = null
        // At most as many moves as the player makes (MAX_LANGUAGE_MOVES).
        repeat(4) {
            val info = try {
                repo.resolvePlayAnyProvider(
                    subjectId = t.subjectId, title = t.title, year = t.year, isSeries = t.tv,
                    season = t.season, episode = t.episode, dub = dub,
                    exclude = exclude, prefer = prefer,
                )
            } catch (e: Throwable) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                steps += "no source: ${e.message}"
                return Verdict(
                    t.label, kept?.first, kept?.second.orEmpty(), wanted,
                    System.currentTimeMillis() - t0,
                    if (kept != null) steps + "kept what played" else steps,
                )
            }
            val provider = Repository.Provider.entries.firstOrNull { it.label == info.provider }
            if (dub != "Original" && !info.selectedDub.contains(dub, true) &&
                info.provider == prefer?.label && info.dubs.isNotEmpty()
            ) {
                // What the player does: a dub the source turns out not to have
                // keeps what was playing, then the other sources are asked.
                steps += "${info.provider} has no '$dub' copy"
                exclude = exclude + listOfNotNull(provider)
                prefer = null
                return@repeat
            }
            val original = AudioTracks.normalize(
                runCatching {
                    repo.originalLanguageFor(
                        info, com.moviebox.tv.data.TitleClean.showTitle(t.title), t.year, t.tv,
                    )
                }.getOrNull(),
            )
            wanted = AudioTracks.wantedLanguages(original, tagged)
            val tracks = runCatching { AudioTracks.tracksOf(ctx, info) }.getOrElse {
                steps += "${info.provider}: tracks unreadable (${it.message?.take(60)})"
                return Verdict(t.label, null, info.provider, wanted, System.currentTimeMillis() - t0, steps)
            }
            val d = AudioTracks.decide(
                tracks, info.dubs.map { it.name }, info.selectedDub, original, tagged,
            )
            if (kept == null) kept = tracks.firstOrNull { it.selected }?.lang to info.provider
            steps += "${info.provider}[${tracks.joinToString(",") {
                (if (it.selected) "*" else "") + (it.lang ?: "?")
            }}] ${d.javaClass.simpleName}"
            when (d) {
                is AudioTracks.Decision.Fine ->
                    return Verdict(t.label, d.heard, info.provider, wanted, System.currentTimeMillis() - t0, steps)
                is AudioTracks.Decision.PickTrack -> {
                    if (d.lang == wanted.first()) {
                        return Verdict(t.label, d.lang, info.provider, wanted, System.currentTimeMillis() - t0, steps)
                    }
                    // The player then hears the original and looks further
                    // for the preferred language, as below.
                    return better(ctx, repo, t, info, d.lang, wanted, exclude, steps, t0)
                }
                is AudioTracks.Decision.Unsure ->
                    return Verdict(
                        t.label, tracks.firstOrNull { it.selected }?.lang, info.provider, wanted,
                        System.currentTimeMillis() - t0, steps + d.why,
                    )
                is AudioTracks.Decision.PickDub -> {
                    dub = d.name
                    prefer = provider
                    exclude = exclude - listOfNotNull(provider).toSet()
                }
                is AudioTracks.Decision.LookElsewhere -> {
                    exclude = exclude + listOfNotNull(provider)
                    prefer = null
                    dub = "Original"
                }
                is AudioTracks.Decision.TryForBetter ->
                    return better(ctx, repo, t, info, d.heard, wanted, exclude, steps, t0)
            }
        }
        return Verdict(t.label, null, "", wanted, System.currentTimeMillis() - t0, steps + "gave up")
    }

    /** What the player does once it hears [heard], acceptable but not the
     *  preferred language: read the other sources in the background and
     *  move only to a copy that has the preferred one. */
    private suspend fun better(
        ctx: android.content.Context, repo: Repository, t: Title, info: PlayInfo,
        heard: String, wanted: List<String>, exclude: Set<Repository.Provider>,
        steps: MutableList<String>, t0: Long,
    ): Verdict {
        val want = wanted.first()
        var others = exclude + listOfNotNull(
            Repository.Provider.entries.firstOrNull { it.label == info.provider },
        )
        for (attempt in 0 until 3) {
            val alt = runCatching {
                repo.resolvePlayAnyProvider(
                    subjectId = t.subjectId, title = t.title, year = t.year,
                    isSeries = t.tv, season = t.season, episode = t.episode,
                    exclude = others, quiet = true,
                )
            }.getOrNull() ?: break
            val altProvider = Repository.Provider.entries.firstOrNull { it.label == alt.provider }
            val via = AudioTracks.findIn(ctx, alt, want) { dubName ->
                repo.resolvePlayAnyProvider(
                    subjectId = t.subjectId, title = t.title, year = t.year,
                    isSeries = t.tv, season = t.season, episode = t.episode,
                    dub = dubName, only = altProvider, quiet = true,
                )
            }
            if (via != null) {
                steps += "${alt.provider} has $want" + if (via.isNotEmpty()) " (its '$via' dub)" else ""
                return Verdict(t.label, want, alt.provider, wanted, System.currentTimeMillis() - t0, steps)
            }
            steps += "${alt.provider}: no $want"
            others = others + listOfNotNull(altProvider)
        }
        return Verdict(t.label, heard, info.provider, wanted, System.currentTimeMillis() - t0, steps)
    }

    fun verdictsJson(): String {
        val snapshot = synchronized(verdicts) { verdicts.toList() }
        val arr = JSONArray()
        snapshot.forEach { v ->
            arr.put(
                JSONObject().put("title", v.title).put("ok", v.ok).put("best", v.best)
                    .put("heard", v.heard ?: JSONObject.NULL).put("source", v.source)
                    .put("wanted", JSONArray(v.wanted)).put("ms", v.ms)
                    .put("steps", JSONArray(v.steps)),
            )
        }
        return JSONObject()
            .put("running", judging).put("done", snapshot.size).put("total", verdictTotal)
            .put("right", snapshot.count { it.ok })
            .put("best", snapshot.count { it.best })
            .put("rows", arr).toString()
    }

    fun json(): String {
        val snapshot = synchronized(rows) { rows.toList() }
        val arr = JSONArray()
        snapshot.forEach { r ->
            arr.put(
                JSONObject()
                    .put("title", r.title).put("source", r.source).put("ok", r.ok)
                    .put("kind", r.kind).put("host", r.host).put("resolveMs", r.resolveMs)
                    .put("mbps", "%.1f".format(r.mbps).toDouble())
                    .put("audio", JSONArray(r.audio)).put("error", r.error),
            )
        }
        val bySource = JSONObject()
        snapshot.groupBy { it.source }.forEach { (s, rs) ->
            bySource.put(s, "${rs.count { it.ok }}/${rs.size}")
        }
        return JSONObject()
            .put("running", running)
            .put("done", snapshot.size).put("total", total)
            .put("startedAt", startedAt).put("finishedAt", finishedAt)
            .put("bySource", bySource)
            .put("rows", arr)
            .toString()
    }

    private const val TAG = "SourceCheck"
}
