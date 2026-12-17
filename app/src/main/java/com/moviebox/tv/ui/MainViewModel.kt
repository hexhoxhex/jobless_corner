package com.moviebox.tv.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.moviebox.tv.data.CaptionTrack
import com.moviebox.tv.data.Details
import com.moviebox.tv.data.HomeContent
import com.moviebox.tv.data.Item
import com.moviebox.tv.data.PlayInfo
import com.moviebox.tv.data.Quality
import com.moviebox.tv.data.Recommendations
import com.moviebox.tv.data.Repository
import com.moviebox.tv.data.SubjectType
import com.moviebox.tv.data.TastePrefs
import com.moviebox.tv.data.UnavailableCatalog
import com.moviebox.tv.data.live.Channel
import com.moviebox.tv.data.live.LiveResolver
import com.moviebox.tv.data.live.LiveTvRepository
import com.moviebox.tv.data.live.ScheduleEvent
import com.moviebox.tv.data.local.AppDatabase
import com.moviebox.tv.data.local.ChannelHealthEntity
import com.moviebox.tv.data.local.DownloadEntity
import com.moviebox.tv.data.local.DownloadStatus
import com.moviebox.tv.data.local.FavouriteEntity
import com.moviebox.tv.data.local.WatchHistoryEntity
import com.moviebox.tv.download.DownloadService
import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

enum class Tab { HOME, LIVE, SEARCH, DOWNLOADS, FAVOURITES }
enum class LiveSubTab { CHANNELS, SCHEDULE }
enum class Screen { TABS, DETAIL, PLAYER }

/** Pre-flight check that runs after a detail loads so the Play button can
 *  reflect actual availability before the user taps. */
enum class Availability { UNKNOWN, CHECKING, AVAILABLE, UNAVAILABLE }

private const val DEFAULT_QUALITY = "720p"

/** How long a resolve may run before we reassure the viewer it is still
 *  working. Long enough that normal starts never show it. */
private const val SLOW_RESOLVE_HINT_MS = 6_000L

/** Times one episode may move to another source because its copy was in
 *  the wrong language, before the app settles for what it has. */
private const val MAX_LANGUAGE_MOVES = 3

/** How many native-HLS failures before we conclude the proxy + ExoPlayer
 *  path is genuinely broken and try the WebView iframe fallback. With the
 *  proxy in place this should almost never fire — it only matters if the
 *  proxy itself is unable to resolve, e.g. donis is down end-to-end.
 *  Raised 6 → 10: with the proxy's last-good cache absorbing transient
 *  upstream 5xx, a real upstream-down event is the only thing that
 *  drives this counter up. A 5-minute session was hitting 6 too easily
 *  on borderline-flaky channels and dumping the user into the (Adscore-
 *  blocked) WebView path. */
// v0.1.78: 10 → 25. Mid-game CDN hiccups (load spikes during live sports) were
// running this counter up to 10 in a few minutes and dumping the user into the
// raw dlhd iframe page mid-retry — the "shows daddy live page when reconnecting"
// complaint. The native resolver retry path almost always recovers; reserve the
// WebView path for genuinely-broken streams.
private const val MAX_RESOLVE_FAILURES_BEFORE_WEBVIEW: Int = 25

/** Refresh count that triggers the auto-failover to a sibling channel on
 *  the same scheduled event. Well below the WebView cap so a genuinely
 *  broken feed (like BBC One UK's CDN throwing 500s) hands off to a
 *  working sibling instead of the user staring at a frozen frame. */
private const val AUTO_FAILOVER_AFTER: Int = 3

/** While offline, the player's fallback retry; the return of the internet
 *  restarts it sooner (MainViewModel.onInternetBack). */
private const val OFFLINE_RETRY_MS: Long = 20_000L

/** Probe up to this season number when discovering hidden seasons that
 *  the H5 detail endpoint under-reports. ~5 covers most network shows
 *  without spamming the origin. */
private const val HIDDEN_SEASON_PROBE_MAX: Int = 6

/** Rolling window for the failure counter. A channel that's been quiet
 *  for this long is presumed healthy again — reset the counter so a
 *  brand-new failure doesn't immediately trigger fallback based on
 *  ancient history. */
private const val FAILURE_WINDOW_MS: Long = 5 * 60 * 1000L  // 5 minutes

/** Wait before each in-place live retry, by how many troubles in a row. The
 *  first is immediate, as before; after that the source is asked less and
 *  less often instead of every few seconds. */
private val LIVE_RETRY_STEPS_MS = longArrayOf(0L, 2_000L, 4_000L, 8_000L, 15_000L, 30_000L, 60_000L)

/** While the source has asked us to wait (or can't be read), check back at
 *  least this often. */
private const val PAUSED_RETRY_MAX_MS: Long = 5 * 60 * 1000L

/** Window after a content switch during which progress saves are dropped,
 *  to keep the previous item's stale tail position from corrupting the new
 *  item's resume point. Covers the resolve (~1-2s) + the player's media
 *  swap; the new item's real saves start flowing ~5s in, well after. */
private const val CONTENT_SWITCH_SUPPRESS_MS: Long = 3_000L

/** How long the live catalog may sit before [MainViewModel.loadLiveIfStale]
 *  re-pulls channels.json. The app used to fetch the catalog exactly once per
 *  launch and keep it forever, so a single bad publish (a throttled scrape
 *  that marked most channels "down") blanked the grid until the app was
 *  killed. Reloading a stale catalog lets the app recover on its own. */
private const val LIVE_RELOAD_INTERVAL_MS: Long = 10 * 60 * 1000L  // 10 minutes

data class UiState(
    val tab: Tab = Tab.HOME,
    val screen: Screen = Screen.TABS,
    val home: HomeContent? = null,
    val homeLoading: Boolean = false,
    val query: String = "",
    val searchType: SubjectType = SubjectType.ALL,
    val searchResults: List<Item> = emptyList(),
    val searchLoading: Boolean = false,
    val detailItem: Item? = null,
    val details: Details? = null,
    val detailLoading: Boolean = false,
    val play: PlayInfo? = null,
    val playLoading: Boolean = false,
    val autoplayNext: Boolean = true,
    val currentSe: Int? = null,
    val currentEp: Int? = null,
    val resumeMs: Long = 0,
    val showRemote: Boolean = false,
    val suggestRemote: Boolean = false,
    val showSettings: Boolean = false,
    val error: String? = null,
    val availability: Availability = Availability.UNKNOWN,
    // ---- Live TV state ----
    val liveSubTab: LiveSubTab = LiveSubTab.CHANNELS,
    val liveChannels: List<Channel> = emptyList(),
    val liveSchedule: List<ScheduleEvent> = emptyList(),
    val liveLoading: Boolean = false,
    val liveError: String? = null,
    /** null = "All". Otherwise the selected `group` value (e.g. "USA (DADDY LIVE)"). */
    val liveGroup: String? = null,
    val liveQuery: String = "",
    /** Current network state from [com.moviebox.tv.debug.NetworkMonitor].
     *  Used by HomeScreen to render the quiet banner / full-page error. */
    val networkState: com.moviebox.tv.debug.NetworkMonitor.State =
        com.moviebox.tv.debug.NetworkMonitor.State.Online,
    /** Bumped each time the internet comes back after an outage; the live
     *  player starts again at once instead of waiting out its retry. */
    val netBackTick: Int = 0,
    /** Update found on GitHub releases, if any. Null until the launch-time
     *  UpdateChecker resolves; null again if we're already on latest. */
    val updateAvailable: com.moviebox.tv.debug.UpdateChecker.Result? = null,
    /** User dismissed the update banner on the TV for this version — don't
     *  re-show it for the rest of this session. */
    val updateDismissedFor: String? = null,
    /** Channel whose stream we're currently trying to play. Used by the
     *  PlayerScreen to spin up the WebView fallback when direct HLS fails. */
    val currentLiveChannel: Channel? = null,
    /** When true, render LiveWebPlayer instead of the native ExoPlayer for
     *  the active live stream. Flipped by [MainViewModel.fallbackToWebPlayer]
     *  after the HLS path errors. */
    val useLiveWebPlayer: Boolean = false,

    /** Monotonic counter bumped each time a channel is added to the
     *  software-decoder set. PlayerScreen includes it in its `remember`
     *  key for ExoPlayer so a hardware-flap-during-playback triggers a
     *  one-shot rebuild with the FFmpeg-preferred renderer factory. The
     *  *value* doesn't matter; only that it changes. */
    val softwareDecoderRevision: Int = 0,

    /** Per-channel playback health (keyed by channelId). Populated from
     *  Room's `channel_health` table. Empty entries mean the channel has
     *  no recorded trouble — Compose looks it up by id to decide whether
     *  to show the "Often unstable" badge on the grid card. */
    val channelHealth: Map<String, ChannelHealthEntity> = emptyMap(),
    /** Latest deep-sweep results from data/health.json. Advisory only —
     *  drives a "Often offline" badge on channel cards. Channels not in
     *  this map have no recent sweep data; treat as "unknown" (no badge,
     *  no penalty). */
    val channelSweep: Map<String, com.moviebox.tv.data.live.HealthEntry> = emptyMap(),
    /** Set of channelIds the user has starred. Drives the star overlay
     *  on each ChannelCard and the "Favourites" strip at the top of the
     *  LIVE tab. */
    val liveFavouriteIds: Set<String> = emptySet(),
    /** Pinned channels in starred-order (newest first). Used to render
     *  the favourites strip without joining ids back to the catalog. */
    val liveFavouriteChannels: List<com.moviebox.tv.data.local.LiveFavouriteEntity> = emptyList(),
)

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val repo = Repository()
    private val liveRepo = LiveTvRepository()
    private val liveResolver = LiveResolver()
    private val liveProxy = com.moviebox.tv.data.live.LiveStreamProxy(liveResolver)
    private val updateChecker = com.moviebox.tv.debug.UpdateChecker()
    @Volatile private var pendingUpdate: com.moviebox.tv.debug.UpdateChecker.Result? = null
    fun pendingUpdateJson(): String =
        pendingUpdate?.toJson() ?: """{"available":false}"""
    private val db = AppDatabase.get(app)
    private val favDao = db.favourites()
    private val watchDao = db.watchHistory()
    private val downloadDao = db.downloads()
    private val channelHealthDao = db.channelHealth()
    private val liveFavDao = db.liveFavourites()

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    override fun onCleared() {
        super.onCleared()
        // Release the live-stream proxy socket. ViewModel is destroyed when
        // the user leaves the app — without this the bound port lingers
        // until process death, which is benign but noisy in logcat.
        runCatching { liveProxy.stop() }
    }

    val favourites: StateFlow<List<Item>> = favDao.all()
        .map { list ->
            val deny = TastePrefs.denyLanguages()
            list.map { it.toItem() }
                .filter { Repository.keepByLanguage(it.title, deny) }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val favouriteIds: StateFlow<Set<String>> = favDao.allIds()
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** Live-channel pins. Drives the "favourites strip" at the top of the
     *  Live tab and the star icon on each ChannelCard. */
    val liveFavourites: StateFlow<List<com.moviebox.tv.data.local.LiveFavouriteEntity>> =
        liveFavDao.all()
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val liveFavouriteIds: StateFlow<Set<String>> = liveFavDao.allIds()
        .map { it.toSet() }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    fun toggleLiveFavourite(channel: com.moviebox.tv.data.live.Channel) {
        viewModelScope.launch {
            if (liveFavDao.isFavourite(channel.id)) {
                liveFavDao.remove(channel.id)
            } else {
                liveFavDao.add(
                    com.moviebox.tv.data.local.LiveFavouriteEntity(
                        channelId = channel.id,
                        name = channel.name,
                        logoUrl = channel.logo,
                        group = channel.group,
                        addedAt = System.currentTimeMillis(),
                    )
                )
            }
        }
    }

    /** Subtitles of what is playing: the shown track, its cues, timing
     *  offset and where the credits start. Shared by the TV's CC menu and
     *  the phone remote (see Subtitles.kt). */
    val subtitles = SubtitleSession(app, viewModelScope)

    /** Key that stays the same across a show's episodes (and its rotating
     *  subjectIds), for per-show subtitle and credits memory. */
    fun showKeyFor(play: PlayInfo): String =
        SubtitleSession.showKeyOf(_state.value.detailItem?.title?.ifBlank { null } ?: play.title)

    /** Intro, recap and credits times for the stream that is playing, from
     *  The Intro DB; null when it has none (or until it answers). Drives the
     *  player's "Skip intro" pill and brings the next-episode countdown to
     *  where the credits really start. */
    private val _skipTimes = MutableStateFlow<SkipTimes?>(null)
    val skipTimes: StateFlow<SkipTimes?> = _skipTimes.asStateFlow()
    private var skipTimesFor: String? = null

    /** [times] belong to the stream at [mediaUrl] only: while the next title
     *  loads, the previous one's intro must not offer a skip (position 0:00
     *  fell inside Rick and Morty S1E3's intro as a film started). */
    data class SkipTimes(val mediaUrl: String, val times: com.moviebox.tv.net.IntroDb.Times)

    /** Skip times for [play], or null when they are for something else. */
    fun skipTimesFor(play: PlayInfo?): com.moviebox.tv.net.IntroDb.Times? =
        _skipTimes.value?.takeIf { play != null && it.mediaUrl == play.mediaUrl }?.times

    /** Called by the player once [play]'s duration is known; looks the times
     *  up once per stream. */
    fun lookUpSkipTimes(play: PlayInfo, durationMs: Long) {
        if (play.isLive || durationMs <= 0) return
        val key = play.mediaUrl
        if (skipTimesFor == key) return
        skipTimesFor = key
        _skipTimes.value = null
        val item = _state.value.detailItem
        viewModelScope.launch {
            val tm = repo.tmdbFor(
                providerSubjectId = play.providerSubjectId,
                title = item?.title?.ifBlank { null } ?: play.title,
                year = item?.year,
                isSeries = play.season > 0,
            ) ?: return@launch
            val times = com.moviebox.tv.net.IntroDb.lookup(
                tmdbId = tm.first, isTv = tm.second,
                season = play.season, episode = play.episode,
                durationMs = durationMs,
            ) ?: return@launch
            if (skipTimesFor == key) _skipTimes.value = SkipTimes(key, times)
        }
    }

    val continueWatching: StateFlow<List<WatchHistoryEntity>> =
        // Every row, not just unfinished ones: a show's card is its LATEST
        // episode, finished or not (opening a finished one starts the next,
        // see resumeFrom). Taking the newest unfinished row instead brought
        // back an episode left half-watched days before the ones after it.
        watchDao.all()
            .map { list ->
                val deny = TastePrefs.denyLanguages()
                // Live channel names, so a legacy live-TV row (the "Fox Usa"
                // entry from an old subjectId mixup) never shows in Continue
                // Watching — live has no resume position. Best-effort
                // snapshot: empty until the live catalog loads, then it
                // filters. New live saves are already blocked in saveProgress.
                val liveNames = _state.value.liveChannels
                    .asSequence().map { it.name.trim().lowercase() }.toSet()
                list.asSequence()
                    .filter { Repository.keepByLanguage(it.title, deny) }
                    .filter { it.title.trim().lowercase() !in liveNames }
                    // Drop subjectIds we've already learned are dead —
                    // a movie that surfaced once, was tapped, failed to
                    // resolve and got UnavailableCatalog.mark'd. Without
                    // this filter it would still appear in Continue
                    // Watching and the user would tap it again, get the
                    // same error ("the recent shows a thing that isn't
                    // actually there"). Same filter Repository uses for
                    // home rows — keeps the two surfaces consistent.
                    .filter { !UnavailableCatalog.isUnavailable(it.subjectId) }
                    // Collapse to ONE card per title. aoneroom rotates
                    // subjectIds, so the same show/film can hold several
                    // ids in history (the "two Family Guy / two Scary Movie
                    // cards" bug). Deduping by normalized TITLE — not
                    // subjectId — collapses those across id rotations while
                    // still showing the newest episode of a series (rows
                    // arrive newest-first from the DAO, so distinctBy keeps
                    // the freshest). Distinct same-title-different-show
                    // collisions are rare enough to accept.
                    // Keyed by the SHOW (TitleClean.showKey): "S13E5 · Family
                    // Guy", "Family Guy" and "Family Guy S1-S23" were three
                    // cards of one show (2026-10-15).
                    .map { it.copy(title = com.moviebox.tv.data.TitleClean.stripEpisodeLabel(it.title)) }
                    .distinctBy { com.moviebox.tv.data.TitleClean.showKey(it.title) }
                    // A watched film is done; a series goes on with the next
                    // episode. durationMs==0 (unknown) is kept.
                    .filter { it.season > 0 || it.durationMs <= 0 || !it.finished }
                    .take(30)
                    .toList()
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    val downloads: StateFlow<List<DownloadEntity>> =
        downloadDao.all()
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** Set of "subjectId|se|ep" keys the user has FINISHED (watched to
     *  within 20 s of the end). The episode picker reads this to draw a
     *  watched check on completed episodes and a "Season complete" mark
     *  when every present episode in a season is finished. */
    /** Keys of everything followed — the TV sports guide's bells read it. */
    val followKeys: StateFlow<Set<String>> =
        db.follows().allKeys()
            .map { it.toSet() }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    /** The bell on a match in the TV sports guide: a reminder for THIS
     *  event. Stored as a SHOW follow on the event's own title, which
     *  [com.moviebox.tv.data.live.FollowMatcher] matches against that title
     *  only — so it rings for this match (and a repeat with the same title),
     *  not for every game either team plays. Pressing it again removes it. */
    fun toggleEventReminder(e: com.moviebox.tv.data.live.ScheduleEvent): Boolean {
        val label = Glyphs.plain(e.title)
        val key = com.moviebox.tv.data.live.FixtureParser.canonical(label)
        if (key.isBlank()) return false
        val on = key !in followKeys.value
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val dao = db.follows()
            if (on) {
                dao.add(
                    com.moviebox.tv.data.local.FollowEntity(
                        key = key,
                        label = label,
                        kind = com.moviebox.tv.data.local.FollowKind.SHOW.name,
                        remindMinutes = com.moviebox.tv.data.local.FollowEntity.DEFAULT_LEAD_MINUTES,
                        remind = true,
                        addedAt = System.currentTimeMillis(),
                    ),
                )
            } else {
                dao.remove(key)
            }
            runCatching {
                com.moviebox.tv.reminders.ReminderScheduler.reschedule(
                    getApplication(),
                    com.moviebox.tv.reminders.ReminderWarm
                        .scheduleOrCached(_state.value.liveSchedule),
                )
            }
        }
        return on
    }

    /** Every history row keyed "subjectId|se|ep" — the TV title page reads
     *  per-episode progress and the resume point from it. */
    val historyByKey: StateFlow<Map<String, WatchHistoryEntity>> =
        watchDao.all()
            .map { list -> list.associateBy { it.key } }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    val watchedKeys: StateFlow<Set<String>> =
        watchDao.all()
            .map { history ->
                history.asSequence()
                    .filter { it.finished }
                    .map {
                        WatchHistoryEntity.keyOf(
                            it.subjectId,
                            it.season.takeIf { s -> s > 0 },
                            it.episode.takeIf { e -> e > 0 },
                        )
                    }
                    .toSet()
            }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptySet())

    init {
        // Load the channel list up front, from cache.
        //
        // It used to load only when the user SWITCHED to the Live tab, when
        // the phone remote asked, or when they hit a retry button. So after
        // any restart that lands straight on Live — which is where a TV that
        // was watching live comes back to — nothing triggered a load and the
        // tab showed an empty grid. Reported as "live tv channels have
        // disappeared", with 752 perfectly good channels sitting in the
        // cache file the whole time.
        //
        // loadLiveIfStale reads that cache first and only re-fetches when it
        // is actually old, so this costs a restart nothing.
        loadLiveIfStale()

        // One-shot reset of bounce counters on this version. v0.1.42
        // added the ffmpeg audio decoder — channels that were stuck
        // web-only because of TCL's 24 kHz audio rejection (FOX USA,
        // FOXNY USA) can now play natively. Without this wipe, the
        // cached webOnlyHint=true from yesterday's failures sends them
        // straight to the WebView fallback and the ffmpeg path never
        // gets exercised. Gated on a SharedPref flag so it only runs
        // once per install — subsequent boots use the normal learned
        // health.
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val prefs = app.getSharedPreferences("migrations", android.content.Context.MODE_PRIVATE)
            if (!prefs.getBoolean("reset_health_ffmpeg_v1", false)) {
                runCatching { channelHealthDao.resetAllBounces() }
                prefs.edit().putBoolean("reset_health_ffmpeg_v1", true).apply()
                android.util.Log.i("LiveDiag",
                    "VM one-shot: reset channel-health bounce counts " +
                        "(ffmpeg renderer now available)")
            }
        }
        // Start the LiveStreamProxy eagerly so its 127.0.0.1 socket is
        // bound by the time the user picks their first channel. The lazy
        // start-on-first-playChannel path was prone to a race: if the
        // user tapped a channel before the NanoHTTPD bind completed,
        // [LiveStreamProxy.proxyUrl] returned null and playback fell
        // through to the catalog's cached (often expired) stream URL —
        // observed on the TV after a fresh launch where logcat showed
        // no PROXY events and no listening port in /proc/$PID/net/tcp.
        // Calling start() here is idempotent and cheap (~5 ms to bind).
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { liveProxy.start() }
        }
        // Mirror live favourites into UiState so Compose can read it
        // synchronously without each ChannelCard subscribing to a Flow.
        viewModelScope.launch {
            liveFavDao.all().collect { rows ->
                _state.update {
                    it.copy(
                        liveFavouriteChannels = rows,
                        liveFavouriteIds = rows.map { f -> f.channelId }.toSet(),
                    )
                }
            }
        }
        // Mirror channel health into UiState so Compose can read it
        // synchronously from `state.channelHealth[ch.id]` without each
        // ChannelCard subscribing to its own DAO query.
        viewModelScope.launch {
            channelHealthDao.all().collect { rows ->
                val map = rows.associateBy { it.channelId }
                _state.update { it.copy(channelHealth = map) }
            }
        }
    }

    private val homeFlow = MutableStateFlow<HomeContent?>(null)

    /** Personalized picks scored from the watch history's taste profile. */
    val recommendations: StateFlow<List<Item>> =
        combine(homeFlow, watchDao.all()) { home, history ->
            val pool = home?.let {
                it.rows.flatMap { r -> r.items } + it.heroes.map { h -> h.item }
            } ?: emptyList()
            val deny = TastePrefs.denyLanguages()
            Recommendations.recommend(pool, history)
                .filter { Repository.keepByLanguage(it.title, deny) }
                // Drop titles we've already learned don't bridge to a real
                // aoneroom stream (released but not on the source yet) — so
                // the auto-advance never lands on a dead pick. The future-
                // release filter in TmdbRepository.toItem handles the
                // "not yet out" case; this handles "out but not available".
                .filter { !UnavailableCatalog.isUnavailable(it.subjectId) }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** subjectId → last-seen cover URL. Populated whenever we encounter an
     *  Item with a cover (search hits, openItem, remotePlay, history rows).
     *  Used as a fallback in saveProgress so an auto-advance to a brand new
     *  Item (no cover yet) doesn't wipe the Continue Watching poster. */
    private val knownCovers = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun coverFor(subjectId: String): String? = knownCovers[subjectId]
    private fun rememberCover(item: Item?) {
        item?.subjectId?.let { id ->
            item.coverUrl?.takeIf { it.isNotBlank() }?.let { knownCovers[id] = it }
        }
    }

    private var subjectId: String = ""
    /**
     * If the current item was bridged from TMDB, holds the original tmdb id so
     * a later resolve() failure can mark it as unavailable.
     */
    private var pendingTmdbId: String? = null
    private var dub: String = "Original"
    // Default to 720p: smoother on weak hardware/connections and far more
    // likely to be hardware-decoded (H.264) than 1080p HEVC. Users can bump up.
    private var quality: String = DEFAULT_QUALITY

    val contentKey: String
        get() = "$subjectId|${_state.value.currentSe}|${_state.value.currentEp}"

    init {
        loadHome()
        backfillHistoryCovers()
        prevalidateRecommendations()
        // Fire one update check on launch. Public GitHub release lookup,
        // no token. Failures are silent — SPA / TV banner just won't show.
        viewModelScope.launch {
            val result = updateChecker.check(com.moviebox.tv.BuildConfig.VERSION_NAME)
            pendingUpdate = result
            if (result != null) {
                _state.update { it.copy(updateAvailable = result) }
                com.moviebox.tv.debug.Telemetry.note(
                    com.moviebox.tv.debug.Telemetry.Severity.INFO,
                    "Update available: ${result.name}",
                )
                com.moviebox.tv.debug.ProviderHealth.success("github")
            } else {
                com.moviebox.tv.debug.ProviderHealth.success("github")
            }
        }
        // The internet came back after an outage: whatever failed meanwhile
        // failed for that reason alone. Clear it and start the live stream
        // again now, instead of after a back-off that grew while offline.
        viewModelScope.launch {
            var offlineSince = 0L
            com.moviebox.tv.debug.NetworkMonitor.state.collect { st ->
                val offline = st != com.moviebox.tv.debug.NetworkMonitor.State.Online
                if (offline) {
                    if (offlineSince == 0L) offlineSince = System.currentTimeMillis()
                } else if (offlineSince != 0L) {
                    val since = offlineSince
                    offlineSince = 0L
                    onInternetBack(since)
                }
                if (st != _state.value.networkState) {
                    _state.update { it.copy(networkState = st) }
                }
            }
        }
        // Tick the NetworkMonitor + persist today's telemetry snapshot
        // every 10s. Cheap — just reads atomic counters into SharedPrefs.
        viewModelScope.launch {
            while (true) {
                kotlinx.coroutines.delay(10_000)
                com.moviebox.tv.debug.NetworkMonitor.tick()
                com.moviebox.tv.debug.Telemetry.persistTodaySnapshot()
                // Expose network state to the UI so the home banner /
                // full-page error can react without each screen having to
                // observe the StateFlow.
                val netNow = com.moviebox.tv.debug.NetworkMonitor.state.value
                if (netNow != _state.value.networkState) {
                    _state.update { it.copy(networkState = netNow) }
                }
            }
        }
    }

    fun dismissUpdateBanner() {
        val v = _state.value.updateAvailable?.tag ?: return
        _state.update { it.copy(updateDismissedFor = v) }
    }

    fun openUpdateInBrowser(context: android.content.Context) {
        val u = _state.value.updateAvailable ?: return
        val intent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse(u.apkUrl.ifBlank { u.htmlUrl }),
        ).apply { addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK) }
        runCatching { context.startActivity(intent) }
    }

    /** One-tap in-app update: download via DownloadManager, then pop the
     *  system install confirmation. Falls back to the browser path if the
     *  release didn't expose a .apk asset (e.g. tag pushed before the CI
     *  artifact uploaded). */
    fun installUpdate(context: android.content.Context) {
        val u = _state.value.updateAvailable ?: return
        if (u.apkUrl.isBlank() || !u.apkUrl.endsWith(".apk", ignoreCase = true)) {
            openUpdateInBrowser(context); return
        }
        com.moviebox.tv.debug.UpdateInstaller.download(
            context, apkUrl = u.apkUrl, version = u.tag,
        )
    }

    /** One-shot startup migration: backfill missing covers in the watch
     *  history. Entries written before v0.1.83 stored coverUrl=null because
     *  the auto-advance path didn't preserve it — Continue Watching then
     *  rendered as a list of names with no posters. For each row with a
     *  blank cover we do a single H5 search by title, take the first hit's
     *  cover, and update the row. Bounded: at most one search per row, the
     *  whole thing runs once per launch, and any failure is silent. */
    /** Background-validate TMDB items in the recommendation pool: try the
     *  H5 search bridge once for each, and mark the failures as unavailable
     *  so they never reach the recommendations row. This is what stops the
     *  "Supergirl → Couldn't auto-match" loop at the source — before, items
     *  were only marked dead AFTER the user tapped one. Capped + throttled
     *  so it can't hammer the API on a fresh launch. */
    private fun prevalidateRecommendations() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            // Wait for the home feed to populate, then check the first ~30
            // TMDB items. Empirically that covers ~5 recommendation rows;
            // anything past that, the user can prune as they go.
            kotlinx.coroutines.delay(2_500)
            val home = homeFlow.value ?: return@launch
            val pool = (home.rows.flatMap { r -> r.items } + home.heroes.map { it.item })
                .distinctBy { it.subjectId }
                .filter { it.subjectId.startsWith("tmdb:") }
                .filter { !UnavailableCatalog.isUnavailable(it.subjectId) }
                .take(30)
            for (item in pool) {
                runCatching {
                    val match = repo.resolveByTitle(item.title, item.year, item.isSeries)
                    if (match == null) {
                        UnavailableCatalog.mark(item.subjectId)
                        android.util.Log.i(
                            "VodDiag",
                            "prevalidate: marked unavailable ${item.title}",
                        )
                    }
                }
                kotlinx.coroutines.delay(120)  // be a good citizen
            }
        }
    }

    private fun backfillHistoryCovers() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val rows = runCatching { watchDao.allOnce() }.getOrNull() ?: return@launch
            // Covers this backfill used to get wrong: it took MovieBox's top
            // search hit whatever its title, and a row from another source
            // (a "7m:" id never matches a MovieBox one) got another show's
            // poster for good — American Dad showed Rick and Morty, Bob's
            // Burgers The Cleveland Show (2026-10-29). Such a row has a
            // MovieBox image on a non-MovieBox id; looked up again once.
            val prefs = getApplication<android.app.Application>()
                .getSharedPreferences("migrations", android.content.Context.MODE_PRIVATE)
            val repair = !prefs.getBoolean("history_covers_v2", false)
            val suspect = if (!repair) emptyList() else rows.filter { r ->
                !r.subjectId.all(Char::isDigit) && r.coverUrl.orEmpty().contains("aoneroom.com")
            }
            // First pass: pre-populate knownCovers from rows that ALREADY have
            // a cover. That way /api/history's in-process fallback can serve
            // posters for the missing rows immediately, even before the async
            // search-backfill below finishes.
            rows.forEach { r ->
                if (r in suspect) return@forEach
                r.coverUrl?.takeIf { it.isNotBlank() }?.let { knownCovers[r.subjectId] = it }
            }
            val missing = rows.filter { it.coverUrl.isNullOrBlank() && it.title.isNotBlank() } +
                suspect
            if (missing.isNotEmpty()) android.util.Log.i(
                "VodDiag",
                "backfillHistoryCovers: ${missing.size} rows missing covers " +
                    "(${suspect.size} to look up again)",
            )
            for (row in missing.take(50)) {  // hard cap so a huge history can't hammer the API
                runCatching {
                    val cover = historyCoverFor(row)
                    if (cover != null) knownCovers[row.subjectId] = cover
                    else knownCovers.remove(row.subjectId)
                    if (cover != null || row in suspect) watchDao.upsert(row.copy(coverUrl = cover))
                }
                kotlinx.coroutines.delay(80)  // gentle, don't burst the H5 search rate limit
            }
            if (repair) prefs.edit().putBoolean("history_covers_v2", true).apply()
        }
    }

    /** The poster for a history row: TMDB's own for a TMDB-keyed id, else a
     *  MovieBox search hit that IS this title (same id, or the same show
     *  name) — never just the top hit. Null when nothing matches. */
    private suspend fun historyCoverFor(row: WatchHistoryEntity): String? {
        repo.tmdbPosterFor(row.subjectId)?.let { return it }
        val items = com.moviebox.tv.net.H5Api.search(row.title, perPage = 5)
        val key = com.moviebox.tv.data.TitleClean.showKey(row.title)
        val same = items.filter { com.moviebox.tv.data.TitleClean.showKey(it.title) == key }
        val pick = items.firstOrNull { it.subjectId == row.subjectId }
            ?: same.firstOrNull { row.year != null && it.year == row.year }
            ?: same.firstOrNull()
        return pick?.coverUrl?.takeIf { it.isNotBlank() }
    }

    fun loadHome() {
        _state.update { it.copy(homeLoading = true, error = null) }
        viewModelScope.launch {
            // Start with an empty content so the UI paints immediately, then
            // fill each row as its fetch returns — beats waiting for the slowest.
            val initial = com.moviebox.tv.data.HomeContent(
                heroes = emptyList(), rows = emptyList(),
            )
            homeFlow.value = initial
            _state.update { it.copy(home = initial, homeLoading = false) }
            repo.streamHome(
                onHero = { hero ->
                    _state.update { s ->
                        val cur = s.home ?: initial
                        val next = cur.copy(heroes = cur.heroes + hero)
                        homeFlow.value = next
                        s.copy(home = next)
                    }
                    enrichHero(hero)
                },
                onRow = { row ->
                    _state.update { s ->
                        val cur = s.home ?: initial
                        val next = cur.copy(rows = cur.rows + row)
                        homeFlow.value = next
                        s.copy(home = next)
                    }
                },
                onError = { e ->
                    _state.update { it.copy(error = e.message) }
                },
            )
        }
    }

    /** The billboard heroes come from the source's trending list, which has
     *  no synopsis and only a portrait cover — the TV billboard showed a
     *  cropped poster and no text. Fold in TMDB's landscape backdrop,
     *  overview and rating, in the background, one hero at a time. */
    private fun enrichHero(hero: com.moviebox.tv.data.Hero) {
        viewModelScope.launch {
            val meta = runCatching {
                repo.enrichMetadata(hero.item.title, hero.item.year, hero.item.isSeries)
            }.getOrNull() ?: return@launch
            _state.update { s ->
                val cur = s.home ?: return@update s
                val heroes = cur.heroes.map { h ->
                    if (h.item.subjectId != hero.item.subjectId) h
                    else h.copy(
                        item = h.item.copy(
                            overview = h.item.overview?.takeIf { it.isNotBlank() } ?: meta.overview,
                            rating = h.item.rating?.takeIf { it > 0 } ?: meta.rating,
                        ),
                        backdropUrl = meta.backdropUrl ?: h.backdropUrl,
                        tagline = h.tagline.ifBlank { meta.overview.orEmpty() },
                    )
                }
                val next = cur.copy(heroes = heroes)
                homeFlow.value = next
                s.copy(home = next)
            }
        }
    }

    fun selectTab(tab: Tab) {
        liveReturnHome = false
        _state.update { it.copy(tab = tab) }
        if (tab == Tab.LIVE) loadLiveIfStale()
    }

    // ---- Live TV ----

    /** elapsedRealtime of the last successful catalog load. Drives
     *  [loadLiveIfStale]. */
    @Volatile private var liveLoadedAt = 0L

    /** Reload the catalog if we've never loaded it or the last good load is
     *  older than [LIVE_RELOAD_INTERVAL_MS]. Cheap to call on every LIVE-tab
     *  open / SPA poll — it no-ops while fresh. The first load uses the normal
     *  TTL path; a stale reload forces past the repo cache so a genuinely
     *  newer channels.json always wins. */
    fun loadLiveIfStale() {
        val s = _state.value
        if (s.liveLoading) return
        val stale = s.liveChannels.isEmpty() ||
            android.os.SystemClock.elapsedRealtime() - liveLoadedAt > LIVE_RELOAD_INTERVAL_MS
        if (stale) loadLive(force = liveLoadedAt != 0L)
    }

    fun loadLive(force: Boolean = false) {
        if (_state.value.liveLoading) return
        _state.update { it.copy(liveLoading = true, liveError = null) }
        viewModelScope.launch {
            runCatching {
                val channels = liveRepo.channels(force = force)
                val schedule = liveRepo.schedule(force = force)
                channels to schedule
            }.onSuccess { (c, s) ->
                liveLoadedAt = android.os.SystemClock.elapsedRealtime()
                _state.update {
                    it.copy(
                        liveChannels = c.ifEmpty { it.liveChannels },
                        // Same rule as the cold-load path: an empty result
                        // from a flaky host must not erase a good catalog.
                        liveSchedule = s.ifEmpty { it.liveSchedule },
                        liveLoading = false,
                    )
                }
                // Every schedule refresh is a chance for a followed team's
                // fixture to have appeared, moved, or been added to. The
                // scheduler is idempotent (alarms keyed by event, fires
                // recorded in a ledger) so re-running it here is cheap and
                // can't double-alert.
                runCatching {
                    com.moviebox.tv.reminders.ReminderWarm.cache(s)
                    com.moviebox.tv.reminders.ReminderScheduler
                        .reschedule(getApplication(), s)
                }
            }.onFailure { e ->
                _state.update {
                    it.copy(liveLoading = false, liveError = e.message)
                }
            }
            // Fetch the deep-sweep health snapshot in parallel. Best-effort
            // — if data/health.json hasn't been published yet (sweep cron
            // hasn't run), the map stays empty and nothing changes about
            // the live grid. Never blocks the user's live tab from
            // rendering.
            runCatching {
                val sweep = liveRepo.health(force = force)
                if (sweep.isNotEmpty()) {
                    _state.update { it.copy(channelSweep = sweep) }
                }
            }
        }
    }

    fun selectLiveSubTab(t: LiveSubTab) = _state.update { it.copy(liveSubTab = t) }
    fun selectLiveGroup(g: String?) = _state.update { it.copy(liveGroup = g) }
    fun onLiveQuery(q: String) = _state.update { it.copy(liveQuery = q) }

    /** Open the player for a TV channel.
     *
     *  Resolves a fresh, IP-signed stream URL via [LiveResolver] first; falls
     *  back to the catalog's cached [Channel.streamUrl] if the resolver
     *  fails. The resolver is necessary because the catalog's signed URLs
     *  are IP-bound to the scraper, not the playback device — see the
     *  IP-binding confirmation in `LIVE_TV_BUG_REPORT.md` §0.
     */
    /** How many recovery attempts have fired in the current rolling window
     *  for the current channel. Counts watchdog freezes and Source errors
     *  alike. Drives the WebView fallback threshold via
     *  [shouldFallbackToWebPlayer]. Resets on channel change, OR if the
     *  last failure was longer than [FAILURE_WINDOW_MS] ago (channel
     *  presumed recovered). */
    private var liveResolveFailures = 0

    /** Wall-clock ms of the last [refreshLiveStream] call, used for the
     *  rolling window reset. */
    private var lastResolveFailureAt = 0L

    /** Set of channelIds we've seen the TV's hardware decoder flap on
     *  this app session — see [LiveCodecFlapDetector]. Playback for any
     *  channel in this set is built with the FFmpeg software renderer
     *  preferred over the SoC's MediaCodec, sidestepping the
     *  segment-boundary tear-down storm we observed on the Realtek
     *  hardware path. In-memory for now; survives until app restart. */
    private val softwareDecoderChannels = mutableSetOf<String>()

    fun preferSoftwareDecoderFor(channelId: String): Boolean =
        channelId in softwareDecoderChannels

    /** Called by PlayerScreen when [LiveCodecFlapDetector] crosses its
     *  threshold. Adding the channel to the set + emitting a state
     *  update triggers the PlayerScreen's `remember(...)` key to change,
     *  which rebuilds ExoPlayer with the FFmpeg-preferred renderer. */
    fun markChannelAsCodecFlapping(channelId: String) {
        if (softwareDecoderChannels.add(channelId)) {
            com.moviebox.tv.debug.Telemetry.note(
                com.moviebox.tv.debug.Telemetry.Severity.WARN,
                "Codec flap on $channelId — switching to software decoder",
            )
            // Bump a state field so the Compose tree recomposes; the
            // value itself doesn't matter, only that it changed.
            _state.update { it.copy(softwareDecoderRevision = it.softwareDecoderRevision + 1) }
        }
    }

    /** Channels that have crashed AudioTrack init at an exotic sample rate
     *  (24 kHz football streams on this TCL, etc.). Tunneling mode bypasses
     *  our SonicAudioProcessor's 48 kHz resample so the raw 24 kHz reaches
     *  AudioTrack and crashes the player. Remember the channel and disable
     *  tunneling for the next attempt — the resample chain then runs. */
    private val nonTunnelingChannels = mutableSetOf<String>()

    private companion object {
        /** Never auto-switch on a stall more often than this. It was two
         *  minutes, and viewers reported the app "switches by itself" over a
         *  match (2026-10-14): a feed gets a real chance to settle first. */
        const val AUTO_SWITCH_COOLDOWN_MS = 10 * 60 * 1000L

        /** After the viewer picks a feed themselves, leave it alone this
         *  long unless it turns out broken. It was 5 minutes, and a feed that
         *  kept stalling stayed frozen that long with 30-odd other feeds of
         *  the match to hand ("buffering instead of finding alternatives",
         *  2026-10-24). A switch still needs a feed measured to be better. */
        const val MANUAL_PICK_GRACE_MS = 2 * 60 * 1000L

        /** After the internet returns, stalls are the stream catching up:
         *  no switching to another feed for this long. */
        const val NET_BACK_GRACE_MS = 60 * 1000L

        /** Moving away from a BROKEN feed (repeats, bad audio timing) may
         *  happen sooner than a stall switch, but not back-to-back. It was
         *  3 minutes, and a feed found broken 36 s after a switch was simply
         *  kept: the verdict was dropped (Hub Premier 3, 12 minutes of skips
         *  and stalls, 2026-10-24). Now 1 minute, and retried when it ends. */
        const val BROKEN_SWITCH_GAP_MS = 60 * 1000L

        /** Rest after an attempt that found no better feed.
         *
         *  90 s, not 5 min. The long rest was set to stop runaway probing,
         *  but on a live match the feed pool changes minute to minute and a
         *  five-minute silence is most of a half. [autoSwitchFeed]'s urgent
         *  path skips this entirely. */
        const val AUTO_SWITCH_FAILED_COOLDOWN_MS = 90 * 1000L

        /** Fresh restarts of one stuck live channel allowed in
         *  [LIVE_RESTART_WINDOW_MS] (see restartStuckLive). */
        const val LIVE_RESTART_MAX = 2
        const val LIVE_RESTART_WINDOW_MS = 10 * 60 * 1000L

        /** Probes to run when a stall forces a decision with no fresh
         *  measurements. Bounded so recovery stays quick. */
        const val AUTO_SWITCH_PROBE_LIMIT = 6

        /** A match-only feed is treated as on from this long before its
         *  listed kick-off... */
        const val MATCH_FEED_EARLY_S = 45 * 60L

        /** ...to this long after (extra time, penalties, a late start). */
        const val MATCH_FEED_LATE_S = 3 * 60 * 60L + 30 * 60L
    }

    fun disableTunnelingFor(channelId: String): Boolean =
        channelId in nonTunnelingChannels

    fun markChannelNeedsNoTunneling(channelId: String) {
        if (nonTunnelingChannels.add(channelId)) {
            com.moviebox.tv.debug.Telemetry.note(
                com.moviebox.tv.debug.Telemetry.Severity.WARN,
                "Audio sample-rate crash on $channelId — disabling tunneling",
            )
            // Re-use the existing softwareDecoderRevision bumper to force
            // ExoPlayer rebuild. PlayerScreen's `remember(isLive, ...)` key
            // already keys off live config; bumping triggers recreation
            // with the new tunneling flag applied during track selection.
            _state.update { it.copy(softwareDecoderRevision = it.softwareDecoderRevision + 1) }
        }
    }

    fun playChannel(ch: Channel) {
        // Deliberately picking a channel always gets a fresh attempt, even
        // if its source was declared down a moment ago. Automatic retries
        // do NOT reset that back-off — see LiveStreamProxy.clearSourceDown.
        runCatching { liveProxy.clearSourceDown(ch.id) }
        // Record the view so live TV shows up in viewing history — channels
        // were previously never recorded anywhere, leaving the "TV stations"
        // side of history empty. Kept out of WatchHistory on purpose: a
        // channel has no position to resume.
        runCatching {
            com.moviebox.tv.data.local.LiveRecents.record(
                ctx = getApplication(), id = ch.id, name = ch.displayName,
                logo = ch.logo, group = ch.group,
                now = System.currentTimeMillis(),
            )
        }
        // The viewer's own pick: leave it alone for a while (see
        // autoSwitchFeed) and give it a fresh pool of alternates.
        if (!switchingAutomatically) {
            lastManualPickAt = android.os.SystemClock.elapsedRealtime()
            autoSwitchTried.clear()
            // The viewer's own pick gets quick retries again.
            liveTroubles.clear()
        }
        // Reset the auto-failover tried-set when the user manually picks
        // a channel. Auto-failover itself also calls playChannel, and that
        // path must preserve the set: comparing with the channel playing
        // before used to clear it on the automatic switches too (the channel
        // switched away from was never in the set), so the failover bounced
        // between the same two channels for good, "1/23 tried" every time
        // (TNT Sports 1 <-> USA Network, 2026-11-07).
        val prev = _state.value.currentLiveChannel?.id
        if (!switchingAutomatically && prev != null && ch.id != prev) {
            // User tapped a different channel entirely — starting fresh.
            triedFailoverAlternates.clear()
        }
        // If this channel has bounced ≥3 times back-to-back, the native
        // HLS path almost certainly won't work this time either — skip
        // the 90-s cascade and open the WebView fallback directly. A
        // single successful playback (>2 min) resets the counter and
        // re-enables the native attempt on the next tap.
        val healthRow = _state.value.channelHealth[ch.id]
        val webOnly = healthRow?.webOnlyHint == true
        // Switching from a channel that is on screen: keep its last picture
        // up until this one draws, instead of black (LiveFrame). Taken now,
        // while the old player's view still exists. A switch made while the
        // previous one is still starting keeps the picture already held.
        _state.value.let { cur ->
            if (cur.screen == Screen.PLAYER && cur.play?.isLive == true &&
                cur.play.mediaUrl.isNotBlank() && !cur.useLiveWebPlayer
            ) {
                LiveFrame.grab()
            }
        }
        // Flip into PLAYER immediately with a placeholder so the user sees
        // the player chrome populate while we resolve. mediaUrl stays blank
        // until the resolver lands — PlayerScreen waits on the blank URL
        // before constructing ExoPlayer.
        _state.update {
            it.copy(
                screen = Screen.PLAYER,
                play = PlayInfo(
                    title = ch.displayName,
                    mediaUrl = "",
                    selected = "LIVE",
                    qualities = emptyList(),
                    captions = emptyList(),
                    dubs = emptyList(),
                    selectedDub = "",
                    season = 0, episode = 0, episodeTitle = "",
                    durationSec = 0,
                    isLive = true,
                    subtitle = ch.group ?: "Live TV",
                ),
                playLoading = !webOnly,
                resumeMs = 0L,
                detailItem = null,
                details = null,
                currentSe = null, currentEp = null,
                error = null,
                currentLiveChannel = ch,
                useLiveWebPlayer = webOnly,
            )
        }
        liveResolveFailures = 0
        lastResolveFailureAt = 0L
        // Run the success-recorder on EVERY play, web or native. If the
        // channel is still selected after 2 min, mark it healthy — this
        // both unsticks unstableHint badges and clears webOnlyHint so
        // the native cascade is tried again next time.
        scheduleHealthSuccess(ch.id)
        if (webOnly) {
            // No resolve needed — PlayerScreen will render LiveWebPlayer
            // straight away. Telemetry still fires so debug rollups see
            // the play attempt.
            com.moviebox.tv.debug.Telemetry.onPlayStart(
                kind = "live", title = ch.displayName, channelId = ch.id,
            )
            com.moviebox.tv.debug.Telemetry.note(
                com.moviebox.tv.debug.Telemetry.Severity.INFO,
                "Channel ${ch.id} flagged web-only after " +
                    "${healthRow?.bounceCount} bounce(s); skipping native cascade",
            )
            return
        }
        viewModelScope.launch {
            // Spin up the proxy and prime its cache for this channel — the
            // first inner-playlist fetch triggers a sync resolve which we
            // do here on the IO dispatcher rather than blocking the
            // first /inner request from the player. If the proxy can't
            // resolve at all (network down at tap time), fall back to the
            // catalog's cached URL so the user still has *something* to
            // try, even if it's an expired token.
            val proxyReady = liveProxy.start()
            com.moviebox.tv.debug.Telemetry.onPlayStart(
                kind = "live", title = ch.displayName, channelId = ch.id,
            )
            // Resolve INTO the proxy cache. Calling the resolver directly
            // here threw the answer away and made the proxy race again on
            // the player's first /master — two full resolves per start.
            val resolved = runCatching {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    liveProxy.prime(ch.id)
                }
            }.getOrNull()
            // Nothing inside the viewer-facing budget. Don't start cold and
            // hope: keep resolving in the background with the patient budget
            // (a trickling source needs ~15 s, the blocking prime waits 9) so
            // the player's own /master retries find a warm cache instead of
            // failing their way to a stop.
            if (resolved == null) liveProxy.primeInBackground(ch.id)
            // Prefer the proxy URL (which transparently refreshes tokens
            // forever); fall back to the directly-resolved URL if the
            // proxy didn't come up; final fallback is the catalog's
            // stored URL even if it might be expired — at least the user
            // sees something attempt to play instead of staring at a
            // loading spinner with no feedback.
            //
            // IMPORTANT — the gate used to be `proxyReady && resolved != null`,
            // which meant a failure of the pre-resolve here (transient
            // donis 5xx, briefly-dead daddy endpoint, anything) skipped
            // the proxy entirely and pushed the user onto the catalog's
            // IP-bound URL — which then 403s on any device that doesn't
            // share the scraper's egress IP. The proxy already does its
            // own resolve on the first /inner request, so the pre-resolve
            // is purely a "prime the cache" optimisation. Don't let it
            // gate the proxy URL.
            val proxyUrl = if (proxyReady) liveProxy.proxyUrl(ch.id) else null
            val finalUrl = proxyUrl
                ?: resolved
                ?: ch.streamUrl
                ?: ""
            if (proxyUrl == null && resolved != null) {
                com.moviebox.tv.debug.Telemetry.note(
                    com.moviebox.tv.debug.Telemetry.Severity.WARN,
                    "Live proxy unavailable; using direct CDN URL " +
                        "(token expiry will end this session in ~60 min)",
                )
            }
            if (finalUrl.isBlank()) {
                _state.update { s ->
                    s.copy(
                        playLoading = false,
                        error = "Couldn't resolve \"${ch.displayName}\".",
                        screen = Screen.TABS, tab = Tab.LIVE, play = null,
                        currentLiveChannel = null, useLiveWebPlayer = false,
                    )
                }
                return@launch
            }
            _state.update { s ->
                if (s.currentLiveChannel?.id != ch.id) {
                    s
                } else {
                    s.copy(
                        play = s.play?.copy(mediaUrl = finalUrl),
                        playLoading = false,
                    )
                }
            }
            // No periodic refresh loop needed — the proxy refreshes its
            // token cache transparently while serving inner-playlist
            // requests. ExoPlayer never sees the URL change.
        }
    }

    /** PlayerScreen calls this when the native HLS player hits an
     *  InvalidResponseCodeException 401/403/410. With the LiveStreamProxy
     *  in place, this is now extremely rare — the proxy refreshes its
     *  cached upstream URL transparently before tokens expire. But the
     *  proxy itself could be down (port bind failed, etc.) or donis could
     *  be unreachable at refresh time, so we still surface a manual retry.
     *
     *  The retry just bumps the failure counter; PlayerScreen will reload
     *  the same proxy URL via its existing source-error retry, and the
     *  next /inner request will force a fresh resolve. */
    fun refreshLiveStream(): Boolean {
        val now = System.currentTimeMillis()
        val chId = _state.value.currentLiveChannel?.id ?: "?"
        // No internet: the channel isn't failing, so nothing counts against
        // it (25 counted failures ended the stream for good) and no other
        // feed is tried. The player starts again the moment the connection
        // returns (see netBackTick); this slow retry is only a fallback.
        if (com.moviebox.tv.debug.NetworkMonitor.isOffline()) {
            nextLiveRetryMs = OFFLINE_RETRY_MS
            android.util.Log.w(
                "LiveDiag",
                "VM ch=$chId no internet — waiting for it, not counting a failure",
            )
            com.moviebox.tv.data.live.LiveStatus.note(
                com.moviebox.tv.data.live.LiveStreamProxy.OFFLINE_NOTE,
            )
            return true
        }
        // Troubles in the last few minutes, across automatic switches, set
        // the wait before the next try: a feed that glitches now and then
        // still retries at once, a source failing over and over is asked
        // less and less often. Quiet for that long = a fresh start.
        while (liveTroubles.isNotEmpty() && now - liveTroubles.first() > FAILURE_WINDOW_MS) {
            liveTroubles.removeFirst()
        }
        if (liveTroubles.isEmpty()) triedFailoverAlternates.clear()
        liveTroubles.addLast(now)
        val trouble = liveTroubles.size
        nextLiveRetryMs = LIVE_RETRY_STEPS_MS[
            (trouble - 1).coerceAtMost(LIVE_RETRY_STEPS_MS.lastIndex)
        ]
        // The source asked us to wait, or changed its format: no retry and no
        // failover can help before that is over (other channels come from the
        // same server), and asking anyway is what stretches a ban. Try again
        // when it's over, checking every few minutes.
        val pause = runCatching { liveProxy.pauseFor(chId) }.getOrNull()
        if (pause != null) {
            lastErrorWasSourceDown = false
            nextLiveRetryMs = pause.leftMs.coerceIn(5_000L, PAUSED_RETRY_MAX_MS)
            val mins = (nextLiveRetryMs + 59_999L) / 60_000L
            android.util.Log.w(
                "LiveDiag",
                "VM ch=$chId paused: ${pause.reason} — next try in ${nextLiveRetryMs / 1000}s, " +
                    "no failover",
            )
            com.moviebox.tv.data.live.LiveStatus.note(
                "${pause.reason}. Trying again in $mins min…",
            )
            runCatching { liveProxy.invalidate(chId) }
            return true
        }
        val window = now - lastResolveFailureAt
        // Rolling-window reset: if the last failure was a while ago, the
        // channel has been healthy enough that we shouldn't hold the
        // earlier flaps against it. Lets a channel that briefly hiccupped
        // once an hour ago use its full retry budget on the new flap.
        if (window > FAILURE_WINDOW_MS) {
            liveResolveFailures = 0
            lastResolveFailureAt = 0L
        }
        liveResolveFailures += 1
        lastResolveFailureAt = now
        android.util.Log.w(
            "LiveDiag",
            "VM ch=$chId refreshLiveStream count=$liveResolveFailures " +
                "/${MAX_RESOLVE_FAILURES_BEFORE_WEBVIEW} " +
                "windowSinceLastFailMs=$window troubles5min=${liveTroubles.size} " +
                "nextTryIn=${nextLiveRetryMs}ms",
        )
        // User-visible: show which attempt we're on so a long loader
        // doesn't feel indefinite. Split the message by phase so the
        // most-likely-informative text wins:
        //   attempts 1-2:      still recovering, be optimistic
        //   attempts 3+:       we're about to auto-failover to a sibling
        //   near MAX:          about to fall to WebView (last resort)
        val statusMsg = when {
            liveResolveFailures >= MAX_RESOLVE_FAILURES_BEFORE_WEBVIEW - 2 ->
                "Native player struggling — switching to the browser player…"
            liveResolveFailures >= AUTO_FAILOVER_AFTER ->
                "Trying another channel for this event…"
            else ->
                "Reconnecting… (attempt $liveResolveFailures/" +
                    "${MAX_RESOLVE_FAILURES_BEFORE_WEBVIEW})"
        }
        com.moviebox.tv.data.live.LiveStatus.note(statusMsg)
        // Drop the proxy's cached resolution + the resolver's cached host so
        // the next /master fetch from ExoPlayer is forced to re-resolve from
        // scratch. Closes the death loop the user described as
        // "works → reconnects → works → reconnects → finally stops":
        // before this call, the proxy kept handing back the same dead
        // upstream URL on every prepare() retry, and only the proxy's own
        // 401/403/410 detection inside /inner would invalidate. Non-auth
        // failures (PlaylistStuck, mid-segment HTTP weirdness, transient
        // origin 5xx that fell off the retry budget) never triggered an
        // invalidation, so the player retried indefinitely on poisoned cache.
        runCatching { liveProxy.invalidate(chId) }

        // Auto-failover: after enough refreshes on the same channel, look
        // up the schedule for what event this channel is currently on,
        // find any sibling channels broadcasting the same event, and
        // hop to the first working one. Handles the "BBC One UK's dlhd
        // host is throwing 500s but the same match is also on channels
        // 5066 / 4003 / 4002" case: instead of the user staring at a
        // frozen frame while we cycle through dead hosts on the same
        // channel, we sidestep to another feed that works.
        //
        // Threshold: 3 refreshes. Well before MAX_RESOLVE_FAILURES_-
        // BEFORE_WEBVIEW (25) so we swap BEFORE the user gets dumped
        // on the Adscore-blocked WebView.
        // A 5xx means the origin is refusing, so move to a sibling feed on
        // the FIRST failure rather than re-preparing a dead source twice more
        // to satisfy a counter. Other errors (token expiry, a dropped
        // segment) still get the full in-place cascade, because those really
        // do recover in place.
        val hardDown = lastErrorWasSourceDown
        lastErrorWasSourceDown = false
        if (liveResolveFailures == AUTO_FAILOVER_AFTER ||
            (hardDown && liveResolveFailures == 1)
        ) {
            if (hardDown) {
                android.util.Log.w(
                    "LiveDiag",
                    "AUTO_FAILOVER ch=$chId early — upstream returned 5xx",
                )
            }
            // Paced like the retries: walking a long list of feeds that all
            // fail at once (a source-wide outage) shouldn't be a burst of
            // resolves either.
            val wait = nextLiveRetryMs
            viewModelScope.launch {
                if (wait > 0) kotlinx.coroutines.delay(wait)
                if (_state.value.currentLiveChannel?.id == chId) tryAutoFailoverLive(chId)
            }
        }
        return true
    }

    /** When the internet last came back (elapsedRealtime); see [autoSwitchFeed]. */
    @Volatile private var netBackAt = 0L

    private fun onInternetBack(offlineSinceMs: Long) {
        val secs = (System.currentTimeMillis() - offlineSinceMs) / 1000
        netBackAt = android.os.SystemClock.elapsedRealtime()
        runCatching { liveProxy.onNetworkBack(offlineSinceMs) }
        liveResolveFailures = 0
        lastResolveFailureAt = 0L
        liveTroubles.clear()
        nextLiveRetryMs = 0L
        lastAutoSwitchFailedAt = 0L
        lastErrorWasSourceDown = false
        val ch = _state.value.currentLiveChannel
        android.util.Log.i(
            "LiveDiag",
            "VM internet back after ${secs}s — live=${ch?.id ?: "none"} starting again",
        )
        if (ch != null && _state.value.play?.isLive == true) {
            // A blip too short to have stopped anything needs no words.
            if (secs >= 5) {
                com.moviebox.tv.data.live.LiveStatus.note("Connection is back. Reconnecting…")
            }
            _state.update { s ->
                if (s.error?.contains("offline", ignoreCase = true) == true) {
                    s.copy(netBackTick = s.netBackTick + 1, error = null)
                } else {
                    s.copy(netBackTick = s.netBackTick + 1)
                }
            }
        }
    }

    /** Set by the player when the last live error was an upstream 5xx.
     *  Read and cleared by [refreshLiveStream]. */
    @Volatile private var lastErrorWasSourceDown = false

    /** When recent live troubles happened, kept across automatic switches;
     *  see [refreshLiveStream]. */
    private val liveTroubles = ArrayDeque<Long>()
    @Volatile private var nextLiveRetryMs = 0L

    /** How long the player should wait before its next in-place retry. */
    fun liveRetryDelayMs(): Long = nextLiveRetryMs

    /** The player saw the origin refuse with a 5xx. */
    fun noteLiveSourceDown() {
        lastErrorWasSourceDown = true
    }

    /** Alternates we've already tried within the current failure cycle.
     *  Cleared when the user manually picks a different channel (see
     *  playChannel) so a fresh manual pick starts with a full pool. */
    private val triedFailoverAlternates = mutableSetOf<String>()

    private suspend fun tryAutoFailoverLive(failingChannelId: String) {
        if (com.moviebox.tv.debug.NetworkMonitor.isOffline()) {
            android.util.Log.i("LiveDiag", "AUTO_FAILOVER ch=$failingChannelId skipped — no internet")
            return
        }
        val schedule = runCatching { liveRepo.schedule() }
            .getOrNull() ?: return
        val channels = runCatching { liveRepo.channels() }
            .getOrNull() ?: return
        val nowSec = System.currentTimeMillis() / 1000
        val alternates = liveRepo.alternatesForEventOn(
            failingChannelId, channels, schedule, nowSec,
        )
        // Same language only, and never a feed already seen broken: this used
        // to take the FIRST alternate listed for the event, whatever its
        // commentary — an English viewer whose feed hiccupped three times
        // could land on a Polish one ("it switches by itself").
        val failingName = channels.firstOrNull { it.id == failingChannelId }?.name
            ?: _state.value.currentLiveChannel?.takeIf { it.id == failingChannelId }?.name
        val myLang = com.moviebox.tv.data.live.ChannelLanguage.guess(failingName)
        // The feed failing now is not one to come back to in this cycle.
        triedFailoverAlternates.add(failingChannelId)
        val next = alternates.asSequence()
            .filter { it.id != failingChannelId && it.id !in triedFailoverAlternates }
            .filter {
                com.moviebox.tv.data.live.ChannelLanguage.compatible(
                    myLang, com.moviebox.tv.data.live.ChannelLanguage.guess(it.name),
                )
            }
            .filter { com.moviebox.tv.data.live.FeedRanker.brokenReason(it.id) == null }
            .sortedBy { com.moviebox.tv.data.live.ChannelLanguage.preference(it.name) }
            .firstOrNull() ?: run {
            android.util.Log.i(
                "LiveDiag",
                "AUTO_FAILOVER ch=$failingChannelId exhausted — " +
                    "${alternates.size} sibling(s) tried; giving up",
            )
            // A 24/7 channel has no siblings; "All 0 channels for this event"
            // read as a bug.
            com.moviebox.tv.data.live.LiveStatus.note(
                when (alternates.size) {
                    0 -> "This channel is offline at the source right now"
                    1 -> "This channel and its alternate feed are offline"
                    else -> "All ${alternates.size} channels for this event are offline"
                },
            )
            _state.update { it.copy(
                error = "This channel and every alternate feed are offline right now.",
            ) }
            return
        }
        triedFailoverAlternates.add(next.id)
        android.util.Log.i(
            "LiveDiag",
            "AUTO_FAILOVER ch=$failingChannelId → ch=${next.id} (${next.displayName}) — " +
                "same event, ${triedFailoverAlternates.size}/${alternates.size} tried",
        )
        com.moviebox.tv.data.live.LiveStatus.note(
            "Switching to ${next.displayName} for this event…",
        )
        // Surface a small info toast via the existing error field. Not an
        // error — but the same top-of-screen banner is fine for now.
        _state.update { it.copy(
            error = "Switched to ${next.displayName} — original feed had issues.",
        ) }
        switchingAutomatically = true
        try { playChannel(next) } finally { switchingAutomatically = false }
    }

    /** Truly-last-resort fallback. Only called after refreshLiveStream has
     *  failed [MAX_RESOLVE_FAILURES_BEFORE_WEBVIEW] times in a row, which
     *  for the default 30-second base means ~10 minutes of unable-to-resolve
     *  before we give up on the native player and try the iframe pages. */
    /** The WebView player has media segments flowing for [channelId]. */
    fun onWebPlayerPlaying(channelId: String, backendIndex: Int) {
        android.util.Log.i(
            "LiveDiag",
            "WEB_PLAYING ch=$channelId backend=$backendIndex",
        )
        com.moviebox.tv.debug.Telemetry.onWebPlayerPlaying()
        com.moviebox.tv.data.live.LiveStatus.clear()
        viewModelScope.launch {
            runCatching {
                channelHealthDao.recordSuccess(channelId, System.currentTimeMillis())
            }
            // The strongest verdict there is: it is playing, on this TV.
            runCatching {
                com.moviebox.tv.data.live.HomeHealthLedger.record(getApplication(), channelId, ok = true)
            }
        }
    }

    fun fallbackToWebPlayer() {
        if (_state.value.currentLiveChannel == null) return
        com.moviebox.tv.debug.Telemetry.onWebPlayerStart()
        android.util.Log.w(
            "LiveDiag",
            "VM ch=${_state.value.currentLiveChannel?.id} FALLBACK_WEB " +
                "after=$liveResolveFailures failures",
        )
        _state.update { it.copy(useLiveWebPlayer = true) }
    }

    /** Skip the resilience cascade entirely and switch to the WebView
     *  fallback right now. Used by PlayerScreen when it catches an
     *  unrecoverable native-player error (e.g.
     *  ERROR_CODE_AUDIO_TRACK_INIT_FAILED on FOXNY USA — the stream's
     *  24 kHz audio config is permanently rejected by this TCL's audio
     *  system, no number of retries will fix it). Bypasses the
     *  10-failure threshold of [shouldFallbackToWebPlayer]. */
    fun forceFallbackToWebPlayer() {
        if (_state.value.currentLiveChannel == null) return
        com.moviebox.tv.debug.Telemetry.onWebPlayerStart()
        android.util.Log.w(
            "LiveDiag",
            "VM ch=${_state.value.currentLiveChannel?.id} FORCE_FALLBACK_WEB " +
                "(unrecoverable native error)",
        )
        _state.update { it.copy(useLiveWebPlayer = true) }
    }

    /** Used by PlayerScreen to decide whether to fall back. */
    fun shouldFallbackToWebPlayer(): Boolean =
        liveResolveFailures >= MAX_RESOLVE_FAILURES_BEFORE_WEBVIEW

    /** Per-channel job that records playback success after 30 s of
     *  uninterrupted "this channel is still selected" time. Cancelled
     *  if the user navigates away before that window elapses. v0.1.43:
     *  dropped from 120 s → 30 s. The old threshold meant a channel
     *  could hit BehindLiveWindow at 60 s, recover, hit it again at
     *  120 s, recover, hit it again at 180 s — never recording a
     *  success because the 120 s job kept getting reset by the
     *  recovery seek. With the success flag never set, prior bounce
     *  counts from earlier sessions accumulate. 30 s is enough
     *  evidence the channel is live + the proxy is healthy. */
    private var healthSuccessJob: kotlinx.coroutines.Job? = null

    private fun scheduleHealthSuccess(channelId: String) {
        healthSuccessJob?.cancel()
        healthSuccessJob = viewModelScope.launch {
            kotlinx.coroutines.delay(30_000)
            val stillOn = _state.value.currentLiveChannel?.id == channelId
            if (stillOn) {
                // BUG FIX: previously this recorded success to the DAO but did
                // NOT reset liveResolveFailures. So cumulative transient blips
                // across multiple healthy-recovery cycles slowly counted toward
                // MAX_RESOLVE_FAILURES_BEFORE_WEBVIEW. After ~3 brief outages
                // the user got doom-looped into the WebView (Adscore-blocked =
                // permanent black screen). Two minutes of healthy play is
                // strong evidence the channel is fine — give it a fresh budget.
                liveResolveFailures = 0
                lastResolveFailureAt = 0L
                runCatching {
                    channelHealthDao.recordSuccess(
                        channelId, System.currentTimeMillis(),
                    )
                }
                runCatching {
                    com.moviebox.tv.data.live.HomeHealthLedger.record(
                        getApplication(), channelId, ok = true,
                    )
                }
            }
        }
    }

    /** Called by [LiveWebPlayer] via [PlayerScreen] when the cascade has
     *  exhausted: native HLS tried [MAX_RESOLVE_FAILURES_BEFORE_WEBVIEW]
     *  times AND the WebView iframe also failed for all backends.
     *
     *  We record one bounce per cascade-exhaustion. After [ChannelHealthEntity
     *  .UNSTABLE_THRESHOLD] the grid shows a badge, after [ChannelHealthEntity
     *  .WEB_ONLY_THRESHOLD] the next tap skips the native attempt entirely. */
    fun recordChannelBounce(channelId: String) {
        viewModelScope.launch {
            runCatching {
                channelHealthDao.recordBounce(
                    channelId, System.currentTimeMillis(),
                )
            }
        }
    }

    /** From a schedule chip — look up the channel by id and play it.
     *  Also the entry point for the mobile-remote `/api/live/play` endpoint:
     *  if the user invokes it before the LIVE tab has loaded, we load the
     *  catalog first, then play. Without that, hitting the API from cold
     *  silently no-ops because `liveChannels` is empty. */
    /**
     * Build a playable channel from a SCHEDULE reference when the catalog
     * doesn't have it.
     *
     * The live site creates dedicated feeds per event (ids 8041-8044 for
     * Manchester United vs Manchester City, 5008 for UFC) and the schedule
     * lists them, but the catalog scraper only captures the fixed 24/7
     * list — it has no ids >= 5000 at all. So tapping one of those feeds
     * hit `firstOrNull { it.id == channelId } ?: return` and silently did
     * nothing. Measured on that fixture: 48 channels offered, 21 of them
     * unplayable; across the whole schedule, 351 of 715 channel references
     * were dead buttons. Worse, the missing ones were the event feeds that
     * were actually serving while the 24/7 channels we did have all routed
     * to a dead origin.
     *
     * The resolver only needs the id, so id + name from the schedule is a
     * complete enough channel to play.
     */
    private fun channelFromSchedule(
        channelId: String,
        schedule: List<com.moviebox.tv.data.live.ScheduleEvent>,
    ): com.moviebox.tv.data.live.Channel? {
        // An event feed carries a different match through the day under a
        // different name each time (27 was "Thmanyah" at noon, "Hub Premier"
        // for Arsenal at 15:00 GMT, "Liga 1 Max Peru" at night): name it after
        // the event on now, not the first one listed.
        val nowSec = System.currentTimeMillis() / 1000
        val listing = schedule.filter { ev -> ev.channels.any { it.id == channelId } }
        val event = listing
            .filter { (it.startUnix ?: Long.MAX_VALUE) <= nowSec + 15 * 60 }
            .maxByOrNull { it.startUnix ?: Long.MIN_VALUE }
            ?: listing.firstOrNull()
        val ref = event?.channels?.firstOrNull { it.id == channelId } ?: return null
        com.moviebox.tv.data.live.LiveEventFeeds.mark(ref.id)
        android.util.Log.i(
            "LiveDiag",
            "VM ch=$channelId not in catalog — playing schedule feed '${ref.name}'",
        )
        return com.moviebox.tv.data.live.Channel(
            id = ref.id,
            name = ref.name,
            streamUrl = null,
            status = "ok",
            logo = null,
            group = "Live event",
            tvgId = null,
        )
    }

    /**
     * Opening a match-only feed while its match isn't on: say so, and when it
     * is next on, instead of a minute of retries ending in "This channel's
     * source is down". Returns true when it refused.
     *
     * "Paramount+" is not a channel: the schedule hands out ~40 numbered
     * Paramount+ feeds, each switched on for one match (2026-10-15: ch 171
     * carried Roma vs Real Madrid one night and answered "unknown channel"
     * the next morning). A feed is on from [MATCH_FEED_EARLY_S] before a
     * listed kick-off to [MATCH_FEED_LATE_S] after.
     */
    private fun refuseOffAirMatchFeed(
        channelId: String,
        schedule: List<com.moviebox.tv.data.live.ScheduleEvent>,
    ): Boolean {
        val events = com.moviebox.tv.reminders.ReminderWarm.scheduleOrCached(schedule)
            .filter { ev -> ev.startUnix != null && ev.channels.any { it.id == channelId } }
        if (events.isEmpty()) return false
        val now = System.currentTimeMillis() / 1000
        val onAir = events.any {
            val start = it.startUnix ?: return@any false
            now >= start - MATCH_FEED_EARLY_S && now <= start + MATCH_FEED_LATE_S
        }
        if (onAir) return false
        val name = events.asSequence().flatMap { it.channels.asSequence() }
            .firstOrNull { it.id == channelId }?.name ?: "This feed"
        val next = events.filter { (it.startUnix ?: 0L) > now }.minByOrNull { it.startUnix ?: 0L }
        val msg = if (next != null) {
            val at = java.util.Date((next.startUnix ?: 0L) * 1000)
            val sameDay = android.text.format.DateUtils.isToday(at.time)
            val time = java.text.SimpleDateFormat(
                if (sameDay) "HH:mm" else "EEE HH:mm", java.util.Locale.getDefault(),
            ).format(at)
            "$name is only on during matches. Next on it: " +
                "${com.moviebox.tv.ui.Glyphs.plain(next.title)} at $time"
        } else {
            "$name is only on during matches, and no match is on it right now."
        }
        android.util.Log.i("LiveDiag", "VM ch=$channelId match-only feed off air — $msg")
        com.moviebox.tv.data.live.LiveStatus.note(msg)
        _state.update { it.copy(error = msg) }
        return true
    }

    /** Measure a feed without touching playback. See LiveStreamProxy.probe. */
    suspend fun probeChannel(channelId: String) = liveProxy.probe(channelId)

    /** Diagnostics: the same measurement of a given playlist. */
    fun probeMaster(channelId: String, master: String) = liveProxy.probeUrl(channelId, master)

    /** Diagnostics: run a lesson on [channelId]'s source now (see SourceTeacher). */
    suspend fun teachChannel(channelId: String): String {
        val (host, page, referer) = liveProxy.lessonTargetFor(channelId)
            ?: return "no player page known for ch=$channelId (play it first)"
        return liveProxy.teachNow(channelId, host, page, referer).report
    }

    /** One feed of the match being watched, as the player's "Other feeds"
     *  panel shows it. */
    data class FeedOption(
        val channel: com.moviebox.tv.data.live.Channel,
        val current: Boolean,
        /** "English", "Other language", or "" when the name doesn't say. */
        val language: String,
        /** How it did when last measured, in words; blank when never. */
        val quality: String,
        /** False when it was measured broken, dead or too slow. */
        val good: Boolean,
    )

    /**
     * The match on the current live channel and every feed listed for it:
     * the one playing first, then feeds in its language, best measured
     * first, unmeasured after, broken last (as the phone remote orders them).
     * Measures nothing: checking 20-odd feeds at once is what gets this
     * address refused by the site. Null when no match is on this channel.
     *
     * Asked for 2026-12-05: a match's listed channel can be showing
     * something else, and there was no way to move to another feed of the
     * same match from the player.
     */
    fun liveFeedOptions(): Pair<String, List<FeedOption>>? {
        val currentCh = _state.value.currentLiveChannel ?: return null
        val current = currentCh.id
        val schedule = com.moviebox.tv.reminders.ReminderWarm
            .scheduleOrCached(_state.value.liveSchedule)
        val nowSec = System.currentTimeMillis() / 1000
        // The one match on now. siblingFeeds() pools every event on this
        // channel within hours either side, so a busy channel offered 28
        // "feeds" for a 7-feed match, most of them other games.
        val onAir = schedule.filter { ev ->
            ev.channels.any { it.id == current } &&
                ev.startUnix?.let { it <= nowSec + 30 * 60 && it >= nowSec - 3 * 3600 } == true
        }
        val match = onAir.filter { (it.startUnix ?: 0L) <= nowSec + 5 * 60 }
            .maxByOrNull { it.startUnix ?: 0L }
            ?: onAir.minByOrNull { it.startUnix ?: Long.MAX_VALUE }
            ?: return null
        // The feed lists some events twice, under two headings: one match.
        val siblings = LinkedHashMap<String, String>()
        schedule.filter { it.title.trim() == match.title.trim() && it.startUnix == match.startUnix }
            .flatMap { it.channels }
            .forEach { siblings.putIfAbsent(it.id, it.name) }
        if (siblings.size <= 1) return null
        val event = match.title
        val ranker = com.moviebox.tv.data.live.FeedRanker
        val lang = com.moviebox.tv.data.live.ChannelLanguage
        val myLang = lang.guess(currentCh.name)
        val byId = _state.value.liveChannels.associateBy { it.id }
        val options = siblings.map { (id, name) ->
            val ch = byId[id] ?: com.moviebox.tv.data.live.Channel(
                id = id, name = name, streamUrl = null, status = null,
                logo = null, group = null, tvgId = null,
            )
            val guess = lang.guess(name)
            val broken = ranker.brokenReason(id)
            val r = ranker.cached(id)?.result
            val (quality, good) = when {
                broken != null -> "Broken: $broken" to false
                // Unmeasured says nothing ("Not checked yet" on every card
                // was only noise).
                r == null -> "" to true
                !r.ok -> "Didn't play when checked" to false
                r.headroom >= com.moviebox.tv.data.live.FeedRanker.MIN_HEADROOM ->
                    "Smooth when checked" to true
                r.headroom >= 1.0f -> "Tight, may buffer" to true
                else -> "Too slow when checked" to false
            }
            FeedOption(
                channel = ch,
                current = id == current,
                language = when (guess) {
                    com.moviebox.tv.data.live.ChannelLanguage.Guess.ENGLISH -> "English"
                    com.moviebox.tv.data.live.ChannelLanguage.Guess.OTHER -> "Other language"
                    else -> ""
                },
                quality = quality,
                good = good,
            ) to (lang.compatible(myLang, guess) to (broken != null))
        }.sortedWith(
            compareByDescending<Pair<FeedOption, Pair<Boolean, Boolean>>> { it.first.current }
                .thenByDescending { it.second.first }      // same language
                .thenBy { it.second.second }               // broken last
                .thenByDescending {
                    ranker.cached(it.first.channel.id)?.result?.headroom ?: -1f
                },
        ).map { it.first }
        return com.moviebox.tv.ui.Glyphs.plain(event) to options
    }

    /** The viewer picked another feed of the match in the player. */
    fun pickLiveFeed(channelId: String) {
        android.util.Log.i("LiveDiag", "FEEDS viewer picked $channelId from the player")
        playScheduleChannel(channelId)
    }

    /** Channels carrying the same fixture as [channelId]. */
    fun siblingFeeds(channelId: String): Map<String, String> =
        com.moviebox.tv.data.live.FeedRanker.siblingsOf(
            channelId,
            com.moviebox.tv.reminders.ReminderWarm
                .scheduleOrCached(_state.value.liveSchedule),
        )

    /**
     * Measure every mirror of the current fixture, in the background.
     * Results land in [FeedRanker] as they arrive, so the phone can render
     * a partial ranking while it runs.
     */
    fun rankFeeds(channelId: String) {
        val ids = siblingFeeds(channelId).keys.toList()
        if (ids.isEmpty()) return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            com.moviebox.tv.data.live.FeedRanker.probeAll(ids) { liveProxy.probe(it) }
        }
    }

    /** Feeds auto-switch already tried and that disappointed. */
    private val autoSwitchTried = mutableSetOf<String>()
    private var lastAutoSwitchAt = 0L
    @Volatile private var autoSwitchInFlight = false
    /** A broken verdict that arrived while another attempt was running. It
     *  used to be dropped: the running attempt (started for a stall) found
     *  nothing and the broken feed was never tried again (2026-10-24). */
    @Volatile private var brokenWhileInFlight: Pair<String, String>? = null
    private var lastAutoSwitchFailedAt = 0L
    /** When the viewer last picked a live channel themselves. */
    @Volatile private var lastManualPickAt = 0L
    /** True while an automatic switch is starting a channel, so playChannel
     *  doesn't mistake it for the viewer's own pick. */
    @Volatile private var switchingAutomatically = false

    /** Fresh restarts of a stuck live channel: (channel, when). */
    private val liveRestarts = mutableListOf<Pair<String, Long>>()

    /**
     * The live player is stuck and putting it back in place didn't help:
     * start the channel again from scratch, as the viewer would.
     *
     * Astro Grandstand, 2026-12-05: after an automatic switch the player
     * never got its first picture. Its playlist answered every 2 s, but the
     * re-prepare put it back in the same spot twice ("anchored 32s behind
     * window"), switching was held back for minutes, and it ended on "This
     * channel's source is down". Starting the match again played in 5 s.
     *
     * At most [LIVE_RESTART_MAX] times per channel in [LIVE_RESTART_WINDOW_MS];
     * returns false when spent, so the caller's own handling carries on.
     */
    fun restartStuckLive(reason: String): Boolean {
        val ch = _state.value.currentLiveChannel ?: return false
        if (_state.value.play?.isLive != true) return false
        if (com.moviebox.tv.debug.NetworkMonitor.isOffline()) {
            android.util.Log.i("LiveDiag", "VM RESTART ch=${ch.id} skipped — no internet ($reason)")
            return false
        }
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(liveRestarts) {
            liveRestarts.removeAll { it.first != ch.id || now - it.second > LIVE_RESTART_WINDOW_MS }
            if (liveRestarts.size >= LIVE_RESTART_MAX) {
                android.util.Log.w(
                    "LiveDiag",
                    "VM RESTART ch=${ch.id} not again (${liveRestarts.size} in " +
                        "${LIVE_RESTART_WINDOW_MS / 60_000} min) — $reason",
                )
                return false
            }
            liveRestarts.add(ch.id to now)
        }
        android.util.Log.w("LiveDiag", "VM RESTART ch=${ch.id} from scratch — $reason")
        com.moviebox.tv.data.live.LiveStatus.note("Restarting the stream…")
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
            if (_state.value.currentLiveChannel?.id != ch.id) return@launch
            switchingAutomatically = true
            try { playChannel(ch) } finally { switchingAutomatically = false }
        }
        return true
    }

    init {
        // A feed seen broken while playing (the proxy saw it repeat chunks,
        // or the player saw its audio timing fail): move off it once.
        com.moviebox.tv.data.live.FeedRanker.onBroken = { channelId, why ->
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                if (_state.value.currentLiveChannel?.id == channelId &&
                    _state.value.play?.isLive == true
                ) {
                    autoSwitchFeed("broken: $why", urgent = true, brokenWhy = why)
                }
            }
        }
        // The source's player taught us what changed: start the channel
        // again now rather than at the end of its pause.
        liveProxy.onLearned = { channelId ->
            viewModelScope.launch(kotlinx.coroutines.Dispatchers.Main) {
                val ch = _state.value.currentLiveChannel
                if (ch?.id == channelId && _state.value.play?.isLive == true) {
                    android.util.Log.i("LiveDiag", "VM ch=$channelId restarting after a lesson")
                    switchingAutomatically = true
                    try { playChannel(ch) } finally { switchingAutomatically = false }
                }
            }
        }
    }

    /**
     * Move to a better mirror of the same match.
     *
     * The viewer asked for this to happen far less (2026-10-14: "it switches
     * by itself"), and only to feeds they would accept:
     *  - same commentary language only ([ChannelLanguage.compatible]);
     *  - never on a thin buffer alone ([urgent] false) — only when playback
     *    has actually stalled, or the feed is broken ([brokenWhy]);
     *  - not within [MANUAL_PICK_GRACE_MS] of the viewer's own pick unless
     *    the feed is broken;
     *  - at most once per [AUTO_SWITCH_COOLDOWN_MS] for stalls (a broken
     *    feed: [BROKEN_SWITCH_GAP_MS]), never back to a feed already tried,
     *    never to one marked broken;
     *  - and it says why.
     */
    fun autoSwitchFeed(
        reason: String,
        urgent: Boolean = false,
        brokenWhy: String? = null,
        /** Diagnostics: skip the waiting rules (language still applies). */
        force: Boolean = false,
    ) {
        val currentCh = _state.value.currentLiveChannel ?: return
        val current = currentCh.id
        val broken = brokenWhy != null
        val now = android.os.SystemClock.elapsedRealtime()
        if (!urgent) {
            // A feed that is still playing on a thin buffer stays. This used
            // to move viewers pre-emptively, which they saw as random switching.
            android.util.Log.i("LiveDiag", "AUTOSWITCH not switching (still playing) reason=$reason")
            return
        }
        // Just back from an outage: the stream is catching up, not failing.
        if (!broken && netBackAt != 0L && now - netBackAt < NET_BACK_GRACE_MS) {
            android.util.Log.i(
                "LiveDiag",
                "AUTOSWITCH skipped (internet back ${(now - netBackAt) / 1000}s ago) reason=$reason",
            )
            return
        }
        // Stalling because the internet is down: every other feed would
        // "fail" too and be remembered as bad (2026-12-05).
        if (com.moviebox.tv.debug.NetworkMonitor.isOffline()) {
            android.util.Log.i("LiveDiag", "AUTOSWITCH skipped (no internet) reason=$reason")
            com.moviebox.tv.data.live.LiveStatus.note(
                com.moviebox.tv.data.live.LiveStreamProxy.OFFLINE_NOTE,
            )
            return
        }
        if (autoSwitchInFlight) {
            if (brokenWhy != null) brokenWhileInFlight = current to brokenWhy
            android.util.Log.i("LiveDiag", "AUTOSWITCH skipped (attempt in flight) reason=$reason")
            return
        }
        // Probing other feeds means asking the same server for them.
        runCatching { liveProxy.pauseFor(current) }.getOrNull()?.let { pause ->
            android.util.Log.i("LiveDiag", "AUTOSWITCH skipped (${pause.reason}) reason=$reason")
            return
        }
        if (!force && !broken && lastManualPickAt != 0L && now - lastManualPickAt < MANUAL_PICK_GRACE_MS) {
            android.util.Log.i(
                "LiveDiag",
                "AUTOSWITCH suppressed (viewer picked this feed " +
                    "${(now - lastManualPickAt) / 1000}s ago) reason=$reason",
            )
            return
        }
        if (!force && !broken &&
            lastAutoSwitchFailedAt != 0L &&
            now - lastAutoSwitchFailedAt < AUTO_SWITCH_FAILED_COOLDOWN_MS
        ) {
            android.util.Log.i(
                "LiveDiag",
                "AUTOSWITCH suppressed (nothing better found " +
                    "${(now - lastAutoSwitchFailedAt) / 1000}s ago) reason=$reason",
            )
            return
        }
        val gap = if (broken) BROKEN_SWITCH_GAP_MS else AUTO_SWITCH_COOLDOWN_MS
        if (!force && lastAutoSwitchAt != 0L && now - lastAutoSwitchAt < gap) {
            android.util.Log.i(
                "LiveDiag", "AUTOSWITCH suppressed (switched ${(now - lastAutoSwitchAt) / 1000}s ago) reason=$reason",
            )
            // A broken feed is not left to play on: try again once the gap
            // is over, if the viewer is still on it.
            if (broken) {
                val wait = gap - (now - lastAutoSwitchAt) + 1_000L
                viewModelScope.launch {
                    kotlinx.coroutines.delay(wait)
                    if (_state.value.currentLiveChannel?.id == current &&
                        com.moviebox.tv.data.live.FeedRanker.brokenReason(current) != null
                    ) {
                        autoSwitchFeed(reason, urgent = true, brokenWhy = brokenWhy)
                    }
                }
            }
            return
        }
        val lang = com.moviebox.tv.data.live.ChannelLanguage
        val myLang = lang.guess(currentCh.name)
        val siblings = siblingFeeds(current).filter { (id, name) ->
            id == current || lang.compatible(myLang, lang.guess(name))
        }
        val currentName = currentCh.displayName
        val langWord = if (myLang == com.moviebox.tv.data.live.ChannelLanguage.Guess.ENGLISH) "English " else ""
        if (siblings.size <= 1) {
            android.util.Log.i("LiveDiag", "AUTOSWITCH no ${langWord}siblings for $current")
            if (broken) {
                com.moviebox.tv.data.live.LiveStatus.note(
                    "$currentName: $brokenWhy. No other ${langWord}feed for this match.",
                )
            }
            return
        }
        autoSwitchInFlight = true
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
          try {
            val ranker = com.moviebox.tv.data.live.FeedRanker
            val exclude = autoSwitchTried + current
            var pick = ranker.best(siblings.keys, exclude, names = siblings)
            if (pick == null) {
                // Nothing fresh enough to trust — measure, then decide.
                com.moviebox.tv.data.live.LiveStatus.note(
                    "Checking other ${langWord}feeds for this match…",
                )
                // One at a time, stopping at the first usable answer, so
                // checking doesn't starve the stream it's trying to rescue.
                val candidates = siblings.keys
                    .filter { it !in exclude && ranker.brokenReason(it) == null }
                    .take(AUTO_SWITCH_PROBE_LIMIT)
                for (cand in candidates) {
                    val probed = runCatching { liveProxy.probe(cand) }.getOrNull()
                    // The internet went while checking: what failed says
                    // nothing about that feed.
                    if (com.moviebox.tv.debug.NetworkMonitor.isOffline()) break
                    probed?.let { ranker.record(it) }
                    pick = ranker.best(siblings.keys, exclude, names = siblings)
                    if (pick != null) break
                }
                // Still nothing? Take the best that can at least keep up.
                if (pick == null) {
                    pick = ranker.best(
                        siblings.keys, exclude,
                        minHeadroom = com.moviebox.tv.data.live.FeedRanker
                            .RELAXED_HEADROOM,
                        names = siblings,
                    )
                    if (pick != null) {
                        android.util.Log.w(
                            "LiveDiag",
                            "AUTOSWITCH nothing cleared " +
                                "${com.moviebox.tv.data.live.FeedRanker.MIN_HEADROOM}" +
                                " — taking ${pick.channelId} at " +
                                "headroom=${pick.headroom}",
                        )
                    }
                }
            }
            if (pick == null) {
                lastAutoSwitchFailedAt = android.os.SystemClock.elapsedRealtime()
                android.util.Log.w(
                    "LiveDiag",
                    "AUTOSWITCH found no better ${langWord}feed among ${siblings.size} — staying",
                )
                com.moviebox.tv.data.live.LiveStatus.note(
                    if (broken) "$currentName: $brokenWhy. No healthier ${langWord}feed right now."
                    else "No better ${langWord}feed for this match right now.",
                )
                return@launch
            }
            val name = siblings[pick.channelId] ?: pick.channelId
            android.util.Log.w(
                "LiveDiag",
                "AUTOSWITCH $current -> ${pick.channelId} ($name) " +
                    "headroom=${pick.headroom} lang=${lang.guess(name)} reason=$reason",
            )
            autoSwitchTried.add(current)
            lastAutoSwitchAt = android.os.SystemClock.elapsedRealtime()
            val why = brokenWhy ?: "it kept stalling"
            com.moviebox.tv.data.live.LiveStatus.note(
                "Switching to $name — $currentName: $why",
            )
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                switchingAutomatically = true
                try { playScheduleChannel(pick.channelId) } finally { switchingAutomatically = false }
            }
          } finally {
            autoSwitchInFlight = false
            // Still on the feed that was found broken meanwhile: try again
            // with that verdict (it skips the waiting rules).
            val pending = brokenWhileInFlight
            brokenWhileInFlight = null
            if (pending != null) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                    if (_state.value.currentLiveChannel?.id == pending.first) {
                        autoSwitchFeed("broken: ${pending.second}", urgent = true, brokenWhy = pending.second)
                    }
                }
            }
          }
        }
    }

    /** Clear auto-switch memory when the user picks a channel themselves. */
    fun resetAutoSwitch() {
        autoSwitchTried.clear()
        lastAutoSwitchAt = 0L
        lastAutoSwitchFailedAt = 0L
    }

    /** A live match started from the home "Live now" row: BACK from the
     *  player returns to Home rather than the Live tab. */
    @Volatile private var liveReturnHome = false

    fun playLiveFromHome(channelId: String) {
        playScheduleChannel(channelId)
        liveReturnHome = true
    }

    fun playScheduleChannel(channelId: String) {
        liveReturnHome = false
        val fromCatalog = _state.value.liveChannels.firstOrNull { it.id == channelId }
        val cached = fromCatalog
            ?: channelFromSchedule(channelId, _state.value.liveSchedule)
        if (cached != null) {
            // Only judge a feed as match-only once the catalogue is known:
            // with it unloaded, a 24/7 channel also looks "not in catalogue".
            if (fromCatalog == null && _state.value.liveChannels.isNotEmpty() &&
                refuseOffAirMatchFeed(channelId, _state.value.liveSchedule)
            ) return
            playChannel(cached); return
        }
        viewModelScope.launch {
            val channels = runCatching { liveRepo.channels() }.getOrNull() ?: return@launch
            // Also warm the schedule cache. The Schedule tab won't show
            // anything otherwise (the SPA + the TV's UI both read from
            // `state.liveSchedule` which is set by the same loadLive flow
            // the user usually triggers via the LIVE tab).
            // .orEmpty() here used to WIPE a perfectly good schedule.
            //
            // raw.githubusercontent.com 503s intermittently (measured: 1 of 3
            // consecutive requests, the other two returning the full 113 KB).
            // A failed fetch became an empty list, which was then written
            // straight into state — so simply playing a channel during a
            // wobble replaced 231 loaded events with 0 and the Schedule tab
            // went blank until something reloaded it. That is the "why is the
            // schedule empty" report.
            //
            // Rule: a failed fetch is not the same as "there is nothing".
            // Keep what we already have and let the next refresh replace it.
            val fetched = runCatching { liveRepo.schedule() }.getOrNull()
            val schedule = if (!fetched.isNullOrEmpty()) {
                fetched
            } else {
                _state.value.liveSchedule
            }
            _state.update { it.copy(liveChannels = channels, liveSchedule = schedule) }
            android.util.Log.i(
                "LiveDiag",
                "VM playScheduleChannel cold-load: channels=${channels.size} " +
                    "schedule=${schedule.size}" +
                    if (fetched.isNullOrEmpty()) " (schedule fetch failed — kept previous)" else "",
            )
            val inCatalog = channels.firstOrNull { it.id == channelId }
            val ch = inCatalog ?: channelFromSchedule(channelId, schedule)
            if (ch != null && inCatalog == null && channels.isNotEmpty() &&
                refuseOffAirMatchFeed(channelId, schedule)
            ) return@launch
            if (ch == null) {
                android.util.Log.w(
                    "LiveDiag",
                    "VM playScheduleChannel: $channelId is in neither the catalog " +
                        "nor the schedule — nothing to play",
                )
                com.moviebox.tv.data.live.LiveStatus.note(
                    "That channel isn't available right now",
                )
                return@launch
            }
            playChannel(ch)
        }
    }


    private var searchJob: kotlinx.coroutines.Job? = null

    /** Live, debounced search — starts pulling results as the user types. */
    fun onQuery(q: String) {
        _state.update { it.copy(query = q) }
        searchJob?.cancel()
        if (q.trim().length < 2) {
            _state.update { it.copy(searchResults = emptyList(), searchLoading = false) }
            return
        }
        searchJob = viewModelScope.launch {
            kotlinx.coroutines.delay(350)
            search()
        }
    }

    fun onSearchType(t: SubjectType) = _state.update { it.copy(searchType = t) }
    fun setAutoplay(v: Boolean) = _state.update { it.copy(autoplayNext = v) }

    fun search() {
        val q = _state.value.query.trim()
        if (q.isEmpty()) return
        _state.update { it.copy(searchLoading = true, error = null) }
        viewModelScope.launch {
            runCatching { repo.searchVariants(q, _state.value.searchType) }
                .onSuccess { r ->
                    _state.update { it.copy(searchResults = r, searchLoading = false) }
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(searchLoading = false, searchResults = emptyList(),
                            error = e.message)
                    }
                }
        }
    }

    /** Billboard "Play" on the TV home: open the title (so BACK from the
     *  player lands on its page, as it would from the title page) and start
     *  playback as soon as its details arrive — resuming where the viewer
     *  left off if they have watched it before. */
    fun playFromHome(item: Item) {
        openItem(item)
        autoPlayFor = item.title
    }

    /** Title (not id: openItem may swap a TMDB id for a source id) that
     *  should start playing once its details load. Any other openItem clears
     *  it, so a stale request never fires on a later title. */
    @Volatile private var autoPlayFor: String? = null

    private fun autoPlayIfRequested(d: Details) {
        val want = autoPlayFor ?: return
        val s = _state.value
        if (s.screen != Screen.DETAIL || s.detailItem?.title != want) return
        autoPlayFor = null
        // The billboard's "Resume S2 E4" label is drawn from this same rule,
        // so the button does what it says.
        val resume = continuePointFor(
            historyByKey.value.values, setOfNotNull(d.subjectId, s.detailItem?.subjectId), want, d,
        )
        if (d.isSeries && d.seasons.isNotEmpty()) {
            if (resume != null && resume.season > 0) {
                playEpisode(resume.season, resume.episode, restoreResume = resume.resume)
            } else {
                val first = d.seasons.firstOrNull { it.realEpisodes?.isNotEmpty() ?: (it.episodes > 0) }
                    ?: d.seasons.first()
                playEpisode(first.season, first.realEpisodes?.firstOrNull() ?: 1, restoreResume = true)
            }
        } else {
            playMovie()
        }
    }

    fun openItem(item: Item) {
        autoPlayFor = null
        // A source pick applies to ONE title; opening another clears it.
        pinnedProvider = null
        rememberCover(item)
        dub = "Original"
        quality = DEFAULT_QUALITY
        _state.update {
            it.copy(
                screen = Screen.DETAIL, detailItem = item, details = null,
                detailLoading = true, currentSe = null, currentEp = null,
                play = null, error = null,
                availability = Availability.UNKNOWN,
            )
        }
        viewModelScope.launch {
            // TMDB picks need bridging to an aoneroom subjectId before either
            // details or playback can resolve — aoneroom doesn't know "tmdb:*".
            pendingTmdbId =
                if (item.subjectId.startsWith("tmdb:")) item.subjectId else null
            val resolvedId = if (item.subjectId.startsWith("tmdb:")) {
                val match = runCatching {
                    repo.resolveByTitle(item.title, item.year, item.isSeries)
                }.getOrNull()
                if (match == null) {
                    // Mark the TMDB pick as un-bridgeable so the recommendations
                    // row stops surfacing it on the next refresh — the same
                    // "Couldn't auto-match" loop kept hitting the user. Push
                    // them into Search with the title pre-filled so they can
                    // pick another record themselves.
                    UnavailableCatalog.mark(item.subjectId)
                    _state.update {
                        it.copy(
                            screen = Screen.TABS,
                            tab = Tab.SEARCH,
                            query = item.title,
                            searchType = SubjectType.ALL,
                            detailLoading = false,
                            detailItem = null,
                            error = "Couldn't auto-match \"${item.title}\" — " +
                                "pick the right entry from search.",
                        )
                    }
                    onQuery(item.title) // kick off the debounced live search
                    return@launch
                }
                // Update the item the UI shows so the rest of the flow keeps
                // working with a real id.
                _state.update {
                    it.copy(detailItem = item.copy(subjectId = match.subjectId))
                }
                match.subjectId
            } else item.subjectId

            subjectId = resolvedId
            runCatching { detailsOrFallback(resolvedId, item) }
                .onSuccess { d ->
                    _state.update { it.copy(details = d, detailLoading = false) }
                    autoPlayIfRequested(d)
                    // Verify in the background — the Play button reflects the
                    // result before the user even reaches for it.
                    precheckPlayback(resolvedId, d)
                    // Enumerate the REAL episode list in the background so
                    // phantom trailing episodes are hidden before the user
                    // ever taps one.
                    enumerateEpisodesInBackground(resolvedId, d)
                    fetchMetadataInBackground(d)
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(detailLoading = false, error = e.message)
                    }
                }
        }
    }

    /**
     * Idempotent details load. Used by [DetailScreen]'s self-heal when the
     * user lands on Detail from the player's back button without details
     * ever having been fetched — typical of a Continue Watching resume that
     * went straight into the player.
     *
     * Cheap no-op when details for this item are already loaded or in
     * flight. Does NOT touch currentSe/currentEp (back from player wants
     * to remember which episode was playing so the picker auto-scrolls to
     * the right row).
     */
    fun ensureDetails(item: Item) {
        val cur = _state.value
        if (cur.detailLoading) return
        if (cur.details?.subjectId == item.subjectId) return
        _state.update { it.copy(detailLoading = true) }
        viewModelScope.launch {
            runCatching { detailsOrFallback(item.subjectId, item) }
                .onSuccess { d ->
                    _state.update {
                        if (it.detailItem?.subjectId == item.subjectId) {
                            it.copy(details = d, detailLoading = false)
                        } else it
                    }
                    precheckPlayback(item.subjectId, d)
                    enumerateEpisodesInBackground(item.subjectId, d)
                    fetchMetadataInBackground(d)
                }
                .onFailure { e ->
                    _state.update {
                        it.copy(detailLoading = false, error = e.message)
                    }
                }
        }
    }

    /** Look up the title's YouTube trailer (Cinemeta, keyless) off the hot
     *  path and fold it into [UiState.details] so the Detail screen's
     *  "Trailer" button appears once resolved. Never blocks the detail load;
     *  a miss just means no trailer button. */
    /** Enrich the open detail page with TMDB-accurate metadata in the
     *  background — correct poster/backdrop, overview, rating, official
     *  trailer, and cast/actors the aoneroom/4KHDHub sources don't carry.
     *  Non-blocking: the base detail renders instantly, then this folds in.
     *  Falls back to Cinemeta for the trailer when TMDB has no match. */
    private fun fetchMetadataInBackground(d: Details) {
        val subjectId = d.subjectId
        viewModelScope.launch {
            val meta = runCatching {
                repo.enrichMetadata(d.title, d.year, d.isSeries)
            }.getOrNull()
            val ytId = meta?.trailerKey
                ?: runCatching {
                    com.moviebox.tv.net.OpenSubtitlesClient
                        .trailerYouTubeId(d.title, d.isSeries)
                }.getOrNull()
            if (meta == null && ytId == null) return@launch
            // Every source is asked for the show this page shows.
            meta?.tmdbId?.let { repo.pinTmdbIdentity(subjectId, it, meta.isTv) }
            _state.update { s ->
                val cur = s.details
                if (cur != null && cur.subjectId == subjectId) {
                    s.copy(
                        details = cur.copy(
                            trailerYouTubeId = ytId ?: cur.trailerYouTubeId,
                            posterUrl = meta?.posterUrl ?: cur.posterUrl,
                            backdropUrl = meta?.backdropUrl ?: cur.backdropUrl,
                            description = meta?.overview?.takeIf { it.isNotBlank() }
                                ?: cur.description,
                            rating = meta?.rating ?: cur.rating,
                            cast = meta?.cast?.takeIf { it.isNotEmpty() } ?: cur.cast,
                            tmdbId = meta?.tmdbId?.takeIf { meta.isTv } ?: cur.tmdbId,
                        ),
                    )
                } else s
            }
        }
    }

    /** Background walk of aoneroom's file listing to replace each
     *  season's maxEp-based episode count with the authoritative real
     *  set. Non-blocking: details render immediately with maxEp, then
     *  the grid refines (phantom episodes drop out) when this finishes.
     *  Best-effort — on any failure the maxEp fallback stands. */
    private fun enumerateEpisodesInBackground(resolvedId: String, d: Details) {
        if (!d.isSeries || d.seasons.isEmpty()) return
        viewModelScope.launch {
            // Probe for hidden seasons in parallel — doesn't depend on the
            // episode-enumeration walk succeeding. enumerateEpisodes hits
            // the legacy mobile API which is 441-gated now; probing only
            // uses the H5 play endpoint we already rely on.
            launch { probeHiddenSeasons(resolvedId, d.subjectId) }
            val realMap = runCatching { repo.enumerateEpisodes(resolvedId) }
                .getOrNull() ?: return@launch  // walk failed/truncated → keep maxEp
            // Guard against the user having navigated away mid-walk.
            val cur = _state.value
            if (cur.details?.subjectId != d.subjectId ||
                cur.detailItem?.subjectId != resolvedId
            ) return@launch
            // The walk completed (enumerateEpisodes only returns non-null
            // on a full walk), so absence of a season from realMap is
            // AUTHORITATIVE: that season is entirely phantom (Family Guy
            // S11/S20/S21 — maxEp claims they exist, aoneroom has zero
            // files). Set realEpisodes for EVERY season: the real list,
            // or an empty list for phantom seasons. The UI then drops
            // empty seasons from the picker.
            val refined = d.seasons.map { s ->
                s.copy(realEpisodes = realMap[s.season] ?: emptyList())
            }
            val dropped = d.seasons.count { realMap[it.season].isNullOrEmpty() }
            android.util.Log.i(
                "EpisodeEnum",
                "${d.title}: refined ${d.seasons.size} seasons " +
                    "($dropped phantom seasons dropped)",
            )
            _state.update { st ->
                // Only apply if the details in state are still THIS series
                // (re-check after the suspend point).
                if (st.details?.subjectId == d.subjectId) {
                    st.copy(details = st.details.copy(seasons = refined))
                } else st
            }
        }
    }

    /**
     * Try play(subjectId, se=N, ep=1) for N above the highest known season.
     * Each call that returns streams reveals a hidden season the H5 detail
     * endpoint didn't list. Adds discovered seasons to state.details so the
     * picker dropdown shows them. The subject-level fallback is restricted
     * to S1E1, so a streams=true response for se=N here is a real S(N)
     * resource — no risk of confusing the show's subject-level S1E1 with a
     * fake S(N) entry.
     *
     * Bounded: probes at most [HIDDEN_SEASON_PROBE_MAX] seasons above the
     * highest known one, and stops on the first consecutive gap (two empty
     * responses in a row).
     */
    private suspend fun probeHiddenSeasons(resolvedId: String, expectedDetailId: String) {
        // TMDB-keyed ids already take their seasons from TMDB.
        if (!repo.isMovieBoxId(resolvedId)) return
        val cur = _state.value
        val known = cur.details?.seasons.orEmpty().mapNotNull { it.season }
            .toMutableList()
        val title = cur.details?.title?.ifBlank { null }
            ?: cur.detailItem?.title?.ifBlank { null } ?: return
        // Seasons the catalogue page didn't list, from TMDB. This used to ask
        // MovieBox to PLAY episode 1 of each season past the last known one —
        // a full play request per season, on every series page opened, out
        // of MovieBox's few free plays. The source chain (7Movies first)
        // plays whatever is picked.
        val tm = repo.tmdbFor(resolvedId, title, cur.detailItem?.year, isSeries = true)
            ?: return
        if (!tm.second) return
        val tmdbSeasons = repo.tmdbSeasons(tm.first)
        val counts = tmdbSeasons.toMap()
        val discovered = tmdbSeasons.map { it.first }
            .filter { it >= 1 && it !in known && (counts[it] ?: 0) > 0 }
        if (discovered.isEmpty()) return
        android.util.Log.i(
            "SeasonProbe",
            "$resolvedId: TMDB lists seasons the catalogue didn't: $discovered",
        )
        val cur2 = _state.value
        if (cur2.details?.subjectId != expectedDetailId ||
            cur2.detailItem?.subjectId != resolvedId
        ) return
        _state.update { st ->
            val curDetails = st.details ?: return@update st
            // Build new season entries. We don't know maxEp from the probe,
            // so we estimate from S1's count (typical for most series).
            // realEpisodes is left null so the user-visible flow can still
            // refine via enumeration if available.
            val newSeasons = curDetails.seasons.toMutableList()
            for (se in discovered) {
                if (newSeasons.none { it.season == se }) {
                    val n = counts[se] ?: continue
                    newSeasons.add(
                        com.moviebox.tv.data.SeasonInfo(
                            season = se, episodes = n, resolutions = emptyList(),
                            realEpisodes = (1..n).toList(),
                        ),
                    )
                }
            }
            newSeasons.sortBy { it.season }
            st.copy(details = curDetails.copy(seasons = newSeasons))
        }
    }

    /**
     * Background availability probe. For movies, attempts to resolve the
     * stream URL; for series, probes S1E1 as a proxy for whether the show is
     * watchable at all. Cheap enough to run on every Detail open.
     */
    private fun precheckPlayback(resolvedId: String, d: Details) {
        _state.update { it.copy(availability = Availability.CHECKING) }
        viewModelScope.launch {
            // Default to S1 when a series has no season metadata. HBO-tier
            // titles (House of the Dragon, etc.) come back from H5 detail
            // with seasons=[] even though the play call accepts se=1 ep=1
            // and returns subject-level streams. Passing season=null
            // upstream skipped that path and the precheck spuriously
            // marked the show UNAVAILABLE.
            val s1 = d.seasons.firstOrNull()?.season ?: 1
            val title = d.title.ifBlank { _state.value.detailItem?.title.orEmpty() }
            val isSeries = d.isSeries
            // Ask MovieBox's catalogue, not its player. Resolving a stream
            // here spent one of MovieBox's few free plays (limited=true,
            // freeNum=3 — 2026-10-11) on every title page opened, before
            // anything was watched: browsing a handful of pages used them up.
            val movieBoxId = repo.isMovieBoxId(resolvedId)
            suspend fun hasVideo(id: String) = repo.movieBoxHasVideo(id, title) == true

            // 1. The tapped subjectId first. Ids tied to another source (a
            //    7Movies/VidNest/TMDB pick) aren't swapped to a MovieBox
            //    entry; the check below asks the other sources about them.
            var workingId: String? =
                if (movieBoxId && hasVideo(resolvedId)) resolvedId else null

            // 2. If the tapped subjectId has no streams, AUTO-PICK from search
            //    instead of telling the user to "pick from search" manually.
            //    aoneroom's home/Popular Series rows surface different
            //    subjectIds than search — e.g. HotD shows on Popular Series
            //    as 5373384118887662624 (no streams) while search returns
            //    7721864815710718808 (works). We search the same title,
            //    iterate matching items, and swap to the first playable one.
            //    Transparent to the user — they see "Play" not "pick".
            if (workingId == null && movieBoxId && title.isNotBlank()) {
                val matches = runCatching {
                    repo.search(keyword = title, type = SubjectType.ALL)
                }.getOrNull().orEmpty()
                // Title match has to be EXACT (after lowercasing + collapsing
                // whitespace + stripping leading/trailing punctuation). The
                // previous startsWith match swapped "Game of Thrones" with
                // "Game Of Thrones Soundtrack | Best Songs ONLY | Vol. I"
                // because the soundtrack title starts with the show name —
                // user landed on a YouTube music playlist instead of the
                // show. Also restrict to the same content type: a TV series
                // (type=1) candidate replacing a TV series request; never
                // a music (type=6) or short (type=other) candidate.
                fun norm(s: String) = s.lowercase().trim()
                    .replace(Regex("[\\p{Punct}]"), "")
                    .replace(Regex("\\s+"), " ")
                val titleNorm = norm(title)
                val originalType = _state.value.detailItem?.type
                val candidates = matches.asSequence()
                    .filter { it.subjectId != resolvedId }
                    .filter { originalType == null || it.type == originalType }
                    .filter { norm(it.title) == titleNorm }
                    .take(3) // bounded — 3 attempts × ~1s each = ~3s budget
                for (cand in candidates) {
                    android.util.Log.i(
                        "VodDiag",
                        "precheck fallback: tapped $resolvedId failed, " +
                            "trying $cand.subjectId for \"${cand.title}\"",
                    )
                    if (hasVideo(cand.subjectId)) {
                        workingId = cand.subjectId
                        break
                    }
                }
            }

            // Be careful not to overwrite the user's state if they've moved on.
            val cur = _state.value
            if (cur.detailItem?.subjectId == resolvedId &&
                cur.screen == Screen.DETAIL
            ) {
                if (workingId != null && workingId != resolvedId) {
                    // SWAP: route future plays through the working subjectId.
                    // playMovie/playEpisode read from `this.subjectId`, and
                    // detailItem.subjectId drives the UI gating, so update
                    // both. Save a knownCover under the new id so any later
                    // refresh has the poster.
                    knownCovers[cur.detailItem.subjectId]
                        ?.let { knownCovers[workingId] = it }
                    subjectId = workingId
                    _state.update {
                        it.copy(
                            detailItem = it.detailItem?.copy(subjectId = workingId),
                            // Drop the OLD details (they belong to the dead
                            // subjectId — e.g. for HotD the Popular Series
                            // subjectId returns seasons=[] but the working
                            // search subjectId may return real seasons +
                            // episodes). Setting detailLoading=true makes
                            // the spinner appear while the reload below
                            // runs; SeriesEpisodes gates on details!=null
                            // so it won't render until the new ones arrive.
                            details = null,
                            detailLoading = true,
                            availability = Availability.AVAILABLE,
                        )
                    }
                    android.util.Log.i(
                        "VodDiag",
                        "precheck swapped $resolvedId → $workingId — reloading details",
                    )
                    // Reload details for the working subjectId so the
                    // episode picker can render. Without this the picker
                    // stayed empty after a swap because state.details still
                    // held the dead subjectId's (empty) season list.
                    runCatching {
                        repo.details(workingId, titleHint = title)
                    }.onSuccess { newD ->
                        val curNow = _state.value
                        if (curNow.detailItem?.subjectId == workingId &&
                            curNow.screen == Screen.DETAIL
                        ) {
                            _state.update {
                                it.copy(details = newD, detailLoading = false)
                            }
                            // Enumerate episodes for the working id too —
                            // the original enumeration ran against the
                            // dead id, so the picker would show phantom
                            // episode counts without this re-run.
                            enumerateEpisodesInBackground(workingId, newD)
                        }
                    }.onFailure {
                        _state.update { it.copy(detailLoading = false) }
                    }
                } else {
                    // Before saying "Not available", ask the SAME cascade the
                    // Play button uses.
                    //
                    // The probe above only tries the source this subjectId is
                    // keyed to (repo.resolvePlay), while pressing Play walks
                    // every provider (repo.resolvePlayAnyProvider) and stops
                    // at the first that answers. So a title that plays fine
                    // through a fallback was still labelled
                    // "Not available — pick from search". Measured on
                    // Spider-Man (2002): the aoneroom resolve times out (its
                    // internal search hit the 30 s ceiling) while VixSrc
                    // serves the film in ~3 s — the user watched it, and the
                    // detail page called it unavailable. The label has to
                    // answer what the viewer is actually asking — "will this
                    // play?" — not "does one particular source carry it?".
                    val playable = workingId != null || runCatching {
                        repo.resolvePlayAnyProvider(
                            subjectId = resolvedId,
                            title = title,
                            year = cur.detailItem?.year,
                            isSeries = isSeries,
                            resolution = quality,
                            season = if (isSeries) s1 else null,
                            episode = if (isSeries) 1 else null,
                            dub = dub,
                            // Never MovieBox from here: its catalogue said
                            // no above, and asking its player would spend a
                            // free play on a page view.
                            exclude = setOf(Repository.Provider.AONEROOM),
                        ).mediaUrl.isNotBlank()
                    }.getOrDefault(false)
                    val now = _state.value
                    if (now.detailItem?.subjectId == resolvedId &&
                        now.screen == Screen.DETAIL
                    ) {
                        android.util.Log.i(
                            "VodDiag",
                            "precheck $resolvedId playable=$playable " +
                                "(cascade consulted=${workingId == null})",
                        )
                        _state.update {
                            it.copy(
                                availability =
                                    if (playable) Availability.AVAILABLE
                                    else Availability.UNAVAILABLE,
                            )
                        }
                    }
                }
            }
        }
    }

    /** From a verified-unavailable Detail, drop into Search with the title. */
    /** Open Search for [text] — a cast member's name on the TV title page
     *  (Search already matches people and lists what they are in). */
    fun searchFor(text: String) {
        _state.update {
            it.copy(
                screen = Screen.TABS,
                tab = Tab.SEARCH,
                query = text,
                searchType = SubjectType.ALL,
                detailItem = null,
                availability = Availability.UNKNOWN,
            )
        }
        onQuery(text)
    }

    fun pickFromSearch() {
        val item = _state.value.detailItem ?: return
        _state.update {
            it.copy(
                screen = Screen.TABS,
                tab = Tab.SEARCH,
                query = item.title,
                searchType = SubjectType.ALL,
                detailItem = null,
                availability = Availability.UNKNOWN,
            )
        }
        onQuery(item.title)
    }

    fun playMovie() {
        _state.update { it.copy(currentSe = null, currentEp = null) }
        startFresh()
        resolve()
    }

    /** A play the viewer started: the sources skipped for the last play of
     *  this title (a dead link, the wrong language) are asked again. The
     *  list used to last as long as the title did, so opening the film
     *  again after a failover still left its first source out. */
    private fun startFresh() {
        failedProviders.clear()
        failedFor = null
        languageFor = null
    }

    /** "Start over" on the TV title page: same as [playMovie], ignoring the
     *  saved position. */
    fun playMovieFromStart() {
        skipResumeNext = true
        playMovie()
    }

    /** TMDB episode names/stills per "tmdbId|season", loaded on demand by
     *  the TV title page. */
    private val _episodeMeta =
        MutableStateFlow<Map<String, List<com.moviebox.tv.data.EpisodeMeta>>>(emptyMap())
    val episodeMeta: StateFlow<Map<String, List<com.moviebox.tv.data.EpisodeMeta>>> = _episodeMeta
    private val episodeMetaInFlight = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    fun loadEpisodeMeta(tmdbId: Int, season: Int) {
        val key = "$tmdbId|$season"
        if (_episodeMeta.value.containsKey(key) || !episodeMetaInFlight.add(key)) return
        viewModelScope.launch {
            val eps = runCatching { repo.episodeMeta(tmdbId, season) }.getOrDefault(emptyList())
            _episodeMeta.update { it + (key to eps) }
            episodeMetaInFlight.remove(key)
        }
    }

    /** Switch playback to (se, ep). Defaults to a fresh start; opt into
     *  resume-from-saved-position with [restoreResume]=true (used by the
     *  episode list inside the details screen where "continue where I
     *  left off" is the obvious expectation). The explicit Next/Prev
     *  buttons leave restoreResume at its default false — tapping Next
     *  has to start the next episode at 00:00, not 10 min in just
     *  because the user happens to have grazed that episode before.
     *  That was the "skip plays 10 mins forward" bug on the SPA + the
     *  in-app Up Next card. */
    fun playEpisode(se: Int, ep: Int, restoreResume: Boolean = false) {
        skipResumeNext = !restoreResume
        // A reload's position belongs to the episode that was reloading.
        pendingResumeMs = null
        streamReloading = false
        _state.update { it.copy(currentSe = se, currentEp = ep) }
        startFresh()
        // Mirror to RemoteController *synchronously*, before the resolve
        // coroutine runs. The PlayerScreen LaunchedEffect that used to
        // do this fires on Compose recomposition, which can be a frame
        // (~16 ms) behind the state mutation — and during that frame
        // the SPA polling /api/state shows the OLD episode. Fixing the
        // mirror here means every poll sees the new episode the moment
        // the user tapped Next.
        com.moviebox.tv.remote.RemoteController.updateEpisode(se, ep)
        resolve()
    }

    /** One-shot flag consumed by [resolve] to decide whether to load the
     *  saved watch-history position. Set by [playEpisode] when the caller
     *  explicitly wants a fresh start. */
    @Volatile private var skipResumeNext: Boolean = false

    /** One-shot, consumed by [resolve]: when the asked-for episode isn't on
     *  any source, try S1E1 instead. Only for an episode taken from saved
     *  history (Continue watching, the phone remote): one the viewer picked
     *  or advanced to must fail as itself, not start the show over. */
    @Volatile private var firstEpisodeFallbackNext: Boolean = false

    /** The resolve in flight; a newer one cancels it (see [resolve]). */
    private var resolveJob: kotlinx.coroutines.Job? = null

    /** The source that served the last stream, and for which title: the
     *  next episode asks it first (see Repository.resolvePlayAnyProvider). */
    private var lastServed: Pair<String, Repository.Provider>? = null

    fun changeQuality(label: String) { keepPlayingIfUnavailable(); quality = label; resolve() }
    fun changeDub(name: String) {
        // A dub from the playing source's own list is that source's to
        // serve. It is asked first (it served last), but it was skipped when
        // the language check had already marked it: MovieBox's "Kung Fu
        // Hustle [English]" plays Chinese by default and has English as a
        // dub, so its English could never be reached (2026-12-17).
        _state.value.play?.takeIf { p -> p.dubs.any { it.name.equals(name, true) } }?.let { p ->
            Repository.Provider.entries.firstOrNull { it.label.equals(p.provider, true) }
                ?.let { failedProviders -= it }
        }
        keepPlayingIfUnavailable(); dub = name; resolve()
    }

    /**
     * Switch to the playing source's own [name] dub, at [positionMs], because
     * the copy playing isn't in a language the viewer wants (the language
     * check in PlayerScreen). Once per stream, within the same limit as a
     * move to another source. False when not done.
     */
    fun dubForLanguage(name: String, positionMs: Long): Boolean {
        val play = _state.value.play ?: return false
        if (play.isLive) return false
        val key = failoverKey()
        if (languageFor != key) {
            languageFor = key
            languageMoves = 0
            languageJudged.clear()
        }
        if (!languageJudged.add("dub|" + play.mediaUrl)) return false
        if (languageMoves >= MAX_LANGUAGE_MOVES) return false
        languageMoves++
        android.util.Log.i(
            "VodDiag",
            "audio: '${play.selectedDub}' on ${play.provider} isn't a wanted language; " +
                "switching to its '$name' dub",
        )
        com.moviebox.tv.data.live.LiveStatus.note("Switching to $name…")
        pendingResumeMs = positionMs.coerceAtLeast(0L)
        changeDub(name)
        return true
    }

    /** What was playing before a language or quality change, to go back to
     *  if no source has the new one. Such a change used to tear the playing
     *  video down on failure ("No source has this title", back to the
     *  details page): picking a language the title doesn't come in stopped
     *  the movie. */
    private class KeepOnFailure(
        val play: PlayInfo, val dub: String, val quality: String,
        /** What to tell the viewer when nothing else could be found. */
        val failNote: String? = null,
    )
    private var keepOnFailure: KeepOnFailure? = null

    private fun keepPlayingIfUnavailable(failNote: String? = null) {
        keepOnFailure = _state.value.play?.takeIf { !it.isLive }
            ?.let { KeepOnFailure(it, dub, quality, failNote) }
    }

    /** The language [play]'s title was made in, for telling a dub from the
     *  original. Null when unknown. */
    suspend fun originalLanguageOf(play: PlayInfo): String? {
        if (play.isLive) return null
        val item = _state.value.detailItem
        return runCatching {
            repo.originalLanguageFor(
                play,
                title = com.moviebox.tv.data.TitleClean.showTitle(item?.title ?: play.title),
                year = item?.year,
                isSeries = item?.isSeries ?: (play.season > 0),
            )
        }.getOrNull()
    }

    /** The language the playing title's name asks for: "[English]" on
     *  MovieBox's English version of a film. Null when it names none. */
    fun languageAskedFor(play: PlayInfo): String? {
        if (play.isLive) return null
        return AudioTracks.taggedLanguage(play.title)
            ?: _state.value.detailItem?.takeIf { it.subjectId == play.providerSubjectId ||
                com.moviebox.tv.data.TitleClean.showKey(it.title) ==
                com.moviebox.tv.data.TitleClean.showKey(play.title) }
                ?.let { AudioTracks.taggedLanguage(it.title) }
    }

    /** Streams already judged for their language, and how many times this
     *  episode has moved to another source for it. */
    private val languageJudged = mutableSetOf<String>()
    private var languageMoves = 0
    private var languageFor: String? = null

    /**
     * Look for [want] (ISO 639-1) on the other sources and play it from
     * [positionMs]. What's playing goes on until one is found; when none is,
     * it stays and the viewer is told.
     *
     * [auto]: the player found that every audio track of this copy is in
     * another language than the title's own or English (The Truman Show
     * came from 7Movies' Vela in Hindi, labelled "Original", 2026-12-17).
     * Then it happens once per stream, at most [MAX_LANGUAGE_MOVES] times
     * per episode, and never when the viewer chose the source or a dub.
     */
    /** The background search for a better language, while the stream it
     *  hopes to replace plays on. */
    private var betterJob: kotlinx.coroutines.Job? = null

    /**
     * What plays will do (the title's own language), but [want] is preferred
     * (English over Korean, Japanese... the user's choice, 2026-12-17). Look
     * through the other sources in the background, reading each one's
     * tracks without playing it, and move only to a copy that really has
     * [want] - at the position playing then. Nothing on screen unless it
     * moves. Once per stream, within [MAX_LANGUAGE_MOVES].
     */
    fun seekBetterLanguage(want: String) {
        val play = _state.value.play ?: return
        if (play.isLive || pinnedProvider != null || !Repository.isOriginalLanguage(dub)) return
        val key = failoverKey()
        if (languageFor != key) {
            languageFor = key
            languageMoves = 0
            languageJudged.clear()
        }
        if (!languageJudged.add("better|" + play.mediaUrl)) return
        if (languageMoves >= MAX_LANGUAGE_MOVES) return
        val current = Repository.Provider.entries.firstOrNull { it.label.equals(play.provider, true) }
        val item = _state.value.detailItem
        val se = _state.value.currentSe
        val ep = _state.value.currentEp
        val wantName = AudioTracks.nameOf(want)
        betterJob?.cancel()
        betterJob = viewModelScope.launch {
            var exclude = (if (failedFor == key) failedProviders.toSet() else emptySet()) +
                listOfNotNull(current)
            repeat(3) {
                val info = runCatching {
                    repo.resolvePlayAnyProvider(
                        subjectId = subjectId, title = item?.title.orEmpty(), year = item?.year,
                        isSeries = item?.isSeries ?: (se != null), resolution = quality,
                        season = se, episode = ep, dub = "Original",
                        exclude = exclude, quiet = true,
                    )
                }.getOrNull()
                if (info == null) {
                    android.util.Log.i("VodDiag", "audio: no other source has $wantName")
                    return@launch
                }
                val found = Repository.Provider.entries.firstOrNull { it.label == info.provider }
                    ?: return@launch
                val via = AudioTracks.findIn(getApplication(), info, want) { dubName ->
                    repo.resolvePlayAnyProvider(
                        subjectId = subjectId, title = item?.title.orEmpty(), year = item?.year,
                        isSeries = item?.isSeries ?: (se != null), resolution = quality,
                        season = se, episode = ep, dub = dubName, only = found, quiet = true,
                    )
                }
                // Something else may have started meanwhile: leave it be.
                if (_state.value.play?.mediaUrl != play.mediaUrl) return@launch
                if (via != null) {
                    android.util.Log.i(
                        "VodDiag",
                        "audio: ${info.provider} has $wantName (${play.provider} plays " +
                            "${play.selectedDub}) — moving there",
                    )
                    languageMoves++
                    if (failedFor != key) {
                        failedProviders.clear()
                        failedFor = key
                    }
                    current?.let { failedProviders += it }
                    lastServed = subjectId to found
                    pendingResumeMs = com.moviebox.tv.remote.RemoteController.positionMs
                        .takeIf { it > 0 }
                    keepPlayingIfUnavailable()
                    if (via.isNotEmpty()) dub = via
                    com.moviebox.tv.data.live.LiveStatus.note("Switching to $wantName…")
                    resolve()
                    return@launch
                }
                android.util.Log.i("VodDiag", "audio: ${info.provider} has no $wantName either")
                exclude = exclude + found
            }
        }
    }

    fun findAudioLanguage(want: String, heard: String?, positionMs: Long, auto: Boolean) {
        val play = _state.value.play ?: return
        if (play.isLive || want.isBlank()) return
        val key = failoverKey()
        if (languageFor != key) {
            languageFor = key
            languageMoves = 0
            languageJudged.clear()
        }
        if (auto) {
            if (!languageJudged.add(play.mediaUrl)) return
            if (pinnedProvider != null || !Repository.isOriginalLanguage(dub)) return
            if (languageMoves >= MAX_LANGUAGE_MOVES) return
        }
        languageMoves++
        val wantName = AudioTracks.nameOf(want)
        val current = Repository.Provider.entries.firstOrNull {
            it.label.equals(play.provider, true)
        }
        if (failedFor != key) {
            failedProviders.clear()
            failedFor = key
        }
        current?.let { failedProviders += it }
        android.util.Log.i(
            "VodDiag",
            "audio is ${heard ?: "unknown"} on ${play.provider}; looking for $wantName elsewhere " +
                "(auto=$auto, skipping ${failedProviders.joinToString { it.label }})",
        )
        keepPlayingIfUnavailable(failNote = "No other source has it in $wantName")
        pendingResumeMs = positionMs.coerceAtLeast(0L)
        pinnedProvider = null
        com.moviebox.tv.data.live.LiveStatus.note(
            if (heard != null) "This copy is in $heard. Looking for $wantName…"
            else "Looking for $wantName on another source…",
        )
        resolve()
    }

    /**
     * Player ran into a decoder error (e.g. 1080P HEVC on a soft decoder).
     * Drop one notch and retry. Returns true if a downgrade is possible —
     * the PlayerScreen uses that to decide whether to surface an error.
     */
    fun downgradeQuality(): Boolean {
        val p = _state.value.play ?: return false
        val available = p.qualities.mapNotNull {
            it.label.trimEnd('P', 'p').toIntOrNull()
        }.distinct().sorted()
        val current = p.selected.trimEnd('P', 'p').toIntOrNull() ?: return false
        val next = available.filter { it < current }.maxOrNull() ?: return false
        quality = "${next}P"
        resolve()
        return true
    }

    fun nextEpisode() {
        val s = _state.value
        if (!episodesKnown(s)) return
        val d = s.details ?: return
        // From the episode on screen: currentSe/Ep move as soon as a switch
        // starts, so a second press mid-switch would skip one.
        val se = s.play?.season?.takeIf { it > 0 } ?: s.currentSe ?: return
        val ep = s.play?.episode?.takeIf { it > 0 } ?: s.currentEp ?: return
        nextEpisodeAfter(d, se, ep)?.let { playEpisode(it.first, it.second) }
    }

    /** Tear down + recreate the LiveStreamProxy + drop ExoPlayer state.
     *  Called by the SPA's "Restart playback" button when the device has
     *  been on a single playback long enough that the live subsystem has
     *  silently degraded (NanoHTTPD socket pile-up, refresh coroutines
     *  stuck, etc). Cheaper than a full force-stop because it leaves the
     *  user on the same screen with state intact. */
    fun resetLivePlayback() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { liveProxy.stop() }
            runCatching { liveProxy.start() }
            android.util.Log.w(
                "LiveDiag",
                "VM resetLivePlayback — proxy bounced",
            )
        }
        liveResolveFailures = 0
        lastResolveFailureAt = 0L
        _state.update { it.copy(useLiveWebPlayer = false) }
    }

    fun prevEpisode() {
        val s = _state.value
        val seasons = s.details?.seasons ?: return
        val se = s.currentSe ?: return
        val ep = s.currentEp ?: return
        val prev = if (ep > 1) se to (ep - 1)
        else {
            val idx = seasons.indexOfFirst { it.season == se }
            if (idx <= 0) null
            else seasons[idx - 1].let { it.season to it.episodes.coerceAtLeast(1) }
        }
        prev?.let { playEpisode(it.first, it.second) }
    }

    fun toggleFavourite(item: Item) {
        viewModelScope.launch {
            if (favouriteIds.value.contains(item.subjectId)) {
                favDao.remove(item.subjectId)
            } else {
                favDao.add(FavouriteEntity.from(item, System.currentTimeMillis()))
            }
        }
    }

    fun removeFavourite(subjectId: String) {
        viewModelScope.launch { favDao.remove(subjectId) }
    }

    fun openRemote() =
        _state.update { it.copy(showRemote = true, suggestRemote = false) }

    fun closeRemote() = _state.update { it.copy(showRemote = false) }

    fun openSettings() = _state.update { it.copy(showSettings = true) }
    fun closeSettings() = _state.update { it.copy(showSettings = false) }

    fun dismissSuggestion() = _state.update { it.copy(suggestRemote = false) }

    fun dismissError() = _state.update { it.copy(error = null) }

    /** Push a user-visible error message — shows the existing top banner.
     *  Used by PlayerScreen when a live HLS stream fatally errors. */
    fun surfaceError(message: String) = _state.update { it.copy(error = message) }

    private var dpadCount = 0
    private var lastSuggestAt = 0L

    /** Called on D-pad input (TV remote). Occasionally suggests the phone remote. */
    fun onDpadUsed() {
        dpadCount++
        val now = System.currentTimeMillis()
        // Not over a playing video: the tip landed on the seek bar mid-scrub.
        if (dpadCount >= 8 && now - lastSuggestAt > 180_000 &&
            !_state.value.showRemote && _state.value.screen != Screen.PLAYER
        ) {
            dpadCount = 0
            lastSuggestAt = now
            _state.update { it.copy(suggestRemote = true) }
        }
    }

    /** Play directly from the mobile remote (by subjectId). */
    fun remotePlay(
        subjectId: String, title: String, coverUrl: String?, type: Int,
        season: Int?, episode: Int?, year: Int? = null,
    ) {
        // The phone has sent the player's label ("S13E5 · Family Guy") as the
        // show's name; see TitleClean.
        @Suppress("NAME_SHADOWING")
        val title = com.moviebox.tv.data.TitleClean.stripEpisodeLabel(title)
        // A source pick applies to ONE title; opening another clears it.
        pinnedProvider = null
        // Flip the TV INSTANTLY to a "loading the new pick" state. Previously
        // we left `play` populated from whatever the TV was already showing,
        // so the old movie kept playing in the foreground while the new
        // title resolved async — user perception: the new pick opens "in
        // the background". Same cleanup openItem() does for the direct path.
        // Remember cover early so even if the play call fails mid-flight,
        // a re-open via history still has the poster.
        coverUrl?.takeIf { it.isNotBlank() }?.let { knownCovers[subjectId] = it }
        _state.update {
            it.copy(
                screen = Screen.PLAYER,
                play = null,
                playLoading = true,
                resumeMs = 0L,
                detailItem = Item(
                    subjectId, title, SubjectType.fromCode(type), year, null,
                    coverUrl ?: knownCovers[subjectId], 0,
                ),
                details = null,
                currentSe = season,
                currentEp = episode,
                error = null,
                // Wipe live-TV transient state so a movie-after-channel
                // hand-off doesn't carry over the WebView fallback flag.
                currentLiveChannel = null,
                useLiveWebPlayer = false,
            )
        }
        viewModelScope.launch {
            // The phone may hand over an episode from saved history.
            firstEpisodeFallbackNext = true
            pendingTmdbId =
                if (subjectId.startsWith("tmdb:")) subjectId else null
            // TMDB-browsed picks need to be resolved to an aoneroom subjectId.
            // aoneroom stays FIRST: its files are streaming-sized and measured
            // smooth here, whereas the TMDB-keyed HLS providers sit on
            // geo-distant CDNs. VixSrc is the fallback below — it fills the
            // gaps aoneroom genuinely lacks (e.g. Spider-Man 2002) rather than
            // displacing a provider that already works.
            val effectiveId = if (subjectId.startsWith("tmdb:")) {
                val isSeries = subjectId.startsWith("tmdb:tv")
                val match = runCatching {
                    repo.resolveByTitle(title, year, isSeries)
                }.getOrNull()
                if (match == null) {
                    // aoneroom doesn't carry it — try the TMDB-keyed HLS
                    // provider before giving up. This is exactly the gap case
                    // (e.g. Spider-Man 2002): resolved BY tmdb id, so there's
                    // no wrong-movie risk, and it serves an adaptive ladder.
                    val tmdbNum = subjectId.substringAfterLast(':').toIntOrNull()
                    if (tmdbNum != null) {
                        val kind = if (subjectId.startsWith("tmdb:tv")) "tv" else "movie"
                        // VidNest first among the TMDB-keyed sources: measured
                        // more reliable (8/8 catalogue hits vs VixSrc's slower
                        // cold-origin CDN). The chain falls through to VixSrc
                        // and 4KHDHub if it doesn't carry the title.
                        this@MainViewModel.subjectId =
                            "${com.moviebox.tv.net.VidNest.PREFIX}$kind:$tmdbNum"
                        dub = "Original"
                        quality = DEFAULT_QUALITY
                        resolve()
                        return@launch
                    }
                    // Mark this TMDB pick as un-bridgeable so the recommendations
                    // row stops surfacing it on the next refresh — the "Supergirl
                    // → couldn't auto-match" loop the user kept hitting was the
                    // same item bubbling back to the top each time. Same as
                    // openItem: don't strand the user. Push the TV to Search
                    // with the title pre-filled so they can pick.
                    UnavailableCatalog.mark(subjectId)
                    _state.update {
                        it.copy(
                            screen = Screen.TABS,
                            tab = Tab.SEARCH,
                            query = title,
                            searchType = SubjectType.ALL,
                            playLoading = false,
                            error = "Couldn't auto-match \"$title\" — " +
                                "pick the right entry from search.",
                        )
                    }
                    onQuery(title)
                    return@launch
                }
                match.subjectId
            } else subjectId

            this@MainViewModel.subjectId = effectiveId
            dub = "Original"
            quality = DEFAULT_QUALITY
            // Re-stamp detailItem with the bridge's effective subjectId now
            // that we know it, so downstream code (favourites, history) keys
            // off the aoneroom id rather than the bare tmdb: prefix.
            _state.update {
                it.copy(
                    detailItem = Item(
                        effectiveId, title, SubjectType.fromCode(type), year, null,
                        coverUrl, 0,
                    ),
                )
            }
            if (season != null) {
                runCatching { repo.details(effectiveId, titleHint = title) }
                    .onSuccess { d ->
                        _state.update { it.copy(details = d) }
                        enumerateEpisodesInBackground(effectiveId, d)
                    }
            }
            resolve()
        }
    }

    fun back() {
        _state.update {
            when (it.screen) {
                Screen.PLAYER -> when {
                    it.play?.isLive == true -> {
                        liveResolveFailures = 0
                        lastResolveFailureAt = 0L
                        com.moviebox.tv.debug.Telemetry.onPlayStopped()
                        val home = liveReturnHome
                        liveReturnHome = false
                        it.copy(
                            screen = Screen.TABS, tab = if (home) Tab.HOME else Tab.LIVE,
                            play = null,
                            currentLiveChannel = null,
                            useLiveWebPlayer = false,
                        )
                    }
                    // VOD: ANY detailItem means we have a show/movie to fall
                    // back to. Going to DETAIL even when details/currentSe
                    // are still loading lets the user reach the season/
                    // episode picker that this VM lazy-loads in the
                    // background. Previously this required currentSe OR
                    // details — for a Continue Watching resume of a series
                    // whose history row had season=0 (movies, but also old
                    // pre-v0.1.83 rows where season was lost), currentSe
                    // came back null and details hadn't loaded yet, so back
                    // dumped the user on the Home tab. Now we trust the
                    // detailItem alone — DetailScreen calls openItem when
                    // it mounts without details, which fills them in.
                    it.detailItem != null ->
                        it.copy(screen = Screen.DETAIL, play = null)
                    else -> it.copy(screen = Screen.TABS, play = null)
                }
                Screen.DETAIL -> it.copy(screen = Screen.TABS)
                Screen.TABS -> it
            }
        }
    }

    /** When the playing content last switched (episode/movie change). Used
     *  to suppress the stale "tail" progress save: during a switch the OLD
     *  player can fire one last onProgress with its near-end position AFTER
     *  state.play has already flipped to the NEW item, which would write the
     *  old position under the new item's key and make it resume mid-way.
     *  Saves within [CONTENT_SWITCH_SUPPRESS_MS] of a switch are dropped. */
    @Volatile private var contentSwitchAtMs = 0L

    /** Explicit source choice from the remote's provider picker. When set,
     *  [resolve] uses ONLY that provider — an explicit pick must never be
     *  silently overridden by failover. Cleared when the user opens a
     *  different title. */
    @Volatile private var pinnedProvider: Repository.Provider? = null

    /** Play the CURRENT title from a specific source (remote source picker).
     *  Keeps season/episode and position; re-resolves against that provider. */
    fun pickProvider(label: String) {
        val p = Repository.Provider.entries.firstOrNull { it.label.equals(label, true) }
            ?: return
        val previous = _state.value.play
        pinnedProvider = p
        viewModelScope.launch {
            _state.update { it.copy(playLoading = true, error = null) }
            val item = _state.value.detailItem
            val got = runCatching {
                repo.resolvePlayAnyProvider(
                    subjectId = subjectId,
                    title = item?.title.orEmpty(),
                    year = item?.year,
                    isSeries = item?.isSeries ?: (_state.value.currentSe != null),
                    resolution = quality,
                    season = _state.value.currentSe,
                    episode = _state.value.currentEp,
                    dub = dub,
                    only = p,
                )
            }.getOrNull()
            if (got != null) {
                quality = got.selected
                _state.update { it.copy(play = got, playLoading = false) }
                return@launch
            }
            // That source can't serve this title — say so and stay on the
            // stream that WAS working rather than leaving a dead player.
            pinnedProvider = null
            // The chain's "No source has this title" would otherwise sit over
            // the video that is still playing.
            com.moviebox.tv.data.live.LiveStatus.clear()
            _state.update {
                it.copy(
                    play = previous, playLoading = false,
                    error = "${p.label} doesn't have this title — kept the current source.",
                )
            }
        }
    }

    /** Person matched by the most recent search (for labelling results). */
    fun personMatch(): com.moviebox.tv.data.tmdb.TmdbRepository.Person? =
        repo.lastPersonMatch

    /** Sources that could serve the current title, for the remote's picker. */
    fun providerOptions(): List<String> =
        Repository.Provider.entries.map { it.label }

    /** Re-resolve the CURRENT title (same provider) to get a fresh stream URL
     *  and resume at [positionMs].
     *
     *  Provider stream URLs are signed and short-lived, so a long watch — or a
     *  long pause — outlives them. The segments then start failing and the
     *  player stops with the picture frozen mid-film and nothing to recover
     *  it (verified: Spider-Man stopped at 89 min of 121 and played instantly
     *  from a freshly-resolved URL). Re-resolving is the fix; the provider is
     *  NOT changed, because the content was never the problem. */
    fun reloadStreamAt(positionMs: Long) {
        if (streamReloading) return
        streamReloading = true
        pendingResumeMs = positionMs.coerceAtLeast(0L)
        android.util.Log.i(
            "VodDiag", "re-resolving stream, resume at ${positionMs / 1000}s",
        )
        _state.update { it.copy(error = null) }
        com.moviebox.tv.net.H5Api.dropCachedStreams(_state.value.play?.mediaUrl)
        resolve()
    }

    /** Guards against a reload storm if the fresh URL fails the same way. */
    @Volatile private var streamReloading: Boolean = false

    /** One-shot resume position for [reloadStreamAt], preferred over the
     *  saved-history position (which lags by up to the save interval). */
    @Volatile private var pendingResumeMs: Long? = null

    /** Last-resort stall recovery: re-resolve the current title on a DIFFERENT
     *  provider. Called by the player's VOD stall watchdog after a re-prepare
     *  and a quality drop both failed to get frames moving again. Banning the
     *  failed source is what stops it re-picking the same dead stream. */
    fun failoverProvider() {
        val current = Repository.Provider.entries.firstOrNull {
            it.label.equals(_state.value.play?.provider, true)
        }
        // Remember every source that failed for THIS episode and walk on past
        // all of them. This used to pin "the first provider that isn't the
        // current one", which only ever went one step and could bounce
        // between two dead sources.
        val key = failoverKey()
        if (failedFor != key) {
            failedProviders.clear()
            failedFor = key
        }
        // The search for another source is already under way, skipping this
        // one: the old stream erroring again while it runs must not start
        // the search over. It did — the dead stream's second error restarted
        // the chain from the top while VixSrc was being asked (2026-12-17).
        if (current != null && current in failedProviders && resolveJob?.isActive == true) {
            android.util.Log.i(
                "VodDiag", "failover: '${current.label}' failed again — the search is already on",
            )
            return
        }
        current?.let { failedProviders += it }
        // And for the title's next episodes, for a while: ask it last.
        current?.let { com.moviebox.tv.data.SourceTrouble.note(subjectId, it.label) }
        // It was remembered as this title's source because it answered with
        // a link; that link doesn't play, so stop sending retries there first.
        val ctx = getApplication<android.app.Application>()
        if (current != null &&
            com.moviebox.tv.data.ProviderMemory.preferredFor(ctx, subjectId) == current.label
        ) com.moviebox.tv.data.ProviderMemory.forget(ctx, subjectId)
        android.util.Log.w(
            "VodDiag",
            "failover: '${current?.label}' failed; skipping " +
                failedProviders.joinToString { it.label },
        )
        // A source the viewer picked whose stream is dead is no longer a
        // choice to honour.
        pinnedProvider = null
        resolve()
    }

    /** The media [checkEpisodeLength] last looked at: each is checked once. */
    @Volatile private var lengthChecked: String? = null

    /**
     * A series episode whose video is far longer or shorter than TMDB's
     * runtime for that episode is the wrong video — a film, or another
     * episode a source filed under this number. The next source is asked
     * instead of playing it. Generous on purpose (1.8x + 5 min, half - 2
     * min): a 22-minute episode only fails as a 45-minute-plus or
     * 9-minute-minus video, so a true episode never gets thrown away.
     */
    fun checkEpisodeLength(play: PlayInfo, durationMs: Long) {
        if (play.isLive || play.season <= 0 || play.episode <= 0 || durationMs <= 0) return
        if (lengthChecked == play.mediaUrl) return
        lengthChecked = play.mediaUrl
        val s = _state.value
        val tmdbId = s.details?.tmdbId?.takeIf { episodesKnown(s) }
            ?: repo.tmdbKeyFor(play.providerSubjectId)?.takeIf { it.second }?.first
            ?: return
        viewModelScope.launch {
            val key = "$tmdbId|${play.season}"
            val eps = _episodeMeta.value[key]
                ?: runCatching { repo.episodeMeta(tmdbId, play.season) }.getOrNull()
                    ?.also { list -> _episodeMeta.update { it + (key to list) } }
                ?: return@launch
            val expected = eps.firstOrNull { it.number == play.episode }
                ?.runtimeMin?.takeIf { it > 0 } ?: return@launch
            val got = durationMs / 60_000.0
            if (got <= expected * 1.8 + 5 && got >= expected * 0.5 - 2) return@launch
            if (_state.value.play?.mediaUrl != play.mediaUrl) return@launch
            android.util.Log.w(
                "VodDiag",
                "S${play.season}E${play.episode} from ${play.provider} runs ${got.toInt()} min, " +
                    "TMDB says $expected — the wrong video; trying another source",
            )
            com.moviebox.tv.data.live.LiveStatus.note(
                "${play.provider} sent the wrong video — trying another source…",
            )
            failoverProvider()
        }
    }

    /** Sources whose stream failed for the episode in [failedFor]. */
    private val failedProviders = mutableSetOf<Repository.Provider>()
    private var failedFor: String? = null
    private fun failoverKey() =
        "$subjectId|${_state.value.currentSe}|${_state.value.currentEp}"


    private fun resolve() {
        contentSwitchAtMs = android.os.SystemClock.elapsedRealtime()
        _state.update { it.copy(playLoading = true, error = null, screen = Screen.PLAYER) }
        // Reassure the viewer while a slow source is still being worked out.
        // Resolving can genuinely take a while (a provider with dead mirrors
        // has to time out before the next is tried) and an unexplained wait
        // reads as a hang. Cancelled as soon as the resolve finishes.
        val slowHint = viewModelScope.launch {
            kotlinx.coroutines.delay(SLOW_RESOLVE_HINT_MS)
            if (_state.value.playLoading) {
                com.moviebox.tv.data.live.LiveStatus.note(
                    "Still finding a good source — hang on…",
                )
            }
        }
        // One resolve at a time. Two in flight raced: at the end of S14E1 the
        // card moved on to E2 and then, while E2 loaded, on to E3; E2's
        // stream landed second and played under E3's name until E3's
        // replaced it — the "plays twice" and the skipped episode
        // (2026-10-29). The newest request wins; an older result is dropped.
        val allowFirstEpisode = firstEpisodeFallbackNext
        firstEpisodeFallbackNext = false
        // Only the language/quality change that asked for it.
        val keep = keepOnFailure
        keepOnFailure = null
        resolveJob?.cancel()
        resolveJob = viewModelScope.launch {
            val wantSubject = subjectId
            val originalSe = _state.value.currentSe
            val originalEp = _state.value.currentEp
            var expectSe = originalSe
            var expectEp = originalEp
            // Try the requested (se, ep) first. If it fails AND we asked
            // for something other than S1E1, retry once with S1E1 — this
            // catches "saved watch history pointed at S3 but aoneroom
            // only has S1" cases. Without this the user got stuck on
            // "Starting…" forever because v0.1.97 (correctly) stopped
            // silently substituting S1 for missing higher seasons.
            suspend fun attempt(se: Int?, ep: Int?) = runCatching {
                val item = _state.value.detailItem
                // Failing over ACROSS providers, not just within aoneroom: a
                // dead stream used to end at "not available" even when another
                // provider carried the same title. Also the only path the TV
                // UI has to reach VixSrc/4KHDHub at all (openItem never built
                // those ids). pinnedProvider honours an explicit source pick.
                repo.resolvePlayAnyProvider(
                    subjectId = subjectId,
                    // Hint lets the H5 lookup search by title when no
                    // detailPath is cached (e.g. resume from history,
                    // direct deep-link). Without it we'd land on the wrong
                    // detailPath and play the wrong movie.
                    title = item?.title.orEmpty(),
                    year = item?.year,
                    isSeries = item?.isSeries ?: (se != null),
                    resolution = quality,
                    season = se, episode = ep,
                    dub = dub,
                    only = pinnedProvider,
                    exclude = if (failedFor == failoverKey()) failedProviders.toSet()
                    else emptySet(),
                    prefer = lastServed?.takeIf { it.first == wantSubject }?.second,
                )
            }
            var primary = attempt(originalSe, originalEp)
            if (coroutineContext[kotlinx.coroutines.Job]?.isActive == false) return@launch
            val askedSpecificEpisode =
                originalSe != null && originalEp != null &&
                    (originalSe != 1 || originalEp != 1)
            if (primary.isFailure && askedSpecificEpisode && allowFirstEpisode) {
                android.util.Log.w(
                    "VodDiag",
                    "resolve: S${originalSe}E${originalEp} failed " +
                        "(${primary.exceptionOrNull()?.message}) — " +
                        "retrying S1E1 since the saved/requested episode " +
                        "isn't on this source",
                )
                val retry = attempt(1, 1)
                if (coroutineContext[kotlinx.coroutines.Job]?.isActive == false) return@launch
                if (retry.isSuccess) {
                    expectSe = 1
                    expectEp = 1
                    // Update state so the player UI reflects the actual
                    // episode being served + future history saves key on it.
                    _state.update {
                        it.copy(
                            currentSe = 1, currentEp = 1,
                            error = "Saved progress was for S${originalSe}E${originalEp} — " +
                                "this source only has S1. Starting from S1E1.",
                        )
                    }
                    com.moviebox.tv.remote.RemoteController.updateEpisode(1, 1)
                    primary = retry
                }
            }
            primary.onSuccess { p ->
                if (subjectId != wantSubject || _state.value.currentSe != expectSe ||
                    _state.value.currentEp != expectEp
                ) {
                    android.util.Log.w(
                        "VodDiag",
                        "dropped a late stream for S${expectSe}E$expectEp — " +
                            "now on S${_state.value.currentSe}E${_state.value.currentEp}",
                    )
                    slowHint.cancel()
                    return@onSuccess
                }
                pendingTmdbId = null
                quality = p.selected
                // Asked for a language and got the original back (the sources
                // that have no such copy answer with what they have): say so,
                // and don't keep asking for it on every next episode.
                val dubNote = if (keep != null && dub != keep.dub &&
                    !dub.contains("original", true) &&
                    !p.selectedDub.contains(dub, true) && !dub.contains(p.selectedDub, true) &&
                    // Another source with no dub list: one file whose
                    // languages are tracks, judged by the language check once
                    // it plays. 4KHDHub's Kung Fu Hustle has English as its
                    // second track and was turned away as "Original" when
                    // English was asked for (2026-12-17).
                    !(p.dubs.isEmpty() && !p.provider.equals(keep.play.provider, true))
                ) {
                    "$dub isn't available for this title".also { dub = keep.dub }
                } else null
                // Then nothing changes: what was playing (French, say) goes on,
                // rather than being swapped for the original the source sent.
                if (dubNote != null && keep != null &&
                    _state.value.play?.mediaUrl == keep.play.mediaUrl
                ) {
                    quality = keep.quality
                    android.util.Log.i("VodDiag", "$dubNote — kept what was playing")
                    slowHint.cancel()
                    _state.update { it.copy(playLoading = false, error = dubNote) }
                    return@onSuccess
                }
                Repository.Provider.entries.firstOrNull { it.label == p.provider }
                    ?.let { lastServed = wantSubject to it }
                val key = WatchHistoryEntity.keyOf(
                    subjectId, _state.value.currentSe, _state.value.currentEp,
                )
                // Honour the one-shot "fresh start" request from
                // playEpisode(restoreResume=false). Consumed here so the
                // next ordinary resolve (quality/dub change) still gets
                // the saved position.
                val skipNow = skipResumeNext
                // A stream-expiry reload carries the EXACT position the player
                // stopped at; prefer it over the saved history position, which
                // lags by up to one save interval and would rewind the viewer.
                val reloadAt = pendingResumeMs
                pendingResumeMs = null
                streamReloading = false
                // A reload that hands back the very link that just failed
                // can't help: nothing changes for the player, so it sat on
                // the error with "Loading from VidNest…" up for good. Move on
                // to another source and resume at the same spot there.
                if (reloadAt != null && p.mediaUrl == _state.value.play?.mediaUrl) {
                    android.util.Log.w(
                        "VodDiag",
                        "reload returned the link that just failed — trying another source",
                    )
                    slowHint.cancel()
                    pendingResumeMs = reloadAt
                    failoverProvider()
                    return@onSuccess
                }
                // A watched episode starts over: The Vampire Diaries S4E15,
                // picked from the list with its spot saved 21 s from the
                // end, played the credits and rolled on to S4E16 (2026-10-31).
                val resume = when {
                    reloadAt != null -> reloadAt
                    skipNow -> 0L
                    else -> watchDao.entryOf(key)?.takeUnless { it.finished }?.positionMs ?: 0L
                }
                skipResumeNext = false
                android.util.Log.i(
                    "VodDiag",
                    "resolve S${_state.value.currentSe}E${_state.value.currentEp} " +
                        "skipResume=$skipNow resume=${resume}ms",
                )
                slowHint.cancel()
                // Leave the overlay to the player: it clears on first frame.
                _state.update {
                    it.copy(play = p, playLoading = false, resumeMs = resume, error = dubNote)
                }
                com.moviebox.tv.debug.Telemetry.onPlayStart(
                    kind = "vod", title = p.title,
                )
            }.onFailure { e ->
                slowHint.cancel()
                // Another request took over: its own result decides.
                if (subjectId != wantSubject || _state.value.currentSe != expectSe ||
                    _state.value.currentEp != expectEp
                ) return@onFailure
                // Always release the reload guard, or a failed re-resolve
                // would block every later recovery attempt.
                streamReloading = false
                pendingResumeMs = null
                // If this play came from a TMDB-bridged item, the bridge picked
                // an aoneroom title but the stream is broken/unavailable —
                // remember the TMDB id is dead and bounce out gracefully.
                // A language or quality change that no source could serve:
                // go on with what was playing, as it was.
                if (keep != null && _state.value.play?.mediaUrl == keep.play.mediaUrl) {
                    val wanted = if (dub != keep.dub) dub else quality
                    dub = keep.dub
                    quality = keep.quality
                    android.util.Log.w(
                        "VodDiag",
                        "no source has '$wanted' for this title — staying on what was playing " +
                            "(${e.message})",
                    )
                    _state.update {
                        it.copy(
                            playLoading = false,
                            error = keep.failNote ?: "$wanted isn't available for this title",
                        )
                    }
                    return@onFailure
                }
                pendingTmdbId?.let { UnavailableCatalog.mark(it) }
                pendingTmdbId = null
                val cur = _state.value
                val fallback = when {
                    cur.detailItem != null -> Screen.DETAIL
                    else -> Screen.TABS
                }
                _state.update {
                    it.copy(
                        playLoading = false,
                        play = null,
                        screen = fallback,
                        error = e.message,
                    )
                }
            }
        }
    }

    /** Called periodically by the player to persist resume position.
     *
     *  [fromSeason]/[fromEpisode] identify the media that PRODUCED this tick.
     *  The player passes its own PlayInfo's values, so a late tick from an
     *  outgoing player is recognisable even after state.play has moved on. */
    fun saveProgress(
        positionMs: Long,
        durationMs: Long,
        fromSeason: Int = -1,
        fromEpisode: Int = -1,
    ) {
        if (durationMs <= 0 || positionMs <= 0) return
        val s = _state.value
        val play = s.play ?: return
        // IDENTITY CHECK, not a stopwatch. The old guard dropped saves for a
        // fixed 3 s after a content switch, on the assumption the outgoing
        // player goes quiet by then. It does not: resolving the next episode
        // now runs a provider failover chain (MovieBox and VidNest both miss
        // on some series, ~5 s each), so the outgoing player's final tick
        // lands well AFTER the window with state.play already pointing at the
        // new episode — and its near-end position got written under the new
        // episode's key.
        //
        // That single leak caused both reported symptoms: the next episode
        // resumed ~2 min from the end (so it ended instantly and auto-advanced
        // — the "looping, changing streams" report), and the episode you just
        // finished never received its own final save, so it never crossed the
        // finished threshold and showed no watched tick.
        //
        // Now a tick is only honoured when it came from the media currently
        // playing. Ticks with no identity (-1) are legacy callers and still
        // fall back to the timer.
        if (fromSeason >= 0 && fromEpisode >= 0) {
            if (fromSeason != play.season || fromEpisode != play.episode) return
        } else if (
            android.os.SystemClock.elapsedRealtime() - contentSwitchAtMs
            < CONTENT_SWITCH_SUPPRESS_MS
        ) return
        // Live TV never belongs in Continue Watching — there's no position
        // to resume. The caller already guards on !play.isLive, but keep a
        // defensive check here so a stray live save (like the legacy
        // "Fox Usa" row) can never be written again.
        if (play.isLive) return
        val item = s.detailItem
        // BUG FIX: use play.season/episode (what's actually playing) rather
        // than state.currentSe/Ep. When the user taps the next episode,
        // playEpisode() updates currentSe/Ep IMMEDIATELY, but the previous
        // player's onDispose runs a final saveProgress *after* that — which
        // used to write the old episode's final position under the NEW
        // episode's key, causing the next episode to resume mid-way through.
        val saveSe = if (play.season > 0) play.season else null
        val saveEp = if (play.episode > 0) play.episode else null
        val key = WatchHistoryEntity.keyOf(subjectId, saveSe, saveEp)
        viewModelScope.launch {
            val row = WatchHistoryEntity(
                    key = key,
                    subjectId = subjectId,
                    title = com.moviebox.tv.data.TitleClean.stripEpisodeLabel(item?.title ?: play.title),
                    // Fall back to the per-subjectId cover map so a re-save
                    // during an auto-advance (when detailItem briefly loses
                    // its cover) doesn't write null and erase the poster on
                    // Continue Watching.
                    coverUrl = item?.coverUrl ?: knownCovers[subjectId],
                    type = item?.type?.code ?: 0,
                    season = play.season,
                    episode = play.episode,
                    episodeTitle = play.episodeTitle,
                    dub = dub,
                    quality = quality,
                    positionMs = positionMs,
                    durationMs = durationMs,
                    updatedAt = System.currentTimeMillis(),
                    genres = item?.genres?.joinToString(",").orEmpty(),
                    year = item?.year,
            )
            watchDao.upsert(row)
            // Mirror it onto the TV home screen's "Continue watching" row so
            // the last thing watched is one click from the launcher, the way
            // the big apps do it. One entry, replaced each time.
            // Off the main thread: it is a cross-process query/delete/insert
            // and used to run on every 5 s save during playback.
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                runCatching {
                    com.moviebox.tv.tv.WatchNext.publish(getApplication(), row)
                }
            }
        }
    }

    /** Resume a Continue-Watching entry straight into the player. */
    fun resumeFrom(h: WatchHistoryEntity) {
        subjectId = h.subjectId
        dub = h.dub
        quality = h.quality.ifBlank { DEFAULT_QUALITY }
        _state.update {
            it.copy(
                detailItem = Item(
                    subjectId = h.subjectId,
                    title = com.moviebox.tv.data.TitleClean.stripEpisodeLabel(h.title),
                    type = SubjectType.fromCode(h.type), year = h.year,
                    rating = null, coverUrl = h.coverUrl, seasonCount = 0,
                    genres = h.genres.split(",").map { g -> g.trim() }
                        .filter { g -> g.isNotEmpty() },
                ),
                currentSe = h.season.takeIf { it > 0 },
                currentEp = h.episode.takeIf { it > 0 },
                // Another title's episode list must not stand in for this
                // one's (see episodesKnown).
                details = it.details?.takeIf { d -> d.subjectId == h.subjectId },
            )
        }
        // The card is the show's latest episode. Finished: the episode after
        // it plays, from the show's list (never a guess past a season's
        // end); with no list, the show's page so the viewer picks.
        if (h.season > 0 && h.finished) {
            _state.update { it.copy(screen = Screen.PLAYER, play = null, playLoading = true, error = null) }
            viewModelScope.launch {
                val known = ensureEpisodeList()
                if (_state.value.detailItem?.subjectId != h.subjectId) return@launch
                val next = _state.value.details?.takeIf { known }
                    ?.let { nextEpisodeAfter(it, h.season, h.episode) }
                if (next != null) {
                    playEpisode(next.first, next.second)
                } else {
                    _state.update { it.copy(screen = Screen.DETAIL, playLoading = false) }
                }
            }
            return
        }
        // Load details too so autoplay-next works for series.
        if (h.season > 0) viewModelScope.launch { ensureEpisodeList() }
        firstEpisodeFallbackNext = true
        resolve()
    }

    /**
     * Load the playing series' episode list if it isn't in hand, asking
     * again a couple of times: true once it is.
     *
     * Resuming Family Guy from Continue watching (2026-10-29) asked once,
     * while MovieBox was rejecting the session token, and gave up quietly.
     * With no list the player took S13E14 for the last episode and offered
     * the top recommendation — American Dad — as "Watch next".
     */
    suspend fun ensureEpisodeList(): Boolean {
        val item = _state.value.detailItem ?: return false
        if (episodesKnown(_state.value)) return true
        // This show's list is in hand but lacks the episode playing.
        _state.value.details
            ?.takeIf { it.subjectId == item.subjectId && it.title.isNotBlank() && it.seasons.isNotEmpty() }
            ?.let { return adoptEpisodeList(withTmdbSeasons(it, item), item) }
        for (attempt in 1..3) {
            // A refused details call doesn't throw: it comes back as an empty
            // stand-in (no title, no seasons), which read as "no episode
            // after this one". Only a real list counts.
            val d = runCatching { repo.details(item.subjectId, titleHint = item.title) }.getOrNull()
                ?.takeIf { it.title.isNotBlank() && it.seasons.isNotEmpty() }
            if (d != null) {
                if (_state.value.detailItem?.subjectId != item.subjectId) return false
                _state.update { it.copy(details = d) }
                enumerateEpisodesInBackground(item.subjectId, d)
                fetchMetadataInBackground(d)
                if (episodesKnown(_state.value)) return true
                return adoptEpisodeList(withTmdbSeasons(d, item), item)
            }
            kotlinx.coroutines.delay(attempt * 3_000L)
        }
        val d = detailsFallback(item.subjectId, item)
        if (d.seasons.isEmpty() || _state.value.detailItem?.subjectId != item.subjectId) {
            android.util.Log.w("VodDiag", "episode list for '${item.title}' could not be loaded")
            return false
        }
        _state.update { it.copy(details = d) }
        fetchMetadataInBackground(d)
        return episodesKnown(_state.value)
    }

    /**
     * [d] with TMDB's seasons when it lacks the episode playing: the seasons
     * it doesn't have are added, and the playing season is TMDB's. A source's
     * list can be a fragment of the show (MovieBox's "Futurama" is season 14
     * alone) while the episode plays from a TMDB-keyed source. Unchanged when
     * TMDB doesn't have the episode either: no list then, rather than a guess.
     */
    private suspend fun withTmdbSeasons(d: Details, item: Item): Details {
        val s = _state.value
        val se = s.play?.season?.takeIf { it > 0 } ?: s.currentSe ?: return d
        val ep = s.play?.episode?.takeIf { it > 0 } ?: s.currentEp ?: return d
        if (listsEpisode(d, se, ep)) return d
        val tmdb = runCatching {
            repo.tmdbSeasonsFor(
                item.subjectId, com.moviebox.tv.data.TitleClean.showTitle(item.title), item.year,
            )
        }.getOrDefault(emptyList())
        val playing = tmdb.firstOrNull { it.season == se }?.takeIf { ep <= it.episodes }
        if (playing == null) {
            android.util.Log.w(
                "VodDiag", "'${item.title}' S${se}E$ep is in neither the source's episode list nor TMDB's",
            )
            return d
        }
        val own = d.seasons.associateBy { it.season }
        val merged = (own.keys + tmdb.map { it.season }).sorted().map { n ->
            if (n == se) playing else own[n] ?: tmdb.first { it.season == n }
        }
        android.util.Log.i(
            "VodDiag", "'${item.title}': source lists seasons ${own.keys.sorted()} " +
                "without S${se}E$ep; using TMDB's seasons too (${merged.size})",
        )
        return d.copy(seasons = merged)
    }

    private fun adoptEpisodeList(d: Details, item: Item): Boolean {
        if (_state.value.detailItem?.subjectId != item.subjectId) return false
        _state.update { it.copy(details = d) }
        return episodesKnown(_state.value)
    }

    /** True for the empty stand-in [Repository.details] returns when the
     *  source refused (no title; for a series, no seasons). */
    private fun isStandIn(d: Details, item: Item): Boolean =
        d.title.isBlank() || (item.isSeries && d.seasons.isEmpty())

    /** Details for [item] when the source won't give them: its own title and
     *  year (so TMDB fills the description and pictures, see
     *  [fetchMetadataInBackground]) and, for a series, TMDB's seasons and
     *  episode counts. */
    private suspend fun detailsFallback(subjectId: String, item: Item): Details {
        val title = com.moviebox.tv.data.TitleClean.showTitle(item.title)
        val seasons = if (item.isSeries) {
            runCatching { repo.tmdbSeasonsByTitle(title, item.year) }.getOrDefault(emptyList())
        } else emptyList()
        android.util.Log.i(
            "VodDiag", "details for '$title' from TMDB (source refused; ${seasons.size} seasons)",
        )
        return Details(
            subjectId = subjectId, title = item.title, type = item.type,
            description = "", year = item.year, isSeries = item.isSeries,
            seasons = seasons, dubs = emptyList(),
        )
    }

    /** [Repository.details], with [detailsFallback] in place of the stand-in. */
    private suspend fun detailsOrFallback(subjectId: String, item: Item): Details {
        val d = repo.details(subjectId, titleHint = item.title)
        return if (isStandIn(d, item)) detailsFallback(subjectId, item) else d
    }

    // -- downloads ---------------------------------------------------------

    fun downloadMovie(item: Item) = enqueueDownload(item, null, null)

    fun downloadEpisode(item: Item, season: Int, episode: Int) =
        enqueueDownload(item, season, episode)

    fun downloadSeason(item: Item, season: Int, episodes: Int) {
        for (ep in 1..episodes) enqueueDownload(item, season, ep)
    }

    private fun enqueueDownload(item: Item, season: Int?, episode: Int?) {
        viewModelScope.launch {
            val key = WatchHistoryEntity.keyOf(item.subjectId, season, episode)
            if (downloadDao.byKey(key) != null) return@launch
            val play = runCatching {
                repo.resolvePlay(item.subjectId, DEFAULT_QUALITY, season, episode, "Original", titleHint = item.title)
            }.getOrNull() ?: return@launch

            val app = getApplication<android.app.Application>()
            val dir = File(app.filesDir, "downloads")
            val file = File(dir, "${key.replace('|', '_')}.mp4")
            val subs = JSONArray()
            play.captions.forEach {
                subs.put(
                    JSONObject().put("code", it.code).put("name", it.name)
                        .put("url", it.url)
                )
            }
            downloadDao.upsert(
                DownloadEntity(
                    key = key, subjectId = item.subjectId, title = item.title,
                    episodeTitle = play.episodeTitle, coverUrl = item.coverUrl,
                    type = item.type.code, season = play.season,
                    episode = play.episode, quality = play.selected, dub = "Original",
                    mediaUrl = play.mediaUrl, subtitleJson = subs.toString(),
                    filePath = file.absolutePath, totalBytes = 0, downloadedBytes = 0,
                    status = DownloadStatus.QUEUED.name,
                    createdAt = System.currentTimeMillis(),
                    genres = item.genres.joinToString(","), year = item.year,
                )
            )
            DownloadService.start(app)
        }
    }

    fun removeDownload(entity: DownloadEntity) {
        viewModelScope.launch {
            downloadDao.remove(entity.key)
            runCatching {
                File(entity.filePath).delete()
                val arr = JSONArray(entity.subtitleJson)
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    if (o.has("path")) File(o.getString("path")).delete()
                }
            }
        }
    }

    /** Play a completed download from local storage (works fully offline). */
    fun playDownload(entity: DownloadEntity) {
        subjectId = entity.subjectId
        dub = entity.dub
        quality = entity.quality
        val captions = mutableListOf<CaptionTrack>()
        runCatching {
            val arr = JSONArray(entity.subtitleJson)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val loc = if (o.has("path")) "file://${o.getString("path")}"
                else o.optString("url")
                captions.add(CaptionTrack(o.getString("code"), o.getString("name"), loc))
            }
        }
        val localUrl = "file://${entity.filePath}"
        val play = PlayInfo(
            title = entity.title, mediaUrl = localUrl, selected = entity.quality,
            qualities = listOf(Quality(entity.quality, localUrl)),
            captions = captions, dubs = emptyList(), selectedDub = entity.dub,
            season = entity.season, episode = entity.episode,
            episodeTitle = entity.episodeTitle, durationSec = 0,
        )
        viewModelScope.launch {
            val resume = watchDao.positionOf(
                WatchHistoryEntity.keyOf(
                    entity.subjectId, entity.season.takeIf { it > 0 },
                    entity.episode.takeIf { it > 0 },
                )
            ) ?: 0L
            _state.update {
                it.copy(
                    detailItem = Item(
                        entity.subjectId, entity.title,
                        SubjectType.fromCode(entity.type), entity.year, null,
                        entity.coverUrl, 0,
                    ),
                    currentSe = entity.season.takeIf { it > 0 },
                    currentEp = entity.episode.takeIf { it > 0 },
                    play = play, screen = Screen.PLAYER, playLoading = false,
                    resumeMs = resume,
                )
            }
        }
    }

    fun removeHistory(key: String) {
        viewModelScope.launch { watchDao.remove(key) }
    }

    fun clearHistory() {
        viewModelScope.launch { watchDao.clear() }
    }
}

/** The history row billboard Play resumes: the newest unfinished one past
 *  30 s for this title, matched by id or title (source ids rotate). The
 *  billboard's label is drawn from the same rule. */
/** Where a show or film picks up: the episode the viewer touched LAST —
 *  resumed when unfinished, else the one after it ([resume] false).
 *
 *  The old rule took the newest UNFINISHED row, so once the viewer finished
 *  S14E3 the Resume button, the billboard and Continue watching all reached
 *  back to an S13E2 left half-watched days earlier (2026-10-29). */
internal data class ContinuePoint(
    val season: Int,
    val episode: Int,
    /** Resume this episode at its saved spot; false = start it fresh. */
    val resume: Boolean,
    val minutesLeft: Int?,
)

/** [details] must be this title's (or null): the episode after a finished
 *  one comes from its list, or is the next number when there's no list. */
internal fun continuePointFor(
    history: Collection<WatchHistoryEntity>,
    subjectIds: Set<String>,
    title: String,
    details: Details?,
): ContinuePoint? {
    val key = com.moviebox.tv.data.TitleClean.showKey(title)
    val latest = history
        .filter {
            it.subjectId in subjectIds ||
                (key.isNotEmpty() && com.moviebox.tv.data.TitleClean.showKey(it.title) == key)
        }
        .maxByOrNull { it.updatedAt } ?: return null
    val left = if (latest.durationMs > 0 && latest.positionMs > 30_000) {
        ((latest.durationMs - latest.positionMs) / 60_000L).toInt().coerceAtLeast(1)
    } else null
    if (latest.season <= 0) {
        return if (latest.finished || latest.positionMs <= 30_000) null
        else ContinuePoint(0, 0, true, left)
    }
    if (!latest.finished) return ContinuePoint(latest.season, latest.episode, true, left)
    val next = if (details != null && listsEpisode(details, latest.season, latest.episode)) {
        nextEpisodeAfter(details, latest.season, latest.episode) ?: return null
    } else latest.season to latest.episode + 1
    return ContinuePoint(next.first, next.second, false, null)
}

/** The episode after S[se]E[ep] in [d]'s list, skipping episodes the
 *  source is known to lack; null after the last one. */
internal fun nextEpisodeAfter(d: Details, se: Int, ep: Int): Pair<Int, Int>? {
    val flat = buildList {
        for (s in d.seasons.sortedBy { it.season }) {
            val eps = s.realEpisodes ?: (1..s.episodes).toList()
            for (e in eps) {
                if (com.moviebox.tv.data.MissingEpisodeCatalog.isPresent(d.subjectId, s.season, e)) {
                    add(s.season to e)
                }
            }
        }
    }
    val idx = flat.indexOf(se to ep)
    return if (idx >= 0) flat.getOrNull(idx + 1)
    else flat.firstOrNull { (s, e) -> s > se || (s == se && e > ep) }
}

/** True when [d]'s list has S[se]E[ep]. MovieBox's "Futurama" lists only
 *  season 14 (3 episodes); S1E9 played from 7Movies was followed by S14E1
 *  (2026-10-29). A list without the episode playing can't say what's next. */
internal fun listsEpisode(d: Details, se: Int, ep: Int): Boolean {
    val s = d.seasons.firstOrNull { it.season == se } ?: return false
    return ep <= (s.realEpisodes?.maxOrNull() ?: s.episodes)
}

/** True when [state] holds the episode list of the title it is on: details
 *  for the same subject, or for the same show by name (a MovieBox copy of a
 *  title picked elsewhere). A previous title's list doesn't count. */
internal fun episodesKnown(state: UiState): Boolean {
    val d = state.details ?: return false
    val item = state.detailItem ?: return false
    // The empty stand-in a refused details call returns knows nothing; nor
    // does a list with no seasons while an episode is playing.
    if (d.title.isBlank() || (state.currentSe != null && d.seasons.isEmpty())) return false
    val se = state.play?.season?.takeIf { it > 0 } ?: state.currentSe
    val ep = state.play?.episode?.takeIf { it > 0 } ?: state.currentEp
    if (se != null && se > 0 && ep != null && ep > 0 && !listsEpisode(d, se, ep)) return false
    return d.subjectId == item.subjectId ||
        com.moviebox.tv.data.TitleClean.showKey(d.title) ==
        com.moviebox.tv.data.TitleClean.showKey(item.title)
}
