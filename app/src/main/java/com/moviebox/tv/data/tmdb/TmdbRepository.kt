package com.moviebox.tv.data.tmdb

import com.moviebox.tv.BuildConfig
import com.moviebox.tv.data.Item
import com.moviebox.tv.data.SubjectType
import com.squareup.moshi.Moshi
import com.squareup.moshi.kotlin.reflect.KotlinJsonAdapterFactory
import okhttp3.OkHttpClient
import okhttp3.Request
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory

/**
 * Catalog + enrichment from TMDB. Browsing the app's rows uses this repository
 * — playback then bridges the picked title back to aoneroom via title+year.
 */
class TmdbRepository(token: String = BuildConfig.TMDB_TOKEN) {

    /** Common TMDB network ids — for the "Browse by streaming service" rows. */
    object Networks {
        const val NETFLIX = 213
        const val HBO = 49
        const val DISNEY_PLUS = 2739
        const val PRIME = 1024
        const val APPLE_TV = 2552
        const val HULU = 453
    }

    private val client = OkHttpClient.Builder()
        .addInterceptor { chain ->
            val req: Request = chain.request().newBuilder()
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .build()
            chain.proceed(req)
        }
        .build()

    private val moshi = Moshi.Builder().add(KotlinJsonAdapterFactory()).build()

    private val api: TmdbApi = Retrofit.Builder()
        .baseUrl("https://api.themoviedb.org/3/")
        .client(client)
        .addConverterFactory(MoshiConverterFactory.create(moshi))
        .build()
        .create(TmdbApi::class.java)

    suspend fun trending(): List<Item> = api.trending().results.mapNotNull { it.toItem() }
    suspend fun popularMovies(): List<Item> =
        api.popularMovies().results.mapNotNull { it.toItem(forceMovie = true) }
    suspend fun popularTv(): List<Item> =
        api.popularTv().results.mapNotNull { it.toItem(forceTv = true) }

    suspend fun byNetwork(networkId: Int, tv: Boolean = true): List<Item> =
        api.discover(if (tv) "tv" else "movie", withNetworks = networkId.toString())
            .results.mapNotNull { it.toItem(forceTv = tv, forceMovie = !tv) }

    // Raw-DTO variants so callers can filter on original_language before mapping.
    suspend fun trendingRaw(): List<TmdbItemDto>      = api.trending().results
    suspend fun popularMoviesRaw(): List<TmdbItemDto> = api.popularMovies().results
    suspend fun popularTvRaw(): List<TmdbItemDto>     = api.popularTv().results
    suspend fun byNetworkRaw(networkId: Int, tv: Boolean = true): List<TmdbItemDto> =
        api.discover(if (tv) "tv" else "movie", withNetworks = networkId.toString())
            .results

    suspend fun byGenre(genreIds: List<Int>, tv: Boolean = false): List<Item> {
        if (genreIds.isEmpty()) return emptyList()
        return api.discover(
            kind = if (tv) "tv" else "movie",
            withGenres = genreIds.joinToString(","),
        ).results.mapNotNull { it.toItem(forceTv = tv, forceMovie = !tv) }
    }

    suspend fun details(id: Int, isSeries: Boolean): TmdbDetailDto =
        if (isSeries) api.tvDetail(id) else api.movieDetail(id)

    suspend fun movieGenres(): List<TmdbGenre> = api.movieGenres().genres
    suspend fun tvGenres(): List<TmdbGenre> = api.tvGenres().genres

    /** TMDB-accurate metadata for a source title (aoneroom/4KHDHub), matched
     *  by title+year+type. Returns null when there's no confident match, so
     *  callers keep the source's own metadata rather than showing a wrong one. */
    data class TmdbMeta(
        val posterUrl: String?,
        val backdropUrl: String?,
        val overview: String?,
        val rating: Double?,
        val trailerKey: String?,
        val cast: List<com.moviebox.tv.data.CastMember>,
        /** The matched TMDB id and whether it is a series — lets the title
         *  page ask for per-season episode names and stills. */
        val tmdbId: Int? = null,
        val isTv: Boolean = false,
    )

    suspend fun enrich(title: String, year: Int?, isSeries: Boolean): TmdbMeta? {
        val match = matchItem(title, year, isSeries) ?: return null
        // Fetch the detail with the MATCHED item's real media type — NOT the
        // source's isSeries. aoneroom can mislabel a series as a movie (The
        // Office → 0 seasons → isSeries=false); the match still finds the TV
        // id, and calling movieDetail() with a TV id returns a different work.
        val matchIsTv = mediaTypeOf(match) == "tv"
        val d = runCatching {
            if (matchIsTv) api.tvDetail(match.id) else api.movieDetail(match.id)
        }.getOrNull() ?: return null
        val trailer = d.videos?.results
            ?.filter { it.site.equals("YouTube", true) && it.type.equals("Trailer", true) }
            ?.maxByOrNull { if (it.official) 1 else 0 }?.key
            ?: d.videos?.results?.firstOrNull { it.site.equals("YouTube", true) }?.key
        val cast = d.credits?.cast.orEmpty()
            .sortedBy { it.order }
            .take(18)
            .map {
                com.moviebox.tv.data.CastMember(
                    name = it.name,
                    character = it.character?.takeIf { c -> c.isNotBlank() },
                    profileUrl = profile(it.profilePath),
                )
            }
        return TmdbMeta(
            posterUrl = poster(d.posterPath, "w500"),
            backdropUrl = backdrop(d.backdropPath),
            overview = d.overview?.takeIf { it.isNotBlank() },
            rating = d.voteAverage?.takeIf { it > 0.0 },
            trailerKey = trailer,
            cast = cast,
            tmdbId = match.id,
            isTv = matchIsTv,
        )
    }

    /** Episodes of one season, numbered as TMDB numbers them. Empty on any
     *  failure; callers fall back to plain "Episode N" cards. */
    suspend fun episodes(tmdbId: Int, season: Int): List<com.moviebox.tv.data.EpisodeMeta> =
        runCatching { api.tvSeason(tmdbId, season).episodes }
            .getOrDefault(emptyList())
            .filter { it.episodeNumber > 0 }
            .map {
                com.moviebox.tv.data.EpisodeMeta(
                    number = it.episodeNumber,
                    name = it.name?.takeIf { n -> n.isNotBlank() },
                    overview = it.overview?.takeIf { o -> o.isNotBlank() },
                    stillUrl = it.stillPath?.let { p -> "https://image.tmdb.org/t/p/w300$p" },
                    runtimeMin = it.runtime?.takeIf { r -> r > 0 },
                )
            }

    /** A person the user might be searching for, with what they're known for. */
    data class Person(
        val id: Int,
        val name: String,
        val department: String?,
        val profileUrl: String?,
    )

    /** Best person match for [query] — an actor, director or producer.
     *  Requires an exact normalized name so an ordinary title search
     *  ("Gladiator") can never be mistaken for a person. Null when the query
     *  isn't a person's name. */
    suspend fun findPerson(query: String): Person? {
        val want = normalize(query)
        if (want.length < 3) return null
        val hits = runCatching { api.searchPerson(query).results }.getOrNull().orEmpty()
        val exact = hits.filter { normalize(it.name) == want }
        // Most-popular exact match: "Chris Evans" is the actor, not the
        // similarly-named lesser credits TMDB also returns.
        val best = exact.maxByOrNull { it.popularity } ?: return null
        return Person(
            id = best.id,
            name = best.name,
            department = best.department,
            profileUrl = profile(best.profilePath),
        )
    }

    /** Everything [personId] acted in, directed or produced, newest and
     *  best-known first. Crew credits are filtered to the jobs people
     *  actually search by — a producer's catering credits aren't a
     *  filmography. */
    suspend fun filmography(
        personId: Int,
        limit: Int = 40,
        department: String? = null,
    ): List<Item> {
        val credits = runCatching { api.personCredits(personId) }.getOrNull()
            ?: return emptyList()
        val acted = credits.cast
        val worked = credits.crew
            .filter { c ->
                val job = c.job.orEmpty()
                job.equals("Director", true) || job.equals("Producer", true) ||
                    job.equals("Executive Producer", true) ||
                    job.equals("Writer", true) || job.equals("Screenplay", true) ||
                    c.department.equals("Directing", true)
            }
            .map { c ->
                TmdbItemDto(
                    id = c.id, title = c.title, name = c.name,
                    mediaType = c.mediaType, releaseDate = c.releaseDate,
                    firstAirDate = c.firstAirDate, posterPath = c.posterPath,
                    backdropPath = c.backdropPath, voteAverage = c.voteAverage,
                    voteCount = c.voteCount, overview = c.overview,
                )
            }
        // Lead with the work this person is KNOWN for. Ranking the union by
        // vote count alone put Denzel Washington's single directing credit on
        // Grey's Anatomy above every film he starred in, because the show is
        // more voted than any one movie. So an actor's roles come first and a
        // director's/producer's own productions come first; the other list
        // follows. Within each, most-voted first.
        val actorFirst = department == null || department.equals("Acting", true)
        val primary = if (actorFirst) acted else worked
        val secondary = if (actorFirst) worked else acted
        fun rank(xs: List<TmdbItemDto>) =
            xs.sortedByDescending { it.voteCount ?: 0 }
        return (rank(primary) + rank(secondary))
            .distinctBy { it.id to (it.mediaType ?: "") }
            .mapNotNull { it.toItem() }
            .take(limit)
    }

    /** Season -> episode-count for a TMDB series, specials (season 0) and
     *  unaired seasons dropped. This is where the season/episode picker comes
     *  from for a show the MovieBox catalogue doesn't carry — WandaVision
     *  rendered an EMPTY picker because seasons only ever came from aoneroom. */
    suspend fun seasonsOf(tmdbId: Int): List<Pair<Int, Int>> {
        val d = runCatching { api.tvDetail(tmdbId) }.getOrNull() ?: return emptyList()
        return d.seasons
            .filter { it.seasonNumber > 0 && it.episodeCount > 0 }
            .sortedBy { it.seasonNumber }
            .map { it.seasonNumber to it.episodeCount }
    }

    private val imdbIds = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** IMDb id ("tt…") for a TMDB title, or null. Keys subtitle lookups
     *  exactly, without the slow search by name. */
    suspend fun imdbIdOf(tmdbId: Int, isTv: Boolean): String? {
        val key = "${if (isTv) "tv" else "movie"}:$tmdbId"
        imdbIds[key]?.let { return it }
        val id = runCatching { api.externalIds(if (isTv) "tv" else "movie", tmdbId).imdbId }
            .getOrNull()?.takeIf { it.startsWith("tt") } ?: return null
        imdbIds[key] = id
        return id
    }

    private val originalLanguages = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** The title's own language ("en", "ko"), or null when TMDB can't say. */
    suspend fun originalLanguageOf(tmdbId: Int, isTv: Boolean): String? {
        val key = "${if (isTv) "tv" else "movie"}:$tmdbId"
        originalLanguages[key]?.let { return it }
        val lang = runCatching { details(tmdbId, isTv).originalLanguage }.getOrNull()
            ?.trim()?.lowercase()?.takeIf { it.length in 2..3 } ?: return null
        originalLanguages[key] = lang
        return lang
    }

    /** TMDB id + whether it's a series, for a source title. Lets the play
     *  failover chain address TMDB-keyed providers (VixSrc) for a title that
     *  only came from aoneroom/4KHDHub. Null when there's no confident match. */
    suspend fun matchId(title: String, year: Int?, isSeries: Boolean): Pair<Int, Boolean>? {
        val m = matchItem(title, year, isSeries) ?: return null
        return m.id to (mediaTypeOf(m) == "tv")
    }

    /** Strict title→TMDB-id match: exact normalized title, right media type,
     *  closest year. No loose/first-result fallback — a wrong match would show
     *  the wrong poster/trailer/cast (the "Affinity → Avengers" failure class). */
    private suspend fun matchItem(title: String, year: Int?, isSeries: Boolean): TmdbItemDto? {
        val clean = cleanTitle(title)
        val want = normalize(clean)
        if (want.isEmpty()) return null
        val results = runCatching { api.searchMulti(clean).results }.getOrNull().orEmpty()
        val wantType = if (isSeries) "tv" else "movie"
        // Consider BOTH media types with an exact normalized title. The
        // requested type is only a tiebreak, NOT a filter — aoneroom's detail
        // for a series can come back with 0 seasons (looks like a movie), and
        // filtering to movies then matches an obscure "The Office" film
        // instead of the famous series. Ranking by votes lets the canonical
        // entry win regardless of that mislabel.
        // Exact normalized title, OR the same title differing only by a
        // leading article. The catalogue and TMDB disagree on those constantly
        // — the catalogue lists "Terminator" where TMDB has "The Terminator"
        // (id 218, 15k votes). A strict compare found ZERO matches, so no TMDB
        // id was produced, so every TMDB-KEYED PROVIDER WAS SKIPPED: the chain
        // went MovieBox -> 4KHDHub and reported "no source has this title",
        // while VidNest was carrying the film the whole time.
        //
        // Deliberately narrow: only a leading "the/a/an" may differ. Anything
        // looser reopens the wrong-match class this filter exists to prevent
        // (the "Affinity -> Avengers" failure).
        val wantBare = stripArticle(want)
        val pool = results.filter {
            val t = normalize(titleOf(it))
            (t == want || stripArticle(t) == wantBare) &&
                (mediaTypeOf(it) == "movie" || mediaTypeOf(it) == "tv")
        }
        if (pool.isEmpty()) return null
        // Rank by vote_count (the canonical show/film for a name is the
        // most-voted), with a dominant boost for a well-voted close-year
        // match, and a small nudge toward the requested type. This picks
        // Spider-Man (2002) by year, and the US "The Office" (5338 votes) for
        // an ambiguous name whose source year/type is unreliable — instead of
        // an obscure same-named entry (the wrong-cast/poster failure).
        return pool.maxByOrNull { c ->
            val votes = (c.voteCount ?: 0).toLong()
            val yearHit = year != null && yearDistance(c, year) <= 1 && votes >= 20
            val typeHit = mediaTypeOf(c) == wantType
            (if (yearHit) 1_000_000L else 0L) + votes + (if (typeHit) 500L else 0L)
        }
    }

    private fun titleOf(d: TmdbItemDto): String = d.title ?: d.name ?: ""
    private fun mediaTypeOf(d: TmdbItemDto): String =
        d.mediaType ?: if (d.title != null) "movie" else "tv"

    /** Drop a leading article AFTER normalisation ("theterminator" ->
     *  "terminator"). Only ever used alongside an exact compare, never alone. */
    private fun stripArticle(normalized: String): String = when {
        normalized.startsWith("the") -> normalized.removePrefix("the")
        normalized.startsWith("an") -> normalized.removePrefix("an")
        normalized.startsWith("a") -> normalized.removePrefix("a")
        else -> normalized
    }

    private fun normalize(s: String): String =
        s.lowercase().replace(Regex("[^a-z0-9]+"), "")

    /** Strip the decorations aoneroom & 4KHDHub bolt onto titles so they match
     *  TMDB's clean title: bracket/paren language+edition tags ("[English]",
     *  "(Version française)"), season ranges ("S5-S12", "Season 3"), and a
     *  trailing year. Without this, "Bleach [English]" normalizes to
     *  "bleachenglish" and never matches TMDB's "bleach". */
    private fun cleanTitle(s: String): String = com.moviebox.tv.data.TitleClean.stripEpisodeLabel(s)
        .replace(Regex("\\[[^\\]]*\\]"), " ")                 // [English], [Version française]
        .replace(Regex("\\([^)]*\\)"), " ")                    // (Version française), (2004)
        .replace(Regex("\\bS\\d{1,2}(\\s*-\\s*S?\\d{1,2})?\\b", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("\\bSeason\\s*\\d+\\b", RegexOption.IGNORE_CASE), " ")
        .replace(Regex("\\s{2,}"), " ")
        .trim()

    private fun yearDistance(d: TmdbItemDto, year: Int?): Int {
        if (year == null) return 0
        val dy = (d.releaseDate ?: d.firstAirDate)?.take(4)?.toIntOrNull() ?: return 50
        return kotlin.math.abs(dy - year)
    }

    companion object {
        const val IMAGE_BASE = "https://image.tmdb.org/t/p/"
        fun poster(path: String?, size: String = "w342"): String? =
            path?.let { IMAGE_BASE + size + it }
        fun backdrop(path: String?, size: String = "w1280"): String? =
            path?.let { IMAGE_BASE + size + it }
        fun profile(path: String?, size: String = "w185"): String? =
            path?.let { IMAGE_BASE + size + it }
    }
}

/** Convert a TMDB list item to the app's [Item] model. */
/** True if [date] ("YYYY-MM-DD" or "YYYY...") parses to a day after today.
 *  Unparseable dates return false (don't drop on bad data). */
private fun isFutureRelease(date: String): Boolean = try {
    java.time.LocalDate.parse(date.take(10))
        .isAfter(java.time.LocalDate.now())
} catch (e: Exception) {
    false
}

fun TmdbItemDto.toItem(forceMovie: Boolean = false, forceTv: Boolean = false): Item? {
    val title = title ?: name ?: return null
    val isSeries = when {
        forceTv -> true
        forceMovie -> false
        else -> mediaType == "tv" || (name != null && title == name)
    }
    val date = if (isSeries) firstAirDate else releaseDate
    // Drop titles that aren't out yet. TMDB trending/popular feeds include
    // UPCOMING movies and shows (hype before release) — those have no
    // aoneroom stream, so playing or auto-advancing into one fails with
    // "not available". A release/air date in the future means "not
    // streamable", so never surface it in rows, heroes, or recommendations.
    // Null/unparseable dates are kept (we can't judge them).
    if (date != null && isFutureRelease(date)) return null
    val year = date?.take(4)?.toIntOrNull()
    val type = if (isSeries) SubjectType.TV_SERIES else SubjectType.MOVIE
    return Item(
        // Prefix TMDB ids so the bridge can detect them and resolve via title.
        subjectId = "tmdb:" + (if (isSeries) "tv" else "movie") + ":" + id,
        title = title,
        type = type,
        year = year,
        rating = voteAverage,
        // w185 is plenty for ~150dp poster cards — halves decode + bytes vs w342.
        coverUrl = TmdbRepository.poster(posterPath, size = "w185"),
        seasonCount = 0,
        genres = emptyList(),
        overview = overview,
        backdropUrl = TmdbRepository.backdrop(backdropPath),
    )
}
