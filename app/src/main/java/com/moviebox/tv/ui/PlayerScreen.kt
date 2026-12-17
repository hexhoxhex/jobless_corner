package com.moviebox.tv.ui

import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.HourglassEmpty
import android.app.Activity
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.focusGroup
import androidx.compose.material.icons.rounded.SwapHoriz
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.height
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Forward10
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Replay10
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.focusable
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import com.moviebox.tv.R
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import com.moviebox.tv.data.CaptionTrack
import com.moviebox.tv.data.PlayInfo
import com.moviebox.tv.net.Constants
import com.moviebox.tv.remote.RemoteController
import com.moviebox.tv.ui.theme.Accent
import com.moviebox.tv.ui.theme.SurfaceElevated
import com.moviebox.tv.ui.theme.TextMuted

@Composable
fun PlayerScreen(state: UiState, vm: MainViewModel) {
    val play = state.play
    val recommendations by vm.recommendations.collectAsState()
    val context = LocalContext.current
    val view = LocalView.current
    val activity = context as? Activity
    val isLandscape =
        LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE
    var controlsVisible by remember { mutableStateOf(true) }
    // Bumped on every control interaction (key / focus move / click) so the
    // auto-hide timer restarts instead of yanking the overlay away while the
    // user is still navigating the buttons with the D-pad.
    var controlsTick by remember { mutableStateOf(0) }
    val bumpControls: () -> Unit = { controlsTick++ }
    // Live: the "Other feeds" panel (see LiveFeedsPanel) and the button that
    // opens it, which gets focus back when the panel closes.
    var feedsOpen by remember { mutableStateOf(false) }
    var returnToFeedsButton by remember { mutableStateOf(false) }
    val feedsButtonFocus = remember { FocusRequester() }
    var feedsButtonPlaced by remember { mutableStateOf(false) }
    var feedsButtonFocused by remember { mutableStateOf(false) }
    // See the surface's onPreviewKeyEvent.
    var swallowOkUp by remember { mutableStateOf(false) }
    val feedOptions = remember(state.currentLiveChannel?.id, state.liveSchedule, feedsOpen) {
        if (play?.isLive == true) vm.liveFeedOptions() else null
    }
    // (playerOverlayVisible mirroring moved below, after upNextCardVisible
    // is computed — it depends on the Up Next card being on screen.)
    // When the WebView fallback (LiveWebPlayer) is active, ExoPlayer's
    // periodic updatePlayback never fires, so RemoteController.title and
    // friends sit at whatever the last ExoPlayer call left them — the
    // phone SPA / Now Playing card show "" instead of the channel name.
    // Mirror the channel directly so the user can see what's on TV from
    // any remote pane while the WebView is doing the playing.
    LaunchedEffect(
        state.useLiveWebPlayer,
        state.currentLiveChannel?.id,
        state.play?.title,
    ) {
        if (state.useLiveWebPlayer && state.currentLiveChannel != null) {
            com.moviebox.tv.remote.RemoteController.updatePlayback(
                title = state.currentLiveChannel.displayName,
                pos = 0L,
                dur = 0L,
                playing = true,
            )
        }
    }
    // Mirror current episode coordinates into RemoteController so the
    // phone SPA's /api/state can show or hide the "Next / Prev episode"
    // controls based on whether we're on a series or a movie.
    LaunchedEffect(state.currentSe, state.currentEp) {
        com.moviebox.tv.remote.RemoteController.updateEpisode(
            state.currentSe, state.currentEp,
        )
    }
    DisposableEffect(Unit) {
        onDispose {
            // PlayerScreen left composition entirely — Home / list screens
            // shouldn't be considered "overlay hidden" mode by the seek
            // gate. Default back to "visible" so DPAD always passes
            // through outside of playback.
            com.moviebox.tv.remote.RemoteController.playerOverlayVisible = true
        }
    }
    var buffering by remember { mutableStateOf(false) }
    // Default to `false` so the loader overlay can show during the
    // ExoPlayer-init/prepare window (before onIsPlayingChanged has fired
    // even once). Starting `true` masked the loader condition and left
    // the user staring at a black screen even when the pipeline was
    // clearly still coming up.
    var playing by remember { mutableStateOf(false) }
    var statusPill by remember { mutableStateOf<String?>(null) }
    // Track whether ExoPlayer has decoded and drawn at least one video frame.
    // Used by the fullscreen loader overlay: once we have a frame, hiding the
    // loader immediately even if the player briefly re-enters BUFFERING avoids
    // flicker; without a frame, we keep the loader visible so the user isn't
    // staring at a mute black surface for 60+ seconds during initial resolve
    // + buffer of a live HLS stream. Reset whenever the stream URL changes
    // — a channel switch is a fresh prepare with a fresh first-frame event.
    var hasRenderedFrame by remember { mutableStateOf(false) }
    LaunchedEffect(play?.mediaUrl) { hasRenderedFrame = false }
    // When a player last put a picture up (first frame drawn, or playing).
    // A picture kept from the previous channel (LiveFrame) stays on screen
    // until a newer one than it arrives.
    var newPictureAt by remember { mutableLongStateOf(0L) }
    val keptFrame by LiveFrame.kept
    var keptExpired by remember { mutableStateOf(false) }
    LaunchedEffect(keptFrame) {
        keptExpired = false
        val k = keptFrame ?: return@LaunchedEffect
        kotlinx.coroutines.delay(
            KEPT_FRAME_MAX_MS - (SystemClock.elapsedRealtime() - k.takenAt),
        )
        keptExpired = true
    }
    val showKeptFrame = keptFrame != null && !keptExpired &&
        play != null && play.isLive && !state.useLiveWebPlayer &&
        state.error == null && newPictureAt < keptFrame!!.takenAt
    // Let go of the picture once it has faded out.
    LaunchedEffect(showKeptFrame, keptFrame) {
        val k = keptFrame ?: return@LaunchedEffect
        if (!showKeptFrame) {
            kotlinx.coroutines.delay(KEPT_FRAME_FADE_MS + 300L)
            LiveFrame.clear(k)
        }
    }
    DisposableEffect(Unit) { onDispose { LiveFrame.clear() } }
    // Observe the live-TV status pipe. Any note from resolver / proxy /
    // ViewModel / auto-failover shows up under the channel title in the
    // fullscreen loader so the user knows what's happening during
    // "boring loadings". Cleared automatically when video actually
    // starts (first-frame render or isPlaying=true, see below).
    val liveStatusMsg by com.moviebox.tv.data.live.LiveStatus.message
        .collectAsState()
    // Keyed on `playing` as well as the first frame. Keying on
    // hasRenderedFrame alone meant this ran exactly ONCE per player: the
    // proxy posts "Buffering…" on every master fetch, including the
    // re-resolves that happen mid-playback, and by then hasRenderedFrame was
    // already true and never changed again — so nothing ever cleared the
    // note and the badge sat on screen over a stream playing happily with a
    // 21 s buffer. Re-running whenever playback resumes clears those.
    LaunchedEffect(hasRenderedFrame, playing) {
        if (hasRenderedFrame && playing) {
            com.moviebox.tv.data.live.LiveStatus.clear()
        }
    }
    // A note posted WHILE the picture plays normally (a background backup
    // lookup's "Fetching streams…", an info line) used to stay up for good:
    // the effect above only runs when playback starts or resumes. Hub
    // Premier 1 / TNT Sports 1 UK (2026-10-24) showed "Fetching streams…"
    // over a match playing with a 20 s buffer. Let it be read, then go.
    LaunchedEffect(liveStatusMsg, hasRenderedFrame, playing, buffering) {
        val msg = liveStatusMsg ?: return@LaunchedEffect
        if (hasRenderedFrame && playing && !buffering) {
            kotlinx.coroutines.delay(STATUS_WHILE_PLAYING_MS)
            if (com.moviebox.tv.data.live.LiveStatus.message.value == msg) {
                com.moviebox.tv.data.live.LiveStatus.clear()
            }
        }
    }
    // Don't clear on mediaUrl change — the resolver posts "Fetching
    // streams…" milliseconds after mediaUrl is set, and clearing here
    // races the post and hides the message. The resolver overwrites
    // the pipe on every fresh call so stale text from a previous
    // channel gets replaced as soon as the new resolve starts.
    var resizeMode by remember {
        mutableStateOf(AspectRatioFrameLayout.RESIZE_MODE_FIT)
    }
    // Live scrubber state: position read from the player every 500ms, plus a
    // user-drag override that suppresses the read while the thumb is being
    // moved so the bar doesn't fight the user.
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var scrubbing by remember { mutableStateOf(false) }
    var scrubTo by remember { mutableLongStateOf(0L) }
    var exoRef by remember { mutableStateOf<androidx.media3.common.Player?>(null) }
    // Subtitles: the app draws them (Subtitles.kt). The session remembers
    // the viewer's choice per show and keeps the TV menu and the phone
    // remote in step; it is re-bound to every new item, which re-applies
    // that choice instead of silently resetting to "Off".
    val subs by vm.subtitles.state.collectAsState()
    val skipTimesState by vm.skipTimes.collectAsState()
    val skipTimes = skipTimesState?.takeIf { it.mediaUrl == play?.mediaUrl }?.times
    // While the app shows a track, the stream's own subtitles (some HLS
    // sources carry them) stay off, so the two never appear together.
    LaunchedEffect(subs.selectedId, exoRef) {
        val exo = exoRef ?: return@LaunchedEffect
        if (subs.selectedId != null) {
            exo.trackSelectionParameters = exo.trackSelectionParameters.buildUpon()
                .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                .build()
        }
    }
    LaunchedEffect(play?.mediaUrl) {
        val p = play
        if (p != null && !p.isLive && p.mediaUrl.isNotBlank()) {
            vm.subtitles.bind(p, vm.showKeyFor(p))
        } else if (p?.isLive == true) {
            vm.subtitles.clear()
        }
    }

    /** The audio tracks of the stream playing, with the mediaUrl they
     *  belong to, so a late report from the previous stream is ignored. */
    var audioTracks by remember {
        mutableStateOf<Pair<String, List<AudioTracks.Option>>?>(null)
    }
    val audioOpts = audioTracks?.takeIf { it.first == play?.mediaUrl }?.second.orEmpty()
    /** The viewer picked an audio track of this stream: the language check
     *  leaves it alone from then on. */
    var audioPicked by remember(play?.mediaUrl) { mutableStateOf(false) }
    /** The language the title was made in, to tell a dub from the original:
     *  the source's word for it, else TMDB's. */
    var originalLang by remember(play?.mediaUrl) { mutableStateOf(play?.originalLanguage) }
    LaunchedEffect(play?.mediaUrl) {
        val p = play ?: return@LaunchedEffect
        if (!p.isLive && p.mediaUrl.isNotBlank() && originalLang == null) {
            originalLang = vm.originalLanguageOf(p)
        }
    }
    /** The language the title's name asks for ("[English]"), if any. */
    val taggedLang = remember(play?.mediaUrl) { play?.let(vm::languageAskedFor) }
    // The language check. The Truman Show came from a source as its
    // "Original" copy and played in Hindi, with no audio menu to change it
    // (2026-12-17). When every track that plays is neither in the title's
    // own language nor English: another track of this stream if one fits,
    // else the other sources are asked while this one plays on. Only when
    // the languages are known, and never over the viewer's own pick.
    //
    // A title whose name asks for a language ("Kung Fu Hustle [English]",
    // MovieBox's English version) wants that one only: 7Movies' copy of it
    // played in Hindi with Cantonese as the alternative, and Cantonese was
    // labelled "yue", read as unknown, so nothing was looked for (2026-12-17).
    // Unknown tracks no longer hold the search back: if one of them is the
    // wanted language, the source moved to has it too.
    LaunchedEffect(audioOpts, originalLang, taggedLang) {
        val p = play ?: return@LaunchedEffect
        if (p.isLive || audioPicked) return@LaunchedEffect
        val decision = AudioTracks.decide(
            tracks = audioOpts.map { AudioTracks.Heard(it.lang, it.name, it.selected) },
            dubs = p.dubs.map { it.name }, selectedDub = p.selectedDub,
            original = originalLang, tagged = taggedLang,
        )
        val exo = exoRef ?: return@LaunchedEffect
        val playingName = audioOpts.firstOrNull { it.selected }?.name
        when (decision) {
            is AudioTracks.Decision.PickTrack -> {
                val fits = audioOpts[decision.index]
                android.util.Log.i(
                    "VodDiag", "audio: $playingName was playing; ${fits.name} is in this stream too",
                )
                AudioTracks.select(exo, fits)
            }
            is AudioTracks.Decision.PickDub -> {
                if (!vm.dubForLanguage(decision.name, exo.currentPosition)) {
                    vm.findAudioLanguage(
                        want = AudioTracks.codeFromName(decision.name) ?: "en",
                        heard = playingName, positionMs = exo.currentPosition, auto = true,
                    )
                }
            }
            is AudioTracks.Decision.LookElsewhere -> vm.findAudioLanguage(
                want = decision.want, heard = AudioTracks.nameOf(decision.heard),
                positionMs = exo.currentPosition, auto = true,
            )
            is AudioTracks.Decision.TryForBetter -> vm.seekBetterLanguage(decision.want)
            else -> {}
        }
    }
    /** The audio menu, as (label, value): this stream's tracks, then any
     *  searches of the other sources. Empty when there is nothing to choose
     *  (one track, already in the right language). */
    val audioMenu: List<Pair<String, String>> = run {
        val searches = AudioTracks.searches(audioOpts, originalLang, taggedLang)
        // A source with several dubs has its own menu (play.dubs).
        if (play == null || play.isLive || play.dubs.size > 1) emptyList()
        else if (audioOpts.size <= 1 && searches.isEmpty()) emptyList()
        else audioOpts.map { it.name to AudioTracks.TRACK + it.key } + searches
    }
    val audioNow = audioOpts.firstOrNull { it.selected }?.name
    /** A pick from the TV's audio menu or the phone's. */
    val pickAudio: (String) -> Unit = { value ->
        when {
            value.startsWith(AudioTracks.TRACK) -> {
                val o = audioOpts.firstOrNull { AudioTracks.TRACK + it.key == value }
                val exo = exoRef
                if (o != null && exo != null) {
                    audioPicked = true
                    AudioTracks.select(exo, o)
                }
            }
            value.startsWith(AudioTracks.FIND) -> vm.findAudioLanguage(
                want = value.removePrefix(AudioTracks.FIND),
                heard = audioOpts.firstOrNull { it.selected }?.lang?.let(AudioTracks::nameOf),
                positionMs = exoRef?.currentPosition ?: 0L,
                auto = false,
            )
        }
    }
    // The phone's Audio picker sends a label: hand it to the same code.
    val pickAudioState = rememberUpdatedState(pickAudio)
    val audioMenuState = rememberUpdatedState(audioMenu)
    DisposableEffect(Unit) {
        RemoteController.audioPicker = { label ->
            // A label from the menu, or a raw search ("find:en").
            val value = label.takeIf { it.startsWith(AudioTracks.FIND) && it.length > 5 }
                ?: audioMenuState.value.firstOrNull { it.first == label }?.second
            if (value != null) pickAudioState.value(value)
            value != null
        }
        onDispose { RemoteController.audioPicker = null }
    }
    // True once the player fires STATE_ENDED for THIS movie/episode — the
    // definitive "content actually finished" signal. The movie / end-of-
    // series auto-advance keys off this instead of a duration estimate,
    // because aoneroom under-reports durations and the old
    // "durationMs - 3min" heuristic skipped movies 5-10 min early. Resets
    // per content.
    var contentEnded by remember(play?.mediaUrl) { mutableStateOf(false) }
    // Up Next card visibility, computed HERE (before the key handler) so
    // the D-pad gate can tell whether the card is on screen. When it is,
    // the TV remote's D-pad must move focus to the card's Next/Cancel
    // buttons instead of seeking the movie — otherwise the buttons are
    // unreachable (the user's "remote only fast-forwards/rewinds, can't
    // pick Next or Cancel" complaint). Reused by the rendering below.
    // The episode list of THIS show. Without it "no next episode" means
    // only "don't know": treating that as the end of the series offered
    // another show as Watch next in the middle of Family Guy (2026-10-29).
    val listKnown = episodesKnown(state)
    val upNext = if (listKnown) nextEpisodeFor(state) else null
    val nearEnd = play != null && !play.isLive && durationMs > 0 &&
        positionMs >= (durationMs - SKIP_BUTTON_WINDOW_MS)
    // The closing song / "thank you for watching" part of an episode:
    // where The Intro DB says the credits start when it knows the episode,
    // else where the dialogue ends (read from the subtitles) or, without
    // subtitles, where the viewer pressed Next on earlier episodes of the
    // show. Viewers asked not to sit through it: the next episode counts
    // down from here.
    val creditsStart = skipTimes?.creditsStartMs ?: subs.creditsStartMs
    val inCredits = play != null && !play.isLive && creditsStart != null &&
        durationMs > 0 && positionMs >= creditsStart && !contentEnded
    // "Keep watching" applies to THIS episode only. It used to switch
    // autoplay off for the rest of the session, so one Cancel and no
    // episode ever followed on by itself again.
    var creditsDismissed by remember(play?.mediaUrl) { mutableStateOf(false) }
    var endDismissed by remember(play?.mediaUrl) { mutableStateOf(false) }
    // Set once this episode hands over to the next one: the card goes and
    // can't fire again. It used to stay up while the next episode loaded,
    // re-aimed at the episode after that, and fired a second time.
    var advanced by remember(play?.mediaUrl) { mutableStateOf(false) }
    // Once the length is known: far off the episode's runtime means the
    // source sent the wrong video (see MainViewModel.checkEpisodeLength).
    LaunchedEffect(play?.mediaUrl, durationMs > 0) {
        val p = play
        if (p != null && durationMs > 0) vm.checkEpisodeLength(p, durationMs)
    }
    val creditsCountdown = inCredits && !creditsDismissed
    val endish = !advanced && ((nearEnd && !creditsDismissed) || creditsCountdown ||
        (contentEnded && !endDismissed))
    val nextPick = recommendations.firstOrNull {
        it.subjectId != state.detailItem?.subjectId
    }
    val showUpNext = endish && state.currentSe != null && upNext != null
    val endOfContent = endish && state.currentSe == null && play?.isLive == false
    val endOfSeries = endish && state.currentSe != null && upNext == null && listKnown
    val episodesUnknown = endish && state.currentSe != null && !listKnown
    val upNextCardVisible = showUpNext ||
        ((endOfContent || endOfSeries) && nextPick != null)
    // Mirror overlay visibility to the singleton MainActivity's
    // dispatchKeyEvent seek-vs-navigate gate. Without this, DPAD_LEFT/RIGHT
    // seeks 10s even while the user is trying to reach the overlay's or
    // the Up Next card's buttons — the "remote only fast-forwards, can't
    // pick Next/Cancel" complaint.
    LaunchedEffect(controlsVisible, upNextCardVisible, feedsOpen) {
        com.moviebox.tv.remote.RemoteController.playerOverlayVisible =
            controlsVisible || upNextCardVisible || feedsOpen
    }
    // Live stream health — VideoPlayer reports stall recovery actions so
    // PlayerScreen can surface a small "Stabilising…" indicator instead of
    // staying silent while the buffer rebuilds.
    var stabilising by remember { mutableStateOf<String?>(null) }

    // Auto-hide controls after idle. controlsTick is bumped by every D-pad
    // interaction (key, focus move, click), so navigating the buttons keeps
    // restarting this timer instead of having the overlay vanish under you.
    LaunchedEffect(controlsVisible, playing, controlsTick) {
        if (controlsVisible && playing && !buffering) {
            kotlinx.coroutines.delay(4000)
            controlsVisible = false
        }
    }
    // Tick position/duration every 500ms. For VOD this must run even with
    // controls hidden, because the Up Next auto-advance detector reads
    // positionMs/durationMs to decide when an episode is near its end —
    // gating it on controls-visible (the old behaviour) meant the values
    // could be stale, which let the countdown linger into (and even skip
    // past) the freshly-started next episode. For LIVE we only need it for
    // the visible scrubber, so keep the controls-visible gate there.
    LaunchedEffect(controlsVisible, play) {
        val isLiveContent = play?.isLive == true
        if (!controlsVisible && isLiveContent) return@LaunchedEffect
        while (true) {
            exoRef?.let {
                // For a moment after a new video is picked the player still
                // holds the last one, and its numbers aren't this video's:
                // Haunted Hotel's 25 minutes, read as Banshee S1E1's, had a
                // working VixSrc stream thrown away as "the wrong video"
                // (2026-11-14). Only the player's own item counts.
                val current = isLiveContent ||
                    it.currentMediaItem?.localConfiguration?.uri?.toString() == play?.mediaUrl
                if (!scrubbing) positionMs = if (current) it.currentPosition else 0L
                durationMs = if (current) it.duration.coerceAtLeast(0) else 0L
            }
            if (!isLiveContent && durationMs > 0) {
                vm.subtitles.onDuration(durationMs)
                play?.let { vm.lookUpSkipTimes(it, durationMs) }
            }
            kotlinx.coroutines.delay(500)
        }
    }
    // Reset the locally-tracked position/duration the instant the playing
    // episode changes, so the Up Next card's nearEnd check cannot linger
    // on the previous episode's end-of-file values. Without this, after an
    // auto-advance the card kept counting into the new episode and could
    // fire again before the new episode's real position arrived — skipping
    // an episode. Keyed on the episode identity AND the media URL so both
    // the immediate intent (playEpisode bumps currentEp) and the actual
    // media swap reset it.
    LaunchedEffect(state.currentSe, state.currentEp, play?.mediaUrl) {
        positionMs = 0L
        durationMs = 0L
    }

    // Auto-dismiss the status pill ~1.5s after it appears.
    LaunchedEffect(statusPill) {
        if (statusPill != null) {
            kotlinx.coroutines.delay(1500)
            statusPill = null
        }
    }
    // Show pill briefly whenever play/buffer state changes, so a tap feels
    // confirmed even when the user didn't toggle anything.
    LaunchedEffect(playing, buffering) {
        statusPill = when {
            buffering -> "Loading"
            playing -> "Playing"
            else -> "Paused"
        }
    }

    // Surface the current quality + dub options to the mobile remote so the
    // SPA's Now Playing pane can show pickers.
    LaunchedEffect(play, audioMenu, audioNow) {
        if (play != null) {
            // The source's dubs when it offers several; otherwise the
            // stream's own audio tracks and the searches, as on the TV.
            val byDub = play.dubs.size > 1 || audioMenu.isEmpty()
            RemoteController.updatePlayTracks(
                selectedQ = play.selected,
                qs = play.qualities.map { it.label },
                selectedD = if (byDub) play.selectedDub else audioNow.orEmpty(),
                ds = if (byDub) play.dubs.map { it.name } else audioMenu.map { it.first },
            )
        }
    }

    // Immersive: hide the system bars while the player is on screen, and
    // restore orientation + bars when leaving. Also keep the TV/phone screen
    // awake — Android TVs sleep on inactivity timers and ignore Media3
    // playback by itself.
    DisposableEffect(Unit) {
        val window = activity?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        controller?.hide(WindowInsetsCompat.Type.systemBars())
        controller?.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        window?.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose {
            controller?.show(WindowInsetsCompat.Type.systemBars())
            window?.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            activity?.requestedOrientation =
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    // Physical-remote input. Because we run with PlayerView.useController=false
    // and own all chrome in Compose, there is NO other listener for hardware
    // remote presses — without this block the TV remote does nothing on the
    // player screen (which is why Netflix/Crackle work and we don't). We grab
    // focus on mount and intercept the standard set of D-pad + media keys.
    val playerFocus = remember { FocusRequester() }
    // Focus targets for the control buttons. The whole point: when the overlay
    // is up the D-pad should MOVE FOCUS between these (Netflix-style), not seek.
    val playPauseFocus = remember { FocusRequester() }
    val scrubFocus = remember { FocusRequester() }
    var scrubFocused by remember { mutableStateOf(false) }
    // Summoned by a directional press → land on the seek bar (LEFT/RIGHT keeps
    // scrubbing); summoned by OK / vertical → land on Play/Pause.
    var focusSeekBarOnShow by remember { mutableStateOf(false) }
    LaunchedEffect(play?.mediaUrl) {
        if (play?.mediaUrl?.isNotBlank() == true) {
            runCatching { playerFocus.requestFocus() }
        }
    }
    // Hand D-pad focus to the buttons when the overlay shows, and back to the
    // player surface when it hides. This is what makes the remote able to
    // "move around the buttons" instead of only seeking.
    LaunchedEffect(controlsVisible, feedsOpen) {
        if (feedsOpen) {
            // The panel places its own focus; the surface must not take it.
        } else if (controlsVisible && play != null && !state.useLiveWebPlayer) {
            // Live with other feeds: the controls open on "Other feeds". It is
            // what a viewer reaches for on a match, and UP from the centre
            // button found the full-screen surface instead of the top bar.
            val wantFeeds = returnToFeedsButton ||
                (play?.isLive == true && feedOptions != null)
            val seekFirst = focusSeekBarOnShow && play?.isLive != true
            returnToFeedsButton = false
            focusSeekBarOnShow = false
            // The overlay is an AnimatedVisibility — its focus target isn't
            // placed on the first frame, so requestFocus() throws until it is.
            // Retry briefly until it lands; without this, focus stays on the
            // player surface and OK toggles controls instead of pressing a button.
            // The feeds button is waited for (it is placed a frame or two
            // later); the centre button only if it never comes.
            // Coming back from the panel, its focused card goes away after
            // the button has taken focus, and Compose then hands focus to the
            // surface: so for the button, keep at it until it has HELD focus
            // for a few checks, not just until one request went through.
            var tries = 0
            var held = 0
            while (tries < 24) {
                kotlinx.coroutines.delay(25)
                if (wantFeeds && feedsButtonPlaced) {
                    if (feedsButtonFocused) {
                        if (++held >= 4) break
                    } else {
                        held = 0
                        runCatching { feedsButtonFocus.requestFocus() }
                    }
                } else if (!wantFeeds || tries >= 14) {
                    val target = if (seekFirst) scrubFocus else playPauseFocus
                    if (runCatching { target.requestFocus() }.isSuccess) break
                }
                tries++
            }
        } else if (!controlsVisible) {
            runCatching { playerFocus.requestFocus() }
        }
    }
    val seekStep = 10_000L  // mirrors the SPA's ±10s buttons for muscle-memory consistency

    // ---- Smooth D-pad scrubbing (2026-10-09) ----
    // LEFT / RIGHT (and the remote's rewind / fast-forward keys) move a
    // preview position along the bar while the video keeps playing; the
    // player seeks ONCE, [SCRUB_COMMIT_MS] after the last press, or on OK.
    // It used to seek on every press — each one a rebuffer — and a held key
    // fired a seek per auto-repeat from a position refreshed only every
    // 500 ms, so it lurched instead of gliding ("not a 15 sec skip").
    // A tap moves 10 s; holding speeds up from ~30 s of video per second to
    // ~90 s and then ~4 min, measured in time held, not key repeats (remotes
    // repeat at different rates).
    val scrubScope = androidx.compose.runtime.rememberCoroutineScope()
    var scrubFrom by remember { mutableLongStateOf(0L) }
    var scrubHoldStart by remember { mutableLongStateOf(0L) }
    var scrubLastKey by remember { mutableLongStateOf(0L) }
    var scrubCommitJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val commitScrub: () -> Unit = {
        scrubCommitJob?.cancel()
        if (scrubbing) {
            android.util.Log.d("Scrub", "commit seekTo=$scrubTo")
            exoRef?.seekTo(scrubTo)
            positionMs = scrubTo
            scrubbing = false
        }
    }
    val scrubKey: (Boolean, Int) -> Unit = { forward, repeat ->
        val exo = exoRef
        val dur = exo?.duration?.takeIf { it > 0 }
        if (exo != null && dur != null) {
            val now = SystemClock.uptimeMillis()
            if (!scrubbing) {
                scrubbing = true
                scrubTo = exo.currentPosition
                scrubFrom = scrubTo
                scrubLastKey = now
            }
            if (repeat == 0) scrubHoldStart = now
            val step = if (repeat == 0) SCRUB_TAP_MS else {
                val held = now - scrubHoldStart
                val perSecond = when {
                    held < 1_500 -> 30_000L
                    held < 3_500 -> 90_000L
                    else -> 240_000L
                }
                val dt = (now - scrubLastKey).coerceIn(16L, 250L)
                (perSecond * dt / 1000).coerceIn(1_000L, maxOf(10_000L, dur / 12))
            }
            scrubLastKey = now
            scrubTo = (scrubTo + if (forward) step else -step)
                .coerceIn(0L, (dur - 2_000L).coerceAtLeast(0L))
            android.util.Log.d("Scrub", "key fwd=$forward repeat=$repeat step=$step to=$scrubTo")
            controlsVisible = true
            bumpControls()
            scrubCommitJob?.cancel()
            scrubCommitJob = scrubScope.launch {
                kotlinx.coroutines.delay(SCRUB_COMMIT_MS)
                commitScrub()
            }
        }
    }
    // MainActivity sees the arrow keys first (so overlay buttons can't
    // swallow a seek); it hands them here while the controls are hidden or
    // a scrub is under way.
    val scrubKeyNow by rememberUpdatedState(scrubKey)
    val isLiveForScrub by rememberUpdatedState(play?.isLive == true)
    DisposableEffect(Unit) {
        com.moviebox.tv.remote.RemoteController.scrubHandler = { forward, repeat ->
            if (isLiveForScrub) false else {
                if (!controlsVisible) focusSeekBarOnShow = true
                scrubKeyNow(forward, repeat)
                true
            }
        }
        com.moviebox.tv.remote.RemoteController.scrubActive = { scrubbing }
        onDispose {
            com.moviebox.tv.remote.RemoteController.scrubHandler = null
            com.moviebox.tv.remote.RemoteController.scrubActive = null
        }
    }

    // The intro or recap being played right now, if The Intro DB marked one.
    // The pill stops a second before its end so a skip always moves forward.
    val activeSkip = if (play != null && !play.isLive) {
        skipTimes?.segments?.firstOrNull {
            positionMs >= it.startMs && positionMs < it.endMs - SKIP_SEGMENT_TAIL_MS
        }
    } else null
    val skipLabel = if (activeSkip?.kind == "recap") "Skip recap" else "Skip intro"
    val skipSegment: () -> Unit = {
        activeSkip?.let { seg ->
            scrubCommitJob?.cancel()
            scrubbing = false
            exoRef?.seekTo(seg.endMs)
            positionMs = seg.endMs
        }
    }
    val skipSegmentState = rememberUpdatedState(skipSegment)
    LaunchedEffect(activeSkip != null, skipLabel) {
        com.moviebox.tv.remote.RemoteController.skipLabel =
            if (activeSkip != null) skipLabel else null
    }
    DisposableEffect(Unit) {
        com.moviebox.tv.remote.RemoteController.skipAction = { skipSegmentState.value() }
        onDispose {
            com.moviebox.tv.remote.RemoteController.skipAction = null
            com.moviebox.tv.remote.RemoteController.skipLabel = null
        }
    }

    Box(
        Modifier.fillMaxSize().background(Color.Black)
            .focusRequester(playerFocus)
            .focusable()
            // The OK that brought the controls up is released on whatever
            // button focus moved to ~50 ms later, and a release is a click:
            // one press showed the controls AND opened Other feeds (on the
            // centre button it would toggle pause). Swallow that release.
            .onPreviewKeyEvent { evt ->
                val ok = evt.key == Key.DirectionCenter || evt.key == Key.Enter ||
                    evt.key == Key.NumPadEnter
                if (ok && evt.type == KeyEventType.KeyUp && swallowOkUp) {
                    swallowOkUp = false
                    true
                } else {
                    if (ok && evt.type == KeyEventType.KeyDown && controlsVisible) swallowOkUp = false
                    false
                }
            }
            .onKeyEvent { evt ->
                // Compose fires both Down and Up; only act on Down so a single
                // press doesn't double-fire.
                if (evt.type != KeyEventType.KeyDown) return@onKeyEvent false
                val exo = exoRef ?: return@onKeyEvent false
                // When the Up Next card is on screen, let the D-pad arrows
                // and OK fall through to Compose focus navigation so they
                // reach the card's Next / Cancel buttons instead of seeking.
                // Dedicated media transport keys still seek unconditionally.
                if (upNextCardVisible && (
                        evt.key == Key.DirectionLeft ||
                        evt.key == Key.DirectionRight ||
                        evt.key == Key.DirectionUp ||
                        evt.key == Key.DirectionDown ||
                        evt.key == Key.DirectionCenter ||
                        evt.key == Key.Enter || evt.key == Key.NumPadEnter)
                ) {
                    return@onKeyEvent false
                }
                val isLiveNow = play?.isLive == true
                // Dedicated transport keys always act, overlay state aside.
                when (evt.key) {
                    Key.MediaPlayPause -> {
                        exo.playWhenReady = !exo.isPlaying
                        controlsVisible = true; bumpControls(); return@onKeyEvent true
                    }
                    Key.MediaPlay -> { exo.playWhenReady = true; return@onKeyEvent true }
                    Key.MediaPause -> { exo.playWhenReady = false; return@onKeyEvent true }
                    Key.MediaRewind, Key.MediaSkipBackward -> {
                        if (!isLiveNow) scrubKey(false, evt.nativeKeyEvent.repeatCount)
                        controlsVisible = true; bumpControls(); return@onKeyEvent true
                    }
                    Key.MediaFastForward, Key.MediaSkipForward -> {
                        if (!isLiveNow) scrubKey(true, evt.nativeKeyEvent.repeatCount)
                        controlsVisible = true; bumpControls(); return@onKeyEvent true
                    }
                    else -> {}
                }
                // The feeds panel owns the D-pad while it is open.
                if (feedsOpen) return@onKeyEvent false
                // Overlay already up → the focused button owns the D-pad; let
                // Compose move focus between buttons instead of seeking. (Focus
                // is normally on a button here, so this branch is the safety net
                // for the frame before focus lands.)
                if (controlsVisible) return@onKeyEvent false
                // Overlay hidden → summon it. A directional press also seeks and
                // drops focus on the seek bar (keep scrubbing with LEFT/RIGHT);
                // OK / vertical lands on Play/Pause so the user can fan out to
                // the other buttons. Mirrors the Netflix player.
                bumpControls()
                when (evt.key) {
                    Key.DirectionLeft -> {
                        if (!isLiveNow) {
                            focusSeekBarOnShow = true
                            scrubKey(false, evt.nativeKeyEvent.repeatCount)
                        }
                        controlsVisible = true; true
                    }
                    Key.DirectionRight -> {
                        if (!isLiveNow) {
                            focusSeekBarOnShow = true
                            scrubKey(true, evt.nativeKeyEvent.repeatCount)
                        }
                        controlsVisible = true; true
                    }
                    Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                        // During an intro or recap OK skips it, as the pill on
                        // screen says, instead of bringing up the controls.
                        if (activeSkip != null && !isLiveNow) {
                            skipSegment()
                        } else {
                            focusSeekBarOnShow = false
                            controlsVisible = true
                            // This press only summons the controls; its release
                            // must not press the button focus lands on.
                            swallowOkUp = true
                        }
                        true
                    }
                    Key.DirectionUp, Key.DirectionDown -> {
                        focusSeekBarOnShow = false
                        controlsVisible = true; true
                    }
                    else -> false
                }
            }
            // Touch (phones): tap the surface to toggle controls. Deliberately
            // a raw pointer handler, NOT .clickable — clickable would add a
            // second key/focus target on the full-screen surface that competes
            // with the D-pad handling above, so OK ended up toggling controls
            // instead of activating the focused button.
            .pointerInput(Unit) {
                detectTapGestures { controlsVisible = !controlsVisible }
            },
    ) {
        // ---- WebView fallback for live streams whose direct HLS 403's ----
        if (play != null && play.isLive && state.useLiveWebPlayer &&
            state.currentLiveChannel != null
        ) {
            LiveWebPlayer(
                channel = state.currentLiveChannel,
                onAllPathsFailed = { msg ->
                    // Both layers of the cascade are now exhausted —
                    // record a bounce so subsequent taps short-circuit
                    // straight to the WebView path and the grid card
                    // can flag this channel as unstable.
                    vm.recordChannelBounce(state.currentLiveChannel.id)
                    vm.surfaceError(msg)
                    vm.back()
                },
                onBack = { vm.back() },
                modifier = Modifier.fillMaxSize(),
                onPlaying = { backend ->
                    vm.onWebPlayerPlaying(state.currentLiveChannel.id, backend)
                },
            )
        } else if (play != null && play.mediaUrl.isNotBlank()) {
            VideoPlayer(
                mediaUrl = play.mediaUrl,
                forceHls = play.hls,
                headers = play.headers,
                prefetchAhead = play.provider == com.moviebox.tv.data.Repository.Provider.SEVENMOVIES.label,
                // Subtitles are drawn by the app (SubtitleText below), so
                // the player is not handed the files: its language-based
                // choice could not tell two English tracks apart, had no
                // timing offset, and kept a choice the menu had reset.
                captions = emptyList(),
                contentKey = vm.contentKey,
                onEnded = {
                    // Live streams don't "end" in the normal sense. For VOD
                    // (movies AND episodes), this STATE_ENDED is the ONLY
                    // definitive "content finished" signal. Both the episode
                    // Up Next card and the movie/end-of-series card auto-
                    // advance off this flag — never a duration estimate — so
                    // nothing skips before the content has genuinely ended.
                    if (!play.isLive) contentEnded = true
                },
                onControlsVisible = { /* native controller is off; we own visibility */ },
                onBuffering = { buffering = it },
                onPlayingChanged = {
                    playing = it
                    if (it) newPictureAt = SystemClock.elapsedRealtime()
                },
                onFirstFrame = {
                    hasRenderedFrame = true
                    newPictureAt = SystemClock.elapsedRealtime()
                },
                onTracks = { audioTracks = play.mediaUrl to AudioTracks.optionsOf(it) },
                onExoReady = { exoRef = it },
                onStabilising = { stabilising = it },
                tryDowngrade = vm::downgradeQuality,
                onVodFailover = vm::failoverProvider,
                onReloadStream = vm::reloadStreamAt,
                resumeMs = if (play.isLive) 0L else state.resumeMs,
                onProgress = { pos, dur ->
                    // Pass WHICH media produced this tick. `play` here is the
                    // PlayInfo this player instance was built for, captured in
                    // the lambda — so a late tick from the outgoing player
                    // still identifies itself as the OLD episode instead of
                    // being attributed to whatever is playing now.
                    if (!play.isLive) {
                        vm.saveProgress(pos, dur, play.season, play.episode)
                    }
                },
                defaultSubtitleLang =
                    LocalConfiguration.current.locales[0].language,
                resizeMode = resizeMode,
                isLive = play.isLive,
                onFatalLiveError = { vm.forceFallbackToWebPlayer() },
                onLiveSourceDown = { vm.noteLiveSourceDown() },
                liveRetryDelayMs = { vm.liveRetryDelayMs() },
                onLiveError = { msg ->
                    // Long-haul resilience cascade. Returns true if the
                    // caller should also call exo.prepare() to attempt
                    // in-place recovery. Returns false if we've routed to
                    // a different recovery (WebView fallback) or are
                    // bailing entirely, in which case prepare() would
                    // just thrash a doomed ExoPlayer instance.
                    when {
                        state.currentLiveChannel == null || state.useLiveWebPlayer -> {
                            vm.surfaceError(msg)
                            vm.back()
                            false
                        }
                        vm.shouldFallbackToWebPlayer() -> {
                            // Stop battering the same channel with the
                            // same recovery cycle — the loop-detection
                            // window has elapsed, switch transports.
                            vm.fallbackToWebPlayer()
                            false
                        }
                        else -> {
                            // Most common case: token expired OR a
                            // recoverable upstream blip. refreshLiveStream
                            // invalidates the proxy cache + bumps the
                            // failure counter; PlayerScreen's caller then
                            // re-prepares ExoPlayer on the fresh state.
                            vm.refreshLiveStream()
                            true
                        }
                    }
                },
                preferSoftwareDecoder = state.currentLiveChannel?.id?.let {
                    vm.preferSoftwareDecoderFor(it)
                } ?: false,
                noTunneling = com.moviebox.tv.data.LiveTuning.forceNoTunneling ||
                    (state.currentLiveChannel?.id?.let {
                        vm.disableTunnelingFor(it)
                    } ?: false),
                onAudioTrackInitFailed = {
                    val chId = state.currentLiveChannel?.id
                    if (chId != null && !vm.disableTunnelingFor(chId)) {
                        vm.markChannelNeedsNoTunneling(chId)
                        true // rebuild scheduled — skip the WebView fallback
                    } else false
                },
                onBandwidthBound = { urgent ->
                    vm.autoSwitchFeed("bandwidth-bound", urgent = urgent)
                },
                onFeedBroken = { why ->
                    state.currentLiveChannel?.id?.let {
                        com.moviebox.tv.data.live.FeedRanker.markBroken(it, why)
                    }
                },
                onLiveStuck = { why -> vm.restartStuckLive(why) },
                netBackTick = state.netBackTick,
                onCodecFlapping = {
                    state.currentLiveChannel?.id?.let {
                        vm.markChannelAsCodecFlapping(it)
                    }
                },
                title = play.let {
                    if (it.isLive) it.title
                    else if (state.currentSe != null)
                        "S${it.season}E${it.episode} · ${it.episodeTitle.ifBlank { it.title }}"
                    else it.title
                },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            Box(Modifier.fillMaxSize(), Alignment.Center) {
                if (state.error != null) Text(state.error, color = TextMuted)
                else LoadingPulse()
            }
        }

        // The previous channel's last picture while the next one starts
        // (LiveFrame). Fades out over the new channel's first frames.
        AnimatedVisibility(
            visible = showKeptFrame,
            enter = androidx.compose.animation.EnterTransition.None,
            exit = androidx.compose.animation.fadeOut(tween(KEPT_FRAME_FADE_MS.toInt())),
        ) {
            keptFrame?.let { KeptFrameOverlay(it, play?.title.orEmpty()) }
        }

        // Starting / re-buffering full-screen overlay.
        // Live TV over HLS can take 5-90 s to get the first frame decoded
        // (resolver race + LiveStreamProxy master fetch + inner playlist +
        // segment download + codec init), and the video surface is BLACK
        // until decode finishes. Without an overlay the user sees a mute
        // black screen and thinks the app froze. Show a Lottie + channel
        // name whenever we're loading OR buffering with nothing on screen
        // yet — regardless of whether the controls are up. The overlay
        // dims slightly (0x99 alpha) so the loader reads even if the CDN
        // did somehow emit a frame while we're still 'loading'.
        // Show loader while the pipeline is still assembling the stream.
        // Hide as soon as ANY of these is true:
        //   - onRenderedFirstFrame fired (canonical: "there is a pixel on screen")
        //   - isPlaying became true (STATE_READY + playing) — safety net for
        //     hardware decoders (e.g. Realtek RTK in tunneling mode) that
        //     don't fire onRenderedFirstFrame reliably. If ExoPlayer says
        //     it's playing, something IS being pushed to the display plane
        //     even if we didn't get the surface callback.
        //   - buffering==false AND playLoading==false — we're not in any
        //     "loading" state per ExoPlayer's own semantics.
        // NOT while the WebView player is in charge. Every input below is
        // ExoPlayer state, and ExoPlayer renders nothing once the WebView
        // takes over — so this stayed true forever and drew a 60%-black
        // "Starting…" layer permanently over a web player that could be
        // playing underneath it. The web player has its own status UI.
        val showFullscreenLoader = play != null && play.mediaUrl.isNotBlank() &&
            !state.useLiveWebPlayer && !showKeptFrame &&
            !hasRenderedFrame && !playing &&
            (state.playLoading || buffering)
        if (showFullscreenLoader) {
            Box(
                Modifier.fillMaxSize().background(Color(0x99000000)),
                Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    LoadingPulse()
                    // Channel/title so user knows exactly what's opening.
                    // Kept concise — long titles wrap and eat the loader.
                    Text(
                        play.title.take(60),
                        color = Color.White,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                    // Sub-status: prefer the live-TV pipeline note
                    // (Fetching streams… / Reconnecting… / All streams
                    // offline) — falls back to the resilience-tracker
                    // stabilising message for VOD paths that don't
                    // publish to LiveStatus. Both are short one-liners.
                    val sub = liveStatusMsg ?: stabilising
                    sub?.let { msg ->
                        Text(msg, color = Color(0xFFE8B341), fontSize = 12.sp)
                    }
                }
            }
        }

        // Status pill: shows what's happening across BOTH the initial-load
        // window and mid-play re-buffers/failovers. Sources merged in priority:
        //   1. resilience-tracker stabilising message (VOD downgrade,
        //      BEHIND_LIVE_WINDOW recovery — the pre-existing signal)
        //   2. LiveStatus pipeline (resolver → proxy → VM notes:
        //      "Fetching streams…", "Reconnecting…", "Switching to X",
        //      "All streams offline") — this now stays visible after the
        //      first-frame loader has dismissed, so users see WHY
        //      playback stopped mid-stream instead of just a black
        //      screen with a spinner.
        // Auto-hides once neither source has anything to say AND the
        // player has been playing cleanly again for a moment (buffering
        // false + first-frame rendered) — that's when [LiveStatus.clear]
        // was called on the last successful segment fetch.
        val liveMsgTop by com.moviebox.tv.data.live.LiveStatus.message
            .collectAsState()
        val pillMsg = stabilising ?: liveMsgTop
        AnimatedVisibility(
            visible = pillMsg != null,
            modifier = Modifier.align(Alignment.TopCenter)
                .statusBarsPadding().padding(top = 18.dp),
        ) {
            Box(
                Modifier.clip(RoundedCornerShape(20.dp))
                    .background(Color(0xCCE8B341))  // warm amber so it reads
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Text(
                    pillMsg ?: "",
                    color = Color.Black, fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        // Transient status pill: confirms what's happening when the user taps.
        AnimatedVisibility(
            visible = statusPill != null,
            modifier = Modifier.align(Alignment.TopCenter)
                .statusBarsPadding().padding(top = 64.dp),
        ) {
            val label = statusPill ?: ""
            Box(
                Modifier.clip(RoundedCornerShape(20.dp))
                    .background(Color(0xCC000000))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        when (label) {
                            "Playing" -> androidx.compose.material.icons.Icons.Rounded.PlayArrow
                            "Paused" -> androidx.compose.material.icons.Icons.Rounded.Pause
                            else -> androidx.compose.material.icons.Icons.Rounded.HourglassEmpty
                        },
                        null, tint = Color.White, modifier = Modifier.size(18.dp),
                    )
                    Text(
                        if (label == "Playing" || label == "Paused") label else "Loading",
                        color = Color.White, fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 6.dp),
                    )
                }
            }
        }

        // Top overlay: back + title + audio/quality + fullscreen. Fades with
        // the native controller so the video can use the whole screen.
        AnimatedVisibility(
            visible = controlsVisible && play != null && !state.useLiveWebPlayer,
            modifier = Modifier.align(Alignment.TopCenter),
        ) {
            Box(
                Modifier.fillMaxWidth().background(
                    Brush.verticalGradient(
                        0f to Color(0xCC000000), 1f to Color.Transparent,
                    )
                ),
            ) {
                Row(
                    Modifier.fillMaxWidth().statusBarsPadding().padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircleBtn(
                        Icons.AutoMirrored.Filled.ArrowBack,
                        onInteract = bumpControls,
                    ) { vm.back() }
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            if (play?.isLive == true) {
                                Box(
                                    Modifier.padding(end = 8.dp)
                                        .clip(RoundedCornerShape(4.dp))
                                        .background(Color(0xCCE5484D))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                ) {
                                    Text("LIVE", color = Color.White,
                                        fontSize = 10.sp, fontWeight = FontWeight.Bold)
                                }
                            }
                            Text(
                                play?.let {
                                    if (it.isLive) it.title
                                    else if (state.currentSe != null)
                                        "S${it.season}E${it.episode} · ${it.episodeTitle.ifBlank { it.title }}"
                                    else it.title
                                } ?: "",
                                color = Color.White, fontWeight = FontWeight.SemiBold,
                                fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (play?.isLive == true && play.subtitle.isNotBlank()) {
                            Text(play.subtitle, color = TextMuted, fontSize = 11.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (play?.isLive == true && feedOptions != null) {
                        val pill = RoundedCornerShape(50)
                        DisposableEffect(Unit) {
                            feedsButtonPlaced = true
                            onDispose { feedsButtonPlaced = false }
                        }
                        Row(
                            Modifier
                                .focusRequester(feedsButtonFocus)
                                .focusProperties { down = playPauseFocus }
                                .onFocusChanged {
                                    feedsButtonFocused = it.isFocused
                                    // Keeps the controls up while it is
                                    // focused, as the other buttons do.
                                    if (it.isFocused) bumpControls()
                                }
                                .tvFocusRing(pill)
                                .clip(pill)
                                .background(Color(0x33FFFFFF))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = ownFocusIndication(),
                                ) {
                                    controlsVisible = false
                                    feedsOpen = true
                                }
                                .padding(horizontal = 16.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                androidx.compose.material.icons.Icons.Rounded.SwapHoriz, null,
                                tint = Color.White, modifier = Modifier.size(20.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                "Other feeds · ${feedOptions.second.size - 1}",
                                color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                    if (play != null && !play.isLive) {
                        if (play.dubs.size > 1) {
                            Dropdown("Audio: ${play.selectedDub}",
                                play.dubs.map { d ->
                                    (d.name + if (d.original) " (Original)" else "") to d.name
                                }, onInteract = bumpControls) { vm.changeDub(it) }
                        } else {
                            // The provider offers no dub variants, but the
                            // FILE may still carry several audio languages —
                            // and nothing surfaced them, so a viewer handed a
                            // dub had no way back ("the spiderman playing is
                            // in hindi ... there is no way for me to switch
                            // languages"). Read the tracks off the player —
                            // by name too: BigBang names its tracks and gives
                            // no language code. A one-track copy in the wrong
                            // language still gets the menu, to look for the
                            // right one on another source (The Truman Show
                            // in Hindi, 2026-12-17).
                            if (audioMenu.isNotEmpty()) {
                                Dropdown(
                                    "Audio: ${audioNow ?: "Default"}", audioMenu,
                                    onInteract = bumpControls,
                                ) { picked -> pickAudio(picked) }
                            }
                        }
                        Dropdown(play.selected,
                            play.qualities.map { it.label to it.label },
                            onInteract = bumpControls) {
                            vm.changeQuality(it)
                        }
                        // Subtitles selector. Shows whenever the H5 caption
                        // fetch returned any tracks. "Off" + one entry per
                        // caption language. Applies via the player's
                        // trackSelectionParameters so no DefaultTrackSelector
                        // handle is needed here.
                        if (play.captions.isNotEmpty()) {
                            val current = play.captions
                                .firstOrNull { it.id == subs.selectedId }?.name
                                ?.let { if (subs.mismatch) "$it (doesn't match)" else it }
                                ?: "Off"
                            val options = listOf("Off" to "") +
                                play.captions.map { it.name to it.id }
                            Dropdown(
                                "CC: $current", options,
                                onInteract = bumpControls,
                            ) { picked ->
                                vm.subtitles.select(picked.ifBlank { null })
                                // The app draws subtitles; keep the player's
                                // own text track (in-stream ones) off so the
                                // two never show at once.
                                exoRef?.let { exo ->
                                    exo.trackSelectionParameters =
                                        exo.trackSelectionParameters.buildUpon()
                                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                                            .build()
                                }
                            }
                            if (subs.selectedId != null) {
                                // Timing: positive = subtitles later. Kept
                                // per subtitle file (episodes' files differ).
                                Dropdown(
                                    "Sync: ${offsetLabel(subs.offsetMs)}" +
                                        if (subs.autoSynced) " (auto)" else "",
                                    SUB_OFFSETS.map { offsetLabel(it) to it.toString() },
                                    onInteract = bumpControls,
                                ) { picked ->
                                    picked.toLongOrNull()?.let { vm.subtitles.setOffset(it) }
                                }
                            }
                        }
                    }
                    CircleBtn(Icons.Filled.AspectRatio, onInteract = bumpControls) {
                        resizeMode = when (resizeMode) {
                            AspectRatioFrameLayout.RESIZE_MODE_FIT ->
                                AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                            AspectRatioFrameLayout.RESIZE_MODE_ZOOM ->
                                AspectRatioFrameLayout.RESIZE_MODE_FILL
                            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                        }
                    }
                    CircleBtn(
                        if (isLandscape) Icons.Filled.FullscreenExit
                        else Icons.Filled.Fullscreen,
                        onInteract = bumpControls,
                    ) {
                        activity?.requestedOrientation =
                            if (isLandscape) ActivityInfo.SCREEN_ORIENTATION_USER
                            else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                    }
                }
            }
        }

        // ---- Center cluster: skip back · play/pause · skip forward ----
        AnimatedVisibility(
            visible = controlsVisible && play != null && !state.useLiveWebPlayer,
            modifier = Modifier.align(Alignment.Center),
            enter = androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.fadeOut(),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Live streams don't seek; show only the play/pause toggle.
                if (play?.isLive != true) {
                    // Start over: back to 0:00 of what is playing.
                    SkipBtn(
                        Icons.Filled.SkipPrevious,
                        onInteract = bumpControls,
                    ) {
                        scrubCommitJob?.cancel()
                        scrubbing = false
                        exoRef?.seekTo(0)
                        positionMs = 0
                    }
                    SkipBtn(
                        Icons.Filled.Replay10,
                        onInteract = bumpControls,
                    ) {
                        exoRef?.seekTo((positionMs - 10_000).coerceAtLeast(0))
                    }
                }
                BigPlayPauseBtn(
                    playing = playing,
                    buffering = buffering,
                    // Default spatial focus search handles DOWN→seek-bar and
                    // UP→top-bar (explicit focusProperties to the bottom bar
                    // didn't resolve while its fade-in was still placing it).
                    modifier = Modifier
                        .focusRequester(playPauseFocus)
                        // Live: UP found the full-screen video surface (its
                        // top edge is "above"), so the top bar, Other feeds
                        // included, could not be reached. Linked explicitly,
                        // only once the button is on screen.
                        .focusProperties { if (feedsButtonPlaced) up = feedsButtonFocus }
                        // The link above did not take on the TV build: UP
                        // still found the surface. Done by hand.
                        .onPreviewKeyEvent { evt ->
                            if (evt.key == Key.DirectionUp && feedsButtonPlaced) {
                                if (evt.type == KeyEventType.KeyDown) {
                                    runCatching { feedsButtonFocus.requestFocus() }
                                }
                                true
                            } else false
                        },
                    onInteract = bumpControls,
                    onClick = {
                        exoRef?.let { it.playWhenReady = !it.isPlaying }
                    },
                )
                if (play?.isLive != true) {
                    SkipBtn(
                        Icons.Filled.Forward10,
                        onInteract = bumpControls,
                    ) {
                        exoRef?.seekTo(
                            (positionMs + 10_000)
                                .coerceAtMost(durationMs.coerceAtLeast(0))
                        )
                    }
                }
            }
        }

        // ---- Bottom strip: scrubber + time labels (VOD only) ----
        AnimatedVisibility(
            visible = controlsVisible && play != null && play.isLive != true && !state.useLiveWebPlayer,
            modifier = Modifier.align(Alignment.BottomCenter),
            enter = androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.fadeOut(),
        ) {
            Box(
                Modifier.fillMaxWidth().background(
                    Brush.verticalGradient(
                        0f to Color.Transparent, 1f to Color(0xCC000000),
                    )
                ),
            ) {
                Column(
                    Modifier.fillMaxWidth().padding(
                        start = 18.dp, end = 18.dp, top = 12.dp, bottom = 18.dp,
                    )
                        // The seek bar is itself a focus target. When focused,
                        // LEFT/RIGHT seek ±10s and UP returns to the buttons —
                        // so the D-pad scrubs here and navigates there, like
                        // Netflix. The Slider below is touch-only (canFocus=false)
                        // so it never competes for D-pad focus.
                        .focusRequester(scrubFocus)
                        .onFocusChanged { scrubFocused = it.isFocused; if (it.isFocused) bumpControls() }
                        .focusable()
                        .onKeyEvent { evt ->
                            if (evt.type != KeyEventType.KeyDown) return@onKeyEvent false
                            when (evt.key) {
                                Key.DirectionLeft -> {
                                    scrubKey(false, evt.nativeKeyEvent.repeatCount); true
                                }
                                Key.DirectionRight -> {
                                    scrubKey(true, evt.nativeKeyEvent.repeatCount); true
                                }
                                Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> {
                                    // OK while scrubbing = "go there now";
                                    // otherwise play / pause as before.
                                    if (scrubbing) commitScrub()
                                    else exoRef?.let { it.playWhenReady = !it.isPlaying }
                                    bumpControls(); true
                                }
                                else -> false   // UP handled by focusProperties
                            }
                        },
                ) {
                    val dur = durationMs.coerceAtLeast(1)
                    val cur = (if (scrubbing) scrubTo else positionMs)
                        .coerceIn(0, dur)
                    androidx.compose.material3.Slider(
                        value = cur.toFloat(),
                        valueRange = 0f..dur.toFloat(),
                        onValueChange = {
                            scrubbing = true
                            scrubTo = it.toLong()
                        },
                        onValueChangeFinished = {
                            exoRef?.seekTo(scrubTo)
                            positionMs = scrubTo
                            scrubbing = false
                        },
                        colors = androidx.compose.material3.SliderDefaults.colors(
                            thumbColor = Accent,
                            activeTrackColor = Accent,
                            inactiveTrackColor = Color(0x55FFFFFF),
                        ),
                        modifier = Modifier.fillMaxWidth()
                            .focusProperties { canFocus = false }
                            .then(
                                if (scrubFocused)
                                    Modifier.border(
                                        2.dp, Color.White, RoundedCornerShape(8.dp),
                                    )
                                else Modifier,
                            ),
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            formatTime(cur), color = Color.White,
                            fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        )
                        Text(
                            formatTime(dur), color = Color.White.copy(alpha = .8f),
                            fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        )
                    }
                }
            }
        }

        // ---- Where a D-pad scrub will land ----
        if (scrubbing && play != null && !play.isLive) {
            val delta = scrubTo - scrubFrom
            // Just above the seek bar, clear of the buttons in the middle.
            Column(
                Modifier.align(Alignment.BottomCenter)
                    .padding(bottom = 120.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Color(0xB3000000))
                    .padding(horizontal = 22.dp, vertical = 12.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(
                    formatTime(scrubTo), color = Color.White,
                    fontSize = 34.sp, fontWeight = FontWeight.Bold,
                )
                Text(
                    (if (delta < 0) "Back " else "Forward ") + formatTime(kotlin.math.abs(delta)),
                    color = Color(0xFFC9D0DA), fontSize = 15.sp,
                )
            }
        }

        // ---- Live: other feeds of this match ----
        if (feedsOpen && play?.isLive == true) {
            val close: () -> Unit = {
                feedsOpen = false
                returnToFeedsButton = true
                controlsVisible = true
            }
            androidx.activity.compose.BackHandler(enabled = true, onBack = close)
            val opts = feedOptions
            if (opts == null) {
                LaunchedEffect(Unit) { close() }
            } else {
                LiveFeedsPanel(
                    match = opts.first,
                    feeds = opts.second,
                    modifier = Modifier.align(Alignment.BottomCenter),
                    onClose = close,
                    onPick = { id ->
                        feedsOpen = false
                        if (id != state.currentLiveChannel?.id) vm.pickLiveFeed(id)
                        else close()
                    },
                )
            }
        }

        // ---- Subtitles ----
        // A file that turned out to be for another video is not drawn; say
        // so for a few seconds rather than leave the viewer wondering.
        if (play != null && !play.isLive && subs.selectedId != null && subs.mismatch) {
            var noteVisible by remember(subs.selectedId) { mutableStateOf(true) }
            LaunchedEffect(subs.selectedId) {
                kotlinx.coroutines.delay(8_000)
                noteVisible = false
            }
            if (noteVisible) {
                val name = play.captions.firstOrNull { it.id == subs.selectedId }?.name ?: "These"
                SubtitleText(
                    "$name subtitles are for a different video, so they are hidden.",
                    Modifier.align(Alignment.BottomCenter)
                        .padding(start = 48.dp, end = 48.dp, bottom = 40.dp),
                )
            }
        }
        // Position read straight from the player every 100 ms (the 500 ms
        // tick is too coarse for dialogue), minus the offset.
        if (play != null && !play.isLive && subs.selectedId != null && subs.cues.isNotEmpty()) {
            var line by remember { mutableStateOf<String?>(null) }
            LaunchedEffect(subs.cues, subs.offsetMs) {
                while (true) {
                    val pos = exoRef?.currentPosition ?: 0L
                    line = subs.cues.textAt(pos - subs.offsetMs)
                    kotlinx.coroutines.delay(100)
                }
            }
            line?.let {
                SubtitleText(
                    it,
                    Modifier.align(Alignment.BottomCenter)
                        .padding(
                            start = 48.dp, end = 48.dp,
                            // Above the controls when they are up.
                            bottom = if (controlsVisible) 150.dp else 40.dp,
                        ),
                )
            }
        }

        // ---- Up Next overlay (VOD series, last 30s of an episode) ----
        // Netflix-style: appears bottom-right ~30s before the end with a
        // countdown + next episode info + Play Now / Cancel buttons. Auto-
        // advances when the timer hits 0 so the user doesn't have to do
        // anything. The user complaint was "the app fails to proceed
        // automatically when one episode ends" — ExoPlayer's STATE_ENDED
        // doesn't always fire cleanly on the heavier aoneroom resources,
        // and even when it does the seasons array may not be populated
        // yet. This overlay short-circuits both paths.
        // Detection trigger: appear once we're inside the "credits window"
        // (last 2 min by default). dlhd / aoneroom don't expose a real
        // "credits start" timestamp, so we approximate — most episodes
        // run end credits over the final ~90-120 s. Triggering this early
        // means the user sees the Up Next card during credits and can
        // either tap Play Now or wait for the 10-s auto-advance counter.
        // Up Next overlay — two phases:
        //   nearEnd (within SKIP_BUTTON_WINDOW_MS of the FILE end): a MANUAL
        //     "Next" button the user presses the instant credits start.
        //   contentEnded (STATE_ENDED, real end after credits): the 10s
        //     auto-advance countdown runs as a fallback.
        // Netflix model: a button you control + safety-net auto-advance.
        // Never auto-skips off a duration estimate, so nothing is cut off
        // early; the next item always starts fresh at 0:00. (upNext,
        // nearEnd, endish, showUpNext, endOfContent, endOfSeries, nextPick
        // are computed once near the top so the key handler can see them.)
        // "Skip intro": only while the controls are down, so it never competes
        // with the overlay's buttons for OK. A tap also works on phones.
        AnimatedVisibility(
            visible = activeSkip != null && !controlsVisible && !upNextCardVisible,
            modifier = Modifier.align(Alignment.BottomEnd)
                .padding(end = 22.dp, bottom = 82.dp),
            enter = androidx.compose.animation.fadeIn(),
            exit = androidx.compose.animation.fadeOut(),
        ) {
            SkipPill(label = skipLabel, onSkip = skipSegment)
        }
        AnimatedVisibility(
            visible = showUpNext,
            modifier = Modifier.align(Alignment.BottomEnd)
                .padding(end = 22.dp, bottom = 82.dp),
            enter = androidx.compose.animation.fadeIn() +
                androidx.compose.animation.slideInVertically { it / 4 },
            exit = androidx.compose.animation.fadeOut(),
        ) {
            if (upNext != null) {
                // Counts down in the credits, or after the file ends.
                // Otherwise (the last 40 s with no credits estimate) the
                // card is a manual Next button.
                val counting = (creditsCountdown || (contentEnded && !endDismissed)) &&
                    state.autoplayNext
                // Leaving the episode for the next one from here: record it
                // as finished, or Continue watching would offer it again
                // (the credits start before the "finished" mark).
                val advance = {
                    if (!advanced) {
                        advanced = true
                        val p = play
                        if (p != null && durationMs > 0) {
                            vm.saveProgress(durationMs, durationMs, p.season, p.episode)
                        }
                        vm.playEpisode(upNext.first, upNext.second)
                    }
                }
                var counter by remember(upNext, counting) {
                    mutableStateOf(AUTO_ADVANCE_SECONDS)
                }
                LaunchedEffect(counting, upNext) {
                    if (!counting) return@LaunchedEffect
                    counter = AUTO_ADVANCE_SECONDS
                    while (counter > 0) {
                        kotlinx.coroutines.delay(1_000)
                        counter -= 1
                    }
                    advance()
                }
                UpNextCard(
                    nextSeason = upNext.first,
                    nextEpisode = upNext.second,
                    // null = manual mode (just a Next button, no timer).
                    secondsRemaining = if (counting) counter else null,
                    onPlayNow = {
                        if (!contentEnded && durationMs > 0) {
                            vm.subtitles.noteNextPressed(durationMs - positionMs)
                        }
                        advance()
                    },
                    onDismiss = {
                        if (contentEnded) endDismissed = true else creditsDismissed = true
                    },
                )
            }
        }
        // Movie OR last episode of a series: no next episode, so offer the
        // top recommendation. Same two-phase model — manual "Watch next"
        // button from nearEnd, 10s auto-advance only at the real end.
        // (endOfContent/endOfSeries/nextPick computed near the top.)
        AnimatedVisibility(
            visible = (endOfContent || endOfSeries) && nextPick != null,
            modifier = Modifier.align(Alignment.BottomEnd)
                .padding(end = 22.dp, bottom = 82.dp),
            enter = androidx.compose.animation.fadeIn() +
                androidx.compose.animation.slideInVertically { it / 4 },
            exit = androidx.compose.animation.fadeOut(),
        ) {
            if (nextPick != null) {
                var counter by remember(nextPick, contentEnded) {
                    mutableStateOf(AUTO_ADVANCE_SECONDS)
                }
                val counting = contentEnded && !endDismissed && state.autoplayNext
                LaunchedEffect(counting, nextPick) {
                    if (!counting) return@LaunchedEffect
                    counter = AUTO_ADVANCE_SECONDS
                    while (counter > 0) {
                        kotlinx.coroutines.delay(1_000)
                        counter -= 1
                    }
                    if (!advanced) { advanced = true; vm.openItem(nextPick) }
                }
                UpNextItemCard(
                    title = nextPick.title,
                    coverUrl = nextPick.coverUrl,
                    secondsRemaining = if (counting) counter else null,
                    onPlayNow = { if (!advanced) { advanced = true; vm.openItem(nextPick) } },
                    // This title only: autoplay stays on for the next one.
                    onDismiss = { endDismissed = true },
                )
            }
        }
        // No recommendation to offer (rare) — bounce to details only at the
        // genuine end, never off the duration estimate.
        if ((endOfContent || endOfSeries) && nextPick == null) {
            LaunchedEffect(contentEnded) {
                if (contentEnded && state.autoplayNext) vm.back()
            }
        }
        // A series episode near its end with the show's episode list not
        // in hand: fetch it, and the Up Next card appears once it's in. If
        // it can't be had, the details page at the real end — never another
        // show.
        if (episodesUnknown) {
            LaunchedEffect(contentEnded) {
                if (!vm.ensureEpisodeList() && contentEnded && state.autoplayNext) vm.back()
            }
        }
    }
}

/** A single tap of LEFT / RIGHT on the seek bar. */
private const val SCRUB_TAP_MS: Long = 10_000L

/** Quiet time after the last press before the player actually seeks. */
private const val SCRUB_COMMIT_MS: Long = 700L

/** Live audio re-alignments that mark a feed broken: this many inside the
 *  window (the broken feed measured ~2.5 a second; healthy ones ~none). */
private const val AUDIO_JUMPS_TO_BREAK = 10
private const val AUDIO_JUMP_WINDOW_MS = 30_000L

/** A re-alignment this big is a visible skip: the picture holds, then jumps
 *  ahead with the sound. Hub Premier 1 (2026-10-24) did 2.0 s ones, two or
 *  three a minute (the source's own clock jumping), which never came near
 *  [AUDIO_JUMPS_TO_BREAK]; the match froze and skipped for six minutes
 *  while 33 other feeds carried it. A clean feed does none. */
private const val BIG_AUDIO_JUMP_MS = 1_000L
private const val BIG_JUMPS_TO_BREAK = 3
private const val BIG_JUMP_WINDOW_MS = 120_000L

/** How long a status note stays over a picture that is playing normally. */
private const val STATUS_WHILE_PLAYING_MS = 6_000L

/** The previous channel's picture is held at most this long while the next
 *  one starts; a switch that takes longer shows the plain loader, so a long
 *  run of failing feeds doesn't look like a frozen match. */
private const val KEPT_FRAME_MAX_MS = 45_000L

/** Fade from the held picture to the new channel. */
private const val KEPT_FRAME_FADE_MS = 300L

/**
 * The previous channel's last picture (LiveFrame), drawn exactly where the
 * video was, slightly dimmed, with the loader and the channel being opened.
 */
@Composable
private fun KeptFrameOverlay(kept: LiveFrame.Kept, title: String) {
    var origin by remember { mutableStateOf(androidx.compose.ui.geometry.Offset.Zero) }
    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black)
            .onGloballyPositioned { origin = it.positionInWindow() },
        Alignment.Center,
    ) {
        androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
            drawImage(
                image = kept.image,
                dstOffset = androidx.compose.ui.unit.IntOffset(
                    (kept.left - origin.x).toInt(), (kept.top - origin.y).toInt(),
                ),
                dstSize = androidx.compose.ui.unit.IntSize(kept.width, kept.height),
            )
            // Dim it a little: the picture reads as paused, the status on top.
            drawRect(Color(0x47000000))
        }
        Column(
            Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(Color(0xB3000000))
                .padding(horizontal = 28.dp, vertical = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            LoadingPulse()
            if (title.isNotBlank()) {
                Text(
                    title.take(60),
                    color = Color.White,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** Target durations a live playlist may stay unchanged before the player
 *  calls it stuck (Media3: 3.5). 9 x 5 s = 45 s: longer than every source
 *  pause measured, shorter than a source that has really gone. */
private const val LIVE_PLAYLIST_STUCK_TARGETS = 9.0

/** The skip pill goes away this long before the intro/recap ends. */
private const val SKIP_SEGMENT_TAIL_MS = 1_000L

/** How early (before content end) the Up Next overlay starts showing.
 *  Sized for the typical end-credit length so the user sees the card during
 *  credits instead of catching it in the last 30 seconds. */
/** How early before the end of an episode to surface the Up Next card.
 *  v0.1.48: 120 s → 180 s. Many series (Family Guy, animated half-hours)
 *  have credits that run 60–90 s; with 120 s, the overlay appeared
 *  AFTER credits finished, which defeats the purpose. 180 s catches
 *  credit-start on most US TV shows. Movies tend to have longer credits
 *  but they don't need Up Next anyway (no next episode). */
private const val UP_NEXT_WINDOW_MS: Long = 180_000

/** Independent countdown that fires the next episode. Replaces the old
 *  "remaining wall-clock until duration end" timer, which left users with
 *  a 2-minute counter ticking through credits instead of giving them a
 *  predictable 10-second window before auto-advance. */
private const val AUTO_ADVANCE_SECONDS: Int = 10

/** A live channel that fires this many ERROR_CODE_BEHIND_LIVE_WINDOW
 *  events inside [BEHIND_LIVE_WINDOW_MS] gets force-fallback'd to the
 *  WebView player. Even with snap-to-live recovery on every error, some
 *  CDN siblings serve a manifest window smaller than the player's
 *  configured offsets allow — we drift back every ~30s and the user
 *  sees "plays, stops, plays, stops" forever. BBC One UK on zalis was
 *  the repro. WebView's playback stack doesn't share the same windowing
 *  constraints so it usually rescues these. */
private const val BEHIND_THRESHOLD: Int = 4
private const val BEHIND_LIVE_WINDOW_MS: Long = 3 * 60 * 1000L

/** Where we want to sit relative to the live edge of the manifest
 *  window. Drives BOTH [MediaItem.LiveConfiguration.setTargetOffsetMs]
 *  AND the post-seek landing position for the proactive drift
 *  prevention below — they MUST agree, or the player will speed-
 *  adjust against the seek and you'll see slow-motion or jitter.
 *
 *  v0.1.56: raised 10s → 15s. The offset is the HARD CAP on how much
 *  video we can buffer ahead — ExoPlayer speeds up (maxPlaybackSpeed)
 *  to hold the playhead at this offset, so a 10s offset meant at most
 *  ~10s of cushion regardless of LoadControl.maxBuffer. For a high-
 *  bitrate single-variant live stream (FOX USA: 720p60, 3.23 Mbps, no
 *  lower rendition to drop to) a 10s cushion drained on every network
 *  dip and the VIDEO sample queue starved while the deeper AUDIO queue
 *  kept playing — the user's "video buffers, audio clean" report. 15s
 *  in a 24s manifest window gives ~50% more cushion while still
 *  leaving ~9s of back-edge margin (handled by the proactive drift
 *  seek). Costs ~5s more latency-behind-live, imperceptible for sport.
 *
 *  v0.1.59: 15s → 18s for marginal-bandwidth channels (BBC One UK,
 *  1080p50 @ 9.7 Mbps on a connection right at the edge). A deeper
 *  cushion absorbs more of the video-queue micro-drains that show as
 *  "video hitches, audio fine". 18s in the 24s window still leaves 6s
 *  of back-edge margin. Paired with a gentle 1.06 max speed so the
 *  player doesn't burn the cushion racing back to the live edge. */
// 25 s. NOTE (tried and REVERTED 2026-09-05): dropping this to 12 s to
// keep the playhead further from the back edge looked right on paper --
// a 25 s target sits past the 22 s maxOffset below and past a 24 s
// manifest window. But measured, it made things markedly WORSE: BBC One
// went from 45/50 samples with video and a ~22 s buffer to 3/71 with a
// 1.4 s buffer. The reason is in the line below: the offset IS the
// cushion. Channels publishing a ~60 s window (CNN measured dur=59041)
// were relying on the full 25 s of it. If this is revisited, the fix is
// to derive the offset from the ACTUAL window length per channel rather
// than to lower the constant globally.
//
// Original rationale: the manifest window is ~24 s (6 x 4 s), and
// the LiveConfiguration below sets maxOffset = 22 s. A 25 s target is
// therefore BOTH past the configured maximum AND past the end of the
// window — it asks the player to sit further behind live than there is
// content to sit in, permanently parked on the back edge where segments
// are actively rolling off.
//
// That is precisely what was observed on CNN:
//   PLAYER STALL_RECOVERY pos=-33048 dur=60058 (anchored 33s behind)
// followed by repeated `SEG 403` on segments that had aged out, a
// re-prepare, and the same anchor again — the user's "plays, freezes,
// says reconnecting, over and over".
//
// Each earlier bump was chasing more cushion to ride out CDN hiccups.
// But cushion past the back edge is not cushion, it is a stall. 12 s
// leaves roughly half the window ahead of the playhead as genuine
// margin, and still sits comfortably inside the 60 s windows some
// channels publish.
private const val LIVE_TARGET_OFFSET_MS: Long = 25_000L

/** Proactive drift prevention. When the player's position drops to
 *  within [DRIFT_DANGER_MS] of the back edge of the live manifest
 *  window (position 0 in ExoPlayer live coordinates), silently seek
 *  forward to land at exactly [LIVE_TARGET_OFFSET_MS] from the live
 *  edge. Silent seek doesn't re-prepare → no codec re-init → no
 *  visible pause. Tuned for dlhd's ~24 s window. */
// v0.1.57: 4.5s → 2.5s. The proactive seek is a video-flushing last
// resort, not the primary drift handler — ExoPlayer's native offset
// control (min/max offset + maxPlaybackSpeed 1.12) smoothly catches
// most drift via tempo with NO decoder flush. Only seek when the
// playhead gets genuinely close to the back edge (within 2.5s) and
// BLW is actually imminent. Fewer seeks = fewer "video buffers, audio
// clean" micro-freezes on channels that drift often (BBC/zalis, TSN).
private const val DRIFT_DANGER_MS: Long = 2_500L

/** Silent-freeze recovery thresholds (v0.1.48). [STALL_MS] is how long
 *  currentPosition can stay frozen while isPlaying=true before we
 *  conclude the codec is stuck and re-prepare. [STALE_FATAL_MS] is
 *  how deeply negative currentPosition can go before we conclude the
 *  player is anchored to a stale manifest window and re-prepare.
 *  Both detected independently of any ExoPlayer error event — the
 *  freezes that triggered this fix never fired onPlayerError. */
private const val STALL_MS: Long = 8_000L

/** A VOD position that has not advanced for this long while the player is
 *  buffering and WANTS to play is a stall, not a pause. Generous enough to
 *  ride out an ordinary rebuffer on a slow CDN. */
private const val VOD_STALL_MS: Long = 20_000L

/** A film that hasn't started: give up on its source when nothing has
 *  loaded for this long... */
private const val VOD_START_IDLE_MS: Long = 25_000L

/** ...or when it still isn't playing after this long in all. A healthy
 *  start takes 1-3 s once the link is in hand (7Movies on the emulator,
 *  2026-10-15). */
private const val VOD_START_MAX_MS: Long = 60_000L

/** A VOD stream that "ends" more than this far from its runtime did not
 *  finish — its URL expired. Wide enough to tolerate the short durations
 *  aoneroom under-reports. */
private const val PREMATURE_END_SLACK_MS: Long = 60_000L
private const val STALE_FATAL_MS: Long = 30_000L

/** Bandwidth-bound detection. A channel that produces this many deep
 *  hard-stalls (STALL_RECOVERY, playhead tens of seconds behind the
 *  window because segments couldn't download) within [BANDWIDTH_WINDOW_MS]
 *  is exceeding the connection's sustained throughput — NOT a manifest or
 *  stream problem. We show a "low bandwidth" hint and keep recovering
 *  natively rather than bouncing to the WebView fallback, which needs the
 *  same bandwidth and carries ads. */
private const val BANDWIDTH_STALL_THRESHOLD: Int = 2
private const val BANDWIDTH_WINDOW_MS: Long = 3 * 60 * 1000L

/** Frame-rate threshold for keeping tunneled video. This TV's panel is
 *  locked to 60Hz (no 50Hz mode, not changeable). Tunneling presents
 *  content at or above this rate cleanly (60fps → 60Hz, 1:1) but slow-
 *  motions anything below (50fps, 25fps). So tunnel only at/above this;
 *  below it, fall back to SurfaceFlinger which does correct-speed frame
 *  conversion. 55 sits between 50 and 59.94 so both classes land right. */
private const val TUNNEL_MIN_FPS: Float = 55f

/** Buffer level at or above which a live status badge is considered stale
 *  and cleared. Well under the ~25 s steady-state cushion, so it only stays
 *  on screen when the stream is actually in trouble. */
private const val BADGE_CLEAR_BUFFER_MS = 8_000L

/** Buffer below this counts as starving for auto-switch purposes. Well
 *  under the ~20 s a healthy feed holds on this box, so a feed has to be
 *  in real trouble to score. */
private const val AUTOSWITCH_LOW_BUFFER_MS = 2_500L

/** Starving ticks (1 Hz) before we go looking for a better feed. ~25 s of
 *  trouble inside a rolling window — long enough that a CDN wobble or a
 *  single rebuffer never triggers it, short enough to rescue a match. */
private const val AUTOSWITCH_STALL_TICKS = 25

/** A live buffer that never climbs above this is running on fumes. Healthy
 *  feeds on this box hold ~20 s; 9 s is comfortably below anything that is
 *  actually coping. */
private const val THIN_BUFFER_MS = 9_000L

/** Seconds of chronically thin buffer before looking for a better feed.
 *  Deliberately long (90 s): this fires while the picture is still fine, so
 *  it must be sure the feed genuinely cannot build a cushion rather than
 *  reacting to a slow patch. */
private const val THIN_BUFFER_TICKS = 90

/** Live rendition ceiling — see the track-selector comment. 720p at up to
 *  ~4.5 Mbps is what this box demonstrably sustains; the 9 Mbps 1080p rung
 *  starves the buffer and freezes. Soft constraints: a channel that only
 *  publishes 1080p still plays. */
private const val LIVE_MAX_W = 1280
private const val LIVE_MAX_H = 720
private const val LIVE_MAX_BITRATE = 4_500_000

/** How long before the FILE end to start showing the manual "Next"
 *  button. The user wants it unobtrusive — appearing only ~40s before
 *  the end, not minutes early. */
private const val SKIP_BUTTON_WINDOW_MS: Long = 40_000L

/** Compute the next (season, episode) tuple based on current UiState, or
 *  null if there is no next episode (last episode of last season, or
 *  seasons data hasn't loaded yet).
 *
 *  Builds one flat, ordered list of every real (season, episode) across
 *  the series — using each season's authoritative [SeasonInfo.realEpisodes]
 *  when the background enumeration has populated it, else the 1..maxEp
 *  fallback — minus anything in MissingEpisodeCatalog. Then returns the
 *  tuple immediately after the currently-playing one. This makes the
 *  cross-season jump (e.g. Family Guy S2 last episode → S3E1) fall out
 *  naturally and never lands on a phantom episode. */
private fun nextEpisodeFor(state: UiState): Pair<Int, Int>? {
    val d = state.details ?: return null
    // The episode on screen, not currentSe/Ep: those move the moment a
    // switch starts, while this player is still showing the old episode.
    val se = state.play?.season?.takeIf { it > 0 } ?: state.currentSe ?: return null
    val ep = state.play?.episode?.takeIf { it > 0 } ?: state.currentEp ?: return null
    return nextEpisodeAfter(d, se, ep)
}

/**
 * "Other feeds" for the match being watched: every channel listed for it,
 * the one playing first ("Watching"), each with its language and how it did
 * when last measured. A listed channel can be showing something else, and
 * there was no way to move to another feed from the player (2026-12-05).
 * OK switches; BACK closes (the caller's BackHandler). Over the bottom of
 * the picture, so the match stays in view above it.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LiveFeedsPanel(
    match: String,
    feeds: List<MainViewModel.FeedOption>,
    modifier: Modifier = Modifier,
    onClose: () -> Unit,
    onPick: (String) -> Unit,
) {
    // Focus on the first OTHER feed: the panel is opened to switch.
    val target = remember { FocusRequester() }
    val targetIndex = if (feeds.size > 1) 1 else 0
    LaunchedEffect(Unit) {
        repeat(20) {
            if (runCatching { target.requestFocus() }.isSuccess) return@LaunchedEffect
            kotlinx.coroutines.delay(25)
        }
    }
    Column(
        modifier
            .fillMaxWidth()
            // BACK closes the panel. Left to the system, the first BACK only
            // moved focus off the card onto the video and the panel stayed.
            .onPreviewKeyEvent { evt ->
                if (evt.key == Key.Back) {
                    if (evt.type == KeyEventType.KeyUp) onClose()
                    true
                } else false
            }
            .background(
                Brush.verticalGradient(
                    0f to Color.Transparent, 0.3f to Color(0xD9000000), 1f to Color(0xF2000000),
                ),
            )
            .padding(top = 56.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Column(Modifier.padding(horizontal = 48.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("Other feeds", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            // "England Premier League : Aston Villa vs Crystal Palace" -> the
            // fixture; the competition is not what helps pick a feed.
            val fixture = match.substringAfter(" : ", match).trim()
            Text(
                if (fixture.isNotBlank()) "$fixture  ·  pick another channel if this one isn't showing it"
                else "Pick another channel if this one isn't showing the match",
                color = FeedDim, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        androidx.compose.foundation.lazy.LazyRow(
            Modifier.focusGroup().tvFocusRestorer(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 48.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            items(feeds.size, key = { feeds[it].channel.id }) { i ->
                val f = feeds[i]
                FeedCard(
                    f,
                    if (i == targetIndex) Modifier.focusRequester(target) else Modifier,
                ) { onPick(f.channel.id) }
            }
        }
    }
}

@Composable
private fun FeedCard(f: MainViewModel.FeedOption, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Column(
        modifier
            .width(268.dp)
            .height(112.dp)
            .tvFocusable(shape = shape, scaleOnFocus = 1.06f, borderColor = Color.White, onClick = onClick)
            .clip(shape)
            .background(Color(0xFF161C26))
            .padding(14.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            ChannelLogoTile(f.channel)
            Spacer(Modifier.width(10.dp))
            Text(
                f.channel.displayName, color = Color.White, fontSize = 16.sp,
                fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (f.current) {
                Text(
                    "Watching", color = Color(0xFF06120B), fontSize = 11.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clip(RoundedCornerShape(5.dp))
                        .background(com.moviebox.tv.ui.theme.Accent)
                        .padding(horizontal = 7.dp, vertical = 2.dp),
                )
                if (f.language.isNotBlank()) Spacer(Modifier.width(8.dp))
            }
            if (f.language.isNotBlank()) {
                Text(f.language, color = FeedMeta, fontSize = 13.sp, maxLines = 1)
            }
        }
        if (f.quality.isNotBlank()) Row(verticalAlignment = Alignment.CenterVertically) {
            // The dot repeats the words in colour, never instead of them.
            Box(
                Modifier.size(8.dp).clip(CircleShape).background(
                    when {
                        !f.good -> Color(0xFFE5484D)
                        f.quality.startsWith("Smooth") -> com.moviebox.tv.ui.theme.Accent
                        f.quality.startsWith("Tight") -> Color(0xFFE0A93B)
                        else -> FeedDim
                    },
                ),
            )
            Spacer(Modifier.width(7.dp))
            Text(
                f.quality, color = FeedMeta, fontSize = 13.sp,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private val FeedMeta = Color(0xFFC9D0DA)
private val FeedDim = Color(0xFFA7B0BE)

@Composable
private fun SkipPill(label: String, onSkip: () -> Unit) {
    Row(
        Modifier.clip(RoundedCornerShape(22.dp))
            .background(Color(0xEE0A0C12))
            .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(22.dp))
            // Not focusable: the player surface keeps focus and turns OK
            // into a skip while this is showing.
            .pointerInput(onSkip) { detectTapGestures(onTap = { onSkip() }) }
            .padding(start = 16.dp, end = 10.dp, top = 10.dp, bottom = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Filled.FastForward, contentDescription = null,
            tint = Color.White, modifier = Modifier.size(22.dp))
        Spacer(Modifier.width(8.dp))
        Text(label, color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
        Spacer(Modifier.width(10.dp))
        Box(
            Modifier.clip(RoundedCornerShape(6.dp))
                .background(Color(0x33FFFFFF))
                .padding(horizontal = 7.dp, vertical = 2.dp),
        ) {
            Text("OK", color = Color(0xCCFFFFFF), fontWeight = FontWeight.SemiBold,
                fontSize = 12.sp)
        }
    }
}

@Composable
private fun UpNextCard(
    nextSeason: Int,
    nextEpisode: Int,
    secondsRemaining: Int?,
    onPlayNow: () -> Unit,
    onDismiss: () -> Unit,
) {
    // Auto-focus the Play now button the moment the card mounts. Without
    // this the TV-remote D-pad can't reach the card — focus is held by
    // the player surface and clickable {} alone isn't enough for Compose
    // to consider these buttons as focus targets.
    val playFocus = remember { androidx.compose.ui.focus.FocusRequester() }
    LaunchedEffect(Unit) {
        // RETRY until it lands. A single attempt loses the race with
        // AnimatedVisibility: the button isn't attached/focusable while the
        // card is still fading in, so requestFocus() throws and runCatching
        // swallowed it — focus stayed on the player surface and the D-pad
        // couldn't reach Next or Cancel at all ("can't even select either").
        var tries = 0
        while (tries < 20) {
            if (runCatching { playFocus.requestFocus() }.isSuccess) break
            kotlinx.coroutines.delay(30)
            tries++
        }
    }
    Box(
        Modifier.clip(RoundedCornerShape(14.dp))
            .background(Color(0xEE0A0C12))
            .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(14.dp))
            .padding(14.dp),
    ) {
        Column(horizontalAlignment = Alignment.Start) {
            // secondsRemaining null = manual mode (button only, no timer);
            // non-null = the auto-advance countdown.
            Text(
                if (secondsRemaining != null) "Next episode in ${secondsRemaining}s"
                else "Up next",
                color = Color(0xFFE8B341),
                fontWeight = FontWeight.Bold, fontSize = 12.sp,
            )
            Spacer(Modifier.height(4.dp))
            Text("S${nextSeason}·E${nextEpisode}",
                color = Color.White,
                fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                var playFocused by remember { mutableStateOf(false) }
                Box(
                    Modifier.clip(RoundedCornerShape(18.dp))
                        .background(if (playFocused) Color(0xFFE8B341) else Color.White)
                        .focusRequester(playFocus)
                        .onFocusChanged { playFocused = it.isFocused }
                        .focusable()
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = ownFocusIndication(), onClick = onPlayNow)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    Text("Play now",
                        color = Color.Black,
                        fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                }
                var cancelFocused by remember { mutableStateOf(false) }
                Box(
                    Modifier.clip(RoundedCornerShape(18.dp))
                        .background(
                            if (cancelFocused) Color(0x77FFFFFF) else Color(0x33FFFFFF))
                        .onFocusChanged { cancelFocused = it.isFocused }
                        .focusable()
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = ownFocusIndication(), onClick = onDismiss)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    Text("Keep watching",
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                }
            }
        }
    }
}

/** Variant of [UpNextCard] for the end of a movie or the last episode of
 *  a series: there's no next episode, so it offers the top recommendation
 *  by title. Same 10-second countdown + Cancel + Play now + D-pad focus
 *  semantics. */
@Composable
private fun UpNextItemCard(
    title: String,
    coverUrl: String?,
    secondsRemaining: Int?,
    onPlayNow: () -> Unit,
    onDismiss: () -> Unit,
) {
    val playFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) {
        // Same retry as UpNextCard — a single attempt races AnimatedVisibility
        // and leaves the card unreachable by the TV remote.
        var tries = 0
        while (tries < 20) {
            if (runCatching { playFocus.requestFocus() }.isSuccess) break
            kotlinx.coroutines.delay(30)
            tries++
        }
    }
    Box(
        Modifier.clip(RoundedCornerShape(14.dp))
            .background(Color(0xEE0A0C12))
            .border(1.dp, Color(0x55FFFFFF), RoundedCornerShape(14.dp))
            .padding(14.dp)
            .widthIn(max = 320.dp),
    ) {
        Column(horizontalAlignment = Alignment.Start) {
            Text(
                if (secondsRemaining != null) "Up next in ${secondsRemaining}s"
                else "Up next",
                color = Color(0xFFE8B341),
                fontWeight = FontWeight.Bold, fontSize = 12.sp,
            )
            Spacer(Modifier.height(4.dp))
            Text(title, color = Color.White,
                fontWeight = FontWeight.SemiBold, fontSize = 16.sp,
                maxLines = 2)
            Spacer(Modifier.height(10.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                var playFocused by remember { mutableStateOf(false) }
                Box(
                    Modifier.clip(RoundedCornerShape(18.dp))
                        .background(if (playFocused) Color(0xFFE8B341) else Color.White)
                        .focusRequester(playFocus)
                        .onFocusChanged { playFocused = it.isFocused }
                        .focusable()
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = ownFocusIndication(), onClick = onPlayNow)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    Text("Watch next",
                        color = Color.Black,
                        fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                }
                var cancelFocused by remember { mutableStateOf(false) }
                Box(
                    Modifier.clip(RoundedCornerShape(18.dp))
                        .background(
                            if (cancelFocused) Color(0x77FFFFFF) else Color(0x33FFFFFF))
                        .onFocusChanged { cancelFocused = it.isFocused }
                        .focusable()
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = ownFocusIndication(), onClick = onDismiss)
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                ) {
                    Text("Cancel",
                        color = Color.White,
                        fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
                }
            }
        }
    }
}

@Composable
private fun BigPlayPauseBtn(
    playing: Boolean,
    buffering: Boolean,
    modifier: Modifier = Modifier,
    onInteract: () -> Unit = {},
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier
            .onFocusChanged { if (it.isFocused) onInteract(); focused = it.isFocused }
            .size(76.dp).clip(CircleShape)
            .then(if (focused) Modifier.border(3.dp, Color.White, CircleShape) else Modifier)
            .background(Color(0xCCFFFFFF))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = ownFocusIndication()) { onInteract(); onClick() },
        contentAlignment = Alignment.Center,
    ) {
        if (buffering) {
            CircularProgressIndicator(
                color = Accent, strokeWidth = 3.dp,
                modifier = Modifier.size(36.dp),
            )
        } else {
            Icon(
                if (playing) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                null,
                tint = Color.Black,
                modifier = Modifier.size(40.dp),
            )
        }
    }
}

@Composable
private fun SkipBtn(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier,
    onInteract: () -> Unit = {},
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier
            .onFocusChanged { if (it.isFocused) onInteract(); focused = it.isFocused }
            .size(56.dp).clip(CircleShape)
            .then(if (focused) Modifier.border(3.dp, Color.White, CircleShape) else Modifier)
            .background(if (focused) Color(0xBB000000) else Color(0x66000000))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = ownFocusIndication()) { onInteract(); onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(30.dp))
    }
}

private fun formatTime(ms: Long): String {
    val totalSec = (ms / 1000).coerceAtLeast(0)
    val s = totalSec % 60
    val m = (totalSec / 60) % 60
    val h = totalSec / 3600
    return if (h > 0) "%d:%02d:%02d".format(h, m, s)
    else "%d:%02d".format(m, s)
}

@Composable
private fun LoadingPulse() {
    val transition = rememberInfiniteTransition(label = "pulse")
    val alpha by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(750), repeatMode = RepeatMode.Reverse,
        ),
        label = "alpha",
    )
    // Pick the most-informative label available:
    //   1. LiveStatus.message  → "Fetching streams…", "Reconnecting… (3/25)",
    //                            "Switching to Foxny Usa for this event…", etc.
    //   2. plain "Starting…"    → fallback for VOD paths and the very-first
    //                            frames before any stage has posted.
    val liveMsg by com.moviebox.tv.data.live.LiveStatus.message.collectAsState()
    val label = liveMsg ?: "Starting…"
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Lottie dot-pulse in brand green replaces the Material spinner —
        // matches the smooth feel of MovieWay's player loader.
        com.moviebox.tv.ui.components.LottieLoader(size = 72.dp)
        Text(
            label,
            color = Color.White.copy(alpha = alpha),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            textAlign = androidx.compose.ui.text.style.TextAlign.Center,
        )
    }
}

@Composable
private fun Dropdown(
    label: String,
    options: List<Pair<String, String>>,
    modifier: Modifier = Modifier,
    onInteract: () -> Unit = {},
    onPick: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    Box {
        Box(
            modifier
                .onFocusChanged { if (it.isFocused) onInteract(); focused = it.isFocused }
                .clip(RoundedCornerShape(16.dp))
                .then(if (focused) Modifier.border(2.5.dp, Color.White, RoundedCornerShape(16.dp)) else Modifier)
                .background(if (focused) Color(0xAA000000) else Color(0x55000000))
                .clickable(interactionSource = remember { MutableInteractionSource() }, indication = ownFocusIndication()) { onInteract(); open = true }.padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Text(label, color = Color.White, fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (text, value) ->
                DropdownMenuItem(text = { Text(text) },
                    modifier = Modifier.tvFocusRing(androidx.compose.ui.graphics.RectangleShape, scaleOnFocus = 1f, inside = true), onClick = {
                    onPick(value); open = false
                })
            }
        }
    }
}

@Composable
private fun CircleBtn(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    modifier: Modifier = Modifier,
    onInteract: () -> Unit = {},
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    Box(
        modifier
            .onFocusChanged { if (it.isFocused) onInteract(); focused = it.isFocused }
            .size(40.dp).clip(CircleShape)
            .then(if (focused) Modifier.border(2.5.dp, Color.White, CircleShape) else Modifier)
            .background(if (focused) Color(0xAA000000) else Color(0x55000000))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = ownFocusIndication()) { onInteract(); onClick() },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = Color.White, modifier = Modifier.size(22.dp)) }
}

@Composable
private fun VideoPlayer(
    /** Treat [mediaUrl] as HLS even when its path doesn't look like one. */
    forceHls: Boolean = false,
    mediaUrl: String,
    /** Headers this stream's CDN requires (Referer/Origin). See [StreamHeaders]. */
    headers: Map<String, String> = emptyMap(),
    /** Download the next chunks side by side (see [VodPrefetch]). */
    prefetchAhead: Boolean = false,
    captions: List<CaptionTrack>,
    contentKey: String,
    onEnded: () -> Unit,
    onControlsVisible: (Boolean) -> Unit,
    onBuffering: (Boolean) -> Unit,
    onPlayingChanged: (Boolean) -> Unit,
    /** Fires exactly once per prepare cycle when ExoPlayer has decoded and
     *  drawn the first video frame. Used by the parent to dismiss the
     *  fullscreen "Loading…" overlay — we don't dismiss on STATE_READY alone
     *  because that fires before any pixel is on the surface; the user
     *  briefly sees "Loading" text over a video that's actually playing. */
    onFirstFrame: () -> Unit = {},
    /** The player's tracks changed (known, or a different audio track was
     *  picked): for the audio menu and the language check. */
    onTracks: (androidx.media3.common.Tracks) -> Unit = {},
    /** Hand the underlying ExoPlayer back to PlayerScreen so the custom
     *  controls overlay can read currentPosition for the scrubber and seek. */
    onExoReady: (androidx.media3.common.Player) -> Unit = {},
    /** Live-stream resilience — emit a short message (or null to clear) when
     *  the tracker forces a bitrate drop or re-prepares the source. */
    onStabilising: (String?) -> Unit = {},
    /** If a decoder/render error fires, ask the VM to drop one quality notch. */
    tryDowngrade: () -> Boolean = { false },
    /** Last-resort VOD stall recovery: re-resolve this title on another
     *  provider. Default no-op keeps other call sites unchanged. */
    onVodFailover: () -> Unit = {},
    /** Re-resolve the current title (fresh stream URL) and resume at the
     *  given position. Used when a VOD stream expires mid-playback. */
    onReloadStream: (Long) -> Unit = {},
    resumeMs: Long,
    onProgress: (Long, Long) -> Unit,
    defaultSubtitleLang: String,
    resizeMode: Int,
    isLive: Boolean,
    /** Called when a live HLS stream errors fatally (token expiry, upstream
     *  offline, etc). Distinct from VOD, where we try downgrading quality. */
    /** Live-only callback fired when ExoPlayer cannot make progress
     *  (Source error, silent freeze, etc.). The outer layer decides
     *  whether we re-prepare in place (return true) or have already
     *  initiated a different recovery — typically the WebView fallback
     *  after the in-place retry has failed too many times — in which
     *  case the player should NOT call prepare() (return false). */
    onLiveError: (String) -> Boolean = { true },
    /** The upstream answered 5xx — it is refusing to serve, not glitching.
     *  Lets the caller fail over to another feed instead of re-preparing the
     *  same dead source three times first. */
    onLiveSourceDown: () -> Unit = {},
    /** How long to wait before the next in-place retry, asked right after
     *  [onLiveError]: retries that keep failing slow down instead of asking
     *  the source again every few seconds. */
    liveRetryDelayMs: () -> Long = { 0L },
    /** Permanent error that the native HLS path can never recover from
     *  for this specific stream (e.g. AUDIO_TRACK_INIT_FAILED on a
     *  channel whose audio sample-rate the device's AudioTrack rejects).
     *  Caller is expected to switch transports immediately (force-fall
     *  to the WebView player) rather than burn the resilience cascade
     *  on errors that will recur every re-prepare. */
    onFatalLiveError: () -> Unit = {},
    /** When true, ExoPlayer is built with the FFmpeg-preferred renderer
     *  factory — software decode — to sidestep a hardware codec that
     *  flaps on the current channel's content. See [LiveCodecFlapDetector]. */
    preferSoftwareDecoder: Boolean = false,
    /** When true, tunneling is disabled even on live. Used for channels
     *  whose audio sample rate (24 kHz football streams) crashes
     *  AudioTrack under tunneling — tunneling bypasses the AudioSink's
     *  SonicAudioProcessor 48 kHz resample. With it off the resample
     *  chain runs and AudioTrack opens normally. See
     *  [MainViewModel.disableTunnelingFor]. */
    noTunneling: Boolean = false,
    /** Fired when [LiveCodecFlapDetector] sees the hardware decoder
     *  being torn down + rebuilt too often on a live stream. */
    onCodecFlapping: () -> Unit = {},
    /** Fired when this feed is measurably heavier than the connection. */
    /** The feed cannot keep up. [urgent] when playback has actually
     *  stalled, as opposed to a pre-emptive thin-buffer check. */
    onBandwidthBound: (urgent: Boolean) -> Unit = {},
    /** The live feed plays badly in a way no connection can fix (its audio
     *  timing is broken). [why] is said to the viewer. */
    onFeedBroken: (why: String) -> Unit = {},
    /** The live player is stuck and re-preparing it in place didn't help.
     *  Returns true when the channel is being started again from scratch. */
    onLiveStuck: (reason: String) -> Boolean = { false },
    /** Bumped when the internet comes back after an outage: a live player
     *  that is waiting (error) or stalled starts again now. */
    netBackTick: Int = 0,
    /** Fired the first time AUDIO_TRACK_INIT_FAILED hits on a live
     *  channel. Caller is expected to mark the channel as needing
     *  tunneling OFF and bump a rebuild revision; the next prepare
     *  routes audio through the AudioSink's resample chain. Returns
     *  true if a no-tunneling retry is being scheduled (so the player
     *  skips the WebView fast-path), false if the channel was already
     *  marked and we should give up to WebView. */
    onAudioTrackInitFailed: () -> Boolean = { false },
    title: String,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val endedState = rememberUpdatedState(onEnded)
    val visibilityState = rememberUpdatedState(onControlsVisible)
    val bufferingState = rememberUpdatedState(onBuffering)
    val playingState = rememberUpdatedState(onPlayingChanged)
    val firstFrameState = rememberUpdatedState(onFirstFrame)
    val tracksState = rememberUpdatedState(onTracks)
    val downgradeState = rememberUpdatedState(tryDowngrade)
    val failoverState = rememberUpdatedState(onVodFailover)
    val reloadState = rememberUpdatedState(onReloadStream)
    val progressState = rememberUpdatedState(onProgress)
    val liveErrorState = rememberUpdatedState(onLiveError)
    val sourceDownState = rememberUpdatedState(onLiveSourceDown)
    val liveRetryDelayState = rememberUpdatedState(liveRetryDelayMs)
    val retryHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    val fatalLiveState = rememberUpdatedState(onFatalLiveError)
    val stabilisingState = rememberUpdatedState(onStabilising)
    val feedBrokenState = rememberUpdatedState(onFeedBroken)
    val liveStuckState = rememberUpdatedState(onLiveStuck)
    val prefetchState = rememberUpdatedState(prefetchAhead)
    // Live audio re-alignments (see onAudioSinkError below), per channel.
    val audioJumps = remember { mutableListOf<Long>() }
    // ...and the big ones (a visible skip), over a longer window.
    val bigAudioJumps = remember { mutableListOf<Long>() }
    val lastUnderrunLogAt = remember { mutableStateOf(0L) }
    val feedBrokenReported = remember { mutableStateOf(false) }
    // The polling loop below is keyed on Unit, so it must read the title
    // through this or the phone keeps showing the episode the player
    // opened on after an auto-advance.
    val titleState = rememberUpdatedState(title)
    // Track BehindLiveWindow recovery timestamps per-channel-session.
    // remember(mediaUrl) means this resets when the user switches
    // channels, so a previous channel's rotting manifest doesn't
    // count against a freshly-played one.
    val behindLiveWindow = remember(mediaUrl) { mutableListOf<Long>() }
    // Track deep "hard stall" recoveries (the player fell tens of seconds
    // behind the window because segments couldn't download). Repeated
    // hard stalls = the channel's bitrate exceeds the connection. When the
    // BLW cascade then escalates, we use this to tell a BANDWIDTH problem
    // apart from a manifest-window problem: bandwidth → show a hint and
    // keep recovering natively (WebView needs the SAME bandwidth + has ads
    // — bouncing there is pointless); manifest-window → WebView as before.
    val bandwidthStalls = remember(mediaUrl) { mutableListOf<Long>() }
    // Stall-detection state for the per-second tick. stallLastPos is
    // the last observed currentPosition; stallSameSince is when it
    // first stopped advancing. Both reset per channel session.
    var stallLastPos by remember(mediaUrl) { mutableStateOf(Long.MIN_VALUE) }
    var stallSameSince by remember(mediaUrl) { mutableStateOf(0L) }
    // Deep-stall re-prepares since the live player last played; a second
    // one means re-preparing in place doesn't help (see onLiveStuck).
    var stuckRecoveries by remember(mediaUrl) { mutableStateOf(0) }
    var liveOffsetLogTick by remember(mediaUrl) { mutableStateOf(0) }
    // VOD stall watchdog state (see the else-branch of the 1 s tick).
    var vodStallLastPos by remember(mediaUrl) { mutableStateOf(Long.MIN_VALUE) }
    var vodStallSince by remember(mediaUrl) { mutableStateOf(0L) }
    var vodStallStrikes by remember(mediaUrl) { mutableStateOf(0) }
    // Set once real playback begins; gates the stall watchdog so startup
    // buffering can never be mistaken for a stall.
    var vodEverPlayed by remember(mediaUrl) { mutableStateOf(false) }
    // Start watchdog: when this stream began trying to start, when it last
    // loaded anything, and how far it had got. See the VOD tick.
    var vodStartAt by remember(mediaUrl) { mutableStateOf(0L) }
    var vodStartProgressAt by remember(mediaUrl) { mutableStateOf(0L) }
    var vodStartBuffered by remember(mediaUrl) { mutableStateOf(Long.MIN_VALUE) }
    var vodStartGaveUp by remember(mediaUrl) { mutableStateOf(false) }
    // One-shot per channel: have we made the tunneling decision once the
    // real video frame rate is known? See the frame-rate check in the
    // per-second tick. Resets per channel so each stream is evaluated on
    // its own frame rate.
    var tunnelingDecided by remember(mediaUrl) { mutableStateOf(false) }
    // Set true when a sub-60fps live stream is detected: switch the video
    // surface from SurfaceView to TextureView. On this 60Hz-locked TCL,
    // SurfaceView throttles non-tunneled 50fps to ~7fps and tunneled
    // 50fps slow-motions; the TextureView (GPU compositor) presents the
    // full frame rate at correct speed. Resets per channel.
    // Default to TextureView when the channel is on the no-tunneling list.
    // Reason: tunneling was enabled in the first place because SurfaceFlinger
    // throttles the BLAST surface to ~31 fps for 60fps live on this TCL panel
    // (user-visible as dark/choppy video). With tunneling forcibly OFF for
    // 24 kHz audio channels (FOX USA), we MUST also avoid SurfaceView or the
    // video composites at the same ~31 fps SurfaceFlinger limit → user saw
    // "audio works, video black" after v0.1.107's prepare-after-rebuild
    // fix landed. TextureView (GPU compositor) sidesteps that limit.
    var useTextureView by remember(mediaUrl, noTunneling) {
        mutableStateOf(noTunneling)
    }
    var lastKey by remember { mutableStateOf<String?>(null) }
    var lastUrl by remember { mutableStateOf<String?>(null) }
    val liveState = rememberUpdatedState(isLive)

    // Live-stream resilience tracker. Kept outside ExoPlayer.Listener so the
    // listener block stays clean; the listener just feeds it events.
    val resilience = remember(isLive) { LiveResilience() }
    // Catches the "silent freeze" case where ExoPlayer stays in READY or
    // BUFFERING with playWhenReady=true but currentPosition stops
    // advancing — no Source error, no STATE_ENDED, so none of the other
    // recovery paths trigger. Ticks every 2 s while live playback is
    // active; fires recovery after 20 s of no position progress.
    val freezeWatchdog = remember(isLive) { LiveFreezeWatchdog() }
    // Hardware-decoder flap detector. Counts decoder-init events; when
    // they cluster (≥8 in 12 s), we know the Realtek/AML SoC is reading
    // every segment boundary as a format change and we should switch
    // to the software (FFmpeg) renderer for this channel.
    val flapDetector = remember(isLive) { LiveCodecFlapDetector() }
    // VOD slow-motion detector. ExoPlayer reports dropped video frames via
    // AnalyticsListener; if sustained drops exceed ~12% over an 8s window
    // the hardware decoder can't keep up with the chosen variant — fire
    // tryDowngrade() and announce it. Reset per-content via the
    // LaunchedEffect(contentKey) further down.
    val vodDrops = remember(isLive) { VodFrameDropTracker() }
    // Track selector shared between the player and the resilience logic —
    // Set true after we've retried a VOD prepare with the audio renderer
    // disabled, in response to a decoder failure on the audio track
    // (broken AAC container metadata, unsupported multichannel format,
    // etc.). Guards against a decoder-fail retry loop — we only attempt
    // the video-only fallback once per play. Reset on mediaUrl change so
    // a movie switch gets a fresh chance at audio.
    val audioDisabled = remember { mutableStateOf(false) }
    // One shot at "try a different quality" before muting the film, so a
    // variant whose audio ALSO fails can't ping-pong between qualities.
    val audioQualityTried = remember { mutableStateOf(false) }
    // Re-resolves since the last rendered frame. A source whose fresh links
    // fail the same way would otherwise be re-resolved forever.
    val reloadsSinceFrame = remember { mutableStateOf(0) }
    LaunchedEffect(mediaUrl) {
        audioDisabled.value = false
        synchronized(audioJumps) { audioJumps.clear() }
        synchronized(bigAudioJumps) { bigAudioJumps.clear() }
        feedBrokenReported.value = false
    }

    // resilience uses it to cap max bitrate after repeated stalls.
    val trackSelector = remember(isLive, noTunneling) {
        androidx.media3.exoplayer.trackselection.DefaultTrackSelector(context).apply {
            // Tunneled video — only for live, and only when not on the
            // no-tunneling list. SurfaceFlinger on this TCL panel was
            // composing the BLAST surface at ~31 fps even though the
            // source is 59.94 fps; result was the codec dropping ~32
            // frames/sec at render and the user seeing 1 fps choppy
            // video they perceived as "the stream is reconnecting".
            // Tunneling pipes codec output past SurfaceFlinger straight
            // to the display, which is the path TCL/Realtek actually
            // optimize for live TV. VOD doesn't show the symptom (24/30
            // fps source composites cleanly under SurfaceFlinger), so
            // leave it off there.
            // The noTunneling param disables it even on live for channels
            // whose audio sample rate (24 kHz football) crashes
            // AudioTrack under tunneling — see VideoPlayer's docstring.
            // Default audio to English. aoneroom VOD files are often
            // MULTI-audio (they bundle English + a regional dub — Spanish,
            // Portuguese — in one MP4), and without a language preference
            // ExoPlayer's DefaultTrackSelector picks whichever track the
            // container lists first. That order varies per file, which is
            // exactly the "episode 1 English, episode 2 Spanish" shift the
            // user reported. Preferring English (+ common variants) makes
            // the selector lock onto the English track when one exists,
            // and degrade gracefully (pick whatever's available) when it
            // doesn't — setPreferredAudioLanguages is a preference, not a
            // hard filter. Applied to live too; live streams are almost
            // always single-audio so it's a harmless no-op there.
            parameters = buildUponParameters()
                .setPreferredAudioLanguages("en", "eng", "en-US")
                .setTunnelingEnabled(isLive && !noTunneling)
                .apply {
                    // Cap the live rendition. Measured on this box, same
                    // channel, minutes apart: the 1280x720 @ 1620 kbps rung
                    // held a 24 s buffer with 1 rebuffer, while the
                    // 1920x1080 @ 9000 kbps rung starved (avg 1576 ms
                    // buffer, 7 rebuffers in 2 min) and froze constantly.
                    // The panel is 60 Hz-locked and the box is memory- and
                    // throughput-tight; 9 Mbps of 1080p59.94 is simply more
                    // than this hardware sustains over this link.
                    //
                    // These are SOFT constraints — DefaultTrackSelector
                    // exceeds them rather than failing when a channel
                    // offers nothing lighter (plenty are 1080p-only), so a
                    // single-rendition channel still plays.
                    if (isLive) {
                        setMaxVideoSize(LIVE_MAX_W, LIVE_MAX_H)
                        setMaxVideoBitrate(LIVE_MAX_BITRATE)
                    }
                }
                .build()
        }
    }

    // CRITICAL: noTunneling is in the remember key. Without it, when
    // v0.1.103's onAudioTrackInitFailed → markChannelNeedsNoTunneling
    // fired, the trackSelector was recreated (it IS keyed on noTunneling)
    // but `exo` kept the OLD trackSelector with tunneling=on. The rebuild
    // looked like it ran in the logs but the player wasn't actually
    // remade — next prepare hit the same 24 kHz AudioTrack crash → black
    // screen. Including noTunneling here forces a fresh ExoPlayer with
    // the new tunneling-off track selector when the channel is marked.
    val exo = remember(isLive, preferSoftwareDecoder, noTunneling) {
        // Live streams (public CDN, CORS open, no auth) want a CLEAN factory —
        // injecting the MovieBox Referer would either be ignored or rejected.
        // VOD reuses the header-injecting factory the rest of the app relies on.
        // Live HLS: OkHttpDataSource with HTTP/1.1 forced. We previously tried
        // OkHttp with its default protocol list [H2, H1] — froze on the TCL
        // TV's TLS stack during HTTP/2 ALPN negotiation. Forcing HTTP/1.1
        // sidesteps that path entirely while still getting OkHttp's
        // connection pool + keep-alive (the actual win vs DefaultHttpDataSource,
        // which goes through Android's java.net.HttpURLConnection and pays a
        // fresh handshake more often than the browser does).
        val httpFactory = if (isLive) {
            // 30 s read: the proxy sends nothing until a disguised chunk is
            // whole, and it may spend up to 26 s on one (a stalled connection,
            // then pieces). Giving up sooner only made the player ask again.
            val ok = okhttp3.OkHttpClient.Builder()
                .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
                .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                .retryOnConnectionFailure(true)
                .build()
            androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(ok)
                .setUserAgent(
                    "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                )
        } else {
            // Per-stream headers: several providers' CDNs 404/403 without the
            // exact Referer that came back with the stream (vidnest returns a
            // different one per sub-server). The factory is built once inside
            // this remember, so it reads StreamHeaders at createDataSource
            // time rather than capturing a snapshot — HLS makes a new data
            // source per segment, so each one picks up the current values.
            // Chunks VodPrefetch fetched ahead are read from it; its own
            // downloads come through [direct], the same stack and headers.
            val delegate = DefaultHttpDataSource.Factory()
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(15_000)
                .setReadTimeoutMs(20_000)
                .setUserAgent(
                    "Mozilla/5.0 (Linux; Android 12) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
                )
            val direct = {
                delegate.setDefaultRequestProperties(
                    Constants.mediaHeadersFor(StreamHeaders.current),
                )
                delegate.createDataSource()
            }
            object : androidx.media3.datasource.HttpDataSource.Factory {
                override fun setDefaultRequestProperties(
                    defaultRequestProperties: MutableMap<String, String>,
                ) = apply { delegate.setDefaultRequestProperties(defaultRequestProperties) }

                override fun createDataSource(): androidx.media3.datasource.HttpDataSource =
                    PrefetchingDataSource(direct(), direct)
            }
        }
        // Live tuning: keep the latency tight to ~12s but allow a real cushion
        // so a momentary network dip doesn't pause playback. Numbers in ms:
        //   minBuffer  / maxBuffer  / bufferForPlayback / bufferForPlaybackAfterRebuffer
        val loadControl = if (isLive) {
            // v0.1.44 — REAL fix for the stop/recover loop. The previous
            // 45/90/10/3 numbers were impossible for dlhd live: the
            // manifest window is ~24 s of content, but we were trying
            // to buffer 45–90 s. ExoPlayer was constantly fighting to
            // pre-load segments it couldn't actually get, and the 10 s
            // bufferForPlayback meant every recovery paused for ten
            // wallclock seconds even after the codec already had a
            // frame ready.
            //
            // v0.1.56 — tuned for high-bitrate single-variant streams
            // (FOX USA 720p60 @ 3.23 Mbps) on a marginal connection. The
            // governing lever is LIVE_TARGET_OFFSET_MS (now 15s) which
            // caps how much we can buffer ahead; these durations let
            // ExoPlayer actually FILL that cushion:
            //   minBuffer 12 s           — try to keep 12s of video ahead
            //   maxBuffer 24 s           — = the full manifest window;
            //                              the offset caps the real value
            //   bufferForPlayback 2 s    — start with a small cushion
            //   bufferAfterRebuffer 2 s  — after a starve, wait for 2s of
            //                              video before resuming so we
            //                              don't immediately re-starve
            //
            // The deeper cushion is what rides out the network dips that
            // were starving the video sample queue while audio kept
            // playing. Recovery-after-BLW prepare() still resumes fast.
            // v0.1.59: minBuffer 12→15, start/rebuffer 2→3s. Marginal-
            // bandwidth channels do better starting with a bigger cushion
            // and waiting a touch longer after a stall before resuming, so
            // they don't immediately re-starve. minBuffer is capped in
            // practice by the 18s live offset.
            DefaultLoadControl.Builder()
                // args = (minBuffer, maxBuffer, bufferForPlayback, bufferAfterRebuffer)
                //   minBuffer 22 s          — steady-state cushion. Bumped
                //                             from 15 s after logs showed
                //                             xameleon inner-playlist fetches
                //                             occasionally take 3-4 s (vs
                //                             typical 180-500 ms). A 15 s
                //                             cushion would drain during
                //                             those stalls; 22 s absorbs
                //                             the worst-observed hiccup with
                //                             headroom. Live-edge target is
                //                             also bumped in lockstep (see
                //                             LIVE_TARGET_OFFSET_MS).
                //   maxBuffer 30 s          — matched to the live-edge
                //                             window we can actually hold.
                //   bufferForPlayback 1.5 s — start decoding after ~half a
                //                             segment. Cuts tap → picture.
                //   bufferAfterRebuffer 5 s — after a starve, wait 5 s of
                //                             video before resuming. Was
                //                             3 s but the CDN's 3-4 s stalls
                //                             kept re-triggering rebuffer
                //                             before the buffer had actually
                //                             recovered.
                // 2026-10-07: 22/30 s -> 40/60 s, with a 48 MB byte ceiling.
                // The loader can never get ahead of the live edge, so these
                // only matter when the source gives us MORE than real time —
                // and some do it in bursts: Nicktoons ran at 0.62-0.76x real
                // time for minutes (measured from a PC, independent of the
                // TV), its lag swinging 10-35 s, then published the backlog
                // at once. A 30 s cap threw that burst away; banking it is
                // what carries playback through the next slow stretch.
                // 48 MB = ~87 s at 4.4 Mbps, ~28 s at 13.8 Mbps, well inside
                // the TV's 192 MB heap.
                //
                // bufferAfterRebuffer 5 s -> 10 s, same day. A stall at the
                // live edge means the SOURCE is behind, and resuming on one
                // 5 s segment just stalls again on the next late one: that
                // was the "plays, freezes, plays" cycle — 10 freezes in 90 s
                // while Nicktoons ran slow, then 20 clean minutes. Waiting
                // for two segments halves the freezes and leaves twice the
                // cushion for the next slow stretch. DefaultLoadControl caps
                // this at half the live target (18 s hold-back -> 9 s), so
                // short windows can never wait longer than they hold.
                .setBufferDurationsMs(40_000, 60_000, 1_500, 10_000)
                .setTargetBufferBytes(48 * 1024 * 1024)
                .setPrioritizeTimeOverSizeThresholds(false)
                .setBackBuffer(0, false)
                .build()
        } else {
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(30_000, 120_000, 2_500, 5_000)
                .build()
        }
        val dataSourceFactory = DefaultDataSource.Factory(context, httpFactory)
        val sourceFactory = if (isLive) {
            // Explicit HLS factory: dlhd.pk streams are .m3u8 but Media3's
            // type sniffer is occasionally wrong on signed-token URLs.
            // Custom LoadErrorHandlingPolicy: Media3's default gives up after
            // 3 retries on a chunk failure, which over real Wi-Fi means a
            // single dropped segment cascades into a Source error and the
            // user sees "Reconnecting…" → bounce. 6 retries with a longer
            // backoff floor lets the LiveStreamProxy's own 3-retry budget
            // (200/400/800 ms) compose nicely — combined we tolerate ~5 s of
            // intermittent network trouble before the source-error path is
            // reached.
            HlsMediaSource.Factory(dataSourceFactory)
                // Read the actual media before preparing, rather than
                // trusting the playlist's CODECS attribute.
                //
                // Chunkless preparation builds the track list from what the
                // master playlist CLAIMS. When the claim stops matching the
                // media — which is routine on these relays, where the
                // provider switches encoder at an ad break or a feed change —
                // the player cannot attach to the new video and dies with
                // "Unable to bind a sample queue to TrackGroup with MIME type
                // video/…". Seen twice inside a minute on Canal+ Foot France
                // (2026-09-19), each time surfacing as a freeze and a reload.
                // Its declaration came from upstream there; for the feeds
                // whose master carries no STREAM-INF at all we invent one
                // (see LiveStreamProxy.handleMaster), which is the same bet
                // with worse odds. Preparing from the chunk costs a fraction
                // of a second at start and makes a mid-stream format change
                // survivable instead of fatal.
                .setAllowChunklessPreparation(false)
                // Patience with a playlist that stops changing. Media3 gives
                // up after 3.5 target durations (~18 s at 5 s chunks) and
                // throws PlaylistStuckException, which reloads the stream and
                // throws away the cushion. Sources pause 9-27 s routinely
                // (four feeds measured 2026-10-24) and then carry on; a 26 s
                // pause on TNT Sports 1 UK ended in a reload and a switch to
                // a worse feed. Waiting lets the picture resume where it was,
                // the pause's delay kept as cushion (the proxy keeps ~60 s of
                // chunks behind the source's window for exactly this).
                .setPlaylistTrackerFactory { dsf, policy, parsers ->
                    androidx.media3.exoplayer.hls.playlist.DefaultHlsPlaylistTracker(
                        dsf, policy, parsers, LIVE_PLAYLIST_STUCK_TARGETS,
                    )
                }
                .setLoadErrorHandlingPolicy(
                    object : androidx.media3.exoplayer.upstream
                        .DefaultLoadErrorHandlingPolicy() {
                        override fun getMinimumLoadableRetryCount(dataType: Int): Int = 6
                        override fun getRetryDelayMsFor(
                            loadErrorInfo: androidx.media3.exoplayer.upstream
                                .LoadErrorHandlingPolicy.LoadErrorInfo,
                        ): Long {
                            val attempts = loadErrorInfo.errorCount
                            // A 404 gets a SHORT, BOUNDED retry — not the
                            // escalating budget below. The comment under
                            // isEligibleForFallback assumes a 404 is a
                            // transient edge-desync that resolves on the next
                            // attempt; on volder.timst.cfd it usually is not.
                            // Telemetry caught 50 error events covering just
                            // TWO segment URLs — the player re-asking for the
                            // same dead chunks ~25 times each, riding
                            // 1+2+4+8+8+8s of backoff ≈ 31 s of frozen picture
                            // before giving up. That is the "TV just freezes
                            // while streaming" report.
                            //
                            // Two quick retries cover the genuine desync case
                            // (the segment lands within a few hundred ms if it
                            // is coming at all); past that, returning
                            // TIME_UNSET stops the retry so the player can move
                            // on to the next segment instead of staring at a
                            // chunk that will never exist. Worst case is now
                            // ~0.6 s, not ~31 s.
                            val cause = loadErrorInfo.exception
                            val is404 = cause is androidx.media3.datasource
                                .HttpDataSource.InvalidResponseCodeException &&
                                cause.responseCode == 404
                            if (is404) {
                                return if (attempts <= 2) 300L else C.TIME_UNSET
                            }
                            // 1s, 2s, 4s, 8s, 8s, 8s — caps at 8s so we
                            // don't sit on a single dead chunk forever.
                            return (1000L shl (attempts - 1).coerceAtMost(3))
                                .coerceAtMost(8_000L)
                        }
                        override fun isEligibleForFallback(
                            exception: java.io.IOException,
                        ): Boolean {
                            // Media3's default treats 404/410 as fallback-eligible,
                            // which for a single-source live stream means the source
                            // dies immediately instead of using the 6-retry budget
                            // above. On DADDY LIVE CDNs a 404 on a manifest-advertised
                            // segment is almost always a transient edge-desync
                            // (the manifest was refreshed before the segment
                            // propagated to this edge). Force the retry path — by
                            // the time attempt 2 fires (1 s later) the segment
                            // usually resolves. Keep default fallback behavior
                            // for 403 (rate-limit / geo-block — sibling really
                            // does help) and 5xx / timeouts (upstream degraded
                            // — LiveStreamProxy rotates to a sibling).
                            if (exception is androidx.media3.datasource
                                    .HttpDataSource.InvalidResponseCodeException) {
                                val code = exception.responseCode
                                if (code == 404 || code == 410) return false
                            }
                            return super.isEligibleForFallback(exception)
                        }
                    }
                )
        } else {
            // For VOD: route DASH (.mpd) manifests through DashMediaSource and
            // everything else through the default factory. aoneroom's
            // high-quality movie streams come as DASH (the subject/play
            // response's `dash[0].url` points at h5-api.aoneroom.com/playstream.mpd);
            // without this branch ExoPlayer would treat the manifest as MP4 and
            // fail to start. The DefaultMediaSourceFactory below handles plain
            // MP4 + everything else.
            object : androidx.media3.exoplayer.source.MediaSource.Factory {
                private val dash = androidx.media3.exoplayer.dash.DashMediaSource
                    .Factory(dataSourceFactory)
                private val default = DefaultMediaSourceFactory(dataSourceFactory)
                private fun isDash(uri: android.net.Uri): Boolean {
                    val path = uri.path?.lowercase().orEmpty()
                    return path.endsWith(".mpd") || path.contains("playstream.mpd")
                }
                override fun getSupportedTypes(): IntArray =
                    (default.supportedTypes.toList() +
                        dash.supportedTypes.toList()).toIntArray()
                override fun setDrmSessionManagerProvider(
                    p: androidx.media3.exoplayer.drm.DrmSessionManagerProvider,
                ): androidx.media3.exoplayer.source.MediaSource.Factory {
                    dash.setDrmSessionManagerProvider(p); default.setDrmSessionManagerProvider(p); return this
                }
                override fun setLoadErrorHandlingPolicy(
                    p: androidx.media3.exoplayer.upstream.LoadErrorHandlingPolicy,
                ): androidx.media3.exoplayer.source.MediaSource.Factory {
                    dash.setLoadErrorHandlingPolicy(p); default.setLoadErrorHandlingPolicy(p); return this
                }
                override fun createMediaSource(
                    mediaItem: MediaItem,
                ): androidx.media3.exoplayer.source.MediaSource {
                    // ALWAYS go through the default factory when the item has
                    // sideloaded subtitles: DashMediaSource.Factory ignores
                    // them, so a DASH stream lost every caption track. The
                    // MediaItem now declares APPLICATION_MPD, which the default
                    // factory routes to DASH itself — and it wraps the result in
                    // a MergingMediaSource carrying the subtitles.
                    val uri = mediaItem.localConfiguration?.uri
                    val hasSubs = mediaItem.localConfiguration
                        ?.subtitleConfigurations?.isNotEmpty() == true
                    return if (uri != null && isDash(uri) && !hasSubs)
                        dash.createMediaSource(mediaItem)
                    else default.createMediaSource(mediaItem)
                }
            }
        }
        // Renderer factory: when [preferSoftwareDecoder] is set (the SoC
        // flapped on this channel earlier in the session), filter the
        // MediaCodec selector down to software-only decoders. Every
        // Android device ships built-in C2 software decoders
        // (c2.android.avc.decoder for H.264, c2.android.hevc.decoder for
        // HEVC, etc.) — no extra .so files needed. They're slower than
        // hardware but tolerate segment-boundary format hints without
        // tearing the codec down, which was the Realtek failure mode.
        // ffmpeg renderers for live, but AUDIO ONLY.
        //
        // We use nextlib's NextRenderersFactory for its ffmpeg AAC audio
        // decoder: the platform AAC decoder on this TCL refuses to open
        // AudioTrack for 24 kHz stereo (FOX USA / FOXNY USA), while ffmpeg
        // decodes + resamples to 48 kHz which AudioTrack accepts.
        //
        // REGRESSION FIX (v0.1.62): the factory ALSO ships an ffmpeg
        // *video* renderer, and EXTENSION_RENDERER_MODE_PREFER made
        // ExoPlayer prefer it over the hardware decoder for EVERY live
        // stream. Software-decoding a 1080p50 channel (BBC One UK) caps
        // at ~8 fps — which is exactly the "slow motion / sluggish" the
        // user saw, and a regression from when v0.1.42 added the audio
        // fix. (The stream is fine — it plays perfectly in a browser.)
        // So we keep PREFER (ffmpeg audio wins, fixing FOX) but strip the
        // ffmpeg *video* renderer out of the list, so video always uses
        // the platform hardware decoder. Best of both: hardware video +
        // ffmpeg-fallback audio.
        val renderersFactory = if (isLive) {
            object : io.github.anilbeesetti.nextlib.media3ext.ffdecoder
                .NextRenderersFactory(context) {
                override fun buildVideoRenderers(
                    context: android.content.Context,
                    extensionRendererMode: Int,
                    mediaCodecSelector: androidx.media3.exoplayer.mediacodec
                        .MediaCodecSelector,
                    enableDecoderFallback: Boolean,
                    eventHandler: android.os.Handler,
                    eventListener: androidx.media3.exoplayer.video
                        .VideoRendererEventListener,
                    allowedVideoJoiningTimeMs: Long,
                    out: ArrayList<androidx.media3.exoplayer.Renderer>,
                ) {
                    super.buildVideoRenderers(
                        context, extensionRendererMode, mediaCodecSelector,
                        enableDecoderFallback, eventHandler, eventListener,
                        allowedVideoJoiningTimeMs, out,
                    )
                    // Drop the ffmpeg software video renderer — hardware
                    // MediaCodecVideoRenderer only.
                    val before = out.size
                    out.removeAll {
                        it is io.github.anilbeesetti.nextlib.media3ext
                            .ffdecoder.FfmpegVideoRenderer
                    }
                    android.util.Log.i(
                        "LiveDiag",
                        "RENDERERS removed ${before - out.size} ffmpeg video " +
                            "renderer(s); ${out.size} video renderer(s) left " +
                            "(hardware)",
                    )
                }

                // Strip FfmpegAudioRenderer when this channel hit the
                // 24 kHz AudioTrack crash. NextLib's FfmpegAudioRenderer
                // constructs its own AudioSink internally — bypasses the
                // buildAudioSink override that has SonicAudioProcessor in
                // its chain. Result: 24 kHz audio reaches AudioTrack at 24
                // kHz and the TV refuses to allocate the AudioTrack →
                // ERROR_CODE_AUDIO_TRACK_INIT_FAILED → black screen.
                // Stripping it forces the platform MediaCodecAudioRenderer
                // (which DOES use our buildAudioSink) → SonicAudioProcessor
                // resamples 24 → 48 → AudioTrack opens.
                // EXTENSION_RENDERER_MODE_OFF DOESN'T DO THIS for NextLib's
                // audio path; explicit removeAll after super does.
                override fun buildAudioRenderers(
                    context: android.content.Context,
                    extensionRendererMode: Int,
                    mediaCodecSelector: androidx.media3.exoplayer.mediacodec
                        .MediaCodecSelector,
                    enableDecoderFallback: Boolean,
                    audioSink: androidx.media3.exoplayer.audio.AudioSink,
                    eventHandler: android.os.Handler,
                    eventListener: androidx.media3.exoplayer.audio
                        .AudioRendererEventListener,
                    out: ArrayList<androidx.media3.exoplayer.Renderer>,
                ) {
                    super.buildAudioRenderers(
                        context, extensionRendererMode, mediaCodecSelector,
                        enableDecoderFallback, audioSink, eventHandler,
                        eventListener, out,
                    )
                    if (noTunneling) {
                        val beforeA = out.size
                        out.removeAll {
                            it is io.github.anilbeesetti.nextlib.media3ext
                                .ffdecoder.FfmpegAudioRenderer
                        }
                        android.util.Log.i(
                            "LiveDiag",
                            "RENDERERS noTunneling=true: removed " +
                                "${beforeA - out.size} ffmpeg audio renderer(s); " +
                                "${out.size} audio renderer(s) left (platform)",
                        )
                    }
                }

                // Universal audio-rate fix. Some live channels carry odd
                // sample rates (FOX USA = 24 kHz) that this TCL's AudioTrack
                // refuses to open — the failure cascaded to the WebView
                // fallback (ads). Instead, force a SonicAudioProcessor that
                // RESAMPLES everything to 48 kHz, which AudioTrack always
                // accepts. No per-channel logic, no WebView for audio:
                // every channel's audio is normalised to 48 kHz before it
                // reaches the device. Applies to BOTH the ffmpeg and the
                // platform audio renderer (they share this sink).
                override fun buildAudioSink(
                    context: android.content.Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): androidx.media3.exoplayer.audio.AudioSink {
                    val resampleTo48k = androidx.media3.common.audio
                        .SonicAudioProcessor().apply {
                            setOutputSampleRateHz(48_000)
                        }
                    return androidx.media3.exoplayer.audio.DefaultAudioSink
                        .Builder(context)
                        // Float output OFF: SonicAudioProcessor resamples
                        // 16-bit PCM; float output would bypass it. The
                        // resample-to-48k is what actually fixes the odd-
                        // rate AudioTrack failures, not float.
                        .setEnableFloatOutput(false)
                        .setEnableAudioTrackPlaybackParams(
                            enableAudioTrackPlaybackParams)
                        .setAudioProcessors(arrayOf(resampleTo48k))
                        .build()
                }
            }.setExtensionRendererMode(
                androidx.media3.exoplayer.DefaultRenderersFactory
                    .EXTENSION_RENDERER_MODE_PREFER,
            )
        } else {
            // VOD path — use the SAME nextlib renderers factory the live
            // path uses, so a movie whose audio track blows up the platform
            // AAC decoder (c2.android.aac) can fall through to ffmpeg's
            // AAC. Previously we constructed a bare DefaultRenderersFactory
            // here, which meant no fallback at all: Scary Movie (subject
            // 3994122036112146904) crashed with
            //   MediaCodecDecoderException: Decoder failed: c2.android.aac.decoder
            //   → ExoPlayer IllegalStateException in doSomeWork
            // and playback died before a single frame.
            //
            // setEnableDecoderFallback(true) tells ExoPlayer to try the
            // next matching decoder when the primary throws at runtime —
            // essential for the c2.android.aac → ffmpeg AAC transition
            // above. EXTENSION_RENDERER_MODE_PREFER makes ffmpeg the
            // preferred renderer only for formats the platform can't
            // reliably handle; well-behaved MP4/AAC content still plays
            // on the hardware path.
            // VOD gets the SAME ffmpeg-video strip the live path above does.
            // EXTENSION_RENDERER_MODE_PREFER makes ExoPlayer prefer ffmpeg's
            // SOFTWARE video renderer over the hardware decoder, which caps a
            // 1080p stream at a handful of fps — the "video plays in slow
            // motion / images tail behind the audio" report. Audio sounds fine
            // because only the video renderer falls behind. This was fixed for
            // live in v0.1.62 but VOD kept the plain factory; it stayed hidden
            // while movies were 720p MP4 and surfaced as soon as VOD served
            // 1080p HLS (measured droppedRatio ~0.30). Keep PREFER so the
            // ffmpeg AAC fallback still rescues c2.android.aac failures
            // (Scary Movie), and drop only the ffmpeg VIDEO renderer.
            object : io.github.anilbeesetti.nextlib.media3ext.ffdecoder
                .NextRenderersFactory(context) {
                override fun buildVideoRenderers(
                    context: android.content.Context,
                    extensionRendererMode: Int,
                    mediaCodecSelector: androidx.media3.exoplayer.mediacodec
                        .MediaCodecSelector,
                    enableDecoderFallback: Boolean,
                    eventHandler: android.os.Handler,
                    eventListener: androidx.media3.exoplayer.video
                        .VideoRendererEventListener,
                    allowedVideoJoiningTimeMs: Long,
                    out: ArrayList<androidx.media3.exoplayer.Renderer>,
                ) {
                    super.buildVideoRenderers(
                        context, extensionRendererMode, mediaCodecSelector,
                        enableDecoderFallback, eventHandler, eventListener,
                        allowedVideoJoiningTimeMs, out,
                    )
                    val before = out.size
                    out.removeAll {
                        it is io.github.anilbeesetti.nextlib.media3ext
                            .ffdecoder.FfmpegVideoRenderer
                    }
                    android.util.Log.i(
                        "VodDiag",
                        "RENDERERS removed ${before - out.size} ffmpeg video " +
                            "renderer(s); ${out.size} left (hardware)",
                    )
                }

                // The audio passes through SpeechTapSink unchanged; it keeps
                // a speech-energy reading per 50 ms that the subtitle check
                // lines the cues up against (SpeechTap.kt). Both the platform
                // and the ffmpeg audio renderer are built with this sink.
                override fun buildAudioSink(
                    context: android.content.Context,
                    enableFloatOutput: Boolean,
                    enableAudioTrackPlaybackParams: Boolean,
                ): androidx.media3.exoplayer.audio.AudioSink? =
                    super.buildAudioSink(
                        context, enableFloatOutput, enableAudioTrackPlaybackParams,
                    )?.let { SpeechTapSink(it) }
            }
                .setEnableDecoderFallback(true)
                .setExtensionRendererMode(
                    androidx.media3.exoplayer.DefaultRenderersFactory
                        .EXTENSION_RENDERER_MODE_PREFER,
                )
        }
        // (Live audio is now handled by the custom buildAudioSink above,
        // which resamples everything to 48 kHz — the float-output tweak
        // that used to live here is superseded by that and removed, since
        // SonicAudioProcessor needs 16-bit PCM, not float.)
        if (preferSoftwareDecoder) {
            renderersFactory.setMediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
                androidx.media3.exoplayer.mediacodec.MediaCodecUtil
                    .getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
                    .filter { !it.hardwareAccelerated }
            }
        } else if (isLive) {
            // Hardware-first selector. Default Media3 selector returned
            // c2.android.avc.decoder (Google's software AVC) for some live
            // channels (e.g. FOXNY USA 720p60) when tunneling was on, even
            // though the TCL Realtek hardware AVC decoder is present and
            // capable. The fallback happens because the hardware decoder
            // refused tunneling for that specific stream's CSD; the
            // selector then picked the next "tunneling-supporting" entry,
            // which on Android is always the software decoder. The result
            // was 720p60 software decode → MediaCodec::flush every 2 s and
            // ~600 dropped frames per minute (the user's "reconnecting"
            // complaint). Sort hardware-accelerated decoders first;
            // tunneling still applies if the chosen HW one supports it,
            // otherwise we get a non-tunneled HW decoder which is still
            // dramatically better than tunneled software.
            renderersFactory.setMediaCodecSelector { mimeType, requiresSecure, requiresTunneling ->
                androidx.media3.exoplayer.mediacodec.MediaCodecUtil
                    .getDecoderInfos(mimeType, requiresSecure, requiresTunneling)
                    .sortedByDescending { it.hardwareAccelerated }
            }
        }
        ExoPlayer.Builder(context, renderersFactory)
            .setMediaSourceFactory(sourceFactory)
            .setLoadControl(loadControl)
            .setTrackSelector(trackSelector)
            // Start ABR conservatively instead of trusting the LINK speed.
            // Measured on the TV: the local link reports ~10 Mbps, so ExoPlayer
            // opened an HLS ladder at the 720p rung — but provider CDNs that
            // lazily pull from origin deliver only ~0.5-1.7 Mbps on a title's
            // FIRST watch (warm segments then hit ~7.5). Starting high against
            // a cold origin starves the buffer into the freeze/"something went
            // wrong" failure. A low initial estimate makes the first rendition
            // a safe one; ExoPlayer's own measurements ramp it up within
            // seconds once segments start flowing.
            .setBandwidthMeter(
                androidx.media3.exoplayer.upstream.DefaultBandwidthMeter.Builder(context)
                    .setInitialBitrateEstimate(1_200_000L)
                    .build(),
            )
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .setWakeMode(androidx.media3.common.C.WAKE_MODE_NETWORK)
            .build()
            .apply { playWhenReady = true }
        // WAKE_MODE_NETWORK = partial wake lock + Wi-Fi lock held while
        // the player is playing. Released when the player is paused,
        // stopped, or destroyed. The wake lock counts as ongoing user
        // activity to Android's PowerManagerService, which prevents the
        // TV's DreamX bedtime / DayDream screensaver from triggering
        // mid-stream. FLAG_KEEP_SCREEN_ON (set in the outer PlayerScreen
        // DisposableEffect) handles the panel; the wake lock handles the
        // "should we start a Dream" check that fires independently.
    }

    // CRITICAL: include the same keys as `exo`'s remember(). When the
    // noTunneling rebuild fires, exo is recreated as a fresh instance —
    // but without these keys here, this effect won't re-run, so the new
    // exo never gets setMediaItem + prepare called on it. Result: rebuild
    // log fires, new player initialised, but no media source attached →
    // sits idle, no /inner polls, screen stays black. Was the v0.1.106
    // residual bug: audio strip ran correctly but playback never resumed.
    LaunchedEffect(mediaUrl, contentKey, preferSoftwareDecoder, noTunneling) {
        if (mediaUrl.isBlank()) return@LaunchedEffect
        // Next episode requested: the episode number (contentKey) changes at
        // once, its stream URL a moment later. Reloading the OLD URL under
        // the new key restarted the previous episode at its resume point,
        // and the new episode then "kept" that position as if only the
        // quality had changed: the next episode began mid-way whenever the
        // previous one had been resumed (measured: E2 started at 11:44,
        // E1's resume point). Wait for the new URL instead.
        if (!isLive && mediaUrl == lastUrl && contentKey != lastKey) return@LaunchedEffect
        val item = if (isLive) {
            // 12s target offset = our "head space" buffer behind the live edge.
            // ExoPlayer will resync toward this target after rebuffer events.
            MediaItem.Builder()
                .setUri(mediaUrl)
                .setMimeType(MimeTypes.APPLICATION_M3U8)
                .setLiveConfiguration(
                    // Target offset trimmed 22s → 10s and max 45s → 24s.
                    // dlhd publishes a typical 6-segment × 4 s = ~24 s
                    // manifest window; sitting 22 s back left only ~2 s
                    // of buffer to the back edge before BehindLiveWindow
                    // fired, and a maxOffset of 45 s allowed drift WELL
                    // past the manifest window length. Nick / kolis with
                    // ~1 s playlist fetches looped on this every 30-60 s
                    // — error, snap to default position (still old slow
                    // offset), drift again. New numbers keep us closer to
                    // the live edge so a slow CDN can't push us off the
                    // back. Also bump maxPlaybackSpeed to 1.10 so the
                    // player can speed up to catch up to live edge after
                    // a hiccup before falling out of the window.
                    // === Live playback strategy (v0.1.46, comprehensive) ===
                    //
                    // The dlhd manifest window is ~24 s of content. To
                    // play smoothly we need to sit at a stable offset
                    // from the live edge, never drift to either edge,
                    // and never slow down (slow motion is what you SEE;
                    // hitting the back edge is what you HEAR as a pause).
                    //
                    // Configuration (v0.1.56 — deeper for buffer cushion):
                    //   targetOffset = LIVE_TARGET_OFFSET_MS = 15 s.
                    //     Sits further behind the live edge so there's a
                    //     bigger video buffer to ride out network dips on
                    //     high-bitrate streams. The offset IS the cushion
                    //     cap (see the constant's doc).
                    //   minOffset = 10 s. Don't let the player speed up
                    //     past a 10s cushion — that's the whole point.
                    //   maxOffset = 22 s. Within the 24 s window, 2 s of
                    //     hard back-edge margin (the proactive seek at
                    //     DRIFT_DANGER_MS = 4.5 s from the back edge fires
                    //     well before this).
                    //   minPlaybackSpeed = 1.0 (DON'T slow down — slow
                    //     motion is more visible than a small drift).
                    //   maxPlaybackSpeed = 1.08 (gentle catch-up — lower
                    //     than before so it doesn't aggressively burn the
                    //     cushion racing back to the live edge).
                    //
                    // The proactive 1 Hz seek catches catastrophic drift
                    // before BLW; seeks land at exactly target offset so
                    // the player resumes at 1.0× — no slow-motion penalty.
                    // No target/min/max offset here any more (2026-10-07).
                    // Those were absolute wall-clock numbers measured against
                    // the playlist's PROGRAM-DATE-TIME, and sources whose
                    // clock lags real time quietly lost that much cushion:
                    // Nicktoons' clock is ~13 s behind, so "25 s behind live"
                    // was 6-13 s behind the newest segment and it rebuffered
                    // 81 times in a session. Left unset, ExoPlayer takes the
                    // HOLD-BACK the proxy writes into each playlist (the
                    // window less 2 s, measured from the playlist's end; the
                    // proxy also strips the clock stamps, so no speed control
                    // eats the cushion back after a stall).
                    MediaItem.LiveConfiguration.Builder()
                        .setMinPlaybackSpeed(1.0f)
                        // v0.1.57: 1.08 → 1.12. Let ExoPlayer's NATIVE
                        // live-offset control catch drift back to target
                        // via a smooth tempo nudge (pitch-preserved by
                        // Sonic) instead of leaning on the proactive
                        // seek, which flushes the video decoder and
                        // causes a brief video freeze while audio plays
                        // on — itself a "video buffers, audio clean"
                        // symptom on channels that drift often. 1.12×
                        // commentary is barely noticeable; a video
                        // freeze is very noticeable.
                        // v0.1.59: 1.12 → 1.06. With the deeper 18s
                        // cushion, gentle catch-up preserves the buffer
                        // (aggressive catch-up races to live and drains
                        // it). For marginal bandwidth, stable-and-deep
                        // beats current-but-starving.
                        .setMaxPlaybackSpeed(1.06f)
                        .build()
                )
                .build()
        } else {
            // Attach every caption track as a selectable subtitle, but do
            // NOT flag any as DEFAULT — subtitles are opt-in via the "CC"
            // dropdown in the control overlay. Auto-forcing subs based on
            // device locale surprised users who just wanted English audio
            // (the primary complaint); making them opt-in keeps the screen
            // clean until the user asks for them. The dropdown enables a
            // track via setPreferredTextLanguage + re-enabling TEXT type.
            val subs = captions.map { c ->
                val mime = if (c.url.endsWith(".vtt", true)) MimeTypes.TEXT_VTT
                else MimeTypes.APPLICATION_SUBRIP
                MediaItem.SubtitleConfiguration.Builder(Uri.parse(c.url))
                    .setMimeType(mime).setLanguage(c.code).setLabel(c.name)
                    .build()
            }
            // Publish this stream's required headers BEFORE the media item is
            // built, so the very first manifest fetch already carries them.
            StreamHeaders.current = headers
            // Declare HLS explicitly when the URL can't be sniffed by suffix.
            // Provider playlists like vixsrc's "/playlist/693435?token=…" carry
            // no .m3u8 extension, so ExoPlayer's extension-based inference fell
            // back to a PROGRESSIVE source and died with
            // UnrecognizedInputFormatException instead of using HlsMediaSource.
            val b = MediaItem.Builder().setUri(mediaUrl)
                .setSubtitleConfigurations(subs)
            if (forceHls || looksLikeHls(mediaUrl)) b.setMimeType(MimeTypes.APPLICATION_M3U8)
            // Declare DASH the same way. This is what lets the DEFAULT media
            // source factory route the manifest correctly — which matters
            // because only that factory merges sideloaded subtitles into the
            // source. Building a DashMediaSource directly (what we used to do)
            // silently DROPPED every subtitle track: the CC menu listed 33
            // languages and picking one did nothing on any DASH stream.
            else if (looksLikeDash(mediaUrl)) b.setMimeType(MimeTypes.APPLICATION_MPD)
            b.build()
        }
        // VOD: resume from saved position; quality/dub swap on same content keeps
        // the current position. Live: always go to (or near) the live edge.
        val seekTo = when {
            isLive -> C.TIME_UNSET
            contentKey == lastKey -> exo.currentPosition
            else -> resumeMs
        }
        if (seekTo == C.TIME_UNSET) exo.setMediaItem(item)
        else exo.setMediaItem(item, seekTo)
        exo.prepare()
        lastKey = contentKey
        lastUrl = mediaUrl
    }

    // Push state to the mobile remote every 1s; persist resume pos every ~5s.
    LaunchedEffect(Unit) {
        var tick = 0
        // Rolling counters for the rendered-fps calculation below.
        var lastRenderedFrames = 0
        var lastFpsAtMs = 0L
        // Rolling stall score for the auto-switch trigger (1 Hz ticks).
        var liveStallScore = 0
        var liveStallDecay = 0
        var thinBufferTicks = 0
        while (true) {
            kotlinx.coroutines.delay(1_000)
            // ---- Frame-rate-aware tunneling correction (app-wide) ----
            // This TV's panel is locked to 60Hz/30Hz — it has NO 50Hz mode
            // and the refresh rate isn't changeable (confirmed via dumpsys
            // display). Tunneled video hands A/V sync to the TCL hardware,
            // which presents sub-60fps content (50fps UK/EU channels like
            // BBC One UK, 25fps feeds) in SLOW MOTION on the 60Hz panel.
            // 60fps content (most US channels) maps 1:1 and is smooth.
            //
            // So tunneling must be CONDITIONAL on the stream's real frame
            // rate, which we only know once the first video Format loads:
            //   ≥55fps  → keep tunneling (it needs it — without it
            //             SurfaceFlinger composites 60fps at ~31fps, the
            //             original choppy-live bug tunneling was added for)
            //   <55fps  → drop tunneling so SurfaceFlinger does the
            //             correct-SPEED 50→60 (or 25→60) frame conversion.
            // One-time per channel; the re-prepare is a ~1s blip then
            // correct-speed playback. Applies to EVERY channel, not BBC.
            if (liveState.value && !tunnelingDecided &&
                !com.moviebox.tv.data.LiveTuning.forceNoTunneling
            ) {
                val fps = exo.videoFormat?.frameRate ?: 0f
                if (fps > 0f) {
                    tunnelingDecided = true
                    val tunnelingOn = trackSelector.parameters.tunnelingEnabled
                    if (fps < TUNNEL_MIN_FPS) {
                        android.util.Log.w(
                            "LiveDiag",
                            "PLAYER ${fps}fps < $TUNNEL_MIN_FPS on 60Hz-locked " +
                                "panel — TextureView + no tunneling (fixes " +
                                "slow-motion AND the SurfaceView ~7fps throttle)",
                        )
                        runCatching {
                            if (tunnelingOn) {
                                trackSelector.parameters = trackSelector
                                    .buildUponParameters()
                                    .setTunnelingEnabled(false)
                                    .build()
                            }
                        }
                        // Switch the surface to TextureView. The AndroidView
                        // below recreates on this flag; exo re-attaches to
                        // the new surface, which presents at full fps.
                        useTextureView = true
                    } else {
                        android.util.Log.i(
                            "LiveDiag",
                            "PLAYER ${fps}fps — tunneling=${tunnelingOn} kept",
                        )
                    }
                }
            }
            // Live position-health checks. ExoPlayer's live coordinates:
            // position=0 is the back edge of the manifest window (oldest
            // segment), position=duration is the live edge (newest).
            // Three failure modes, three responses:
            //
            //   (a) BACK-EDGE DRIFT — playing but position drifted into
            //       [0, DRIFT_DANGER_MS]. Silent seek to target offset.
            //       No prepare → no codec re-init → invisible. Gated
            //       on isPlaying because if we're already stalled
            //       a silent seek won't help — see (c).
            //
            //   (b) STALL WHILE PLAYING — isPlaying=true and position
            //       hasn't advanced for STALL_MS. ExoPlayer didn't
            //       emit an error but the codec isn't progressing.
            //       Re-prepare to recover.
            //
            //   (c) ANCHORED TO STALE WINDOW — position has gone
            //       deeply negative (< -STALE_FATAL_MS) because the
            //       manifest rolled past us while we were paused/
            //       buffering/whatever. Observed on the TV after long
            //       runs: position=-5,872,501 ms = -98 min. No error
            //       ever fires, just a silently frozen frame on
            //       screen. Hard re-prepare. Runs regardless of
            //       isPlaying — this case is DEFINED by being not
            //       playing.
            if (liveState.value) {
                val dur = exo.duration
                val pos = exo.currentPosition
                // (c) — anchored to stale window. Most severe; check first.
                // Only when actually stuck: since the cushion became the whole
                // window (HOLD-BACK, 2026-10-07) the player routinely plays
                // from a 20-30 s buffer while sitting behind the oldest listed
                // segment, and re-preparing that would skip 30 s of content
                // that was about to play.
                val playingFromBuffer = exo.isPlaying && exo.totalBufferedDuration > 5_000
                if (dur > 0 && pos < -STALE_FATAL_MS && !playingFromBuffer) {
                    stuckRecoveries += 1
                    android.util.Log.w(
                        "LiveDiag",
                        "PLAYER STALL_RECOVERY pos=$pos dur=$dur " +
                            "(anchored ${-pos / 1000}s behind window) " +
                            "state=${exo.playbackState} loading=${exo.isLoading} " +
                            "buffered=${exo.totalBufferedDuration} " +
                            "bufferedPos=${exo.bufferedPosition} " +
                            "frames=${exo.videoDecoderCounters?.renderedOutputBufferCount} " +
                            "try=$stuckRecoveries — re-prepare",
                    )
                    // Record this hard stall — a cluster of these means
                    // the connection can't sustain the channel's bitrate.
                    val nowMs = SystemClock.elapsedRealtime()
                    bandwidthStalls.removeAll { nowMs - it > BANDWIDTH_WINDOW_MS }
                    bandwidthStalls.add(nowMs)
                    // Re-preparing already put it back in this spot once:
                    // start the channel again instead of a third time.
                    val restarted = stuckRecoveries >= 2 &&
                        liveStuckState.value("re-prepared and still stuck ${-pos / 1000}s behind")
                    if (restarted) {
                        stuckRecoveries = 0
                    } else {
                        runCatching {
                            exo.seekToDefaultPosition()
                            exo.prepare()
                        }
                    }
                    stallLastPos = Long.MIN_VALUE
                    stallSameSince = 0L
                } else if (exo.isPlaying && dur > 0) {
                    stuckRecoveries = 0
                    // (b) — stall while playing. Track position across
                    // ticks; if it hasn't advanced for STALL_MS, recover.
                    val now = SystemClock.elapsedRealtime()
                    if (pos == stallLastPos) {
                        if (stallSameSince == 0L) stallSameSince = now
                        else if (now - stallSameSince > STALL_MS) {
                            android.util.Log.w(
                                "LiveDiag",
                                "PLAYER STALL_WHILE_PLAYING pos frozen at $pos " +
                                    "for ${(now - stallSameSince) / 1000}s — re-prepare",
                            )
                            runCatching {
                                exo.seekToDefaultPosition()
                                exo.prepare()
                            }
                            stallLastPos = Long.MIN_VALUE
                            stallSameSince = 0L
                        }
                    } else {
                        stallLastPos = pos
                        stallSameSince = 0L
                    }
                    // Where the player actually sits vs where it aims — the
                    // numbers behind every "it keeps buffering" on live.
                    liveOffsetLogTick += 1
                    if (liveOffsetLogTick % 10 == 0) {
                        val w = androidx.media3.common.Timeline.Window()
                        val tl = exo.currentTimeline
                        val target = if (!tl.isEmpty) {
                            tl.getWindow(exo.currentMediaItemIndex, w).liveConfiguration?.targetOffsetMs
                        } else null
                        android.util.Log.i(
                            "LiveDiag",
                            "PLAYER LIVEOFFSET current=${exo.currentLiveOffset} target=$target " +
                                "pos=$pos dur=$dur buffered=${exo.totalBufferedDuration} " +
                                "speed=${exo.playbackParameters.speed}",
                        )
                    }
                    // (a) — back-edge drift. Silent seek.
                    // Unchanged on purpose (a no-op on windows up to ~26 s).
                    // Tried 2026-10-07 to seek to the default position here
                    // instead: on Nicktoons' 20 s window the source stalls its
                    // playlist ~10 s then publishes 2-3 segments at once,
                    // which drops pos near 0 for a moment — harmless, the next
                    // segments are still listed — and the seek skipped ~5 s of
                    // content each time, throwing away the cushion it had
                    // just regained. Sitting near the back edge is not a
                    // danger; the loader falling behind is, and that surfaces
                    // as BehindLiveWindow, which is recovered below.
                    if (pos in 0L..DRIFT_DANGER_MS) {
                        val target = (dur - LIVE_TARGET_OFFSET_MS).coerceAtLeast(0L)
                        if (target > pos + 1_000) {
                            android.util.Log.i(
                                "LiveDiag",
                                "PLAYER proactive seek pos=$pos dur=$dur → " +
                                    "target=$target (back-edge drift)",
                            )
                            runCatching { exo.seekTo(target) }
                        }
                    }
                }
            } else {
                // VOD stall watchdog. Everything above is live-only, so a
                // movie that buffer-starved with no error and no dropped
                // frames had NO recovery at all — ExoPlayer sat in
                // STATE_BUFFERING and the user watched a spinner until they
                // pressed Back ("it just stops"). Escalate instead:
                //   1st  re-prepare in place (transient CDN hiccup)
                //   2nd  drop a quality rung (the pipe can't hold this one)
                //   3rd  fail over to another provider (this source is bad)
                // Only counts time spent NOT advancing while we're supposed
                // to be playing, so a user-initiated pause never trips it.
                val pos = exo.currentPosition
                // ARM ONLY AFTER PLAYBACK HAS GENUINELY STARTED. Startup
                // buffering legitimately holds the position still for well
                // over the stall threshold on a cold CDN, and treating that
                // as a stall cascaded: prepare() restarted buffering, the
                // position was still frozen, so it downgraded and then failed
                // over — killing a stream that was merely slow to open and
                // dumping the viewer back on the detail page.
                if (exo.isPlaying) vodEverPlayed = true
                // A stream that NEVER starts had no way out: the stall
                // watchdog below arms only once playback has begun (so a
                // slow open isn't mistaken for a stall), errors were the only
                // other trigger, and a source that answers but sends nothing
                // raises none. The screen said "Loading from 7Movies…" for
                // as long as anyone would wait (viewers' reports,
                // 2026-10-15). Give up on it when nothing has loaded for
                // [VOD_START_IDLE_MS], or it is still not playing after
                // [VOD_START_MAX_MS] however slowly it loads, and move on to
                // the next source.
                if (!vodEverPlayed && !vodStartGaveUp && exo.playWhenReady &&
                    exo.playbackState == Player.STATE_BUFFERING
                ) {
                    val now = SystemClock.elapsedRealtime()
                    if (vodStartAt == 0L) { vodStartAt = now; vodStartProgressAt = now }
                    val b = exo.bufferedPosition
                    if (b > vodStartBuffered + 500) {
                        vodStartBuffered = b; vodStartProgressAt = now
                    }
                    val idle = now - vodStartProgressAt > VOD_START_IDLE_MS
                    val tooLong = now - vodStartAt > VOD_START_MAX_MS
                    if (idle || tooLong) {
                        vodStartGaveUp = true
                        android.util.Log.w(
                            "VodDiag",
                            "VOD START never began after ${(now - vodStartAt) / 1000}s " +
                                "(${if (idle) "nothing loaded for ${(now - vodStartProgressAt) / 1000}s" else "loading too slowly"}, " +
                                "buffered to ${exo.bufferedPosition}ms) — trying the next source",
                        )
                        com.moviebox.tv.debug.Telemetry.onFreeze()
                        failoverState.value()
                    }
                }
                val wantPlay = vodEverPlayed && exo.playWhenReady &&
                    exo.playbackState == Player.STATE_BUFFERING
                if (wantPlay && pos == vodStallLastPos) {
                    val now = SystemClock.elapsedRealtime()
                    if (vodStallSince == 0L) vodStallSince = now
                    else if (now - vodStallSince > VOD_STALL_MS) {
                        vodStallStrikes++
                        android.util.Log.w(
                            "VodDiag",
                            "VOD STALL pos frozen at $pos for " +
                                "${(now - vodStallSince) / 1000}s — recovery #$vodStallStrikes " +
                                "buffered=${(exo.bufferedPosition - pos).coerceAtLeast(0)}ms",
                        )
                        com.moviebox.tv.debug.Telemetry.onFreeze()
                        when (vodStallStrikes) {
                            // 1. Transient hiccup: re-prepare what we have.
                            1 -> runCatching { exo.prepare() }
                            // 2. Get a FRESH stream URL and resume here.
                            //
                            // These URLs are token-signed and short-lived —
                            // VixSrc mints a token per request and a feature
                            // film outlives it, which is the same expiry that
                            // used to end Spider-Man at 89 min of 121 (see
                            // the STATE_ENDED path below, where re-resolving
                            // resumed it instantly). A bare prepare() re-uses
                            // the DEAD url, so on an expired stream strike 1
                            // could never work and the viewer sat through the
                            // whole escalation — 20 s frozen per strike —
                            // before anything that could actually help ran.
                            // Same provider, same position, new token.
                            2 -> reloadState.value(pos)
                            // 3. Still stuck: it looks bandwidth-bound.
                            3 -> if (!downgradeState.value()) vodStallStrikes++
                            // 4. Nothing worked — try a different source.
                            else -> failoverState.value()
                        }
                        vodStallSince = 0L
                        vodStallLastPos = Long.MIN_VALUE
                    }
                } else if (pos != vodStallLastPos) {
                    vodStallLastPos = pos
                    vodStallSince = 0L
                    // Sustained progress clears the strike count so a rough
                    // patch hours apart doesn't inherit an old escalation.
                    if (exo.isPlaying) vodStallStrikes = 0
                }
            }
            RemoteController.updatePlayback(
                titleState.value, exo.currentPosition, exo.duration.coerceAtLeast(0),
                exo.isPlaying,
            )
            // Feed the Debug pane's realtime metrics.
            //
            // fps is REAL rendered frames, not the format's declared rate:
            // the delta of renderedOutputBufferCount over the tick. The
            // declared rate says what the stream claims; this says what
            // actually reached the screen, which is the only number that
            // can distinguish "playing fine" from "audio with a black
            // picture". It read a hardcoded 0 until now because nothing
            // ever passed fps in — a dead gauge is worse than no gauge,
            // because it looks like evidence.
            val rendered = runCatching {
                exo.videoDecoderCounters?.renderedOutputBufferCount ?: 0
            }.getOrDefault(0)
            val nowMs = android.os.SystemClock.elapsedRealtime()
            val dtMs = nowMs - lastFpsAtMs
            val fpsNow = if (lastFpsAtMs != 0L && dtMs >= 500) {
                (((rendered - lastRenderedFrames).coerceAtLeast(0)) * 1000L / dtMs).toInt()
            } else {
                null
            }
            if (fpsNow != null) {
                lastRenderedFrames = rendered
                lastFpsAtMs = nowMs
            } else if (lastFpsAtMs == 0L) {
                lastRenderedFrames = rendered
                lastFpsAtMs = nowMs
            }
            // ---- Auto-switch trigger ----
            //
            // Hooking this to the existing BEHIND_LIVE_WINDOW + hard-stall
            // compound condition was too narrow: a feed that had already
            // FAILED a bandwidth probe ran five minutes without ever
            // satisfying it. So trigger on the symptom the viewer actually
            // sees — the stream repeatedly not playing, or running on
            // fumes — accumulated over a rolling window so one ordinary
            // hiccup can't move anyone off a working feed.
            if (liveState.value) {
                val starving = !exo.isPlaying ||
                    exo.totalBufferedDuration < AUTOSWITCH_LOW_BUFFER_MS
                if (starving) {
                    liveStallScore += 1
                } else if (liveStallScore > 0) {
                    // Decay twice as slowly as it builds: a feed that
                    // limps has to genuinely recover to earn its place.
                    liveStallDecay += 1
                    if (liveStallDecay >= 2) {
                        liveStallDecay = 0
                        liveStallScore -= 1
                    }
                }
                if (liveStallScore >= AUTOSWITCH_STALL_TICKS) {
                    liveStallScore = 0
                    thinBufferTicks = 0
                    android.util.Log.w(
                        "LiveDiag",
                        "PLAYER sustained live stalling — asking for a better feed",
                    )
                    onBandwidthBound(true)
                }

                // Chronically thin buffer, measured BEFORE anything freezes.
                //
                // Sky Sports Main Event at 13790 kbps played 79/79 samples
                // with zero stalls, yet held only 3.8-12.9 s of buffer
                // (avg 7.6) where a healthy feed on this box sits at ~20 s.
                // It never tripped the stall trigger and never would --
                // until one hiccup dropped it. Waiting for the freeze the
                // user can see means always reacting too late, so treat a
                // buffer that cannot climb as the leading indicator it is.
                if (exo.isPlaying &&
                    exo.totalBufferedDuration in 1 until THIN_BUFFER_MS
                ) {
                    thinBufferTicks += 1
                } else if (thinBufferTicks > 0) {
                    thinBufferTicks -= 1
                }
                if (thinBufferTicks >= THIN_BUFFER_TICKS) {
                    thinBufferTicks = 0
                    android.util.Log.w(
                        "LiveDiag",
                        "PLAYER buffer stuck under ${THIN_BUFFER_MS}ms for " +
                            "${THIN_BUFFER_TICKS}s — pre-emptive feed check",
                    )
                    onBandwidthBound(false)
                }
            }

            // Clear a stale status badge whenever playback is comfortably
            // healthy.
            //
            // The LaunchedEffect(hasRenderedFrame, playing) above only fires
            // on a state CHANGE. Measured on a 5-minute Sky Sports watch:
            // `playing` stayed true the entire time while the proxy kept
            // posting "CDN slow — serving cached playlist…" on each slow
            // playlist fetch, so nothing ever re-ran the effect and the
            // badge sat on screen for 213 s of 300 s (71%) over a stream
            // that was playing fine 98% of the window with a 16.6 s average
            // buffer. A slow playlist fetch we absorbed is not something the
            // viewer needs to be told about — only show it when the cushion
            // is genuinely thin.
            if (liveState.value &&
                exo.isPlaying &&
                exo.totalBufferedDuration >= BADGE_CLEAR_BUFFER_MS
            ) {
                com.moviebox.tv.data.live.LiveStatus.clear()
            }
            com.moviebox.tv.debug.Telemetry.updateRealtime(
                fps = fpsNow,
                bufferMs = exo.totalBufferedDuration,
                bitrateBps = exo.videoFormat?.bitrate?.toLong()?.takeIf { it > 0 } ?: 0L,
                resolution = exo.videoFormat?.let { f ->
                    if (f.width > 0 && f.height > 0) "${f.width}x${f.height}" else ""
                } ?: "",
            )
            if (++tick % 5 == 0 && exo.isPlaying && exo.duration > 0) {
                progressState.value(exo.currentPosition, exo.duration)
            }
        }
    }

    // The internet is back: a live player that gave up meanwhile (error,
    // waiting out a retry that grew while offline) or sits stalled with
    // nothing buffered starts again at the live edge now. One still playing
    // from its buffer is left alone.
    LaunchedEffect(exo, netBackTick) {
        if (netBackTick == 0 || !isLive) return@LaunchedEffect
        // Stalls while offline say nothing about this feed.
        bandwidthStalls.clear()
        stuckRecoveries = 0
        val st = exo.playbackState
        val ahead = exo.totalBufferedDuration
        android.util.Log.i(
            "LiveDiag",
            "PLAYER internet back — state=$st buffered=${ahead}ms",
        )
        runCatching {
            when {
                st == Player.STATE_IDLE -> {
                    exo.seekTo(androidx.media3.common.C.TIME_UNSET)
                    exo.prepare()
                }
                st == Player.STATE_BUFFERING && ahead < 1_000L ->
                    exo.seekToDefaultPosition()
            }
        }
    }

    // Keyed on `exo`, NOT Unit: the player is recreated whenever isLive /
    // preferSoftwareDecoder / noTunneling change (see the remember above).
    // With DisposableEffect(Unit) the listener attached to the FIRST instance
    // only, so after a swap (movie -> live -> movie) nothing ever called
    // onPlaybackStateChanged again: `buffering` stayed frozen at its last
    // value and the spinner sat on top of a perfectly healthy stream, while
    // RemoteController.player also still pointed at the dead instance.
    DisposableEffect(exo) {
        RemoteController.player = exo
        onExoReady(exo)
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                val isBuffering = playbackState == Player.STATE_BUFFERING
                bufferingState.value(isBuffering)
                if (playbackState == Player.STATE_ENDED) {
                    if (liveState.value) {
                        // Live streams should never genuinely "end" while the
                        // user is watching. ExoPlayer transitions to ENDED
                        // when the upstream HLS playlist either returned an
                        // `#EXT-X-ENDLIST` tag (upstream signed off) or
                        // simply stopped advancing past the live edge
                        // (network blip, origin hiccup). Either way the
                        // recovery is the same: seek to live edge and
                        // re-prepare. Was previously a no-op via endedState,
                        // which left the player silently paused — that's
                        // exactly the "channel pausing by itself" behaviour
                        // the user reported.
                        stabilisingState.value("Reconnecting…")
                        // Log to LiveDiag as well as Telemetry — Telemetry
                        // notes are internal, but LiveDiag is what shows up
                        // when we're tailing logcat during a freeze. Without
                        // this line, the FOX USA World Cup freezes on
                        // 2026-07-09 looked like the app had gone completely
                        // silent (no LiveDiag lines for minutes), when in
                        // fact this handler was firing every ~5s.
                        android.util.Log.w(
                            "LiveDiag",
                            "PLAYER STATE_ENDED (live) — seek+prepare",
                        )
                        com.moviebox.tv.debug.Telemetry.note(
                            com.moviebox.tv.debug.Telemetry.Severity.WARN,
                            "Live STATE_ENDED — seeking to live edge",
                        )
                        runCatching {
                            exo.seekTo(androidx.media3.common.C.TIME_UNSET)
                            exo.prepare()
                        }
                    } else {
                        // A VOD "end" well short of the runtime is NOT the
                        // content finishing — it's the stream URL dying under
                        // us. Provider tokens are short-lived, so a long watch
                        // (or a long pause) outlives them: segments start
                        // failing, the player gives up, and the picture sat
                        // frozen mid-film with nothing to recover it. Verified
                        // on Spider-Man, which stopped at 89 min of 121 and
                        // resumed instantly from a freshly-resolved URL.
                        // Re-resolve and pick up where it stopped.
                        val dur = exo.duration
                        val pos = exo.currentPosition
                        val premature = dur > 0 && pos > 0 &&
                            pos < dur - PREMATURE_END_SLACK_MS
                        if (premature) {
                            android.util.Log.w(
                                "VodDiag",
                                "STATE_ENDED (VOD) at ${pos / 1000}s of " +
                                    "${dur / 1000}s — stream expired, re-resolving",
                            )
                            reloadState.value(pos)
                        } else {
                            android.util.Log.i("VodDiag",
                                "STATE_ENDED (VOD) — content finished, will advance")
                            // Record the finish BEFORE advancing. The periodic
                            // progress tick only fires while isPlaying, so at
                            // ENDED it never runs again and the last stored
                            // position is up to 5 s short of the duration —
                            // which, combined with the leak fixed in
                            // saveProgress, is why episodes you actually
                            // finished showed no watched tick in the picker.
                            // Writing the full duration here makes "finished"
                            // unambiguous.
                            if (dur > 0) progressState.value(dur, dur)
                            endedState.value()
                        }
                    }
                }
                if (isBuffering && playbackState != Player.STATE_BUFFERING) {
                    // No-op; left for parallel structure with the telemetry
                    // call below — we only want to count "transition INTO
                    // buffering" not "still buffering".
                }
                if (isBuffering) {
                    com.moviebox.tv.debug.Telemetry.onBufferStart()
                }
                // Live resilience: feed state transitions to the tracker.
                if (liveState.value) {
                    resilience.onBufferingChanged(
                        buffering = isBuffering,
                        player = exo,
                        trackSelector = trackSelector,
                        announce = { msg ->
                            stabilisingState.value(msg)
                            if (msg != null) com.moviebox.tv.debug.Telemetry.note(
                                com.moviebox.tv.debug.Telemetry.Severity.WARN, msg,
                            )
                        },
                    )
                }
            }
            override fun onIsPlayingChanged(isPlayingNow: Boolean) {
                playingState.value(isPlayingNow)
            }
            override fun onTimelineChanged(
                timeline: androidx.media3.common.Timeline, reason: Int,
            ) {
                // The playlist is in: hand its chunks to the prefetcher, the
                // way the HLS source resolves them, so the URLs it opens match.
                // Not for byte-range playlists, whose chunks share one URL.
                val playlist = (exo.currentManifest as?
                    androidx.media3.exoplayer.hls.HlsManifest)?.mediaPlaylist
                if (liveState.value || !prefetchState.value || playlist == null ||
                    playlist.segments.any {
                        it.byteRangeLength != androidx.media3.common.C.LENGTH_UNSET.toLong()
                    }
                ) {
                    if (playlist != null || !prefetchState.value) VodPrefetch.stop()
                    return
                }
                VodPrefetch.start(playlist.segments.map {
                    androidx.media3.common.util.UriUtil
                        .resolveToUri(playlist.baseUri, it.url).toString()
                })
            }
            override fun onRenderedFirstFrame() {
                reloadsSinceFrame.value = 0
                firstFrameState.value()
            }
            override fun onTracksChanged(tracks: androidx.media3.common.Tracks) {
                // Log every audio + text track and whether it's selected.
                // Diagnostic for the "language shifts between episodes"
                // report — tells us if a file is multi-audio (our
                // preferred-language pick applies) or single-track (the
                // dub selector is the only lever).
                val sb = StringBuilder("TRACKS ")
                for (g in tracks.groups) {
                    val t = g.type
                    if (t != androidx.media3.common.C.TRACK_TYPE_AUDIO &&
                        t != androidx.media3.common.C.TRACK_TYPE_TEXT
                    ) continue
                    val kind = if (t == androidx.media3.common.C.TRACK_TYPE_AUDIO)
                        "AUD" else "TXT"
                    for (i in 0 until g.length) {
                        val f = g.getTrackFormat(i)
                        val sel = if (g.isTrackSelected(i)) "*" else " "
                        sb.append("[$kind$sel lang=${f.language} " +
                            "label=${f.label} codec=${f.sampleMimeType}] ")
                    }
                }
                android.util.Log.i("VodDiag", sb.toString())
                tracksState.value(tracks)
            }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                com.moviebox.tv.debug.Telemetry.onPlayFailed(
                    error.cause?.message ?: error.message ?: "playback error",
                )
                val httpCode = (error.cause as? androidx.media3.datasource
                    .HttpDataSource.InvalidResponseCodeException)?.responseCode
                android.util.Log.w(
                    "LiveDiag",
                    "PLAYER onPlayerError live=${liveState.value} " +
                        "code=$httpCode errName=${error.errorCodeName} " +
                        "cause=${error.cause?.javaClass?.simpleName} " +
                        "msg=${error.cause?.message ?: error.message}",
                )
                if (liveState.value) {
                    val cause = error.cause
                    // ExoPlayer gave up waiting: it buffered, stopped loading
                    // and never started (Astro Grandstand, 2026-12-05, ended
                    // on "source is down" with its playlist answering fine).
                    // A fresh start of the channel is what works.
                    if (cause is IllegalStateException &&
                        cause.message.orEmpty().contains("stuck buffering") &&
                        liveStuckState.value("player stuck buffering and not loading")
                    ) {
                        stuckRecoveries = 0
                        return
                    }
                    // BEHIND_LIVE_WINDOW: the player drifted further behind
                    // the live edge than the manifest covers (typical on
                    // slow CDN siblings — kolis often does ~1 s playlist
                    // fetches that drain the 22 s buffer faster than it
                    // fills). The right recovery is just to jump to the
                    // current live edge — NOT to refresh the proxy cache,
                    // which doesn't help and counts against the WebView
                    // fallback budget. Without this specific handler the
                    // player loops every 30 s: error → refreshLiveStream
                    // → re-prepare → buffers ~30 s → falls behind again
                    // → error. User reported as "Nick plays for 30 s then
                    // shows black screen / trying to recover" forever.
                    if (error.errorCode == androidx.media3.common.PlaybackException
                            .ERROR_CODE_BEHIND_LIVE_WINDOW
                    ) {
                        // Count BehindLiveWindow events per channel. After
                        // BEHIND_THRESHOLD in a rolling window, the snap-
                        // to-live recovery isn't actually keeping up — the
                        // CDN's manifest window is shorter than our offsets
                        // tolerate, so we drift back every 30 s no matter
                        // what we do. Surface this as a permanent native-
                        // path failure and let the WebView fallback take
                        // over (it's a different playback stack that
                        // doesn't have the same windowing constraints).
                        val now = SystemClock.elapsedRealtime()
                        val recentBehind = behindLiveWindow
                            .filter { now - it < BEHIND_LIVE_WINDOW_MS }
                            .toMutableList()
                            .apply { add(now) }
                        behindLiveWindow.clear(); behindLiveWindow.addAll(recentBehind)
                        if (recentBehind.size >= BEHIND_THRESHOLD) {
                            // Bandwidth vs manifest-window: if we've also seen
                            // a cluster of deep hard-stalls, the channel's
                            // bitrate exceeds the connection — bouncing to
                            // WebView is pointless (same bandwidth, plus ads).
                            // Show a hint and keep recovering natively instead.
                            val nowMs = SystemClock.elapsedRealtime()
                            bandwidthStalls.removeAll { nowMs - it > BANDWIDTH_WINDOW_MS }
                            val bandwidthBound = bandwidthStalls.size >= BANDWIDTH_STALL_THRESHOLD
                            if (bandwidthBound) {
                                android.util.Log.w(
                                    "LiveDiag",
                                    "PLAYER BEHIND_LIVE_WINDOW × ${recentBehind.size}" +
                                        " WITH ${bandwidthStalls.size} hard-stalls — " +
                                        "BANDWIDTH-bound, NOT manifest. Hint + keep " +
                                        "native (WebView won't help).",
                                )
                                stabilisingState.value(
                                    "Low bandwidth — looking for a better feed…",
                                )
                                // Bandwidth-bound means THIS feed is heavier
                                // than the connection, not that the match is
                                // unwatchable: the same fixture is typically
                                // mirrored across dozens of channels at very
                                // different bitrates (measured 13380 kbps vs
                                // 4640 kbps for the same game). Move to one
                                // that fits instead of buffering forever.
                                onBandwidthBound(true)
                                behindLiveWindow.clear()
                                // Recover in place; don't escalate to WebView.
                                runCatching {
                                    // The player's own default position IS
                                    // the hold-back target; "window - 25 s"
                                    // was the back edge on a 20 s window.
                                    exo.seekToDefaultPosition()
                                    exo.prepare()
                                }
                                return
                            }
                            android.util.Log.w(
                                "LiveDiag",
                                "PLAYER BEHIND_LIVE_WINDOW × ${recentBehind.size}" +
                                    " in ${BEHIND_LIVE_WINDOW_MS / 1000}s — manifest" +
                                    " window too short for native player; force" +
                                    " WebView fallback",
                            )
                            behindLiveWindow.clear()
                            fatalLiveState.value()
                            return
                        }
                        android.util.Log.w(
                            "LiveDiag",
                            "PLAYER BEHIND_LIVE_WINDOW (${recentBehind.size}" +
                                "/$BEHIND_THRESHOLD) — snap closer to live edge",
                        )
                        runCatching {
                            // Land at exactly the target offset so the
                            // player resumes at 1.0×. Landing closer
                            // to live (e.g. dur - 2 s) was making the
                            // player slow down to 0.95× to "catch back"
                            // to target — visible slow-motion.
                            // Default position = the hold-back target.
                            exo.seekToDefaultPosition()
                            exo.prepare()
                        }
                        return
                    }
                    // Audio-init failure used to fast-path to WebView for
                    // streams with sample rates the platform AudioTrack
                    // refuses (FOX USA / FOXNY USA at 24 kHz). With the
                    // ffmpeg audio renderer (v0.1.42) the ffmpeg AAC
                    // decoder outputs 48 kHz regardless of source rate,
                    // so this error code shouldn't appear for normal
                    // streams. Keep the WebView fast-path as a safety
                    // net for any case ffmpeg also fails — but it now
                    // means a real codec problem, not "TCL just doesn't
                    // like this sample rate."
                    // PlaylistStuckException: the HLS playlist parser timed
                    // out waiting for new segments. Usually triggered when
                    // the proxy rotated to a CDN sibling that's serving a
                    // stale playlist (mediaSeq went backwards or stopped
                    // advancing). Triggering full refreshLiveStream here
                    // forces a re-resolve through donis — slow (~5 s) and
                    // visible. Better: silent prepare() of the existing
                    // proxy URL; by the time the player retries, the
                    // proxy has usually fetched a fresh playlist from a
                    // recovering sibling and the segments are advancing
                    // again. Falls through to the generic recovery if
                    // still stuck after the silent retry.
                    if (cause is androidx.media3.exoplayer.hls.playlist
                            .HlsPlaylistTracker.PlaylistStuckException
                    ) {
                        android.util.Log.w(
                            "LiveDiag",
                            "PLAYER PlaylistStuckException — silent prepare " +
                                "(proxy will serve fresh segments)",
                        )
                        runCatching { exo.prepare() }
                        return
                    }
                    if (error.errorCode == androidx.media3.common.PlaybackException
                            .ERROR_CODE_AUDIO_TRACK_INIT_FAILED
                    ) {
                        // The TV's AudioTrack can't open at the source
                        // sample rate (24 kHz on football channels). Our
                        // SonicAudioProcessor → 48 kHz IS in the AudioSink
                        // chain — but tunneling mode bypasses the
                        // processor chain and routes decoder output
                        // straight to AudioTrack at the source rate.
                        // First failure: ask the VM to mark the channel
                        // no-tunneling + rebuild. Second time (we're
                        // already on the no-tunneling path), give up
                        // and fall to WebView so the user isn't stuck.
                        val rebuilding = onAudioTrackInitFailed()
                        if (rebuilding) {
                            android.util.Log.w(
                                "LiveDiag",
                                "PLAYER audio-init failure — disabling " +
                                    "tunneling + rebuilding (msg=${error.message})",
                            )
                            return
                        }
                        android.util.Log.w(
                            "LiveDiag",
                            "PLAYER audio-init failure again — no-tunneling " +
                                "didn't help, falling back to WebView",
                        )
                        fatalLiveState.value()
                        return
                    }
                    val msg = when {
                        cause is androidx.media3.datasource.HttpDataSource
                            .InvalidResponseCodeException &&
                            cause.responseCode in listOf(401, 403, 410) ->
                            "This channel is offline right now."
                        else -> "Couldn't connect — try another channel."
                    }
                    // Recover the player IN PLACE. Previously we only surfaced
                    // a friendly message and let the outer onLiveError chain
                    // call vm.refreshLiveStream() — which only bumped a counter
                    // without ever telling ExoPlayer to leave ERROR state. The
                    // channel would stay paused with the last decoded frame on
                    // screen until the user manually navigated away. This is
                    // the "channel pauses itself" symptom the user reported
                    // for the case where the upstream cut wins the race
                    // against the LiveStreamProxy stall detector (15 s
                    // threshold) — e.g. a single segment 4xx that ExoPlayer
                    // sees direct from the CDN, never via our proxy.
                    //
                    // Order matters here. The outer onLiveError callback
                    // runs synchronously when we invoke liveErrorState.value,
                    // and for the in-place-retry branch it calls
                    // vm.refreshLiveStream() → liveProxy.invalidate(channelId).
                    // We need that cache invalidation to complete BEFORE
                    // exo.prepare() fires its first /master/+/inner/ fetches,
                    // otherwise ExoPlayer races the invalidate and lands on
                    // the still-stale cache entry.
                    //
                    // Sequence: surface message → outer invalidates proxy
                    // → exo.seekTo+prepare picks up clean state.
                    stabilisingState.value("Reconnecting…")
                    com.moviebox.tv.debug.Telemetry.note(
                        com.moviebox.tv.debug.Telemetry.Severity.WARN,
                        "Live source error — re-preparing",
                    )
                    // A 5xx is the origin saying "not serving this", and
                    // re-asking it rarely changes that answer: measured on
                    // 2026-09-19, three 503 cycles ~30 s apart went by before
                    // the failover threshold was reached — 90 seconds of
                    // "Reconnecting…" while a working sibling feed sat there.
                    if (cause is androidx.media3.datasource.HttpDataSource
                            .InvalidResponseCodeException &&
                        cause.responseCode in 500..504
                    ) {
                        sourceDownState.value()
                    }
                    val shouldPrepare = liveErrorState.value(msg)
                    if (shouldPrepare) {
                        // Retries that keep failing wait longer each time (see
                        // MainViewModel.liveRetryDelayMs). Re-preparing at once
                        // every time is what got the address banned on
                        // 2026-11-07: a reload every 3.5 s for two minutes.
                        val wait = liveRetryDelayState.value()
                        if (wait <= 0L) {
                            runCatching {
                                exo.seekTo(androidx.media3.common.C.TIME_UNSET)
                                exo.prepare()
                            }
                        } else {
                            val item = exo.currentMediaItem
                            retryHandler.postDelayed({
                                // Only the same stream, still waiting: a switch
                                // made meanwhile has its own start.
                                runCatching {
                                    if (exo.currentMediaItem == item &&
                                        exo.playbackState == androidx.media3.common.Player.STATE_IDLE
                                    ) {
                                        exo.seekTo(androidx.media3.common.C.TIME_UNSET)
                                        exo.prepare()
                                    }
                                }
                            }, wait)
                        }
                    }
                    // If shouldPrepare == false the outer handler already
                    // routed to a different recovery (WebView fallback or
                    // bounce back to channel grid). Re-preparing would just
                    // start a new BUFFERING cycle on a player that's about
                    // to be disposed.
                    return
                }
                // VOD audio-decoder failure (broken audio track in the MP4
                // container — Scary Movie 2160p mp4a.40.2 394kbps with
                // channelCount=0 was the trigger). Both platform AAC and
                // ffmpeg AAC choke on it, and there's no way to demux
                // around a container-level metadata bug in-app. Retry with
                // the audio renderer disabled entirely — user gets
                // video-only playback (better than "stuck loading" forever)
                // and can enable subtitles for dialogue.
                val cause2 = error.cause
                val isAudioDecoderFail =
                    error.errorCode == androidx.media3.common.PlaybackException
                        .ERROR_CODE_DECODING_FAILED &&
                        cause2?.stackTrace?.any {
                            it.className.contains("Audio", ignoreCase = true) ||
                                it.className.contains("DecoderAudio")
                        } == true
                // Before muting the film, TRY ANOTHER QUALITY. A broken audio
                // track is usually specific to one variant — the user hit this
                // on Doctor Strange, where 1080p's audio failed but 720p's was
                // fine, and we silently dropped them to a silent 1080p instead
                // of a working 720p. Only when no lower variant exists is
                // video-only the right answer.
                if (isAudioDecoderFail && !audioDisabled.value &&
                    !audioQualityTried.value
                ) {
                    audioQualityTried.value = true
                    android.util.Log.w(
                        "VodDiag",
                        "audio decoder failed — trying a different quality " +
                            "variant before giving up on sound",
                    )
                    stabilisingState.value("Audio unsupported — trying another quality…")
                    if (downgradeState.value()) return
                    android.util.Log.w("VodDiag", "no lower variant — video-only")
                }
                if (isAudioDecoderFail && !audioDisabled.value) {
                    audioDisabled.value = true
                    android.util.Log.w(
                        "LiveDiag",
                        "VOD audio-decoder failure — retrying video-only " +
                            "(cause=${cause2?.javaClass?.simpleName})",
                    )
                    stabilisingState.value(
                        "Audio track unsupported — playing video-only",
                    )
                    // Disable audio track selection at the trackSelector,
                    // then rebuild the media pipeline from scratch. Just
                    // prepare() alone doesn't clear the ERROR state — the
                    // player stays broken. stop() + setMediaItem() +
                    // prepare() is the reset dance ExoPlayer expects
                    // after an unrecoverable renderer error.
                    val params = trackSelector.buildUponParameters()
                        .setTrackTypeDisabled(androidx.media3.common.C.TRACK_TYPE_AUDIO, true)
                        .build()
                    trackSelector.setParameters(params)
                    runCatching {
                        val resumeMs = exo.currentPosition
                        exo.stop()
                        val item = androidx.media3.common.MediaItem.fromUri(mediaUrl)
                        exo.setMediaItem(item, resumeMs.coerceAtLeast(0L))
                        exo.prepare()
                        exo.play()
                    }
                    return
                }
                // A network/source error mid-film is usually an EXPIRED stream
                // URL (provider tokens are short-lived), not a bitrate the
                // link can't carry — dropping quality re-uses the same dead
                // URL and fails again. Re-resolve first and resume in place;
                // only fall back to a quality downgrade if that isn't the
                // shape of the failure.
                val cause = error.cause
                val looksExpired = cause is androidx.media3.datasource
                    .HttpDataSource.InvalidResponseCodeException ||
                    cause is androidx.media3.datasource.HttpDataSource
                        .HttpDataSourceException
                if (looksExpired && exo.currentPosition > 0 &&
                    reloadsSinceFrame.value < MAX_RELOADS_WITHOUT_FRAME
                ) {
                    android.util.Log.w(
                        "VodDiag",
                        "VOD source error at ${exo.currentPosition / 1000}s " +
                            "(${cause?.javaClass?.simpleName}) — re-resolving",
                    )
                    reloadsSinceFrame.value++
                    reloadState.value(exo.currentPosition)
                    return
                }
                // VOD: try one notch lower (e.g. 1080P HEVC → 720P / 480P H.264).
                if (downgradeState.value()) return
                // Nothing lower to try (the adaptive providers serve a single
                // "Auto" stream), so this source's stream is dead: move on to
                // the next source. This used to stop here and leave "Loading
                // from VidNest…" up forever — Rick and Morty's VidNest link
                // was a 403 while VixSrc had the episode. The view model skips
                // every source that already failed for the episode, so this
                // ends in an error message, never a loop.
                android.util.Log.w(
                    "VodDiag",
                    "VOD ${error.errorCodeName} with no lower quality — trying another source",
                )
                failoverState.value()
            }
        }
        exo.addListener(listener)

        // VOD slow-motion detector. Only attached for VOD streams; live HLS
        // uses LiveResilience instead.
        val analytics = object :
            androidx.media3.exoplayer.analytics.AnalyticsListener {
            override fun onDroppedVideoFrames(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                droppedFrames: Int,
                elapsedMs: Long,
            ) {
                com.moviebox.tv.debug.Telemetry.onDroppedFrames(droppedFrames, elapsedMs)
                if (liveState.value) return
                // Initial 5s settle — the first few frames are nearly always
                // dropped while ExoPlayer warms the decoder.
                if (exo.currentPosition < 5_000) return
                if (vodDrops.observe(droppedFrames, elapsedMs)) {
                    stabilisingState.value(
                        "Reducing quality for smoother playback…",
                    )
                    val didDowngrade = downgradeState.value()
                    // If no lower variant exists, clear the message — there's
                    // nothing we can do silently. The pill still flashed
                    // briefly so the user knows we noticed.
                    if (!didDowngrade) {
                        stabilisingState.value(null)
                    }
                }
            }
            // Live-only: a feed whose audio timestamps don't match its sound.
            //
            // The audio sink re-aligns its clock whenever the incoming
            // timestamps are more than 200 ms from where the sound it has
            // played says they should be. TNT Sports 4 UK (2026-10-14) did it
            // every 0.4 s, always 202.7 ms: the decoded sound ran a third
            // longer than its timestamps. Each re-alignment is a click or a
            // gap, and video follows the audio clock, so the picture hitched
            // too — "the volume becomes bad". A healthy feed does this rarely
            // if ever, so a burst means the feed is broken, not the network.
            override fun onAudioSinkError(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                audioSinkError: Exception,
            ) {
                if (audioSinkError !is
                    androidx.media3.exoplayer.audio.AudioSink.UnexpectedDiscontinuityException
                ) {
                    android.util.Log.w(
                        if (liveState.value) "LiveDiag" else "VodDiag",
                        "PLAYER audio sink error: ${audioSinkError.javaClass.simpleName}: " +
                            "${audioSinkError.message}",
                    )
                    return
                }
                val now = SystemClock.elapsedRealtime()
                val n = synchronized(audioJumps) {
                    audioJumps.add(now)
                    audioJumps.removeAll { now - it > AUDIO_JUMP_WINDOW_MS }
                    audioJumps.size
                }
                // Films too: "the sound is messing up" (viewers, 2026-10-15)
                // needs numbers, so every re-alignment goes in the log —
                // the first few in a burst, then a count.
                if (n <= 3 || n == AUDIO_JUMPS_TO_BREAK) {
                    android.util.Log.w(
                        if (liveState.value) "LiveDiag" else "VodDiag",
                        "PLAYER audio re-aligned (#$n in ${AUDIO_JUMP_WINDOW_MS / 1000}s): " +
                            "sound expected at ${audioSinkError.expectedPresentationTimeUs / 1000}ms, " +
                            "came at ${audioSinkError.actualPresentationTimeUs / 1000}ms",
                    )
                }
                if (!liveState.value) {
                    // A copy whose sound jumps this often is unwatchable;
                    // the next source is a better bet than staying.
                    if (n >= AUDIO_JUMPS_TO_BREAK && !feedBrokenReported.value) {
                        feedBrokenReported.value = true
                        android.util.Log.w(
                            "VodDiag",
                            "PLAYER audio re-aligned $n times in " +
                                "${AUDIO_JUMP_WINDOW_MS / 1000}s — this copy's sound is broken, " +
                                "trying the next source",
                        )
                        failoverState.value()
                    }
                    return
                }
                if (n >= AUDIO_JUMPS_TO_BREAK && !feedBrokenReported.value) {
                    feedBrokenReported.value = true
                    android.util.Log.w(
                        "LiveDiag",
                        "PLAYER audio re-aligned $n times in " +
                            "${AUDIO_JUMP_WINDOW_MS / 1000}s — this feed's audio timing is broken",
                    )
                    feedBrokenState.value("its sound is out of step with the picture")
                    return
                }
                // Big jumps: the feed itself skips (see BIG_AUDIO_JUMP_MS).
                val jumpMs = kotlin.math.abs(
                    audioSinkError.actualPresentationTimeUs -
                        audioSinkError.expectedPresentationTimeUs,
                ) / 1000
                if (jumpMs < BIG_AUDIO_JUMP_MS) return
                val big = synchronized(bigAudioJumps) {
                    bigAudioJumps.add(now)
                    bigAudioJumps.removeAll { now - it > BIG_JUMP_WINDOW_MS }
                    bigAudioJumps.size
                }
                android.util.Log.w(
                    "LiveDiag",
                    "PLAYER skip of ${jumpMs}ms (#$big in ${BIG_JUMP_WINDOW_MS / 1000}s)",
                )
                if (big >= BIG_JUMPS_TO_BREAK && !feedBrokenReported.value) {
                    feedBrokenReported.value = true
                    android.util.Log.w(
                        "LiveDiag",
                        "PLAYER $big skips of a second or more in " +
                            "${BIG_JUMP_WINDOW_MS / 1000}s — this feed keeps skipping",
                    )
                    feedBrokenState.value("it keeps freezing and skipping ahead")
                }
            }
            // The audio output ran dry: the sound breaks up. Logged (at most
            // a few a minute) so a shared log shows it.
            override fun onAudioUnderrun(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                bufferSize: Int,
                bufferSizeMs: Long,
                elapsedSinceLastFeedMs: Long,
            ) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastUnderrunLogAt.value < 15_000L) return
                lastUnderrunLogAt.value = now
                android.util.Log.w(
                    if (liveState.value) "LiveDiag" else "VodDiag",
                    "PLAYER audio underrun (buffer ${bufferSizeMs}ms, " +
                        "last fed ${elapsedSinceLastFeedMs}ms ago)",
                )
            }
            // Live-only: hardware-decoder flap detection. Each codec
            // init event is fed into [flapDetector]; when it crosses
            // its threshold, [onCodecFlapping] tells the VM to remember
            // this channel needs software decode, which bumps a state
            // counter that recomposes us with `preferSoftwareDecoder =
            // true`, rebuilding `exo` with the FFmpeg renderer.
            override fun onVideoDecoderInitialized(
                eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                if (!liveState.value || preferSoftwareDecoder) return
                flapDetector.onDecoderInitialized()
                if (flapDetector.isFlapping()) {
                    com.moviebox.tv.debug.Telemetry.note(
                        com.moviebox.tv.debug.Telemetry.Severity.WARN,
                        "Codec flapping on $decoderName — falling back to software",
                    )
                    stabilisingState.value("Switching decoder…")
                    onCodecFlapping()
                    flapDetector.reset()
                }
            }
        }
        exo.addAnalyticsListener(analytics)

        // Silent-freeze watchdog. Only meaningful for live: VOD plays a
        // finite media item; a "freeze" there is just an end-of-stream
        // condition handled elsewhere.
        //
        // CAUTION — tunneled video disables this watchdog. With tunneling,
        // codec frames go straight to the display and Media3's
        // `currentPosition` stops ticking back through the normal
        // reporting path. The watchdog reads currentPosition to decide
        // "frozen"; under tunneling it sees a stationary position even on
        // perfectly healthy playback and fires every 30 s (cooldown).
        // Each fire = seekTo + prepare = a visible "stop and play" the
        // user perceives as reconnecting. 10 false-positive fires in 5 min
        // exhaust [MAX_RESOLVE_FAILURES_BEFORE_WEBVIEW] and dump the user
        // into the Adscore-blocked WebView path. Diag log from one such
        // session:
        //
        //   10:37:41 FREEZE_WATCHDOG firing → count=6
        //   10:38:11 FREEZE_WATCHDOG firing → count=7
        //   ...
        //   10:40:11 FALLBACK_WEB after=10 failures
        //
        // while every PROXY ch=303 inner OK fetch in between reported
        // mediaSeq advancing normally — the stream WAS playing fine.
        //
        // The original failure mode this watchdog was added for (codec
        // QIB dropping to zero with no error fired) cannot happen under
        // tunneling: the render path is entirely different and the codec
        // can't get stuck composing into a SurfaceFlinger layer that the
        // OS has throttled. So we lose nothing by skipping the watchdog
        // here, and lose a major source of user-visible flapping.
        // Skip the freeze watchdog when:
        //   - tunneling is ON (old reason: currentPosition stops ticking
        //     under tunneling so the watchdog sees a stationary position
        //     and fires every 30s on perfectly healthy playback)
        //   - noTunneling is forced ON for this channel (new reason,
        //     v0.1.109: FOX USA / 24 kHz channels run on TextureView
        //     after the audio rebuild; that path also has choppy
        //     position reporting at 60 fps that the watchdog mistakes
        //     for a freeze. Symptom: 30s "stop and play" cadence
        //     visible to the user, exactly 25 fires → MAX_RESOLVE_-
        //     FAILURES_BEFORE_WEBVIEW → FALLBACK_WEB → Adscore-blocked
        //     black screen. Already-degraded channel; another small
        //     degradation (no watchdog) is fine.
        val tunnelingOn = trackSelector.parameters.tunnelingEnabled
        if (liveState.value && !tunnelingOn && !noTunneling) {
            freezeWatchdog.start(exo) {
                android.util.Log.w(
                    "LiveDiag",
                    "PLAYER FREEZE_WATCHDOG firing — re-preparing",
                )
                // Same shape as onPlayerError's recovery path.
                stabilisingState.value("Reconnecting…")
                com.moviebox.tv.debug.Telemetry.note(
                    com.moviebox.tv.debug.Telemetry.Severity.WARN,
                    "Live silent freeze — re-preparing",
                )
                // Trigger the outer error handler so it invalidates the
                // proxy cache (and may also decide to fall back to
                // WebView once the in-place retry budget is exhausted).
                // Mirrors the onPlayerError order above.
                val shouldPrepare = liveErrorState.value("Reconnecting…")
                if (shouldPrepare) {
                    runCatching {
                        exo.seekTo(androidx.media3.common.C.TIME_UNSET)
                        exo.prepare()
                    }
                }
            }
        }

        onDispose {
            if (exo.duration > 0) {
                progressState.value(exo.currentPosition, exo.duration)
            }
            RemoteController.clearPlayback()
            freezeWatchdog.stop()
            retryHandler.removeCallbacksAndMessages(null)
            VodPrefetch.stop()
            exo.removeListener(listener)
            exo.removeAnalyticsListener(analytics)
            exo.release()
        }
    }

    // Reset the drop tracker every time the content (or quality variant)
    // changes, so a fresh attempt after a manual quality switch isn't
    // poisoned by old counters.
    LaunchedEffect(contentKey, mediaUrl) {
        vodDrops.reset()
    }

    // Surface choice keyed on useTextureView. When it flips (a sub-60fps
    // live stream was detected), Compose disposes the SurfaceView-backed
    // PlayerView and inflates the TextureView one; exo re-attaches to the
    // new surface. SurfaceView is the default everywhere else (lower
    // power, supports tunneling for 60fps live + clean VOD).
    val playerOnRelease: (PlayerView) -> Unit = { playerView ->
        // SURFACE LEAK FIX: PlayerView holds a SurfaceView whose GPU
        // render-target only gets freed if we explicitly detach the player
        // before the view leaves composition. On TCL Android TVs the GPU
        // has 8 RTS IDs total; after 8 reconnect cycles without this
        // cleanup the GPU panics with "HWPerfSetSurfaceInfo: Max RTS IDs
        // (8) reached" and subsequent ExoPlayer surfaces refuse to render.
        LiveFrame.detach(playerView.videoSurfaceView)
        runCatching { playerView.player = null }
    }
    // Live: a reconnect inside the same player (an error retry, a fresh
    // link, the internet coming back) resets the player, and PlayerView then
    // closed its black shutter over the video until the next frame. Keep the
    // last picture up instead; a switch to another channel keeps it through
    // LiveFrame, since that builds a new player.
    val keepPicture = isLive
    if (useTextureView) {
        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                (android.view.LayoutInflater.from(ctx)
                    .inflate(R.layout.player_texture, null) as PlayerView)
                    .apply {
                        player = exo
                        setKeepContentOnPlayerReset(keepPicture)
                        LiveFrame.attach(videoSurfaceView)
                    }
            },
            update = { it.resizeMode = resizeMode },
            onRelease = playerOnRelease,
        )
    } else {
        AndroidView(
            modifier = modifier,
            factory = { ctx ->
                PlayerView(ctx).apply {
                    player = exo
                    useController = false   // we own the chrome
                    setShowSubtitleButton(false)
                    setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
                    setKeepContentOnPlayerReset(keepPicture)
                    LiveFrame.attach(videoSurfaceView)
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                }
            },
            update = { it.resizeMode = resizeMode },
            onRelease = playerOnRelease,
        )
    }
}

/** True when [url] is an HLS playlist ExoPlayer can't identify by suffix.
 *  Direct .m3u8 links sniff fine; provider-minted playlist endpoints (e.g.
 *  vixsrc's "/playlist/{id}?token=…") have no extension, so the MIME type has
 *  to be declared or the player picks a progressive extractor and fails. */
/** DASH manifest by URL shape — aoneroom serves its high-quality streams as
 *  `…/playstream.mpd`, sometimes with query params after the extension. */
private fun looksLikeDash(url: String): Boolean {
    val u = url.substringBefore('?').lowercase()
    return u.endsWith(".mpd") || u.contains("playstream.mpd")
}

/** Fresh links that fail before a frame is shown, after which the source is
 *  treated as dead rather than re-resolved again. */
private const val MAX_RELOADS_WITHOUT_FRAME = 2

private fun looksLikeHls(url: String): Boolean {
    val u = url.substringBefore('?').lowercase()
    if (u.endsWith(".m3u8") || u.endsWith(".m3u")) return true
    if (u.endsWith(".mp4") || u.endsWith(".mkv") || u.endsWith(".webm") ||
        u.endsWith(".avi") || u.endsWith(".mpd")
    ) return false
    return url.contains("/playlist/") || url.contains("/hls/")
}

/**
 * Headers the CURRENT VOD stream's CDN requires (Referer/Origin).
 *
 * Held here rather than passed through the data-source factory because the
 * factory is created once per player instance while the headers change per
 * stream — and some providers hand back a different Referer per sub-server.
 * Set from [PlayInfo.headers] whenever the media item changes.
 */
internal object StreamHeaders {
    @Volatile var current: Map<String, String> = emptyMap()
}
