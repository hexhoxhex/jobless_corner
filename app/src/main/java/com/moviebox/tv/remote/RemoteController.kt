package com.moviebox.tv.remote

import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Player
import com.moviebox.tv.data.Item
import com.moviebox.tv.data.Repository
import com.moviebox.tv.data.SubjectType
import com.moviebox.tv.data.live.Channel
import com.moviebox.tv.data.live.ScheduleEvent
import com.moviebox.tv.data.tmdb.TmdbRepository
import com.moviebox.tv.data.local.DownloadEntity
import com.moviebox.tv.data.local.WatchHistoryEntity
import com.moviebox.tv.ui.MainViewModel
import java.lang.ref.WeakReference

/**
 * Bridge between the embedded remote server (background threads) and the app's
 * player + ViewModel (main thread). The player is never touched off the main
 * thread: reads come from cached @Volatile fields, commands are posted to the
 * main looper.
 */
object RemoteController {

    private val main = Handler(Looper.getMainLooper())
    private val repo = Repository()
    private val tmdb = TmdbRepository()

    /** Slice id: one of "trending" | "popular_movies" | "popular_tv" |
     *  "netflix" | "hbo" | "disney" | "prime" | "apple" | "hulu" |
     *  "genre_movie:<csv ids>" | "genre_tv:<csv ids>". */
    suspend fun browse(slice: String): List<Item> = runCatching {
        // Try aoneroom's own server-curated rows first — every item is real
        // catalog with hasResource + detailPath, so the SPA's Browse stops
        // showing TMDB titles that aoneroom can't actually stream. Only
        // fall through to TMDB for the legacy network/genre slices.
        val h5 = h5BrowseSlice(slice)
        if (h5 != null) return@runCatching h5
        val rows = when {
            slice == "trending"        -> tmdb.trending()
            slice == "popular_movies"  -> tmdb.popularMovies()
            slice == "popular_tv"      -> tmdb.popularTv()
            slice == "netflix" -> tmdb.byNetwork(TmdbRepository.Networks.NETFLIX)
            slice == "hbo"     -> tmdb.byNetwork(TmdbRepository.Networks.HBO)
            slice == "disney"  -> tmdb.byNetwork(TmdbRepository.Networks.DISNEY_PLUS)
            slice == "prime"   -> tmdb.byNetwork(TmdbRepository.Networks.PRIME)
            slice == "apple"   -> tmdb.byNetwork(TmdbRepository.Networks.APPLE_TV)
            slice == "hulu"    -> tmdb.byNetwork(TmdbRepository.Networks.HULU)
            slice.startsWith("genre_movie:") -> tmdb.byGenre(
                slice.removePrefix("genre_movie:")
                    .split(",").mapNotNull { it.toIntOrNull() }, tv = false,
            )
            slice.startsWith("genre_tv:") -> tmdb.byGenre(
                slice.removePrefix("genre_tv:")
                    .split(",").mapNotNull { it.toIntOrNull() }, tv = true,
            )
            else -> emptyList()
        }
        // Drop titles already known not to resolve to a real aoneroom stream,
        // so the phone's Browse rows stop showing things that "don't exist".
        rows.filter { !com.moviebox.tv.data.UnavailableCatalog.isUnavailable(it.subjectId) }
    }.getOrDefault(emptyList())

    /** Map a SPA browse slice to a real aoneroom row when possible. Returns
     *  null if the slice is genre/network — those still use TMDB. */
    private suspend fun h5BrowseSlice(slice: String): List<Item>? = runCatching {
        when (slice) {
            "trending" -> com.moviebox.tv.net.H5Api.trending()
            "popular_movies", "popular_tv" -> {
                val wantSeries = (slice == "popular_tv")
                val rows = com.moviebox.tv.net.H5Api.home()
                // The server names the rows directly — "Popular Movie" /
                // "Popular Series". Match by name; fall back to the first
                // row that matches the type if the names ever drift.
                val byName = rows.firstOrNull {
                    it.title.contains("Popular", ignoreCase = true) &&
                        it.title.contains(if (wantSeries) "Series" else "Movie", ignoreCase = true)
                }
                (byName?.items ?: rows.flatMap { it.items })
                    .filter { it.isSeries == wantSeries }
                    .take(24)
            }
            else -> return@runCatching null
        }
    }.getOrNull()

    suspend fun movieGenres() = runCatching { tmdb.movieGenres() }
        .getOrDefault(emptyList())
    suspend fun tvGenres() = runCatching { tmdb.tvGenres() }
        .getOrDefault(emptyList())

    @Volatile var player: Player? = null
    @Volatile var audioManager: AudioManager? = null

    /** True while PlayerScreen's overlay (transport buttons, progress
     *  bar, title row, episode picker) is on screen. Read by
     *  [MainActivity.dispatchKeyEvent] to decide whether DPAD_LEFT/RIGHT
     *  should seek (overlay hidden — Netflix-style invisible-surface
     *  seek) or pass through to the Compose focus tree so the user
     *  navigates the overlay buttons (overlay visible). Defaults to true
     *  because PlayerScreen mounts with the overlay open on entry. */
    @Volatile var playerOverlayVisible: Boolean = true

    /** The player's smooth-scrub entry point (PlayerScreen registers it):
     *  (forward, key repeat count) -> handled. Null off the player. */
    @Volatile var scrubHandler: ((Boolean, Int) -> Boolean)? = null

    /** True while a D-pad scrub is under way, so its key repeats keep going
     *  to the scrub even once the controls are on screen. */
    @Volatile var scrubActive: (() -> Boolean)? = null

    /** The running activity, for the debug held-key test. */
    @Volatile var activityRef: WeakReference<android.app.Activity>? = null

    fun dispatchKey(event: android.view.KeyEvent) = main.post {
        activityRef?.get()?.dispatchKeyEvent(event)
    }
    private var vmRef: WeakReference<MainViewModel>? = null

    @Volatile var nowPlayingTitle: String = ""
    @Volatile var positionMs: Long = 0
    @Volatile var durationMs: Long = 0
    @Volatile var isPlaying: Boolean = false
    /** Current series episode coordinates. Null for movies + live TV. The
     *  phone SPA reads these out of /api/state to decide whether to show
     *  the "Prev / Next ep" controls — they'd be no-ops on a movie so we
     *  hide them entirely there. */
    @Volatile var currentSeason: Int? = null
    @Volatile var currentEpisode: Int? = null
    @Volatile var selectedQuality: String = ""
    @Volatile var availableQualities: List<String> = emptyList()
    @Volatile var selectedDub: String = ""
    @Volatile var availableDubs: List<String> = emptyList()

    /** Effective (aoneroom) subjectId / type / year of whatever's on the
     *  player, so the phone's episode picker can enumerate the real episodes
     *  of the *currently playing* series. detailItem is re-stamped to the
     *  bridged aoneroom id at play time, so this is already the right id. */
    val nowPlayingSubjectId: String? get() = vm?.state?.value?.detailItem?.subjectId
    val nowPlayingType: Int get() = vm?.state?.value?.detailItem?.type?.code ?: 0
    val nowPlayingYear: Int? get() = vm?.state?.value?.detailItem?.year

    /** Is the thing on screen a SERIES? The remote used to infer this from
     *  the type code and had it wrong (`type === 1` is MOVIE; TV_SERIES is
     *  2), so every film offered "All episodes" and Prev/Next episode —
     *  buttons that do nothing for a movie. Answer it here, where the real
     *  type lives, instead of making the phone guess. */
    val nowPlayingIsSeries: Boolean get() {
        val st = vm?.state?.value ?: return false
        return st.details?.isSeries ?: (st.detailItem?.type?.isSeries == true)
    }

    /** Synopsis of what is playing, for the remote's Now Playing card. */
    val nowPlayingDescription: String get() {
        val st = vm?.state?.value ?: return ""
        return st.details?.description?.takeIf { it.isNotBlank() }
            ?: st.detailItem?.overview.orEmpty()
    }
    /** Poster of what's playing, so the remote's Now Playing screen can show
     *  cover art instead of a bare title. Falls back to the in-process
     *  cover map (for a Continue-Watching resume that went straight to the
     *  player without a detail load). */
    val nowPlayingCover: String? get() =
        vm?.state?.value?.detailItem?.coverUrl?.takeIf { it.isNotBlank() }
            ?: nowPlayingSubjectId?.let { knownCover(it) }

    // ---- Subtitles (CC) for the phone remote ----
    /** Available subtitle tracks for what's playing, as (code, name) pairs.
     *  Sourced from the play resolution's caption list (aoneroom captions +
     *  OpenSubtitles languages). Empty for live TV / titles with no subs. */
    val availableSubtitles: List<Pair<String, String>>
        get() = vm?.state?.value?.play?.captions?.map { it.id to it.name }
            ?: emptyList()

    /** Id of the subtitle track shown on the TV, or null = off. Read from
     *  the same session the TV's CC menu uses, so the two always agree. */
    val currentSubtitleLang: String?
        get() = vm?.subtitles?.state?.value?.selectedId

    val subtitleOffsetMs: Long
        get() = vm?.subtitles?.state?.value?.offsetMs ?: 0L

    /** The playing show's own name, without the player's "S1E2 · " label —
     *  what the phone must send back when it asks for another episode. */
    val showTitle: String
        get() = com.moviebox.tv.data.TitleClean.stripEpisodeLabel(
            vm?.state?.value?.detailItem?.title?.ifBlank { null } ?: nowPlayingTitle,
        )

    val creditsStartMs: Long?
        get() = vm?.let { it.skipTimesFor(it.state.value.play)?.creditsStartMs }
            ?: vm?.subtitles?.state?.value?.creditsStartMs

    /** "Skip intro" / "Skip recap" while the TV is in one (The Intro DB
     *  times), else null. Set by the player. */
    @Volatile var skipLabel: String? = null

    /** Jumps past the current intro/recap. Set by the player. */
    @Volatile var skipAction: (() -> Unit)? = null

    fun skip() = main.post { skipAction?.invoke() }

    /** The offset was measured from the audio by the TV. */
    val subtitleAuto: Boolean
        get() = vm?.subtitles?.state?.value?.autoSynced == true

    /** The chosen subtitles are for another video and are hidden. */
    val subtitleMismatch: Boolean
        get() = vm?.subtitles?.state?.value?.mismatch == true

    fun setSubtitleOffset(ms: Long) = main.post { vm?.subtitles?.setOffset(ms) }

    /** Show a subtitle track on the TV (null/blank = off). [code] is a
     *  track id ("en", "en~os") or, from an older phone page, a bare
     *  language code — the source's own track is used then. The app draws
     *  subtitles itself, so the player's own text track is kept off. */
    fun setSubtitle(code: String?) = main.post {
        vm?.subtitles?.select(code?.takeIf { it.isNotBlank() })
        val p = player ?: return@post
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_TEXT, true)
            .build()
    }

    private val vm: MainViewModel? get() = vmRef?.get()

    fun bind(viewModel: MainViewModel, am: AudioManager) {
        vmRef = WeakReference(viewModel)
        audioManager = am
    }

    fun updatePlayback(title: String, pos: Long, dur: Long, playing: Boolean) {
        nowPlayingTitle = title
        positionMs = pos
        durationMs = dur
        isPlaying = playing
    }

    fun clearPlayback() {
        player = null
        nowPlayingTitle = ""
        positionMs = 0; durationMs = 0; isPlaying = false
        selectedQuality = ""; availableQualities = emptyList()
        selectedDub = ""; availableDubs = emptyList()
        currentSeason = null; currentEpisode = null
    }

    /** Mirror the currently-playing (season, episode) into RemoteController.
     *  Pass null/null for movies + live so the SPA hides the episode
     *  controls. Called by PlayerScreen when entry / episode change. */
    fun updateEpisode(se: Int?, ep: Int?) {
        currentSeason = se; currentEpisode = ep
    }

    fun updatePlayTracks(
        selectedQ: String, qs: List<String>,
        selectedD: String, ds: List<String>,
    ) {
        selectedQuality = selectedQ; availableQualities = qs
        selectedDub = selectedD;     availableDubs = ds
    }

    fun pickQuality(label: String) = main.post { vm?.changeQuality(label) }
    /** The player's audio menu, set while the player is on screen: takes a
     *  label from it (a track of the stream, or a search of the other
     *  sources) and says whether it was one. */
    @Volatile var audioPicker: ((String) -> Boolean)? = null

    fun pickDub(name: String) = main.post {
        if (audioPicker?.invoke(name) != true) vm?.changeDub(name)
    }

    /**
     * First authenticated request from any phone: dismiss the D-pad-suggestion
     * tip AND close the QR overlay so the TV gets out of the user's way.
     */
    fun onClientActive() = main.post {
        vm?.dismissSuggestion()
        vm?.closeRemote()
    }

    // -- transport ---------------------------------------------------------

    fun playPause() = main.post {
        player?.let { it.playWhenReady = !it.isPlaying }
    }

    fun seekTo(ms: Long) = main.post { player?.seekTo(ms.coerceAtLeast(0)) }

    fun seekBy(deltaMs: Long) = main.post {
        player?.let { it.seekTo((it.currentPosition + deltaMs).coerceAtLeast(0)) }
    }

    // -- volume ------------------------------------------------------------

    fun volumeUp() = audioManager?.adjustStreamVolume(
        AudioManager.STREAM_MUSIC, AudioManager.ADJUST_RAISE, AudioManager.FLAG_SHOW_UI,
    )

    fun volumeDown() = audioManager?.adjustStreamVolume(
        AudioManager.STREAM_MUSIC, AudioManager.ADJUST_LOWER, AudioManager.FLAG_SHOW_UI,
    )

    fun volumePercent(): Int {
        val am = audioManager ?: return 0
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        if (max == 0) return 0
        return am.getStreamVolume(AudioManager.STREAM_MUSIC) * 100 / max
    }

    fun setVolumePercent(pct: Int) {
        val am = audioManager ?: return
        val max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        am.setStreamVolume(
            AudioManager.STREAM_MUSIC,
            (pct.coerceIn(0, 100) * max / 100), 0,
        )
    }

    // -- browse / play -----------------------------------------------------

    suspend fun search(query: String): List<Item> =
        runCatching { repo.searchVariants(query) }.getOrDefault(emptyList())

    suspend fun details(subjectId: String): com.moviebox.tv.data.Details? =
        runCatching { repo.details(subjectId) }.getOrNull()

    /** TMDB-accurate poster/backdrop/rating/trailer/cast for the remote's
     *  detail view (the APK folds this in via the VM; the remote fetches it
     *  here). Null on no confident match. */
    suspend fun enrichMetadata(title: String, year: Int?, isSeries: Boolean) =
        runCatching { repo.enrichMetadata(title, year, isSeries) }.getOrNull()

    /** Real season → episode-numbers map for the phone's episode picker.
     *  Bridges a tmdb: id to its aoneroom record first (resolveByTitle), then
     *  returns the ENUMERATED episodes that actually exist — no phantom
     *  Seasons 1-8 / arbitrary episode numbers. Falls back to the catalog's
     *  declared maxEp only if the enumeration walk hasn't completed yet. */
    suspend fun episodes(
        subjectId: String, title: String?, year: Int?, isSeries: Boolean,
    ): Map<Int, List<Int>> = runCatching {
        val realId = if (subjectId.startsWith("tmdb:")) {
            repo.resolveByTitle(title.orEmpty(), year, isSeries)?.subjectId
                ?: return@runCatching emptyMap()
        } else subjectId
        // Prefer the real enumerated list if the background walk has cached it
        // (warm for the currently-playing series); never trigger a fresh ~19-
        // call walk inside a request — fall back to the fast declared maxEp.
        val cached = repo.cachedEpisodes(realId)
        if (!cached.isNullOrEmpty()) return@runCatching cached
        val d = repo.details(realId)
        d.seasons.associate { it.season to (1..it.episodes).toList() }
            .filterValues { it.isNotEmpty() }
    }.getOrDefault(emptyMap())

    fun playOnTv(
        subjectId: String, title: String, coverUrl: String?, type: Int,
        season: Int?, episode: Int?, year: Int? = null,
    ) = main.post {
        vm?.remotePlay(subjectId, title, coverUrl, type, season, episode, year)
    }

    // -- library -----------------------------------------------------------

    /** Person (actor/director/producer) matched by the last search, if any —
     *  lets the remote label the filmography rows. Read from THIS controller's
     *  own Repository, which is the instance that ran the remote's search —
     *  the ViewModel holds a different one and would always report null. */
    fun lastPersonMatch(): com.moviebox.tv.data.tmdb.TmdbRepository.Person? =
        repo.lastPersonMatch

    /** Recently watched live channels, most recent first. */
    fun liveRecents(): List<com.moviebox.tv.data.local.LiveRecents.Entry> {
        val ctx = com.moviebox.tv.App.instance
        return runCatching { com.moviebox.tv.data.local.LiveRecents.all(ctx) }
            .getOrDefault(emptyList())
    }

    fun removeLiveRecent(id: String) = runCatching {
        com.moviebox.tv.data.local.LiveRecents.remove(com.moviebox.tv.App.instance, id)
    }

    /** Source serving the current stream (e.g. "MovieBox"/"VixSrc"/"4KHDHub"). */
    val currentProvider: String get() = vm?.state?.value?.play?.provider.orEmpty()

    /** Sources the remote may switch the current title to. */
    fun providerOptions(): List<String> = vm?.providerOptions() ?: emptyList()

    /** Re-resolve the playing title on [label]'s source. */
    fun pickProvider(label: String) = main.post { vm?.pickProvider(label) }

    fun history(): List<WatchHistoryEntity> = vm?.continueWatching?.value ?: emptyList()
    fun downloads(): List<DownloadEntity> = vm?.downloads?.value ?: emptyList()
    fun deleteHistory(key: String) = main.post { vm?.removeHistory(key) }

    /** Per-process cover fallback for the /api/history endpoint — old
     *  WatchHistory rows pre-v0.1.83 have null coverUrl, so the SPA's
     *  Continue Watching list rendered as names only. The VM populates this
     *  map from search/openItem/remotePlay and the startup backfill task. */
    fun knownCover(subjectId: String): String? = vm?.coverFor(subjectId)
    fun clearHistory() = main.post { vm?.clearHistory() }

    fun startDownload(
        subjectId: String, title: String, coverUrl: String?, type: Int,
        season: Int?, episode: Int?,
    ) = main.post {
        val item = Item(
            subjectId = subjectId, title = title,
            type = SubjectType.fromCode(type),
            year = null, rating = null, coverUrl = coverUrl, seasonCount = 0,
        )
        if (season == null) vm?.downloadMovie(item)
        else vm?.downloadEpisode(item, season, episode ?: 1)
    }

    fun deleteDownload(key: String) = main.post {
        val d = vm?.downloads?.value?.firstOrNull { it.key == key } ?: return@post
        vm?.removeDownload(d)
    }

    // -- live TV -----------------------------------------------------------

    /** Snapshot of the live channel catalog held by the VM. May be empty if
     *  the LIVE tab hasn't been opened yet — caller should invoke
     *  [ensureLiveLoaded] and retry shortly after. */
    fun liveChannels(): List<Channel> = vm?.state?.value?.liveChannels ?: emptyList()

    /** Channel id currently on screen, for defaulting /api/live/feeds. */
    fun currentLiveChannelId(): String? = vm?.state?.value?.currentLiveChannel?.id

    /**
     * The live channel on screen, for the phone's Now playing card: its name
     * and logo, and what the schedule has on it now. Null when what is
     * playing is not live TV.
     */
    fun liveNowJson(): org.json.JSONObject? {
        if (selectedQuality != "LIVE") return null
        val st = vm?.state?.value ?: return null
        val ch = st.currentLiveChannel ?: return null
        val now = System.currentTimeMillis() / 1000
        val ev = st.liveSchedule
            .filter { e ->
                val start = e.startUnix ?: return@filter false
                e.channels.any { it.id == ch.id } &&
                    now >= start - LIVE_EVENT_EARLY_S && now <= start + LIVE_EVENT_LATE_S
            }
            .maxByOrNull { it.startUnix ?: 0L }
        return org.json.JSONObject()
            .put("id", ch.id)
            .put("name", ch.displayName)
            .put("logo", ch.logo.orEmpty())
            .put("group", ch.group.orEmpty())
            .put("event", ev?.let { com.moviebox.tv.ui.Glyphs.plain(it.title) }.orEmpty())
            .put("eventStart", ev?.startUnix ?: 0L)
    }

    /** Episodes of one season with names, stills and runtimes (TMDB), for
     *  the phone's episode list and Now playing card. Cached: the phone asks
     *  again whenever the season changes. Empty when TMDB has no match. */
    suspend fun episodeMeta(
        subjectId: String, title: String, year: Int?, season: Int,
    ): List<com.moviebox.tv.data.EpisodeMeta> = runCatching {
        val play = vm?.state?.value?.play
        // The playing title's own source id is the surest TMDB key
        // ("7m:tv:1434"); otherwise match the show by name.
        val keyId = play?.providerSubjectId
            ?.takeIf { it.isNotBlank() && subjectId == nowPlayingSubjectId } ?: subjectId
        val show = com.moviebox.tv.data.TitleClean.showTitle(title)
            .replace(Regex("""\s+S\d+\s*-\s*S?\d+\s*$""", RegexOption.IGNORE_CASE), "")
        val (id, isTv) = repo.tmdbFor(keyId, show, year, true) ?: return@runCatching emptyList()
        if (!isTv) return@runCatching emptyList()
        val key = "$id:$season"
        episodeMetaCache[key] ?: repo.tmdbEpisodes(id, season).also {
            if (it.isNotEmpty()) episodeMetaCache[key] = it
        }
    }.getOrDefault(emptyList())

    private val episodeMetaCache =
        java.util.concurrent.ConcurrentHashMap<String, List<com.moviebox.tv.data.EpisodeMeta>>()

    /** A scheduled match counts as "on now" from this long before its
     *  listed start to this long after (extra time, a late start). */
    private const val LIVE_EVENT_EARLY_S = 15 * 60L
    private const val LIVE_EVENT_LATE_S = 3 * 60 * 60L

    /** Switch the current live channel to the WebView player (diagnostics). */
    fun forceWebPlayer() = main.post { vm?.forceFallbackToWebPlayer() }

    /** Exercise the auto-switch path on demand (diagnostics). */
    fun forceAutoSwitch() = main.post { vm?.autoSwitchFeed("manual", urgent = true, force = true) }

    /** Diagnostics: mark a live feed broken, as the proxy/player would. */
    fun markFeedBroken(channelId: String, why: String) =
        com.moviebox.tv.data.live.FeedRanker.markBroken(channelId, why)

    /** Kick off a background probe of every mirror of this fixture. */
    fun rankFeeds(channelId: String) { vm?.rankFeeds(channelId) }

    /** Channels carrying the same fixture as [channelId]. */
    fun siblingFeeds(channelId: String): Map<String, String> =
        vm?.siblingFeeds(channelId) ?: emptyMap()

    /** Probe a feed's health without disturbing what is playing. */
    suspend fun probeChannel(channelId: String) = vm?.probeChannel(channelId)

    /** Diagnostics: the same measurement of a given playlist. */
    fun probeMaster(channelId: String, master: String) = vm?.probeMaster(channelId, master)

    /** Diagnostics: run a lesson on a channel's source now. */
    suspend fun teachChannel(channelId: String): String = vm?.teachChannel(channelId) ?: "no player"

    fun liveSchedule(): List<ScheduleEvent> =
        vm?.state?.value?.liveSchedule ?: emptyList()

    /** Latest deep-sweep health map (data/health.json). Keyed by channel
     *  id. SPA's /api/live/channels reads this to attach a "sweep" hint
     *  to each card so the phone can show the same "Often offline"
     *  advisory the TV grid does. */
    fun liveSweep(): Map<String, com.moviebox.tv.data.live.HealthEntry> =
        vm?.state?.value?.channelSweep ?: emptyMap()

    /** True after the first successful fetch — lets the SPA stop polling. */
    fun liveLoaded(): Boolean = (vm?.state?.value?.liveChannels?.isNotEmpty()) == true

    /** Kick off a load on the VM if we don't have channels yet OR the catalog
     *  has gone stale. Cheap to call repeatedly — the VM guards against
     *  concurrent loads and no-ops while the catalog is still fresh. The
     *  staleness reload is what lets the app recover from a transient bad
     *  publish without being killed and relaunched. */
    fun ensureLiveLoaded() = main.post {
        vm?.loadLiveIfStale()
    }

    /** Force an immediate catalog re-pull, bypassing the cache. Recovery
     *  hatch wired to /api/live/channels?force=1 — lets the phone refresh a
     *  stuck/stale channel list without restarting the TV app. The reload is
     *  async; the SPA picks up the new list on its next poll. */
    fun forceLiveReload() = main.post { vm?.loadLive(force = true) }

    /** Advance to the next episode in the currently-playing series.
     *  No-op for live or for movies. Triggered by the phone remote SPA
     *  "Next ⏭" button — gave the user a way to skip ahead without
     *  fumbling for the TV remote mid-show. */
    fun nextEpisode() = main.post { vm?.nextEpisode() }

    /** Drop back to the previous episode. Symmetric counterpart of
     *  [nextEpisode]. Wraps backward across season boundaries. */
    fun prevEpisode() = main.post { vm?.prevEpisode() }

    /** SPA-triggered "Restart live playback" — bounces the LiveStreamProxy
     *  socket and resets the failure counter. Recovery hatch for the
     *  long-haul stuck-channel case where the proxy's socket has
     *  silently degraded. */
    fun resetLivePlayback() = main.post { vm?.resetLivePlayback() }

    /** Close the player and return to the previous screen — equivalent
     *  to the user tapping Back. Lets the phone remote get out of a
     *  playback the user picked up by accident. */
    fun closePlayer() = main.post { vm?.back() }

    /** Play a live channel by its catalog id. */
    fun playLiveChannel(channelId: String) = main.post {
        vm?.playScheduleChannel(channelId)
    }

    /** Snapshot the latest update-check result for the SPA. JSON. */
    fun pendingUpdateJson(): String =
        vm?.pendingUpdateJson() ?: """{"available":false}"""
}
