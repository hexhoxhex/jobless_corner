package com.moviebox.tv.data.live

import android.util.Log
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Local HTTP proxy that gives ExoPlayer a stable URL to the live stream
 * while we re-resolve the donis token transparently in the background.
 *
 * **Why this exists.** The catalog's signed stream URLs expire after ~60
 * minutes. The previous approach (re-resolve and swap `play.mediaUrl`)
 * forces ExoPlayer to call `setMediaSource + prepare()`, which **throws
 * away the existing buffer** — visible as a freeze/rebuffer at each
 * token refresh. From the user's seat, that's the "channel froze at 10
 * min and tried to recover" symptom; it now happens *every refresh*,
 * which over a week of continuous viewing is hundreds of blips.
 *
 * With this proxy, ExoPlayer plays `http://127.0.0.1:PORT/master/<id>`
 * once. That URL never changes. The proxy serves:
 *
 *   - **GET /master/<id>** — a hand-rewritten master playlist whose
 *     stream-inf entry points at `/inner/<id>` on the same proxy.
 *   - **GET /inner/<id>** — fetches the upstream inner playlist (per
 *     the currently-cached resolved URL), returns its body verbatim.
 *     The segment URLs inside the inner playlist are absolute upstream
 *     CDN URLs — ExoPlayer fetches those directly, no further proxying.
 *
 * The cache is refreshed in the background after [REFRESH_AT_MS] of age.
 * The refresh runs in a coroutine; while it's in flight, requests serve
 * the stale-but-still-valid cached URLs. When the refresh completes, the
 * next `/inner/<id>` fetch transparently picks up the new token — HLS's
 * media-sequence numbers carry the user across the boundary, ExoPlayer
 * doesn't know anything changed.
 *
 * **Lifetime.** Single instance held by `MainViewModel`. Started on the
 * first live channel tap, never stopped within a session. The
 * `127.0.0.1` bind + OS-assigned port means it's not reachable from
 * outside the device.
 */
class LiveStreamProxy(
    private val resolver: LiveResolver,
) {

    private val server = ProxyServer()
    private val cache = ConcurrentHashMap<String, CacheEntry>()
    private val refreshLocks = ConcurrentHashMap<String, Mutex>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Per-channel inner-fetch state across multiple HTTP requests. Lets us:
     *   - Avoid yanking a sibling on the first transient 5xx (count
     *     consecutive failures before deciding the sibling is dead).
     *   - Mark "the next /inner/ response needs an EXT-X-DISCONTINUITY"
     *     after a rotation, so ExoPlayer treats the splice as a clean
     *     boundary instead of a confusing media-sequence time-warp.
     */
    private data class InnerState(
        /** When this channel's playlist first came back fine (0 = not yet);
         *  backups are looked up once it has played a while. */
        var goodSinceMs: Long = 0L,
        var consecutive5xx: Int = 0,
        var rotationPending: Boolean = false,
        /** URL we successfully served from on the previous inner request.
         *  If it differs from the URL we serve from now, we've crossed an
         *  upstream boundary (background refresh, rotation, etc.) and need
         *  to inject an EXT-X-DISCONTINUITY. */
        var lastServedFrom: String? = null,
        /** Most recent successful inner-playlist body and when it was
         *  fetched. Lets us absorb a brief upstream 5xx by returning the
         *  same body again so ExoPlayer keeps consuming the segments it
         *  already saw (they're hosted on a separate CDN node and usually
         *  stay alive across nginx hiccups). Without this, every transient
         *  upstream blip surfaces as a 503 → ExoPlayer pauses → user sees
         *  "stop and play". */
        var lastGoodBody: String? = null,
        var lastGoodAtMs: Long = 0L,
        /** When the mediaSeq-regression guard below started rejecting, or 0
         *  while it is accepting. Without this the guard has no way out: it
         *  rejects anything numbered lower than what it already served, so a
         *  CDN that RESETS its numbering (new stream instance) traps it
         *  forever. Observed on Nick: served 23024, CDN restarted at 9905, and
         *  the proxy served a stale playlist for 30 minutes while the player
         *  buffered — it would have taken ~13000 segments to climb back. */
        var regressedSinceMs: Long = 0L,
        /** Consecutive times we answered from cache because upstream was slow.
         *  Stale-serving rides out a hiccup, but a CDN that is CONSISTENTLY
         *  slow never recovers on its own and the guard just hides that:
         *  measured on Nick, hdesx.cdx-08192.website averaged 10.7 s per
         *  playlist fetch (one took 30 s) against the ~4-6 s a live playlist
         *  must refresh in, so playback could never sustain. Forcing a
         *  re-resolve moved it to another CDN and it played immediately. */
        var staleServeStreak: Int = 0,
        /** Last few segment URIs we actually served to ExoPlayer (newest
         *  last). When we cross a sibling boundary, scan the new playlist
         *  for any of these — if we find one, the new playlist overlaps
         *  what the player just buffered, and we can trim the overlap
         *  off and skip the EXT-X-DISCONTINUITY tag entirely. That kills
         *  the "replay last 20 seconds at rotation" symptom users
         *  reported. */
        var recentSegments: ArrayDeque<String> = ArrayDeque(),
        /** Highest EXT-X-MEDIA-SEQUENCE we've served to ExoPlayer. When
         *  we rotate to a sibling whose mediaSeq is LOWER, the player
         *  sees the playlist go backwards in time → PlaylistStuckException
         *  ~12 s later (player waits for "new" segments that are
         *  actually older than what it already has). Reject such
         *  rotations and force a re-rotation to a different sibling. */
        var lastServedMediaSeq: Long = -1L,
        /** Wall-clock ms the most recent inner-playlist fetch took. Feeds
         *  the stale-while-revalidate check at the top of the inner
         *  handler — if the previous fetch was slow, serve the cached
         *  body immediately on the next request so ExoPlayer's buffer
         *  doesn't drain waiting through another 8-second CDN stall.
         *  Reset to 0 once we've served stale, so we don't loop on it. */
        var lastInnerFetchDurationMs: Long = 0L,
    )
    private val innerState = ConcurrentHashMap<String, InnerState>()

    /**
     * Default client for CDN fetches — WITH a real connection pool.
     *
     * A live playlist is refetched every few seconds forever. With pooling
     * disabled every one of those paid a fresh TCP + TLS handshake, and on
     * this TV's TLS stack that handshake — not the tiny playlist body — is
     * what the time goes on. Measured against the live CDNs: a fresh
     * connection costs ~0.58 s of which ~0.40 s is handshake, while the
     * second request on a kept-alive connection completes in ~0.18 s with a
     * 0 ms handshake. That is why the same channel is smooth in a browser
     * (one connection, reused) and stalls here: our fetch times swung between
     * 0.7 s and 14.7 s, which is handshake variance, and a single slow one
     * drains the live buffer.
     *
     * HTTP/1.1 ONLY. The live CDNs (api.cdnlivetv.tv, epidd, obstreamx) all
     * negotiate h2, and OkHttp then multiplexes EVERY request to that host —
     * the segment being downloaded, the next playlist poll, a feed probe —
     * onto ONE TCP connection. These origins throttle per connection (they
     * push viewers to P2P), so the whole channel was squeezed through one
     * throttled pipe and the tiny playlist poll queued behind a 4.5 MB
     * segment. Measured on DAZN LaLiga, same origin, order h2/h1/h1/h2:
     * h2 = 1077-1359 kbps with playlist polls averaging 21.9-24.7 s under
     * load; h1.1 = 1866-2425 kbps with polls averaging 286-313 ms. On the TV
     * that showed up as `inner attempt N timeout` (49-63 s) while the stream
     * sat frozen 81-93% of the time. With h1.1 each concurrent request gets
     * its own kept-alive connection from the pool.
     */
    private val pooledClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .connectionPool(okhttp3.ConnectionPool(6, 5, TimeUnit.MINUTES))
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .addInterceptor(HostGate)
        .build()

    /**
     * Fresh connection per request, for the ONE CDN family that requires it.
     *
     * Cloudflare's bot management on xameleon.phantemlis.top would 200 the
     * master and then 403 the inner playlist on the SAME reused connection
     * with identical headers — per-connection state, not per-URL policy. That
     * is a real behaviour and this client preserves the workaround; what was
     * wrong was applying it to every host. phantemlis has since been
     * deprioritised almost out of use, so the global cost bought us nothing.
     */
    private val freshConnClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
        .addInterceptor(HostGate)
        .build()

    /** Pooling by default; fresh connections only where a CDN demands them. */
    private fun clientFor(url: String): OkHttpClient =
        if (hostOf(url).endsWith("phantemlis.top")) freshConnClient else pooledClient

    /**
     * Bind the socket. Idempotent — repeated calls are no-ops. Returns true
     * if the proxy is alive after the call, false if bind failed.
     *
     * The user reported "failed to connect to localhost" on the mobile
     * build, which means ExoPlayer couldn't reach 127.0.0.1:PORT.
     * Previously [start] would silently swallow a bind IOException and
     * leave [server.isAlive] = false; callers would then hit the
     * `check(server.isAlive)` in [proxyUrl] and crash. Now bind failure
     * is logged + reported to telemetry, and [proxyUrl] returns null
     * instead of throwing so callers can fall through to the direct
     * stream URL.
     */
    fun start(): Boolean {
        if (server.isAlive) return true
        return runCatching {
            server.start(NanoHTTPD.SOCKET_READ_TIMEOUT, /* daemon = */ true)
            // NanoHTTPD.start() can return before the accept thread is
            // ready on slow devices; spin briefly until listeningPort is
            // valid OR a short deadline expires.
            val deadline = System.currentTimeMillis() + 1_500
            while (System.currentTimeMillis() < deadline &&
                (!server.isAlive || server.listeningPort <= 0)
            ) {
                runCatching { Thread.sleep(20) }
            }
            if (!server.isAlive || server.listeningPort <= 0) {
                Log.e(TAG, "Proxy bind succeeded but socket isn't usable")
                com.moviebox.tv.debug.Telemetry.note(
                    com.moviebox.tv.debug.Telemetry.Severity.ERROR,
                    "Live proxy bind unusable",
                )
                return@runCatching false
            }
            Log.i(TAG, "Proxy listening on 127.0.0.1:${server.listeningPort}")
            true
        }.getOrElse { e ->
            Log.e(TAG, "Proxy bind failed: ${e.message}", e)
            com.moviebox.tv.debug.Telemetry.note(
                com.moviebox.tv.debug.Telemetry.Severity.ERROR,
                "Live proxy bind failed: ${e.message?.take(120)}",
            )
            false
        }
    }

    /** Stop the socket. Safe to call repeatedly. */
    fun stop() {
        if (server.isAlive) server.stop()
    }

    /**
     * Stable URL ExoPlayer should play, or null if the proxy isn't running.
     * Caller is expected to handle null by falling back to the direct
     * stream URL (which works for ~60 min on a fresh resolve).
     */
    fun proxyUrl(channelId: String): String? {
        if (!server.isAlive || server.listeningPort <= 0) return null
        return "http://127.0.0.1:${server.listeningPort}/master/$channelId"
    }

    /**
     * Force-drop the cached upstream resolution for [channelId] so the
     * next /master or /inner fetch must re-resolve via [LiveResolver].
     * Called by [MainViewModel.refreshLiveStream] when the player hits an
     * error the proxy itself couldn't infer was a token death (e.g.
     * HlsPlaylistTracker.PlaylistStuckException, mid-segment HTTP failures
     * ExoPlayer reports without ever asking the proxy for a new /inner).
     *
     * Without this, the player loops: error → prepare() → /master → same
     * stale entry → /inner → same dead upstream URL → error → ... → 25
     * failures → WebView fallback (Adscore-blocked = black screen). With
     * this, the next /master fetch forces refreshCache(), the resolver
     * picks a fresh signed URL from donis, and the stream recovers in
     * place — exactly the "reconnect that actually works" the user wants.
     *
     * Also resets [LiveResolver]'s cachedHost so a host that's slowly
     * dying (or that we got stuck on) gets re-discovered.
     */
    /** One feed's measured health. */
    data class ProbeResult(
        val channelId: String,
        val ok: Boolean,
        /** Playlist round trip. The first thing that goes bad on a
         *  struggling feed. */
        val playlistMs: Long,
        /** Throughput actually achieved on a real segment, kbps. */
        val throughputKbps: Int,
        /** What the feed says it needs, kbps (0 when undeclared). */
        val declaredKbps: Int,
        val host: String,
        val note: String,
        /** How far the newest chunk ends behind real time, by the playlist's
         *  own clock (PROGRAM-DATE-TIME); -1 when the playlist has none. A
         *  source that has stalled or fallen behind shows it here
         *  (beIN Sports MENA English 1: 209 s on 2026-10-17). */
        val sourceLagSec: Int = -1,
        /** The CDN hosts its chunks are on. */
        val chunkHosts: String = "",
    ) {
        /** Achieved throughput over required bitrate. Below ~1.3 the feed
         *  has no margin and will bleed its buffer under any hiccup. */
        val headroom: Float
            get() = if (declaredKbps > 0 && throughputKbps > 0) {
                throughputKbps.toFloat() / declaredKbps
            } else 0f
    }

    /**
     * Measure a channel WITHOUT touching playback.
     *
     * The point is to answer "which of the feeds carrying this match is
     * actually healthy?" while the user keeps watching. Two constraints
     * shape it:
     *
     *  - It must not disturb the player: nothing here goes near ExoPlayer,
     *    the serving cache, or the rotation state.
     *  - It must not steal the bandwidth it is measuring. Pulling a full
     *    13 Mbps probe stream would starve the very playback we are trying
     *    to protect. So during playback we go by the chunks it has fetched
     *    anyway, and only read at most [PROBE_BYTES] or [PROBE_MS] from a host
     *    it isn't using: enough to measure rate, small enough to be background
     *    noise. A whole chunk is fetched only when nothing is playing.
     */
    suspend fun probe(channelId: String): ProbeResult {
        val t0 = System.currentTimeMillis()
        val master = runCatching {
            resolver.resolveStream(
                channelId,
                budgetMs = LiveResolver.PROBE_RESOLVE_BUDGET_MS,
                announce = false,
            )
        }.getOrNull()
            ?: return ProbeResult(
                channelId, false, 0, 0, 0, "", "could not resolve",
            )
        return probeUrl(channelId, master, t0)
    }

    /** Measure the stream at [master] (see [probe]): a playlist round trip and
     *  how its chunks would fetch, host by host. Also used to rate backup routes. */
    fun probeUrl(
        channelId: String,
        master: String,
        t0: Long = System.currentTimeMillis(),
    ): ProbeResult {
        val host = hostOf(master)

        val parsed = parseMaster(master)
            ?: return ProbeResult(
                channelId, false, System.currentTimeMillis() - t0, 0, 0, host,
                "master unreadable",
            )
        val (innerUrl, streamInf) = parsed
        val declaredKbps = (streamInf?.let { bandwidthOf(it) } ?: 0L).toInt() / 1000

        // Playlist timing.
        val tPl = System.currentTimeMillis()
        val plBody = runCatching {
            val sent = tokenized(innerUrl)
            clientFor(innerUrl).newCall(buildCdnRequest(sent).build())
                .execute().use { r ->
                    if (!r.isSuccessful) null else r.body?.string()?.let { unseal(it, sent) }
                }
        }.getOrNull()
        val playlistMs = System.currentTimeMillis() - tPl
        if (plBody.isNullOrBlank()) {
            return ProbeResult(
                channelId, false, playlistMs, 0, declaredKbps, host,
                "playlist failed",
            )
        }

        // Every chunk listed. They are shared out between CDN hosts and the
        // player loads them in order, so what a feed costs is the sum over all
        // of them. Reading just the newest one made the score depend on which
        // host it landed on, and counted the wait for the first byte against a
        // 512 KB read, which capped the score below what a heavy feed needs.
        // Measured against real fetches on the TV (2026-11-03): 39 of 50 probes
        // of 5 healthy feeds fell under the 1.3 bar. Sky Sports Main Event
        // scored 0.17-2.6 while it really fetched at 1.85x, so auto-switch
        // nearly always reported "no better feed".
        val chunks = listedChunks(plBody, innerUrl)
        if (chunks.isEmpty()) {
            return ProbeResult(
                channelId, false, playlistMs, 0, declaredKbps, host,
                "no segments listed",
            )
        }
        val byHost = chunks.groupBy { hostOf(it.first) }
        val chunkHosts = byHost.keys.joinToString(",") { it.substringBefore('.') }
        val speeds = HashMap<String, ChunkSpeed>()
        var sampledBytes = 0L
        var sampledSec = 0.0
        for ((chunkHost, listed) in byHost) {
            // The oldest listed on this host: the proxy holds the player
            // about 30 s behind live, so that's where it would be reading.
            val (url, sec) = listed.first()
            val head = chunkHead(url)
            val speed = speedOf(chunkHost, url, head)
                ?: return ProbeResult(
                    channelId, false, playlistMs, 0, declaredKbps, host,
                    "segment failed on ${chunkHost.substringBefore('.')}",
                    chunkHosts = chunkHosts,
                )
            speeds[chunkHost] = speed
            val size = head?.size ?: speed.sampleSize
            if (size > 0 && sec > 0.5) {
                sampledBytes += size
                sampledSec += sec
            }
        }
        val bytesPerSec = if (sampledSec > 0) sampledBytes / sampledSec else declaredKbps * 1000.0 / 8
        val videoMs = chunks.sumOf { it.second } * 1000
        val fetchMs = chunks.sumOf { (url, sec) ->
            speeds.getValue(hostOf(url)).msFor(bytesPerSec * sec)
        }.coerceAtLeast(1.0)
        // No declared bitrate? Work out what the feed really needs from the
        // segment itself: its full size over its duration.
        //
        // Nearly every feed that works today (epidd, obstreamx, cdnlivetv)
        // serves a MEDIA playlist with no #EXT-X-STREAM-INF, so there is no
        // BANDWIDTH to read. declaredKbps stayed 0, headroom came out 0, and
        // FeedRanker.best() filtered every one of them out — auto-switch
        // logged "found no feed clearing headroom 1.3 among 28" while 4 of
        // the 6 probed feeds were usable. Content-Length is the size of the
        // whole segment (measured: 4734780 B for a 10.0 s cdnlivetv segment =
        // 3788 kbps required), so this is the real requirement, not a guess.
        val requiredKbps = if (declaredKbps > 0) declaredKbps else (bytesPerSec * 8 / 1000).toInt()
        val how = if (declaredKbps > 0) "declared" else if (requiredKbps > 0) "from segment" else "unknown"
        // What it can be fetched at, so that headroom comes out as seconds of
        // video per second of fetching.
        val kbps = (requiredKbps * videoMs / fetchMs).toInt()
        // The newest chunk's end by the playlist's own clock.
        var pdtSec: Double? = null
        var lastEnd: Double? = null
        for (raw in plBody.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-PROGRAM-DATE-TIME:") ->
                    pdtSec = SourceRate.parsePdt(line.substringAfter(':'))
                line.startsWith("#EXTINF:") -> {
                    val d = line.substringAfter(':').substringBefore(',').toDoubleOrNull() ?: 0.0
                    pdtSec?.let { lastEnd = it + d; pdtSec = it + d }
                }
            }
        }
        val lagSec = lastEnd?.let { (System.currentTimeMillis() / 1000.0 - it).toInt() } ?: -1
        return ProbeResult(
            channelId, true, playlistMs, kbps, requiredKbps, host,
            "${(videoMs / 1000).toInt()}s of video in ${(fetchMs / 1000).toInt()}s, " +
                speeds.entries.joinToString { (h, s) -> "${h.substringBefore('.')}: ${s.how}" } +
                ", needs ${requiredKbps}kbps ($how)" +
                (if (lagSec >= 0) ", ${lagSec}s behind live" else ""),
            sourceLagSec = lagSec,
            chunkHosts = chunkHosts,
        )
    }

    /** Every chunk in a media playlist, oldest first, with its seconds. */
    private fun listedChunks(playlist: String, playlistUrl: String): List<Pair<String, Double>> {
        val out = ArrayList<Pair<String, Double>>()
        var seconds = 0.0
        for (raw in playlist.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXTINF:") ->
                    seconds = line.removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull() ?: 0.0
                line.isEmpty() || line.startsWith("#") -> Unit
                else -> {
                    val url = if (line.startsWith("http")) line else {
                        playlistUrl.substringBeforeLast('/') + "/" + line
                    }
                    out += url to seconds
                    seconds = 0.0
                }
            }
        }
        return out
    }

    /** What fetching a chunk from one host costs, in ms for a size in bytes. */
    private class ChunkSpeed(
        val how: String,
        /** Whole size of the chunk measured; -1 if not known here. */
        val sampleSize: Long,
        val msFor: (Double) -> Double,
    ) {
        val at = android.os.SystemClock.elapsedRealtime()
    }

    /** One chunk really fetched, unwrapped and ready. */
    private class Fetched(val at: Long, val bytes: Long, val ms: Long, val pieces: Boolean)

    /**
     * Chunks really fetched lately, per host: the best guide there is to what
     * the next one will cost, at no cost at all. A short sample can't stand in
     * for them. Measured on the TV (2026-11-03): four pieces came back in 53 ms,
     * making a 5 MB chunk look instant when it took 1-3 s, and the same four on
     * p19 took 1.2-8 s minutes apart, so scores swung fivefold and passed a feed
     * that really fetched at 1.1x.
     */
    private val fetched = ConcurrentHashMap<String, ArrayDeque<Fetched>>()

    private fun noteFetched(host: String, bytes: Long, ms: Long, pieces: Boolean) {
        val q = fetched.getOrPut(host) { ArrayDeque() }
        synchronized(q) {
            q.addLast(Fetched(android.os.SystemClock.elapsedRealtime(), bytes, ms, pieces))
            while (q.size > FETCHED_KEEP) q.removeFirst()
        }
    }

    /** Pieces take as many rounds of [ChunkPieces.connections] as they need,
     *  and a round lasts about as long as its slowest piece. One connection
     *  is simply size over rate. */
    private fun realSpeed(host: String): ChunkSpeed? {
        val q = fetched[host] ?: return null
        val now = android.os.SystemClock.elapsedRealtime()
        val recent = synchronized(q) { q.filter { now - it.at < FETCHED_FRESH_MS } }
        val last = recent.lastOrNull() ?: return null
        val same = recent.filter { it.pieces == last.pieces }
        if (last.pieces) {
            val piece = ChunkPieces.pieceBytes.toDouble()
            val connections = ChunkPieces.connections.coerceAtLeast(1)
            fun rounds(bytes: Double) = kotlin.math.ceil(bytes / piece / connections).coerceAtLeast(1.0)
            val round = same.map { it.ms / rounds(it.bytes.toDouble()) }.average()
            return ChunkSpeed("${same.size} chunks in pieces, ${round.toInt()}ms a round", -1) { size ->
                rounds(size) * round
            }
        }
        val perMs = same.sumOf { it.bytes }.toDouble() / same.sumOf { it.ms }.coerceAtLeast(1)
        return ChunkSpeed("${same.size} chunks at ${perMs.toInt()} KB/s", -1) { size -> size / perMs }
    }

    /** Short reads, for a host no chunk has come from lately. Hosts are shared
     *  by every feed on them, so one serves them all for [HOST_SPEED_KEEP_MS]. */
    private val hostSpeeds = ConcurrentHashMap<String, ChunkSpeed>()

    /** When the player last asked for a chunk: it is using the line. */
    @Volatile private var chunkAskedAt = 0L

    private fun playingNow(): Boolean =
        chunkAskedAt != 0L && android.os.SystemClock.elapsedRealtime() - chunkAskedAt < PLAYING_WITHIN_MS

    /** Size and kind of a chunk, for the price of 8 bytes. */
    private class ChunkHead(val size: Long, val disguised: Boolean)

    private fun chunkHead(url: String): ChunkHead? = runCatching {
        piecesClient.newCall(buildCdnRequest(url).header("Range", "bytes=0-7").build())
            .execute().use { r ->
                if (r.code != 206) return@use null
                val size = r.header("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                    ?: return@use null
                val first = r.body?.bytes() ?: return@use null
                ChunkHead(size, DisguisedSegment.isPng(first, first.size))
            }
    }.getOrNull()

    /**
     * What chunks cost from [host]. Recent real chunks if there are any, which
     * during playback there nearly always are. With nothing playing there is no
     * viewer to steal from, so fetch one whole chunk, the way playback would.
     * Otherwise a short read: a host playback isn't using, while it's using the
     * line.
     */
    private fun speedOf(host: String, url: String, head: ChunkHead?): ChunkSpeed? {
        if (debugProbeFresh) {
            fetched.remove(host)
            hostSpeeds.remove(host)
        }
        realSpeed(host)?.let { return it }
        hostSpeeds[host]?.takeIf {
            android.os.SystemClock.elapsedRealtime() - it.at < HOST_SPEED_KEEP_MS
        }?.let { return it }
        if (head?.disguised == true && !playingNow()) {
            fetchWholeChunk(host, url)
            realSpeed(host)?.let { return it }
        }
        return oneConnectionSpeed(url)?.also { hostSpeeds[host] = it }
    }

    /** One disguised chunk, by the same rules as [handleSegment]: 5 s on one
     *  connection, then pieces, remembering the host if it needed them. */
    private fun fetchWholeChunk(host: String, url: String) {
        val piecesOn = ChunkPieces.connections > 0
        if (!piecesOn || (host !in slowHosts && host != debugSlowHost)) {
            val t0 = System.currentTimeMillis()
            val call = clientFor(url).newCall(buildCdnRequest(url).build())
            val cut = segWatchdog.schedule({ runCatching { call.cancel() } }, HEALTHY_SEG_MS, TimeUnit.MILLISECONDS)
            val file = runCatching {
                call.execute().use { r -> if (r.isSuccessful) r.body?.bytes() else null }
            }.getOrNull()
            cut.cancel(false)
            val ms = System.currentTimeMillis() - t0
            if (file != null) {
                noteFetched(host, file.size.toLong(), ms, false)
                return
            }
            if (!piecesOn || ms < HEALTHY_SEG_MS) return
            noteSlowHost(host)
        }
        val job = ChunkPieces(SPEED_TEST, url, piecesClient) { buildCdnRequest(it) }
        val t0 = System.currentTimeMillis()
        job.start()
        job.await(PIECES_WAIT_MS)
        val file = job.take()
        job.cancel()
        if (file != null) noteFetched(host, file.size.toLong(), System.currentTimeMillis() - t0, true)
    }

    /** A short read on one connection. The wait for the first byte is kept
     *  apart from the rate: a chunk pays it once, whatever its size. */
    private fun oneConnectionSpeed(url: String): ChunkSpeed? = runCatching {
        val t0 = System.currentTimeMillis()
        clientFor(url).newCall(buildCdnRequest(url).build()).execute().use { r ->
            if (!r.isSuccessful) return@use null
            val firstByteMs = System.currentTimeMillis() - t0
            val body = r.body ?: return@use null
            val stream = body.byteStream()
            val buf = ByteArray(16 * 1024)
            var bytes = 0L
            while (true) {
                val n = stream.read(buf)
                if (n <= 0) break
                bytes += n
                if (bytes >= PROBE_BYTES) break
                if (System.currentTimeMillis() - t0 > PROBE_MS) break
            }
            if (bytes <= 0) return@use null
            val bodyMs = (System.currentTimeMillis() - t0 - firstByteMs).coerceAtLeast(1)
            val perMs = bytes.toDouble() / bodyMs
            ChunkSpeed(
                "one connection, ${firstByteMs}ms then ${perMs.toInt()} KB/s",
                body.contentLength(),
            ) { size -> firstByteMs + size / perMs }
        }
    }.getOrNull()

    /**
     * Resolve [channelId] straight into the serving cache and return the
     * master URL, or null if no source answered.
     *
     * Channel start used to resolve TWICE. The ViewModel pre-resolved via
     * [LiveResolver.resolveStream] to "prime" the proxy, but that result was
     * never stored anywhere the proxy reads — it only decided whether a URL
     * existed — so the player's first /master found an empty cache and ran
     * the whole race again. Measured on 7 starts: every one paid two full
     * races back to back (e.g. Viaplay Sports 1: 3.9 s race discarded, then a
     * 5.0 s race, first frame 11.3 s). Resolving here fills the cache, so the
     * player's first /master is a hit and the start costs one race.
     */
    suspend fun prime(channelId: String): String? =
        // Stays on the short budget: playChannel AWAITS this before it opens
        // the player, so a patient prime here means the viewer stares at a
        // blank screen for a minute. Patience belongs in
        // [primeInBackground], after the player is up.
        refreshCache(channelId)?.masterUrl

    /** Keep resolving after the caller has given up waiting.
     *
     *  The blocking prime is bounded by what a viewer will sit through (9 s).
     *  When the source is trickling that is simply not enough — measured
     *  2026-09-26, the wrapper page is 644 KB (168 KB gzipped) served at
     *  ~13 KB/s, so ~15 s at best — and the player then starts with an empty
     *  cache, fails, retries, fails again and stops. That is exactly the
     *  "plays, then fails, reconnects, then stops" report.
     *
     *  So let the resolve continue on the proxy's own scope with the patient
     *  budget. The player is already up and its /master retries hit the same
     *  cache, so it recovers on its own once the answer lands. */
    fun primeInBackground(channelId: String) {
        scope.launch {
            runCatching {
                refreshCache(channelId, LiveResolver.PATIENT_RESOLVE_BUDGET_MS)
            }
        }
    }

    /** Resolve AND parse the master for [channelId] — the same two steps a
     *  real start takes, so a non-null answer means "this device could play
     *  it". For the background [HomeSweepWorker]: patient, because nothing is
     *  waiting on it, and it does not need the proxy's server running. */
    suspend fun verify(channelId: String): String? =
        refreshCache(channelId, LiveResolver.PATIENT_RESOLVE_BUDGET_MS, announce = false)?.masterUrl

    fun invalidate(channelId: String) {
        Log.i(DIAG, "PROXY ch=$channelId INVALIDATE (caller-requested)")
        cache.remove(channelId)
        innerState.remove(channelId)
        history.remove(channelId)
        servedStart.remove(channelId)
        lastServed.remove(channelId)
        // Start the channel with a clean slate — a fresh session gets a
        // fresh window, and yesterday's dead names must not block it.
        deadSegments.remove(channelId)
        // NOTE: deliberately does NOT clear the source-down back-off.
        // invalidate() is called on the AUTOMATIC retry path, so clearing it
        // here let every auto-retry wipe the back-off and the resolve/503
        // loop resumed within seconds — the honest "source is down" message
        // appeared and was then overwritten by "Preparing player…" again.
        // Only an explicit user re-selection should give a dead source a
        // fresh chance; see [clearSourceDown].
        resolver.resetCachedHost()
    }

    /** The internet is back after an outage that began at [sinceMs]:
     *  back-offs and "server gone" marks made meanwhile only say the
     *  connection was down, so give every channel a clean start. */
    fun onNetworkBack(sinceMs: Long) {
        val held = sourceDownUntil.size
        sourceDownUntil.clear()
        sourceDownStreak.clear()
        lastResolveFail.clear()
        resolver.forgetOutage(sinceMs)
        resolver.resetCachedHost()
        Log.i(DIAG, "PROXY internet back — cleared $held source back-off(s)")
    }

    // ---- internals ----

    private inner class ProxyServer : NanoHTTPD("127.0.0.1", /* port = */ 0) {
        override fun serve(session: IHTTPSession): Response {
            val uri = session.uri ?: return notFound()
            return when {
                uri.startsWith("/master/") -> handleMaster(uri.removePrefix("/master/"))
                uri.startsWith("/inner/")  -> handleInner(uri.removePrefix("/inner/"))
                uri.startsWith("/seg/")    -> {
                    // /seg/<channelId>/<base64-url>. channelId is needed
                    // so a 403 → invalidate hits the right cache entry.
                    val rest = uri.removePrefix("/seg/")
                    val slash = rest.indexOf('/')
                    if (slash <= 0) notFound() else handleSegment(
                        channelId = rest.substring(0, slash),
                        encodedUrl = rest.substring(slash + 1),
                    )
                }
                else -> notFound()
            }
        }

        private fun notFound() = newFixedLengthResponse(
            Response.Status.NOT_FOUND, "text/plain", "not found",
        )
    }

    /**
     * Fetch a segment from the upstream CDN. The segment URL is signed
     * with an IP-bound token that expires every ~30 s; ExoPlayer fetching
     * direct used to surface as a 403 every ~30 s ("stream stuck for a
     * few seconds, plays, stuck again"). Routing segments through here
     * lets us detect that 403 in one place, invalidate the proxy cache
     * + re-resolve, then retry the segment ONCE on a freshly-signed URL.
     * Most of the time the fresh resolve gives us a sibling URL with a
     * matching segment name so playback continues seamlessly.
     */
    private fun handleSegment(channelId: String, encodedUrl: String): NanoHTTPD.Response {
        val originalUrl = runCatching {
            String(android.util.Base64.decode(encodedUrl, android.util.Base64.URL_SAFE))
        }.getOrNull() ?: return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.BAD_REQUEST, "text/plain", "bad url")

        // The call in flight, so a body read that has stalled can be cut off
        // from the watchdog (see readDisguisedBody).
        var lastCall: okhttp3.Call? = null
        var lastUrl = originalUrl
        fun fetchOnce(url: String): okhttp3.Response? = runCatching {
            lastUrl = url
            if (debugBlockedHost != null && hostOf(url) == debugBlockedHost) {
                throw java.net.ConnectException("refused (blocked for a test)")
            }
            clientFor(url).newCall(
                buildCdnRequest(url).build()
            ).also { lastCall = it }.execute()
        }.getOrNull()

        // A segment we already proved is gone never comes back — the live
        // window only moves forward. Fail it instantly instead of paying
        // another upstream round trip for a known 403.
        val segName = originalUrl.substringAfterLast('/').substringBefore('?')
        if (isSkippedSegment(channelId, segName)) return emptySegment()
        // Its server stopped answering and playback moved to a backup: the
        // chunks the player still has queued from the old playlist can't
        // come, so skip them at once instead of waiting 8 s on each.
        if (resolver.isUnreachable(channelId, hostOf(originalUrl))) {
            return emptySegment()
        }
        // Test hook (/api/debug/skipchunk): skip the next chunk on purpose
        // to see the player carry on past it.
        if (debugSkipNext == channelId) {
            debugSkipNext = null
            markSkippedSegment(channelId, segName)
            Log.w(DIAG, "PROXY ch=$channelId SEG ${shortSeg(originalUrl)} SKIPPED for a test")
            return emptySegment()
        }
        if (isDeadSegment(channelId, segName)) {
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.NOT_FOUND,
                "text/plain", "segment rolled out of the live window",
            )
        }

        val segT0 = System.currentTimeMillis()
        chunkAskedAt = android.os.SystemClock.elapsedRealtime()
        noteAsked(channelId, originalUrl)
        // Test hook (/api/debug/gate?missing=): this host's chunks are gone.
        if (debugMissingHost != null && hostOf(originalUrl) == debugMissingHost) {
            noteChunkMissing(channelId, segName, originalUrl)
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.NOT_FOUND, "text/plain", "upstream 404 (test)",
            )
        }
        // A host known to be slow on one connection goes straight to pieces:
        // the first try would only spend 5 s finding that out again. If the
        // host refuses instead, the usual handling below deals with it.
        val chunkHost = hostOf(originalUrl)
        if ((chunkHost in slowHosts || chunkHost == debugSlowHost) &&
            ChunkPieces.connections > 0 && chunkHost != debugBlockedHost
        ) {
            val job = fetchInPieces(channelId, originalUrl, segName, segT0)
            if (!job.refused) {
                return serveWhole(
                    channelId, originalUrl, segName, job.take(), false, segT0, -1L,
                    job.contentType, pieces = true,
                )
            }
        }
        // The first try gets [SEG_FIRST_BYTES_MS] to answer and send its
        // first bytes, then it is cut off and a fresh connection tries.
        // Waiting out the socket's 15 s instead froze El Clasico on
        // Viaplay Sports 1 UK (2026-10-25): a chunk sat unanswered for 15 s
        // and the retry fetched all 1.5 MB of it in 0.37 s; the next stuck
        // one hung the channel for 45 s and walked the viewer off the feed.
        val firstBytes = segWatchdog.schedule(
            { runCatching { lastCall?.cancel() } }, SEG_FIRST_BYTES_MS, TimeUnit.MILLISECONDS,
        )
        var resp = fetchOnce(originalUrl)
        if (resp == null || !resp.isSuccessful) firstBytes.cancel(false)
        if (resp == null && System.currentTimeMillis() - segT0 >= SEG_FIRST_BYTES_MS) {
            return stuckChunk(channelId, originalUrl, segName, segT0, "no answer")
        }
        if (resp == null) {
            // Was silent: a failed segment left no trace in the log.
            Log.w(DIAG, "PROXY ch=$channelId SEG ${shortSeg(originalUrl)} fetch failed " +
                "after ${System.currentTimeMillis() - segT0}ms")
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
                "text/plain", "segment fetch failed",
            )
        }
        // 401/403/410 = signed token died. Resolve a fresh upstream, find
        // the same-named segment in the new playlist, refetch. If the
        // segment file name carries forward (most CDN siblings reuse
        // the live-edge segment names) the retry succeeds.
        if (resp.code in listOf(401, 403, 410)) {
            val code = resp.code
            resp.close()

            // Two very different failures share these status codes:
            //
            //   a) the signed token expired, but the segment is still in
            //      the live window  -> re-resolve and refetch (below).
            //   b) the segment has rolled OUT of the window  -> it exists
            //      on no CDN, and never will again.
            //
            // We used to treat every one as (a): nuke the cache, re-resolve
            // (~4 s), rotate CDN, retry the same name. Observed on CNN, the
            // same segment 403'd across three rotations
            // (xameleon -> api.cdnlivetv.tv -> xameleon) while the playlist
            // itself kept advancing normally -- ~4 s of dead time per
            // attempt, buffer drained to zero, and the stream wedged.
            //
            // The freshest inner playlist is the authority on which is
            // which: if the name isn't listed any more, it rolled off.
            // Fail fast with 404 so the player abandons that chunk and
            // resyncs to the live edge instead of us chasing a ghost.
            val stillListed = innerState[channelId]?.lastGoodBody
                ?.contains(segName) ?: true
            if (!stillListed) {
                markDeadSegment(channelId, segName)
                Log.w(
                    DIAG,
                    "PROXY ch=$channelId SEG $code on ${shortSeg(originalUrl)} " +
                        "— rolled out of the live window, failing fast " +
                        "(no re-resolve, no rotation)",
                )
                return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.NOT_FOUND,
                    "text/plain", "segment rolled out of the live window",
                )
            }

            Log.w(DIAG, "PROXY ch=$channelId SEG $code on " +
                "${shortSeg(originalUrl)} — token dead but still in window; " +
                "invalidating + retry with fresh URL")
            cache.remove(channelId)
            val fresh = runBlocking { refreshCache(channelId) }
            if (fresh != null) {
                val freshUrl = mapSegmentToFreshUrl(originalUrl, fresh.innerUrl)
                if (freshUrl != null) {
                    resp = fetchOnce(freshUrl)
                    if (resp == null) {
                        return NanoHTTPD.newFixedLengthResponse(
                            NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
                            "text/plain", "segment retry failed",
                        )
                    }
                    // A fresh token that still 4xxs means the segment is
                    // gone regardless of what the cached playlist claimed.
                    // Remember it so the next request short-circuits.
                    if (resp.code in listOf(401, 403, 410)) {
                        markDeadSegment(channelId, segName)
                        Log.w(
                            DIAG,
                            "PROXY ch=$channelId SEG ${resp.code} on " +
                                "${shortSeg(originalUrl)} again after refresh " +
                                "— marking dead",
                        )
                    }
                }
            }
        }
        // Gone because the source dropped it from its list: a chunk we kept
        // after the source moved on (see history), or one the player asked
        // for again after a seek. A 404 here is fatal to the player once its
        // two quick retries are spent, and it restarted the channel: TNT
        // Sports 1 on cdn.hdm1.net, 2 s after a back-edge seek re-asked for a
        // kept chunk the server had already deleted (2026-11-18). An empty
        // chunk skips that stretch and the picture carries on.
        if (resp.code == 404 &&
            innerState[channelId]?.lastGoodBody?.contains(segName) == false
        ) {
            resp.close()
            markSkippedSegment(channelId, segName)
            notePrunesDropped(channelId)
            Log.w(DIAG, "PROXY ch=$channelId SEG 404 on ${shortSeg(lastUrl)} host=${hostOf(lastUrl)} — " +
                "no longer listed and deleted at the source; skipped instead of failing the player")
            return emptySegment()
        }
        if (!resp.isSuccessful) {
            val code = resp.code
            resp.close()
            // Was passed on without a trace; the 404s of 2026-11-07 left no
            // line in the log at all.
            if (code == 404) noteChunkMissing(channelId, segName, lastUrl)
            else Log.w(DIAG, "PROXY ch=$channelId SEG HTTP $code on ${shortSeg(lastUrl)} host=${hostOf(lastUrl)}")
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.lookup(code) ?: NanoHTTPD.Response.Status.INTERNAL_ERROR,
                "text/plain", "upstream $code",
            )
        }
        val ct = resp.header("Content-Type") ?: "video/mp2t"
        // STREAM the segment through; do not buffer it first.
        //
        // This used to be `resp.body.bytes()` — the whole segment pulled into
        // a ByteArray before the player saw one byte. Measured: segments are
        // ~1.9 MB of 4 s video on a stream that must sustain 3.96 Mbps, so
        // buffering serialised every fetch (CDN download THEN player read)
        // when the two should overlap, and each segment allocated 1.9 MB on a
        // device sitting at 37 MB free. Handing over the body stream lets the
        // player consume bytes as they arrive, which is what a direct fetch
        // does — and a direct fetch of these same segments measured 5-19 Mbps
        // against the 3.96 needed.
        //
        // NanoHTTPD closes the InputStream when it finishes, and closing
        // OkHttp's byteStream releases the response — so no explicit close
        // here, and closing early would truncate the body.
        val body = resp.body
        if (body == null) {
            resp.close()
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
                "text/plain", "empty segment",
            )
        }
        val len = body.contentLength()
        val stream = body.byteStream()

        // Peek at the first bytes. A real TS segment starts with the sync byte
        // and goes on streaming exactly as before; only a disguised one is
        // buffered. Some CDNs now serve the stream inside a PNG — see
        // DisguisedSegment — which ExoPlayer rejects outright with "Cannot
        // find sync byte", failing the whole channel.
        val head = ByteArray(8)
        var got = 0
        while (got < head.size) {
            val n = runCatching { stream.read(head, got, head.size - got) }.getOrDefault(-1)
            if (n < 0) break
            got += n
        }
        firstBytes.cancel(false)
        if (got < head.size && System.currentTimeMillis() - segT0 >= SEG_FIRST_BYTES_MS) {
            resp.close()
            return stuckChunk(channelId, originalUrl, segName, segT0, "no data")
        }
        if (DisguisedSegment.isPng(head, got)) {
            var file = readDisguisedBody(
                channelId, originalUrl, lastCall, stream, head, got, len, segT0,
            )
            resp.close()
            // A connection that stalls holds the whole channel: the player
            // loads chunks in order, so nothing after this one plays either.
            // TNT Sports 3, 2026-10-15: one 7 MB chunk took 64 s on a stuck
            // connection while playlist fetches on others answered in
            // 0.23 s; the picture froze for 31 s and recovery skipped 35 s
            // of the match. A fresh connection fetches it in 1-2 s, and pieces
            // are fresh connections too: they cover that case and the host
            // that is simply slow, which a second lone connection can't help.
            var retried = false
            var pieces = false
            if (file == null) {
                retried = true
                if (ChunkPieces.connections > 0) {
                    noteSlowHost(hostOf(lastUrl))
                    pieces = true
                    file = fetchInPieces(channelId, lastUrl, segName, segT0).take()
                } else {
                    file = fetchFresh(channelId, lastUrl)
                }
            }
            return serveWhole(
                channelId, originalUrl, segName, file, retried, segT0, len, ct, pieces,
            )
        }
        val joined = java.io.SequenceInputStream(
            java.io.ByteArrayInputStream(head, 0, got), stream,
        )
        return if (len >= 0) {
            NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, ct, joined, len,
            )
        } else {
            // Length unknown (chunked upstream): stream it on without one.
            NanoHTTPD.newChunkedResponse(
                NanoHTTPD.Response.Status.OK, ct, joined,
            )
        }
    }

    /** The first try at a chunk gave nothing in time ([what]): one try on a
     *  fresh connection, then the same rules as a chunk whose body stalls. */
    private fun stuckChunk(
        channelId: String, originalUrl: String, segName: String, segT0: Long, what: String,
    ): NanoHTTPD.Response {
        Log.w(DIAG, "PROXY ch=$channelId SEG ${shortSeg(originalUrl)} $what after " +
            "${System.currentTimeMillis() - segT0}ms — trying a fresh connection")
        var file = fetchFresh(channelId, originalUrl)
        var pieces = false
        // Silent, then too slow on a second connection as well. Time is left
        // before the player gives up: the host may just be slow. Only a host
        // of disguised chunks is marked for it: those are read whole anyway,
        // and plain ones are better streamed straight through to the player.
        if (file == null && ChunkPieces.connections > 0) {
            pieces = true
            file = fetchInPieces(channelId, originalUrl, segName, segT0).take()
            if (file != null && DisguisedSegment.isPng(file, file.size)) {
                noteSlowHost(hostOf(originalUrl))
            }
        }
        return serveWhole(
            channelId, originalUrl, segName, file, true, segT0, -1L, "video/mp2t", pieces,
        )
    }

    /** Hosts that have been too slow on one connection. Kept for as long as
     *  the app runs: pieces cost nothing noticeable on a host that recovers,
     *  and finding out again costs 5 s of an empty buffer. */
    private val slowHosts: MutableSet<String> = ConcurrentHashMap.newKeySet()

    private fun noteSlowHost(host: String) {
        if (slowHosts.add(host)) {
            Log.w(DIAG, "PROXY $host is too slow on one connection — its chunks come in pieces from now on")
        }
    }

    /** Chunks being fetched in pieces, by name. The player waits [PIECES_WAIT_MS]
     *  at most; if it asks again it finds the same download further along. */
    private val pieceJobs = ConcurrentHashMap<String, ChunkPieces>()

    /** For [ChunkPieces]: its connections stay open between chunks, one chunk
     *  from a host arriving every 10 s or so, and a single stalled request
     *  loses little, because another connection asks for that piece again. */
    private val piecesClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .connectionPool(okhttp3.ConnectionPool(64, 30, TimeUnit.SECONDS))
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .addInterceptor(HostGate)
        .build()

    /**
     * Fetch a chunk in pieces, waiting until the player's patience is nearly up.
     * Finished or not, the job comes back; take() gives null when the chunk
     * isn't there yet, and if it is still coming, the next ask picks it up.
     */
    private fun fetchInPieces(
        channelId: String, url: String, segName: String, askedAt: Long,
    ): ChunkPieces {
        // Leaving a channel stops what it was fetching, which would otherwise
        // compete with the new channel's chunks on the same slow route.
        pieceJobs.entries.removeAll { (_, other) ->
            (other.channelId != channelId).also { if (it) other.cancel() }
        }
        val fresh = ChunkPieces(channelId, url, piecesClient) { buildCdnRequest(it) }
        val running = pieceJobs.putIfAbsent(segName, fresh)
        val job = running ?: fresh.also {
            it.start()
            segWatchdog.schedule(
                { if (pieceJobs.remove(segName, it)) it.cancel() },
                PIECES_KEEP_MS, TimeUnit.MILLISECONDS,
            )
        }
        val early = running != null && segName in prefetched
        // Fetched ahead with a few connections: it is wanted now.
        if (running != null) running.boost(ChunkPieces.connections)
        val wait = (PIECES_WAIT_MS - (System.currentTimeMillis() - askedAt)).coerceAtLeast(1_000L)
        val done = job.await(wait)
        if (done) pieceJobs.remove(segName, job)
        prefetched.remove(segName)
        val waited = System.currentTimeMillis() - askedAt
        if (done) ChunkPieces.adapt(waited, segDurations[segName] ?: DEFAULT_CHUNK_MS)
        Log.i(DIAG, "PROXY ch=$channelId SEG ${shortSeg(url)} ${shortHost(url)} " +
            "${if (done) "in pieces" else "pieces still coming"}: ${job.describe()}" +
            if (early) ", fetched ahead, player waited ${waited}ms" else "")
        return job
    }

    /** Chunks [prefetchSlowChunks] started, by name. */
    private val prefetched: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Chunk lengths from the playlists' EXTINF, by name; for [ChunkPieces.adapt]. */
    private val segDurations = ConcurrentHashMap<String, Long>()

    /**
     * Start the next chunks on a slow host as soon as a playlist lists them.
     *
     * The player sits ~30 s behind the live edge and asks for one chunk at a
     * time, so a chunk on p19 used to start downloading only when it was
     * already due: at 300-700 KB/s a 6-7 MB chunk took 10-20 s for 6 s of
     * video and the buffer drained (Sky Sport 8 NZ, 2026-11-07). Listed
     * chunks are known half a minute before they are needed. Fetching the
     * next [PREFETCH_AHEAD] of them early, on a few connections each, turns
     * that half minute into download time; when the player asks, the job is
     * found running and gets the full connection count.
     *
     * Bounded: chunks after the last one asked for only, at most
     * [PREFETCH_AHEAD] at once per channel, dropped after [PIECES_KEEP_MS] if
     * nobody comes for them. Fast hosts are left alone.
     */
    private fun prefetchSlowChunks(channelId: String, body: String) {
        if (ChunkPieces.connections <= 0 || slowHosts.isEmpty()) return
        val lastAsked = askedChunks[channelId]?.let { synchronized(it) { it.lastOrNull() } }
        var duration = DEFAULT_CHUNK_MS
        val listed = ArrayList<String>()
        for (raw in body.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF:")) {
                line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull()
                    ?.let { duration = (it * 1000).toLong() }
                continue
            }
            if (!line.startsWith("http")) continue
            segDurations[line.substringAfterLast('/').substringBefore('?')] = duration
            listed += line
        }
        while (segDurations.size > 64) segDurations.keys.firstOrNull()?.let { segDurations.remove(it) }
        // Only what the player hasn't asked for yet. Before it has asked for
        // anything, it will start near the beginning of the list.
        val from = lastAsked?.let { a -> listed.indexOfFirst { shortSeg(it) == a } + 1 } ?: 0
        if (from < 0 || from >= listed.size) return
        // Fetched ahead and not yet taken, whether still coming or waiting.
        var running = pieceJobs.entries.count { (name, job) ->
            job.channelId == channelId && name in prefetched
        }
        for (url in listed.subList(from, minOf(listed.size, from + PREFETCH_AHEAD + 1))) {
            if (running >= PREFETCH_AHEAD) break
            if (hostOf(url) !in slowHosts) continue
            val name = url.substringAfterLast('/').substringBefore('?')
            if (pieceJobs.containsKey(name) || isSkippedSegment(channelId, name)) continue
            val job = ChunkPieces(channelId, url, piecesClient, PREFETCH_CONNECTIONS) { buildCdnRequest(it) }
            if (pieceJobs.putIfAbsent(name, job) != null) continue
            prefetched += name
            job.start()
            segWatchdog.schedule(
                {
                    if (pieceJobs.remove(name, job)) job.cancel()
                    prefetched.remove(name)
                },
                PIECES_KEEP_MS, TimeUnit.MILLISECONDS,
            )
            running++
            Log.i(DIAG, "PROXY ch=$channelId SEG ${shortSeg(url)} ${shortHost(url)} fetching ahead")
        }
    }

    private fun shortHost(url: String): String = hostOf(url).substringBefore('.')

    /** A chunk read whole ([file]; null if every try failed): unwrapped if
     *  disguised, skipped or failed if missing. */
    private fun serveWhole(
        channelId: String, originalUrl: String, segName: String, file: ByteArray?,
        retried: Boolean, segT0: Long, len: Long, ct: String, pieces: Boolean = false,
    ): NanoHTTPD.Response {
        val dlMs = System.currentTimeMillis() - segT0
        // Slow on a fresh connection too: this one file is slow at the
        // CDN (TNT Sports 3, 11:14 the same day: 100 KB/s on three
        // connections in a row while the chunks around it came in 1-2 s;
        // the picture froze 45 s). Waiting for it costs a freeze and
        // then a jump of 30+ s; skipping it costs one chunk. Only when
        // the channel's other chunks are arriving fine — on a line
        // that is slow for everything, skipping would just play nothing.
        // At most one a minute: skipping is for the odd bad file. When
        // slow chunks are the norm (seen on the emulator 2026-10-17:
        // most USA Network chunks at ~75 KB/s), skipping each one turned
        // playback into a run of 11-second jumps; waiting lets the stall
        // check move the viewer to a feed that downloads properly.
        if (file == null) fetched.remove(hostOf(originalUrl))
        if (file == null && recentlyHealthy(channelId) && !skippedRecently(channelId)) {
            lastSkipAt[channelId] = android.os.SystemClock.elapsedRealtime()
            markSkippedSegment(channelId, segName)
            pieceJobs.remove(segName)?.cancel()
            Log.w(DIAG, "PROXY ch=$channelId SEG ${shortSeg(originalUrl)} SKIPPED after " +
                "${dlMs}ms: slow on every connection while the chunks around it " +
                "arrive quickly — the player moves on to the next one")
            return emptySegment()
        }
        if (file == null) {
            Log.w(DIAG, "PROXY ch=$channelId SEG ${shortSeg(originalUrl)} read failed " +
                "after ${dlMs}ms (len=$len)")
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
                "text/plain", "segment read failed",
            )
        }
        val size = file.size
        val tU = System.currentTimeMillis()
        val png = DisguisedSegment.isPng(file, file.size)
        val ts = if (png) DisguisedSegment.unwrap(file) else null
        if (ts != null) {
            val (buf, tsLen) = ts
            // One line per segment: how long it took to arrive and to
            // unwrap, and its timestamp span — so a gap between two
            // consecutive segments, or one arriving too slowly to keep
            // up, is visible instead of guessed at.
            val pts = DisguisedSegment.ptsRange(buf, tsLen)
            Log.i(DIAG, "PROXY ch=$channelId SEGSTAT ${shortSeg(originalUrl)} " +
                "bytes=$size/$len dl=${dlMs}ms${if (retried) " retried" else ""}" +
                "${if (pieces) " pieces" else ""} host=${shortHost(originalUrl)} " +
                "unwrap=${System.currentTimeMillis() - tU}ms " +
                "ts=$tsLen pts=" + (pts?.let { "%.3f..%.3f".format(it.first / 90000.0, it.second / 90000.0) } ?: "none"))
            pts?.let { notePts(channelId, originalUrl, it) }
            if (!retried) {
                noteFetched(hostOf(originalUrl), size.toLong(), System.currentTimeMillis() - segT0, pieces)
            }
            if (!retried && dlMs < HEALTHY_SEG_MS) noteHealthy(channelId)
            // It got here on one connection, but too slowly to rely on.
            if (!retried && !pieces && dlMs >= HEALTHY_SEG_MS) noteSlowHost(hostOf(originalUrl))
            if (unwrapLogged.add(channelId)) {
                Log.i(
                    DIAG,
                    "PROXY ch=$channelId SEG was a PNG-disguised stream — " +
                        "unwrapped $size -> $tsLen bytes of MPEG-TS",
                )
            }
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK, "video/mp2t",
                java.io.ByteArrayInputStream(buf, 0, tsLen), tsLen.toLong(),
            )
        }
        if (png) Log.w(DIAG, "PROXY ch=$channelId SEG is a PNG with no stream inside")
        else Log.i(DIAG, "PROXY ch=$channelId SEGSTAT ${shortSeg(originalUrl)} " +
            "bytes=$size dl=${dlMs}ms${if (retried) " retried" else ""}" +
            "${if (pieces) " pieces" else ""} host=${shortHost(originalUrl)} plain")
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, ct,
            java.io.ByteArrayInputStream(file, 0, size), size.toLong(),
        )
    }

    /**
     * Read the rest of a disguised chunk, giving up when its connection has
     * plainly stalled: under [SEG_SLOW_MIN_FRACTION] of it after
     * [SEG_SLOW_CHECK_MS], or not finished [SEG_BODY_BUDGET_MS] after the
     * request went out. Normal chunks take 1-3 s (7 MB at 25-50 Mbps).
     * Null when it gave up or the read failed; the caller tries a fresh
     * connection.
     */
    private fun readDisguisedBody(
        channelId: String,
        url: String,
        call: okhttp3.Call?,
        stream: java.io.InputStream,
        head: ByteArray,
        got: Int,
        len: Long,
        startedAt: Long,
    ): ByteArray? {
        val out = java.io.ByteArrayOutputStream(
            if (len in 1..Int.MAX_VALUE.toLong()) len.toInt() else 2_000_000,
        )
        out.write(head, 0, got)
        // A read that gets nothing at all blocks; only cancelling the call
        // from outside ends it before the socket's own 15 s timeout.
        val left = (SEG_BODY_BUDGET_MS - (System.currentTimeMillis() - startedAt))
            .coerceAtLeast(1_000L)
        val watchdog = segWatchdog.schedule(
            { runCatching { call?.cancel() } }, left, TimeUnit.MILLISECONDS,
        )
        try {
            val buf = ByteArray(64 * 1024)
            var total = got.toLong()
            while (true) {
                val n = stream.read(buf)
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
                val el = System.currentTimeMillis() - startedAt
                if (len > 0 && el > SEG_SLOW_CHECK_MS && total < len * SEG_SLOW_MIN_FRACTION) {
                    Log.w(DIAG, "PROXY ch=$channelId SEG ${shortSeg(url)} stalling: " +
                        "${total / 1024} of ${len / 1024} KB after ${el}ms — asking again")
                    runCatching { call?.cancel() }
                    return null
                }
            }
            return out.toByteArray()
        } catch (e: java.io.IOException) {
            Log.w(DIAG, "PROXY ch=$channelId SEG ${shortSeg(url)} read stopped after " +
                "${System.currentTimeMillis() - startedAt}ms (${out.size() / 1024} of " +
                "${len / 1024} KB): ${e.javaClass.simpleName} — asking again")
            return null
        } finally {
            watchdog.cancel(false)
        }
    }

    /** One more try at a chunk, on a new connection that is used for
     *  nothing else and bounded as a whole. Null if it fails too. */
    private fun fetchFresh(channelId: String, url: String): ByteArray? {
        val t0 = System.currentTimeMillis()
        val call = retryClient.newCall(buildCdnRequest(url).build())
        val bytes = runCatching {
            call.execute().use { r ->
                val body = r.body
                if (!r.isSuccessful || body == null) return@use null
                val len = body.contentLength()
                val out = java.io.ByteArrayOutputStream(
                    if (len in 1..Int.MAX_VALUE.toLong()) len.toInt() else 2_000_000,
                )
                val input = body.byteStream()
                val buf = ByteArray(64 * 1024)
                var total = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    total += n
                    // As slow as the first try: it's the file, not the
                    // connection. Don't spend the rest of the budget on it.
                    if (len > 0 && System.currentTimeMillis() - t0 > FRESH_SLOW_CHECK_MS &&
                        total < len * FRESH_SLOW_MIN_FRACTION
                    ) {
                        call.cancel()
                        return@use null
                    }
                }
                out.toByteArray()
            }
        }.getOrNull()
        Log.i(DIAG, "PROXY ch=$channelId SEG ${shortSeg(url)} fresh connection " +
            (if (bytes != null) "got ${bytes.size / 1024} KB" else "failed too") +
            " in ${System.currentTimeMillis() - t0}ms")
        return bytes
    }

    /** Cuts off chunk reads that run past their budget. */
    private val segWatchdog: java.util.concurrent.ScheduledExecutorService =
        java.util.concurrent.Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "seg-watchdog").apply { isDaemon = true }
        }

    /** For [fetchFresh]: its own pool with nothing kept, so the retry can't
     *  land back on the connection that stalled, and a cap on the whole
     *  call so it can't stall the same way. */
    private val retryClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(6, TimeUnit.SECONDS)
        .callTimeout(SEG_RETRY_BUDGET_MS, TimeUnit.MILLISECONDS)
        .connectionPool(okhttp3.ConnectionPool(0, 1, TimeUnit.SECONDS))
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .addInterceptor(HostGate)
        .build()

    /** For the route survey: does [url] answer with a playlist, using the
     *  same headers playback would. "ok" plus what kind, or why not. */
    fun checkPlaylist(url: String): String = runCatching {
        clientFor(url).newCall(buildCdnRequest(tokenized(url)).build()).execute().use { r ->
            if (!r.isSuccessful) return@use "HTTP ${r.code}"
            val body = r.body?.string().orEmpty()
            when {
                !body.trimStart().startsWith("#EXTM3U") -> "not a playlist"
                "#EXT-X-STREAM-INF" in body -> "ok (master)"
                else -> "ok (" + body.lineSequence().count { it.startsWith("#EXTINF") } + " segments)"
            }
        }
    }.getOrElse { "${it.javaClass.simpleName}: ${it.message?.take(80)}" }

    /** Channels already reported as serving disguised segments; one log line
     *  per channel per session, not one per segment. */
    private val unwrapLogged: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** Per channel: the last segment's URL and the end of its timestamps. */
    private val lastSegPts = ConcurrentHashMap<String, Pair<String, Long>>()
    /** Per channel: when a re-sent chunk of the match was seen. */
    private val repeats = ConcurrentHashMap<String, MutableList<Long>>()
    /** Per channel, since it last started: its chunks in the order the player asked for them. */
    private val askedChunks = ConcurrentHashMap<String, ArrayDeque<String>>()

    private fun noteAsked(channelId: String, url: String) {
        val name = shortSeg(url)
        val asked = askedChunks.getOrPut(channelId) { ArrayDeque() }
        synchronized(asked) {
            if (name !in asked) {
                asked.addLast(name)
                while (asked.size > ASKED_CHUNKS_KEEP) asked.removeFirst()
            }
        }
    }

    /**
     * Spot a feed re-sending part of the match it already sent: a NEW
     * segment (different URL) whose timestamps start well before where the
     * previous one ended. TNT Sports 4 UK did it on 2026-10-14 — two
     * segments 6 s apart, both pts 54256.888..54262.628 — and the player,
     * handed the same seconds twice, rebuffered and lost its place in the
     * live window. Twice inside [REPEAT_WINDOW_MS] marks the feed broken
     * (see [FeedRanker.markBroken]); a retry of the same URL doesn't count.
     */
    private fun notePts(channelId: String, url: String, range: Pair<Long, Long>) {
        // Only chunks in the order they were asked for can be compared. One
        // can finish late: at a channel start the player moves on from its
        // first load (its proactive seek does this), the proxy can't see it
        // hang up, and that chunk arrives after newer ones, which looked like
        // the source re-sending part of the match. Two of those would mark a
        // healthy feed broken.
        val name = shortSeg(url)
        val asked = askedChunks[channelId] ?: return
        val prev = lastSegPts[channelId]
        val late = synchronized(asked) {
            val at = asked.indexOf(name)
            at < 0 || (prev != null && at < asked.indexOf(shortSeg(prev.first)))
        }
        if (late) return
        lastSegPts[channelId] = url to range.second
        if (prev == null || shortSeg(prev.first) == name) return
        val back = prev.second - range.first // 90 kHz ticks
        // 1-60 s backwards: a repeat. More is a restart/discontinuity (or
        // the 33-bit clock wrapping), not the same seconds sent twice.
        if (back < REPEAT_MIN_TICKS || back > REPEAT_MAX_TICKS) return
        val now = android.os.SystemClock.elapsedRealtime()
        val seen = repeats.getOrPut(channelId) { mutableListOf() }
        val count = synchronized(seen) {
            seen.add(now)
            seen.removeAll { now - it > REPEAT_WINDOW_MS }
            seen.size
        }
        Log.w(
            DIAG,
            "PROXY ch=$channelId REPEAT: segment starts ${"%.1f".format(back / 90000.0)}s " +
                "before the previous one ended ($count in ${REPEAT_WINDOW_MS / 60_000} min)",
        )
        if (count >= REPEATS_TO_BREAK) {
            FeedRanker.markBroken(channelId, "it keeps repeating parts of the match")
        }
    }

    /** Carry the OLD segment's last path component into the NEW inner
     *  playlist's path. Live CDNs use stable segment numbering at the
     *  live-edge across siblings, so the same name usually lives at
     *  /new/host/path/<name>?fresh-token. */
    private fun mapSegmentToFreshUrl(oldUrl: String, freshInnerUrl: String): String? {
        val oldSeg = oldUrl.substringAfterLast('/').substringBefore('?')
        if (oldSeg.isBlank()) return null
        val base = freshInnerUrl.substringBeforeLast('/', missingDelimiterValue = "")
        if (base.isBlank()) return null
        // Keep the inner playlist's query string if present — most CDN
        // segments share the same signed query as the playlist.
        val q = freshInnerUrl.substringAfter('?', missingDelimiterValue = "")
        return if (q.isBlank()) "$base/$oldSeg" else "$base/$oldSeg?$q"
    }

    /**
     * Segment names proven gone, per channel. Bounded and FIFO-evicted: the
     * live window only moves forward, so a short memory is enough to break
     * the retry loop without growing across a long session.
     */
    private val deadSegments = ConcurrentHashMap<String, LinkedHashSet<String>>()

    /** Chunks given up on as stuck (see handleSegment); asked for again,
     *  they are answered empty at once. */
    private val skippedSegments = ConcurrentHashMap<String, LinkedHashSet<String>>()

    private fun isSkippedSegment(channelId: String, seg: String): Boolean {
        val set = skippedSegments[channelId] ?: return false
        return synchronized(set) { seg in set }
    }

    private fun markSkippedSegment(channelId: String, seg: String) {
        if (seg.isBlank()) return
        val set = skippedSegments.getOrPut(channelId) { LinkedHashSet() }
        synchronized(set) {
            set.add(seg)
            while (set.size > DEAD_SEGMENT_MEMORY) {
                val oldest = set.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
    }

    /** An empty chunk: the player finds no frames in it and goes on to the
     *  next, skipping that stretch instead of waiting on it. */
    private fun emptySegment(): NanoHTTPD.Response = NanoHTTPD.newFixedLengthResponse(
        NanoHTTPD.Response.Status.OK, "video/mp2t",
        java.io.ByteArrayInputStream(ByteArray(0)), 0L,
    )

    /** Per channel: when recent chunks arrived quickly on the first try. */
    private val healthySegs = ConcurrentHashMap<String, ArrayDeque<Long>>()

    private fun noteHealthy(channelId: String) {
        val q = healthySegs.getOrPut(channelId) { ArrayDeque() }
        val now = android.os.SystemClock.elapsedRealtime()
        synchronized(q) {
            q.addLast(now)
            while (q.size > 8) q.removeFirst()
        }
    }

    /** At least [HEALTHY_MIN] quick chunks in the last [HEALTHY_WINDOW_MS]:
     *  the line and the feed are fine, so one slow chunk is that chunk. */
    /** When a chunk was last skipped as stuck, per channel. */
    private val lastSkipAt = ConcurrentHashMap<String, Long>()

    private fun skippedRecently(channelId: String): Boolean {
        val at = lastSkipAt[channelId] ?: return false
        return android.os.SystemClock.elapsedRealtime() - at < SKIP_MIN_GAP_MS
    }

    private fun recentlyHealthy(channelId: String): Boolean {
        val q = healthySegs[channelId] ?: return false
        val now = android.os.SystemClock.elapsedRealtime()
        return synchronized(q) { q.count { now - it < HEALTHY_WINDOW_MS } >= HEALTHY_MIN }
    }

    private fun markDeadSegment(channelId: String, seg: String) {
        if (seg.isBlank()) return
        val set = deadSegments.getOrPut(channelId) { LinkedHashSet() }
        synchronized(set) {
            set.add(seg)
            while (set.size > DEAD_SEGMENT_MEMORY) {
                val oldest = set.iterator()
                if (!oldest.hasNext()) break
                oldest.next()
                oldest.remove()
            }
        }
    }

    private fun isDeadSegment(channelId: String, seg: String): Boolean {
        if (seg.isBlank()) return false
        val set = deadSegments[channelId] ?: return false
        return synchronized(set) { set.contains(seg) }
    }

    private fun shortSeg(u: String): String =
        u.substringAfterLast('/').substringBefore('?').take(30)

    /** Serve a master playlist pointing at our own /inner/<id> endpoint. */
    private fun handleMaster(channelId: String): NanoHTTPD.Response {
        // A new start begins behind the live edge, so its first chunk starts
        // before the last one of the previous visit ended. Coming back within
        // half a minute twice marked a healthy feed broken (2026-11-03).
        lastSegPts.remove(channelId)
        askedChunks.remove(channelId)

        // Make sure we've at least resolved once, so the upstream master body
        // is available to learn the codecs/resolution headers from. If we
        // can't resolve right now, return 503 and let ExoPlayer retry.
        val entry = ensureCached(channelId)
            ?: return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
                "text/plain", "resolver unavailable",
            )

        // Use the codecs/bandwidth line from the real master if we have it,
        // otherwise a sensible 720p60 H.264 default. ExoPlayer just needs
        // *some* STREAM-INF entry to pick the variant.
        val streamInf = entry.streamInfLine
            ?: """#EXT-X-STREAM-INF:BANDWIDTH=9000000,RESOLUTION=1280x720,""" +
                """FRAME-RATE=59.940,CODECS="avc1.640020,mp4a.40.2""""
        val innerUrl = "http://127.0.0.1:${server.listeningPort}/inner/$channelId"
        val body = buildString {
            appendLine("#EXTM3U")
            appendLine(streamInf)
            appendLine(innerUrl)
        }
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK,
            "application/vnd.apple.mpegurl",
            body,
        )
    }

    /**
     * Serve the upstream inner playlist body, re-resolving lazily if our
     * cache is stale. We always fetch the upstream playlist live (never
     * cache its body) because the segment list is rolling.
     */
    private fun handleInner(
        channelId: String,
        allowRotate: Boolean = true,
    ): NanoHTTPD.Response {
        val entry = ensureCached(channelId)
            ?: return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
                "text/plain", "resolver unavailable",
            )
        // Background refresh if we're past the soft TTL — keeps the next
        // fetch landing on a still-fresh token. A server whose links were
        // seen to expire sooner (see LinkLifetime) is renewed before that.
        // Quietly: a renewal is not something to tell the viewer about, and
        // one at a time, a minute apart if it fails.
        val linkAge = System.currentTimeMillis() - entry.resolvedAtMs
        val renewAfter = LinkLifetime.renewAfterMs(hostOf(entry.innerUrl))
            ?.coerceAtMost(REFRESH_AT_MS) ?: REFRESH_AT_MS
        if (linkAge > renewAfter) {
            val now = System.currentTimeMillis()
            val last = lastRenewAt[channelId] ?: 0L
            if (now - last > RENEW_RETRY_MS) {
                lastRenewAt[channelId] = now
                Log.i(DIAG, "PROXY ch=$channelId RENEW link after ${linkAge / 1000}s " +
                    "(renew at ${renewAfter / 1000}s) host=${hostOf(entry.innerUrl)}")
                startRenewal(channelId, "before it expires")
            }
        }
        // Its link expired and a fresh one is on its way: the old one only
        // answers 403, so the player gets the playlist it already has and
        // plays on from its cushion meanwhile.
        expiredLinks[channelId]?.let { (url, _) ->
            if (url == entry.innerUrl && renewing.containsKey(channelId)) {
                servePrevious(channelId)?.let { return it }
            }
        }

        val state = innerState.getOrPut(channelId) { InnerState() }
        val tStart = System.currentTimeMillis()

        // Try the cached upstream URL up to MAX_INNER_RETRIES times. The
        // rotation policy is intentionally conservative now:
        //   - 4xx auth codes (401/403/410) mean the signed token is dead —
        //     rotate immediately, retrying the same URL is pointless.
        //   - 5xx codes mean origin/CDN trouble. We retry the SAME upstream
        //     a few times across THIS request, and only commit to a sibling
        //     rotation after [ROTATE_AFTER_5XX_RUN] **consecutive** request
        //     boundaries have failed. The previous policy rotated on the
        //     first 5xx, which during normal phantemlis hiccups would yank
        //     ExoPlayer onto a different sibling whose playlist has its OWN
        //     EXT-X-MEDIA-SEQUENCE numbering — surfaced as "the stream
        //     plays then jumps backward and repeats some content," which
        //     is what the user has been reporting.
        // Stale-while-revalidate check: if we have a fresh last-good
        // playlist body AND the previous fetch just took a long time
        // (upstream is slow), serve the cached body FIRST — the segment
        // list inside is still valid (each segment URL points at the
        // same CDN node with its own retry budget) and ExoPlayer keeps
        // pulling segments while we refresh the playlist in-line
        // afterwards. Without this, a single 8-second inner fetch
        // drains ExoPlayer's 22 s buffer to zero and the user sees a
        // pause icon over a black frame. With it, the buffer stays full
        // through the CDN hiccup.
        val cachedForFast = state.lastGoodBody
        val cacheAgeForFast = System.currentTimeMillis() - state.lastGoodAtMs
        if (cachedForFast != null &&
            cacheAgeForFast < FRESH_CACHE_STALE_SERVE_MS &&
            state.lastInnerFetchDurationMs >= SLOW_INNER_FETCH_MS
        ) {
            state.staleServeStreak += 1
            if (allowRotate && state.staleServeStreak >= MAX_STALE_SERVES) {
                // This CDN is not having a hiccup, it cannot serve us. Drop the
                // cached route so the next request re-resolves onto a different
                // one — the same thing "Restart live" does by hand, which is
                // what actually recovered this channel during diagnosis.
                Log.w(DIAG, "PROXY ch=$channelId ROTATE: ${state.staleServeStreak} " +
                    "consecutive stale serves (prev-dt=" +
                    "${state.lastInnerFetchDurationMs}ms) — dropping route")
                LiveStatus.note("Switching to a faster source…")
                state.staleServeStreak = 0
                state.lastInnerFetchDurationMs = 0L
                state.lastGoodBody = null
                cache.remove(channelId)
                // Re-enter ONCE with the route gone: the cache miss makes this
                // pass resolve afresh, landing on a different CDN. allowRotate
                // is false on the way back in so a channel where every CDN is
                // slow degrades to the old stale-serve behaviour instead of
                // recursing.
                return handleInner(channelId, allowRotate = false)
            }
            Log.i(DIAG, "PROXY ch=$channelId STALE_SERVE age=${cacheAgeForFast}ms " +
                "prev-dt=${state.lastInnerFetchDurationMs}ms " +
                "streak=${state.staleServeStreak}")
            LiveStatus.note("Slow connection to the stream — using the cached playlist…")
            // Reset the slow flag so we don't stale-serve forever; the
            // next fetch attempt (kicked off by the ExoPlayer poll ~5 s
            // from now) gets a real try before we consider this route
            // again.
            state.lastInnerFetchDurationMs = 0L
            // The playlist the player last got, kept chunks included: a
            // shorter one would leave a player that sits in them behind the
            // window.
            val again = lastServed[channelId]
            if (again == null) noteServedStart(channelId, cachedForFast)
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK,
                "application/vnd.apple.mpegurl", again ?: withHoldBack(cachedForFast),
            )
        }

        var lastResponseCode: Int? = null
        var lastWasAuthDead = false
        var expiredRenewal = false
        var noAnswer = 0
        var lastWasUnreachable = false
        for (attempt in 1..MAX_INNER_RETRIES) {
            val tAttempt = System.currentTimeMillis()
            val r = if (debugRefuseNext == channelId) {
                debugRefuseNext = null
                Log.w(DIAG, "PROXY ch=$channelId playlist answered 403 for a test")
                runCatching {
                    okhttp3.Response.Builder()
                        .request(Request.Builder().url(entry.innerUrl).build())
                        .protocol(okhttp3.Protocol.HTTP_1_1)
                        .code(403).message("refused for a test")
                        .build() to ""
                }
            } else runCatching { fetchUpstreamInner(entry.innerUrl) }
            state.lastInnerFetchDurationMs = System.currentTimeMillis() - tAttempt
            val resp = r.getOrNull()
            if (resp != null && resp.first.isSuccessful) {
                state.consecutive5xx = 0
                // A renewed link to the same playlist (same address, new
                // token) is the same source: its numbering and chunk names
                // carry straight on, nothing to splice.
                val sourceChanged = state.lastServedFrom != null &&
                    !sameStream(state.lastServedFrom!!, entry.innerUrl)
                val crossingBoundary = state.rotationPending || sourceChanged

                // Discontinuity-suppression: if we just crossed a sibling
                // boundary but the new playlist's first segment is one we
                // already served (mirror feeds + adjacent CDN nodes often
                // share the same segment filenames in the live window),
                // it's a true CONTINUATION — trim the overlap and skip
                // the EXT-X-DISCONTINUITY tag. Without this, ExoPlayer
                // would flush the codec at the splice and re-render the
                // overlap segments from the new sibling, producing the
                // "replay last 20s on rotation" symptom.
                val (servedBody, discInserted) = if (crossingBoundary) {
                    trimOverlapOrInjectDiscontinuity(
                        resp.second, state.recentSegments,
                    )
                } else resp.second to false

                // mediaSeq-regression guard: if a sibling rotation
                // gave us a playlist whose mediaSeq is lower than the
                // last one we served, the player would see time go
                // backwards and stall ~12 s later with
                // PlaylistStuckException. Reject this body, mark the
                // rotation as still pending, and re-fall through to
                // the retry/rotate loop — next attempt will get a
                // different sibling. We hand back lastGoodBody so
                // ExoPlayer keeps consuming what it has.
                val newMediaSeq = extractMediaSeq(servedBody) ?: -1L
                val regressing = crossingBoundary &&
                    state.lastServedMediaSeq >= 0 &&
                    newMediaSeq in 0 until state.lastServedMediaSeq
                // Tell a RESET apart from a desync. A sibling that is merely
                // behind is a few segments back; a drop to a fraction of the
                // old number means upstream restarted and is now numbering
                // from scratch, so the old baseline is meaningless and holding
                // onto it strands us forever. Re-baseline instead of rejecting.
                val looksLikeReset = regressing &&
                    newMediaSeq < state.lastServedMediaSeq - RESET_DROP_SEGMENTS
                // Escape hatch for everything else: however good the reason,
                // never reject for longer than this. A stale playlist served
                // indefinitely is worse than one discontinuity.
                val now = System.currentTimeMillis()
                if (regressing && state.regressedSinceMs == 0L) {
                    state.regressedSinceMs = now
                }
                val stuckTooLong = regressing &&
                    state.regressedSinceMs > 0L &&
                    now - state.regressedSinceMs > REGRESSION_MAX_MS
                if (regressing && (looksLikeReset || stuckTooLong)) {
                    Log.w(DIAG, "PROXY ch=$channelId ACCEPT rebaseline: " +
                        "was=${state.lastServedMediaSeq} got=$newMediaSeq " +
                        "(${if (looksLikeReset) "upstream restarted" else "stuck too long"}) " +
                        "host=${hostOf(entry.innerUrl)}")
                    state.regressedSinceMs = 0L
                    state.recentSegments.clear()   // old segments are meaningless now
                } else if (regressing) {
                    Log.w(DIAG, "PROXY ch=$channelId REJECT regressed " +
                        "rotation: was=${state.lastServedMediaSeq} " +
                        "got=$newMediaSeq host=${hostOf(entry.innerUrl)} — " +
                        "serving lastGoodBody, will retry rotation")
                    state.rotationPending = true
                    val body = lastServed[channelId] ?: state.lastGoodBody ?: servedBody
                    noteServedStart(channelId, body)
                    return NanoHTTPD.newFixedLengthResponse(
                        NanoHTTPD.Response.Status.OK,
                        "application/vnd.apple.mpegurl",
                        body,
                    )
                }

                state.rotationPending = false
                state.regressedSinceMs = 0L
                state.staleServeStreak = 0
                state.lastServedFrom = entry.innerUrl
                state.lastGoodBody = servedBody
                state.lastGoodAtMs = System.currentTimeMillis()
                if (newMediaSeq >= 0) state.lastServedMediaSeq = newMediaSeq
                rememberRecentSegments(state, servedBody)
                // Clean playback = the resolver's blacklist for this
                // channel is stale. Reset so a channel that briefly
                // 403'd but has now healed can race all CDNs equally
                // again on the next re-resolve.
                resolver.reportSuccess(channelId)
                // How fast the source is really feeding this channel: a feed
                // can download fast and still be fed at 68% of real time
                // (see SourceRate). Give up on it like a broken feed.
                SourceRate.note(channelId, hostOf(entry.innerUrl), resp.second)?.let { why ->
                    FeedRanker.markBroken(channelId, why)
                }
                // Played fine for a while: look up this channel's backups in
                // the background, so a dead server can be swapped out fast.
                val nowGood = System.currentTimeMillis()
                if (state.goodSinceMs == 0L) state.goodSinceMs = nowGood
                if (nowGood - state.goodSinceMs > BACKUP_LOOKUP_AFTER_MS &&
                    resolver.wantsBackupSurvey(channelId)
                ) {
                    val playingHost = hostOf(entry.innerUrl)
                    scope.launch {
                        resolver.findBackups(channelId, playingHost) { url ->
                            probeUrl(channelId, url).takeIf { it.ok }?.headroom?.toDouble()
                        }
                    }
                }

                val dt = System.currentTimeMillis() - tStart
                // Real playlist data reached the player — the source is
                // alive, whatever it did a moment ago.
                sourceDownStreak.remove(channelId)
                sourceDownUntil.remove(channelId)
                Log.i(DIAG, "PROXY ch=$channelId inner OK attempt=$attempt " +
                    "dt=${dt}ms disc=$discInserted host=${hostOf(entry.innerUrl)} " +
                    "mediaSeq=$newMediaSeq " +
                    "crossedBoundary=$crossingBoundary")
                // Rewrite segment URLs to go through /seg/$channelId/. With
                // direct upstream URLs, ExoPlayer's segment fetches hit the
                // CDN's signed-URL gate and 403 every ~30 s when the token
                // rotates — user-visible as "playback stuck for a few
                // seconds, plays, stuck again." With this rewrite, segment
                // fetches reach our proxy which can detect 403 in one
                // place, invalidate + re-resolve, and refetch with a
                // fresh-token URL transparently.
                val rewrittenBody = withHoldBack(
                    extendWindow(
                        channelId,
                        rewriteSegmentUrls(
                            body = servedBody, channelId = channelId,
                            baseUrl = entry.innerUrl,
                        ),
                        host = hostOf(entry.innerUrl),
                    ),
                )
                lastServed[channelId] = rewrittenBody
                runCatching { prefetchSlowChunks(channelId, servedBody) }
                return NanoHTTPD.newFixedLengthResponse(
                    NanoHTTPD.Response.Status.OK,
                    "application/vnd.apple.mpegurl",
                    rewrittenBody,
                )
            }
            if (resp != null) {
                lastResponseCode = resp.first.code
                com.moviebox.tv.debug.Telemetry.onHttpError(resp.first.code, entry.innerUrl)
                lastWasAuthDead = resp.first.code in listOf(401, 403, 410)
                // A link that has been playing for a while and is now
                // refused has expired; the route that gave it is fine and
                // gives a fresh one (see LinkLifetime). Blaming the route
                // here put the only working route aside for 20 min and lost
                // the match (2026-12-05).
                val linkAge = System.currentTimeMillis() - entry.resolvedAtMs
                if (lastWasAuthDead &&
                    // A ban says when to come back; that isn't an expiry.
                    resp.first.header("Retry-After") == null &&
                    renewFailedFor[channelId] != entry.innerUrl &&
                    state.lastServedFrom?.let { sameStream(it, entry.innerUrl) } == true &&
                    state.goodSinceMs > 0L &&
                    linkAge >= LinkLifetime.MIN_EXPIRY_MS
                ) {
                    val host = hostOf(entry.innerUrl)
                    LinkLifetime.noteExpired(host, linkAge)
                    Log.w(DIAG, "PROXY ch=$channelId link EXPIRED after ${linkAge / 1000}s " +
                        "(HTTP ${resp.first.code}) host=$host — fresh link from the same route")
                    // Renew in the background, patiently (the site can take
                    // 20 s to answer: 2026-12-05 17:35 it didn't take a
                    // connection for 30 s), while the player plays on from
                    // the playlist it has. Asking in line made the player
                    // wait on the lookup and get an error when it ran out.
                    expiredLinks[channelId] = entry.innerUrl to System.currentTimeMillis()
                    startRenewal(channelId, "expired")
                    servePrevious(channelId)?.let { return it }
                    expiredRenewal = true
                    break
                }
                if (lastWasAuthDead) {
                    // Tell the resolver this CDN is handing back dead
                    // tokens for this channel. After AVOID_AFTER_FAILURES
                    // strikes the next resolveStream will filter that
                    // CDN out of the race — the /plus/ → vinix path (if
                    // available) or another sibling will win instead of
                    // us being stuck in the same xameleon 403 loop.
                    resolver.reportAuthFailure(channelId, hostOf(entry.innerUrl))
                    // The route that produced this stream will produce the
                    // same refused family again; try the next one.
                    resolver.reportDeadRoute(channelId)
                    LiveStatus.note("Stream blocked — trying another…")
                    break  // token death — go rotate now
                }
            } else {
                Log.w(TAG, "inner attempt $attempt for $channelId: " +
                    "${r.exceptionOrNull()?.message}")
                com.moviebox.tv.debug.NetworkMonitor.noteNetworkError(r.exceptionOrNull())
                // No internet: the server is not to blame, and five more
                // tries only delay the player's own wait for the way back.
                if (com.moviebox.tv.debug.NetworkMonitor.isOffline()) break
                // No answer at all (refused, timed out). With a backup known,
                // two in a row is enough: move to it instead of spending ~40 s
                // more on a server that has gone away.
                noAnswer += 1
                if (noAnswer >= UNREACHABLE_AFTER && resolver.hasBackups(channelId) &&
                    !com.moviebox.tv.debug.NetworkMonitor.isOffline()
                ) {
                    resolver.reportUnreachable(channelId, hostOf(entry.innerUrl))
                    LiveStatus.note("Switching to a backup server…")
                    lastWasUnreachable = true
                    break
                }
            }
            if (attempt < MAX_INNER_RETRIES) {
                runCatching { Thread.sleep((200L shl (attempt - 1)).coerceAtMost(1_000)) }
            }
        }

        // Decide whether this request justifies a sibling rotation.
        val transientServerErr = lastResponseCode != null &&
            (lastResponseCode in 500..504 || lastResponseCode in 520..524)
        if (transientServerErr) {
            state.consecutive5xx += 1
        }
        val shouldRotate = lastWasAuthDead || lastWasUnreachable ||
            (transientServerErr && state.consecutive5xx >= ROTATE_AFTER_5XX_RUN)

        if (shouldRotate) {
            Log.i(DIAG, "PROXY ch=$channelId ROTATE code=$lastResponseCode " +
                "authDead=$lastWasAuthDead unreachable=$lastWasUnreachable " +
                "5xxRun=${state.consecutive5xx} " +
                "fromHost=${hostOf(entry.innerUrl)}")
            cache.remove(channelId)
            val refreshed = runBlocking { refreshCache(channelId, announce = !expiredRenewal) }
            if (refreshed != null && refreshed.innerUrl != entry.innerUrl) {
                // A fresh link to the same playlist: serve it the normal way
                // (chunks through us, hold-back, the kept window). The raw
                // body below hands the player the server's own chunk
                // addresses and drops the window it was playing in.
                if (allowRotate && sameStream(refreshed.innerUrl, entry.innerUrl)) {
                    Log.i(DIAG, "PROXY ch=$channelId RENEWED same stream " +
                        "host=${hostOf(refreshed.innerUrl)}")
                    return handleInner(channelId, allowRotate = false)
                }
                runCatching { fetchUpstreamInner(refreshed.innerUrl) }
                    .getOrNull()
                    ?.takeIf { it.first.isSuccessful }
                    ?.let { ok ->
                        state.consecutive5xx = 0
                        state.rotationPending = false
                        state.lastServedFrom = refreshed.innerUrl
                        // Same continuation check as the main success
                        // path — trim overlap if the new sibling shares
                        // segment URIs with what we just served.
                        val (servedBody, disc) =
                            trimOverlapOrInjectDiscontinuity(
                                ok.second, state.recentSegments,
                            )
                        state.lastGoodBody = servedBody
                        state.lastGoodAtMs = System.currentTimeMillis()
                        rememberRecentSegments(state, servedBody)
                        Log.i(DIAG, "PROXY ch=$channelId ROTATE OK " +
                            "newHost=${hostOf(refreshed.innerUrl)} " +
                            "mediaSeq=${extractMediaSeq(servedBody)} disc=$disc")
                        history.remove(channelId)
                        lastServed.remove(channelId)
                        noteServedStart(channelId, servedBody)
                        // Chunks through us, as on every other path: handed
                        // over raw, they went to the server without our
                        // headers (or, if relative, to us under /inner/).
                        val rewritten = withHoldBack(
                            rewriteSegmentUrls(
                                body = servedBody, channelId = channelId,
                                baseUrl = refreshed.innerUrl,
                            ),
                        )
                        lastServed[channelId] = rewritten
                        return NanoHTTPD.newFixedLengthResponse(
                            NanoHTTPD.Response.Status.OK,
                            "application/vnd.apple.mpegurl", rewritten,
                        )
                    }
                // Resolver swap happened but the new URL also failed right
                // now. Mark the rotation as pending so the *next* successful
                // /inner/ response carries the discontinuity tag.
                state.rotationPending = true
            }
        }

        // Last-good cache: if we have a successful body that's still
        // fresh, return it. ExoPlayer keeps reading the segments inside
        // (which usually still work — they live on a separate CDN node
        // than the playlist endpoint that just 5xx'd). This is the most
        // impactful smoothing knob: hides upstream nginx hiccups from
        // the user entirely instead of surfacing them as "stop and play".
        val cached = state.lastGoodBody
        val cacheAge = System.currentTimeMillis() - state.lastGoodAtMs
        if (cached != null && cacheAge < LAST_GOOD_TTL_MS) {
            Log.i(DIAG, "PROXY ch=$channelId CACHE_HIT age=${cacheAge}ms " +
                "code=$lastResponseCode")
            val again = lastServed[channelId]
            if (again == null) noteServedStart(channelId, cached)
            return NanoHTTPD.newFixedLengthResponse(
                NanoHTTPD.Response.Status.OK,
                "application/vnd.apple.mpegurl", again ?: cached,
            )
        }
        Log.w(DIAG, "PROXY ch=$channelId GIVE_UP code=$lastResponseCode " +
            "cacheAge=${cacheAge}ms (returning 503)")
        // An authoritative 4xx on the INNER playlist counts toward the
        // source-down streak too.
        //
        // The first version of this only counted resolve/master failures,
        // which missed the exact case observed on Nicktoons: the master
        // fetch SUCCEEDS and the inner playlist answers 403 (authDead) every
        // time, so ensureCached kept succeeding, the streak kept resetting,
        // and the loop ran forever with an optimistic badge. The token the
        // CDN hands us simply is not accepted; re-resolving produces another
        // one that is refused the same way.
        if (lastResponseCode in listOf(401, 403, 410)) {
            val streak = (sourceDownStreak[channelId] ?: 0) + 1
            sourceDownStreak[channelId] = streak
            if (streak >= SOURCE_DOWN_STREAK) {
                sourceDownUntil[channelId] =
                    System.currentTimeMillis() + SOURCE_DOWN_COOLDOWN_MS
                Log.w(
                    DIAG,
                    "PROXY ch=$channelId source DOWN (inner $lastResponseCode x$streak) " +
                        "— backing off ${SOURCE_DOWN_COOLDOWN_MS / 1000}s",
                )
                LiveStatus.note("This channel's source is down — try another")
            }
        }
        // Out of retries AND no fresh cache. 503 = "retry me" rather than
        // "give up" so ExoPlayer doesn't burn its own retry budget on
        // this one.
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.SERVICE_UNAVAILABLE,
            "text/plain", "upstream busy (${lastResponseCode ?: "timeout"})",
        )
    }

    /**
     * Insert an `#EXT-X-DISCONTINUITY` tag before the first segment in the
     * playlist body. Tells ExoPlayer "the stream you're about to read is
     * NOT the same continuous timeline as what came before" — required by
     * HLS spec when stitching across upstreams that may have unrelated
     * media-sequence numbering. Without this, the player either time-warps
     * (segments at a wildly different sequence number are treated as
     * gap-filling and re-rendered) or throws a behind-live-window error
     * and snaps back, which is what the user described as "repeats some
     * parts when reconnecting".
     */
    private fun hostOf(url: String): String =
        runCatching { url.substringAfter("//").substringBefore('/') }
            .getOrDefault("?")

    /** Two links to the same playlist on the same server, differing only in
     *  their token (`…/hls/k5ain40fwo2ja.m3u8?s=…&e=…`). */
    private fun sameStream(a: String, b: String): Boolean =
        a.substringBefore('?').substringBefore('#') ==
            b.substringBefore('?').substringBefore('#')

    /** Build an outbound request matching what Cloudflare-fronted CDNs
     *  (xameleon, vinix) expect from a real browser tab. Missing the
     *  Sec-Fetch-* / Sec-Ch-Ua-* / Accept-* / Accept-Encoding trio was
     *  triggering Cloudflare's bot-management 403 even when Referer and
     *  Origin were correct — confirmed by the FOX USA log on 2026-07-15
     *  where every /inner fetch got 403 despite headers being right.
     *  The full desktop-Chrome header set matches what dlhd.st's own
     *  iframe player sends when the video works in-browser.
     *
     *  PLUS: layers on the exact header bundle [JsIframeResolver]
     *  captured from a headless WebView the last time it fetched an
     *  m3u8 on this host. The WebView's headers include per-iframe
     *  cookies + resolver-specific quirks that the static Chrome set
     *  can't cover — user's observation that "headers change across
     *  players and channels" was the diagnosis, and the CapturedHeaders
     *  overlay is the fix. Captured entries take priority over our
     *  static defaults. */
    private fun buildCdnRequest(url: String): Request.Builder {
        val builder = Request.Builder().url(url)
            .header("User-Agent", CHROME_UA)
            .header("Referer", refererFor(url))
            .header("Origin", originFor(url))
            .header("Accept", "*/*")
            .header("Accept-Language", "en-US,en;q=0.9")
            .header("Accept-Encoding", "identity")  // don't compress video
            .header("Sec-Fetch-Site", "cross-site")
            .header("Sec-Fetch-Mode", "cors")
            .header("Sec-Fetch-Dest", "empty")
            .header("Sec-Ch-Ua",
                "\"Chromium\";v=\"131\", \"Not_A Brand\";v=\"24\", \"Google Chrome\";v=\"131\"")
            .header("Sec-Ch-Ua-Mobile", "?0")
            .header("Sec-Ch-Ua-Platform", "\"Windows\"")
        // Overlay browser-observed headers if we have a fresh record for
        // this host. `header(name, value)` replaces prior values —
        // captured Referer/Origin/Cookie override our static defaults.
        val host = hostOf(url)
        CapturedHeaders.headersFor(host)?.forEach { (name, value) ->
            builder.header(name, value)
        }
        // What the source's own player sent, when it has taught us.
        Lessons.forHost(host)?.headers?.forEach { (name, value) -> builder.header(name, value) }
        return builder
    }

    private val holdBackLogged: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /**
     * Chunks already served for each channel, kept after they leave the
     * source's playlist, so the player can fall further behind live than the
     * source's ~30 s window without losing its place.
     *
     * Every source pauses now and then — measured from the PC on 2026-10-24
     * across four feeds of one match: pauses of 9-27 s, every feed, sometimes
     * all at once. The player's cushion was capped by that 30 s window, so a
     * 26 s pause froze the picture; and the delay a freeze adds could not be
     * kept, because falling further back meant falling out of the window
     * (BehindLiveWindow, a jump back to the live edge). With [EXTRA_WINDOW_S]
     * more behind it, a freeze's delay stays as cushion for the next pause.
     * The chunk links stay valid for minutes after they leave the playlist
     * (tested: 118 s later, HTTP 200).
     */
    private val history = ConcurrentHashMap<String, java.util.TreeMap<Long, Pair<Double, String>>>()

    /** The first media sequence last served to the player, per channel. A
     *  playlist that starts EARLIER than the previous one counts as older to
     *  ExoPlayer and is ignored — the player then thinks the stream stopped. */
    private val servedStart = ConcurrentHashMap<String, Long>()

    private val headerTags = listOf(
        "#EXTM3U", "#EXT-X-VERSION", "#EXT-X-TARGETDURATION", "#EXT-X-MEDIA-SEQUENCE",
        "#EXT-X-DISCONTINUITY-SEQUENCE", "#EXT-X-PLAYLIST-TYPE", "#EXT-X-INDEPENDENT-SEGMENTS",
        "#EXT-X-ALLOW-CACHE", "#EXT-X-START", "#EXT-X-SERVER-CONTROL",
    )

    /** Record where a playlist handed to the player starts (any path). */
    private fun noteServedStart(channelId: String, body: String) {
        val start = extractMediaSeq(body) ?: return
        servedStart.merge(channelId, start) { a, b -> maxOf(a, b) }
    }

    /** [body] with up to [EXTRA_WINDOW_S] of this channel's earlier chunks in
     *  front. Left as it is (and the history dropped) for anything this
     *  can't carry safely: discontinuities, keys, init segments, an end —
     *  or a [host] that deletes chunks once they leave its list, where a
     *  kept chunk is only a 404 waiting to happen. */
    private fun extendWindow(channelId: String, body: String, host: String? = null): String {
        if (!body.startsWith("#EXTM3U")) return body
        if (host != null && prunesDropped(host)) {
            history.remove(channelId)
            noteServedStart(channelId, body)
            return body
        }
        if (body.contains("#EXT-X-DISCONTINUITY") || body.contains("#EXT-X-KEY") ||
            body.contains("#EXT-X-MAP") || body.contains("#EXT-X-ENDLIST") ||
            body.contains("#EXT-X-DATERANGE")
        ) {
            history.remove(channelId)
            noteServedStart(channelId, body)
            return body
        }
        val header = ArrayList<String>()
        val segs = ArrayList<Pair<Double, String>>()
        var chunk = StringBuilder()
        var dur = 0.0
        var start: Long? = null
        for (line in body.lineSequence()) {
            val t = line.trim()
            when {
                t.isEmpty() -> Unit
                t.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> {
                    start = t.substringAfter(':').trim().toLongOrNull()
                    header += line
                }
                chunk.isEmpty() && headerTags.any { t.startsWith(it) } -> header += line
                t.startsWith("#") -> {
                    if (t.startsWith("#EXTINF:")) {
                        dur = t.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                    }
                    chunk.append(line).append('\n')
                }
                else -> {
                    chunk.append(line).append('\n')
                    segs += dur to chunk.toString()
                    chunk = StringBuilder()
                    dur = 0.0
                }
            }
        }
        val first = start ?: return body.also { noteServedStart(channelId, it) }
        if (segs.isEmpty() || chunk.isNotEmpty()) {
            history.remove(channelId)
            noteServedStart(channelId, body)
            return body
        }
        val h = history.getOrPut(channelId) { java.util.TreeMap() }
        val out: String
        synchronized(h) {
            // Numbering that doesn't continue what we hold (a restart, or a
            // gap we never saw): start the history over.
            if (h.isNotEmpty() && (first > h.lastKey() + 1 || first < h.firstKey())) h.clear()
            // Never start before what the player last got — unless the
            // numbering itself went back (the proxy re-baselined after a
            // source restart): then that is the new normal.
            var floor = servedStart[channelId] ?: Long.MIN_VALUE
            if (first < floor) {
                floor = Long.MIN_VALUE
                h.clear()
            }
            segs.forEachIndexed { i, s -> h[first + i] = s }
            // Keep up to EXTRA_WINDOW_S before this playlist's first chunk,
            // contiguous.
            var oldest = first
            var extra = 0.0
            while (true) {
                val prev = h[oldest - 1] ?: break
                if (oldest - 1 < floor || extra + prev.first > EXTRA_WINDOW_S) break
                extra += prev.first
                oldest--
            }
            h.headMap(oldest).clear()
            val newStart = oldest
            val sb = StringBuilder(body.length + (first - newStart).toInt() * 300)
            for (l in header) {
                if (l.trim().startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                    sb.append("#EXT-X-MEDIA-SEQUENCE:").append(newStart).append('\n')
                } else sb.append(l).append('\n')
            }
            var seq = newStart
            while (seq < first) {
                sb.append(h[seq]?.second ?: break)
                seq++
            }
            if (seq < first) {
                // A hole after all: serve what the source sent.
                h.clear()
                noteServedStart(channelId, body)
                return body
            }
            segs.forEach { sb.append(it.second) }
            out = sb.toString()
            servedStart[channelId] = newStart
            if (first > newStart && extendLogged.add(channelId)) {
                Log.i(DIAG, "PROXY ch=$channelId WINDOW extended by ${"%.0f".format(extra)} s " +
                    "(${first - newStart} chunks kept after the source dropped them)")
            }
        }
        return out
    }

    private val extendLogged: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** [channelId]'s server deleted a chunk that had left its list: keeping
     *  chunks behind its window does it no good, so stop for a while. */
    private fun notePrunesDropped(channelId: String) {
        val host = cache[channelId]?.innerUrl?.let(::hostOf) ?: lastHost[channelId] ?: return
        history.remove(channelId)
        val now = System.currentTimeMillis()
        val before = prunedAt.put(host, now)
        if (before != null && now - before < PRUNES_DROPPED_FOR_MS) return
        Log.w(DIAG, "PROXY $host deletes chunks as soon as they leave its list — " +
            "not keeping old chunks for it for ${PRUNES_DROPPED_FOR_MS / 86_400_000} days")
        runCatching {
            com.moviebox.tv.App.instance
                .getSharedPreferences(KEEP_PREFS, android.content.Context.MODE_PRIVATE)
                .edit().putStringSet("pruned", prunedAt.map { "${it.key}|${it.value}" }.toSet()).apply()
        }
    }

    private fun prunesDropped(host: String): Boolean {
        val at = prunedAt[host] ?: return false
        return System.currentTimeMillis() - at < PRUNES_DROPPED_FOR_MS
    }

    /** The last playlist the main path handed the player, per channel. */
    private val lastServed = ConcurrentHashMap<String, String>()

    /**
     * Tell the player how far behind the live edge to sit, measured from the
     * END OF THIS PLAYLIST: the whole window less 2 s, capped at 30 s — and
     * take the source's clock out of it.
     *
     * Nicktoons, 2026-10-07: 81 rebuffers in one session while Nick had 3.
     * The player held an absolute 14-22 s wall-clock offset (target 25),
     * computed from the playlist's PROGRAM-DATE-TIME, and that source's clock
     * runs ~15 s behind real time, so most of the 25 s were "spent" before a
     * single segment. Measured: the player sat 6-13 s behind the newest
     * segment of a 20 s window, its buffer swinging down to 3.1 s, and every
     * 5 s segment that arrived a little late was a freeze.
     *
     * Hence HOLD-BACK (playlist-relative) and NO PROGRAM-DATE-TIME. With the
     * clock stamps left in, ExoPlayer still anchored on the source's wall
     * clock even with HOLD-BACK: the gap between that clock and ours jumps by
     * up to a segment each time one is published, so its default position
     * landed 1-6 s into the window (measured) — right in the back-edge danger
     * zone, where the drift seek then looped. Without them the position is
     * exact, window minus HOLD-BACK, every time. There is no live speed
     * control without them either, which is the point: the delay a stall
     * adds stays as cushion for the next slow stretch instead of being sped
     * back up and lost. (Playlists with EXT-X-DATERANGE keep their stamps;
     * date ranges are placed by them.)
     */
    private fun withHoldBack(original: String): String {
        if (!original.startsWith("#EXTM3U")) return original
        val body = if (original.contains("#EXT-X-PROGRAM-DATE-TIME") &&
            !original.contains("#EXT-X-DATERANGE")
        ) {
            original.lineSequence()
                .filterNot { it.trimStart().startsWith("#EXT-X-PROGRAM-DATE-TIME") }
                .joinToString("\n")
        } else original
        if (body.contains("#EXT-X-SERVER-CONTROL")) return body
        var target = 0.0
        var window = 0.0
        var longest = 0.0
        for (line in body.lineSequence()) {
            val t = line.trim()
            if (t.startsWith("#EXT-X-TARGETDURATION:")) {
                target = t.substringAfter(':').trim().toDoubleOrNull() ?: 0.0
            } else if (t.startsWith("#EXTINF:")) {
                val d = t.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                window += d
                if (d > longest) longest = d
            }
        }
        if (window <= 0.0) return body
        val segment = maxOf(longest, target)
        // As far back as the window allows, less a 2 s margin: the cushion is
        // what rides out a source that publishes slower than real time
        // (Nicktoons measured one 5 s segment per 6.4 s for minutes). Sitting
        // near the back edge is harmless: what must stay inside the window is
        // the next segment to LOAD, which is at the front.
        val hold = (window - HOLD_BACK_MARGIN_S).coerceIn(maxOf(target, 1.0), HOLD_BACK_MAX_S)
        val nl = body.indexOf('\n')
        if (nl < 0) return body
        if (holdBackLogged.add("%.1f".format(hold))) {
            Log.i(DIAG, "PROXY HOLD-BACK=%.3f (window %.2f s, segment %.2f s)".format(hold, window, segment))
        }
        return body.substring(0, nl + 1) +
            "#EXT-X-SERVER-CONTROL:HOLD-BACK=" +
            String.format(java.util.Locale.US, "%.3f", hold) + "\n" +
            body.substring(nl + 1)
    }

    /** Rewrite each segment URL in [body] to point at our /seg/$channelId/
     *  endpoint. Relative URLs are resolved against the inner-playlist
     *  URL first. Non-URL lines (#EXT*, blank, etc.) pass through unchanged.
     *  Conservatively only touches lines that look like a URL or a relative
     *  path ending in a typical segment extension. */
    private fun rewriteSegmentUrls(
        body: String, channelId: String, baseUrl: String,
    ): String {
        val port = server.listeningPort
        if (port <= 0) return body
        val baseDir = baseUrl.substringBeforeLast('/', missingDelimiterValue = "")
        val sb = StringBuilder(body.length + body.length / 3)
        for (line in body.lineSequence()) {
            val trimmed = line.trim()
            val isComment = trimmed.startsWith("#") || trimmed.isEmpty()
            if (isComment) {
                sb.appendLine(line); continue
            }
            val absoluteUrl = when {
                trimmed.startsWith("http://") || trimmed.startsWith("https://") -> trimmed
                trimmed.startsWith("/") && baseDir.isNotEmpty() -> {
                    val origin = baseDir.substringBefore('/', missingDelimiterValue = baseDir)
                        .let { idx -> baseDir.substring(0, baseDir.indexOf('/', "https://".length).coerceAtLeast(0).let { i -> if (i <= 0) baseDir.length else i }) }
                    "$origin$trimmed"
                }
                baseDir.isNotEmpty() -> "$baseDir/$trimmed"
                else -> trimmed
            }
            val enc = android.util.Base64.encodeToString(
                absoluteUrl.toByteArray(),
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP or android.util.Base64.NO_PADDING,
            )
            sb.appendLine("http://127.0.0.1:$port/seg/$channelId/$enc")
        }
        return sb.toString()
    }

    private fun extractMediaSeq(body: String): Long? {
        for (line in body.lineSequence()) {
            val l = line.trim()
            if (l.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                return l.substringAfter(':').trim().toLongOrNull()
            }
        }
        return null
    }

    /**
     * Decide what to serve at a sibling boundary. Walks the new playlist's
     * segment URIs; if any of them match a segment we recently served,
     * everything up to and including that segment is overlap — drop it,
     * serve only the new tail, and skip the EXT-X-DISCONTINUITY tag (the
     * timeline really IS continuous, just hosted on a different host).
     * If no overlap, fall back to injecting EXT-X-DISCONTINUITY before
     * the first segment so ExoPlayer treats the splice as a fresh
     * boundary instead of a media-sequence time-warp.
     *
     * Returns (body-to-serve, didInjectDiscontinuity).
     */
    private fun trimOverlapOrInjectDiscontinuity(
        upstreamBody: String,
        recentSegments: Collection<String>,
    ): Pair<String, Boolean> {
        if (recentSegments.isEmpty()) {
            return upstreamBody to false
        }
        val seenSet = recentSegments.toHashSet()
        val lines = upstreamBody.lines()
        // Find segment line indices (non-blank, non-# lines).
        val segmentLineIdx = lines.withIndex()
            .filter { (_, raw) ->
                val t = raw.trim()
                t.isNotEmpty() && !t.startsWith("#")
            }
            .map { it.index }
        if (segmentLineIdx.isEmpty()) {
            return upstreamBody to false
        }
        // Walk segments newest-to-oldest in our recent set; find the
        // LATEST overlapping segment in the new playlist and trim there.
        var trimAtSegmentIdx = -1
        for ((idx, lineIdx) in segmentLineIdx.withIndex()) {
            val uri = lines[lineIdx].trim()
            if (uri in seenSet) {
                trimAtSegmentIdx = idx  // 0-based within the segment list
            }
        }
        if (trimAtSegmentIdx < 0) {
            // No overlap — true splice. Inject discontinuity.
            return injectDiscontinuity(upstreamBody) to true
        }
        if (trimAtSegmentIdx == segmentLineIdx.lastIndex) {
            // Every new segment is something we already served — there's
            // nothing fresh to play. Serve the body unchanged; ExoPlayer
            // will skip the dup segments by URI and we wait for the next
            // playlist refresh.
            return upstreamBody to false
        }
        // Compose a trimmed body: keep headers (#EXT-*) and the segments
        // AFTER the overlap point. The MEDIA-SEQUENCE number must be
        // bumped by the number of segments we dropped, so ExoPlayer
        // stays in sync with the original numbering.
        val keepFromSegment = trimAtSegmentIdx + 1
        val droppedCount = trimAtSegmentIdx + 1
        // The kept segment range starts at the (keepFromSegment)-th
        // segment's preceding tags (EXTINF, EXT-X-KEY, etc). Easiest: keep
        // all header lines, then iterate from the first segment line of
        // the kept range outward, walking back to include each segment's
        // EXTINF immediately above it.
        val firstKeptLineIdx = segmentLineIdx[keepFromSegment]
        // Find the start of the kept segment's group: walk back from
        // firstKeptLineIdx while we see #EXT-X-* tags that belong to
        // this segment (EXTINF, EXT-X-KEY, EXT-X-PROGRAM-DATE-TIME,
        // EXT-X-DISCONTINUITY, EXT-X-BYTERANGE).
        var groupStart = firstKeptLineIdx
        while (groupStart > 0) {
            val t = lines[groupStart - 1].trim()
            if (t.startsWith("#EXTINF") ||
                t.startsWith("#EXT-X-KEY") ||
                t.startsWith("#EXT-X-PROGRAM-DATE-TIME") ||
                t.startsWith("#EXT-X-BYTERANGE") ||
                t.startsWith("#EXT-X-DISCONTINUITY")
            ) {
                groupStart -= 1
            } else break
        }
        // Headers = everything before the first segment in the original.
        val headerEnd = segmentLineIdx[0]
        // Walk back from headerEnd to skip any per-segment tags that
        // immediately preceded the first segment (they belong to it).
        var headerCut = headerEnd
        while (headerCut > 0) {
            val t = lines[headerCut - 1].trim()
            if (t.startsWith("#EXTINF") ||
                t.startsWith("#EXT-X-KEY") ||
                t.startsWith("#EXT-X-PROGRAM-DATE-TIME") ||
                t.startsWith("#EXT-X-BYTERANGE") ||
                t.startsWith("#EXT-X-DISCONTINUITY")
            ) {
                headerCut -= 1
            } else break
        }
        val rebuilt = buildString {
            for (i in 0 until headerCut) {
                val raw = lines[i]
                val t = raw.trim()
                // Rewrite MEDIA-SEQUENCE: bump by the number of dropped
                // segments so ExoPlayer's sequence math stays correct.
                if (t.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                    val n = t.substringAfter(':').trim().toIntOrNull() ?: 0
                    append("#EXT-X-MEDIA-SEQUENCE:")
                    append(n + droppedCount)
                    append('\n')
                } else {
                    append(raw); append('\n')
                }
            }
            for (i in groupStart..lines.lastIndex) {
                append(lines[i]); if (i < lines.lastIndex) append('\n')
            }
        }
        return rebuilt to false
    }

    /** Push the new playlist's segment URIs into [InnerState.recentSegments],
     *  keeping at most [RECENT_SEGMENTS_KEEP] of them. ExoPlayer's HLS
     *  source buffers a handful of segments ahead; 12 is plenty to cover
     *  the typical 60 s of live-edge buffer without bloating memory. */
    private fun rememberRecentSegments(state: InnerState, body: String) {
        for (raw in body.lineSequence()) {
            val t = raw.trim()
            if (t.isNotEmpty() && !t.startsWith("#")) {
                state.recentSegments.addLast(t)
                while (state.recentSegments.size > RECENT_SEGMENTS_KEEP) {
                    state.recentSegments.removeFirst()
                }
            }
        }
    }

    private fun injectDiscontinuity(body: String): String {
        val lines = body.lines().toMutableList()
        // Find the first non-comment, non-blank line — that's the first
        // segment URI. Insert a discontinuity tag just above it.
        var firstSegIdx = -1
        for ((i, raw) in lines.withIndex()) {
            val line = raw.trim()
            if (line.isNotEmpty() && !line.startsWith("#")) {
                firstSegIdx = i; break
            }
        }
        if (firstSegIdx < 0) return body
        // The EXTINF for that segment is on the line directly above (or a
        // few lines above if EXT-X-KEY/EXT-X-PROGRAM-DATE-TIME tags exist).
        // Walk back to find the EXTINF and put EXT-X-DISCONTINUITY above it.
        var insertAt = firstSegIdx
        while (insertAt > 0 && !lines[insertAt - 1].trim().startsWith("#EXTINF")) {
            insertAt -= 1
            if (firstSegIdx - insertAt > 5) break
        }
        if (insertAt > 0 && lines[insertAt - 1].trim().startsWith("#EXTINF")) {
            insertAt -= 1
        }
        lines.add(insertAt, "#EXT-X-DISCONTINUITY")
        return lines.joinToString("\n")
    }

    private fun fetchUpstreamInner(url: String): Pair<okhttp3.Response, String> {
        // Test hook (/api/debug/blockhost): act as if this server refused us.
        if (debugBlockedHost != null && hostOf(url) == debugBlockedHost) {
            throw java.net.ConnectException("refused (blocked for a test)")
        }
        val first = fetchInnerOnce(url)
        // Refused for want of a token: remember the host and ask again with one.
        if (noteTokenRequired(url, first.first.code, first.second)) return fetchInnerOnce(url)
        return first
    }

    private fun fetchInnerOnce(url: String): Pair<okhttp3.Response, String> {
        val req = buildCdnRequest(tokenized(url)).build()
        return clientFor(url).newCall(req).execute().use { resp ->
            val body = (resp.body?.string() ?: "").let {
                if (resp.isSuccessful) unseal(it, req.url.toString()) else it
            }
            // Diagnostic: when the CDN blocks us, dump a snapshot of the
            // request headers + response body preview. Cloudflare bot-
            // management includes the block reason in the HTML body
            // ("cf-mitigated: challenge", "Ray ID: …") or the response
            // headers — logging both lets us tell WHY the request was
            // rejected instead of just "403" (bot check vs token-expired
            // vs referer-mismatch look identical without the body).
            if (!resp.isSuccessful) {
                val cfRay = resp.header("cf-ray").orEmpty()
                val cfMit = resp.header("cf-mitigated").orEmpty()
                Log.w(
                    DIAG,
                    "PROXY inner HTTP ${resp.code} host=${hostOf(url)} " +
                        "cf-ray=$cfRay cf-mit=$cfMit " +
                        "sent-referer=${req.header("Referer")} " +
                        "sent-origin=${req.header("Origin")} " +
                        "body-preview=${body.take(160).replace('\n', ' ')}",
                )
            }
            // Note: we have to capture body inside the .use block because
            // .body is closed when use exits. Returning a closed Response is
            // safe — we only read .code / .isSuccessful afterwards.
            resp to body
        }
    }


    /** Returns a cached entry, resolving synchronously if necessary.
     *
     *  Wrapped in a hard timeout so a flaky donis (sometimes 21 s before
     *  returning anything from a Kenyan ISP) can't block NanoHTTPD's
     *  client thread indefinitely. Without this, ExoPlayer's source-
     *  timeout fires first and the connection drops with the "broken
     *  pipe at NanoHTTPD" stack trace that left users stuck on the
     *  loading spinner forever. Returning null here surfaces as a 503
     *  to ExoPlayer, which retries — and the next /master request can
     *  find a cache populated by the background refresh that's still
     *  running on the IO dispatcher. */
    private fun ensureCached(channelId: String): CacheEntry? {
        // NOTE: a cache hit does NOT reset the source-down streak. The
        // observed failure has a WORKING master and a 403 inner playlist, so
        // resetting here wiped every inner-403 increment on the next call
        // and the back-off could never engage. The streak is cleared only
        // when an inner fetch actually succeeds (see "inner OK").
        // Its server asked us to wait, or lists chunks we can't fetch: don't
        // resolve (each resolve is several requests) until that is over.
        pauseFor(channelId)?.let { return null }
        cache[channelId]?.let { return it }
        // Just failed: the player retries a failed playlist within a second
        // or two, and each retry used to start a whole new lookup (8 in 17 s
        // for one channel whose server said it was full, 2026-11-18).
        lastResolveFail[channelId]?.let { at ->
            if (System.currentTimeMillis() - at < RESOLVE_FAIL_HOLD_MS) return null
        }
        // A source that is genuinely down must not be retried forever.
        //
        // Observed on Nicktoons: the CDN answered `503 Backend fetch failed`
        // to EVERY master fetch, and each attempt first paid a ~4 s resolve.
        // The proxy simply looped — resolve, 503, resolve, 503 — while the
        // badge said "Preparing player…" indefinitely. The channel has no
        // schedule siblings either, so auto-switch had nothing to offer
        // ("AUTOSWITCH no siblings"). The user was left staring at a
        // hopeful message that would never come true.
        //
        // After [SOURCE_DOWN_STREAK] consecutive failures, stop re-resolving
        // for a cooldown and fail FAST instead. That lets ExoPlayer's retry
        // budget actually run out, so the player reports an error the user
        // can act on, rather than spinning forever.
        val downSince = sourceDownUntil[channelId] ?: 0L
        if (System.currentTimeMillis() < downSince) return null

        val entry = runBlocking {
            kotlinx.coroutines.withTimeoutOrNull(ENSURE_CACHED_TIMEOUT_MS) {
                refreshCache(channelId)
            }
        }
        if (entry != null) {
            sourceDownStreak.remove(channelId)
            lastResolveFail.remove(channelId)
            return entry
        }
        // Failing because the internet is down says nothing about the
        // source: no streak, no minute-long back-off that would still be
        // running when the connection comes back.
        if (com.moviebox.tv.debug.NetworkMonitor.isOffline()) {
            Log.i(DIAG, "PROXY ch=$channelId no internet — not held against the source")
            LiveStatus.note(OFFLINE_NOTE)
            return null
        }
        lastResolveFail[channelId] = System.currentTimeMillis()
        val streak = (sourceDownStreak[channelId] ?: 0) + 1
        sourceDownStreak[channelId] = streak
        if (streak >= SOURCE_DOWN_STREAK) {
            // Before declaring the channel dead, try once more on a FRESH
            // route. The back-off used to sleep the whole channel for a
            // minute on the strength of one failing origin — and measured on
            // 2026-09-19 the prober resolved that same channel successfully
            // (1.57x headroom) while the player sat in that sleep. The
            // channel was serviceable; only the route we had cached was not.
            // Dropping the resolver's cached host makes the next race start
            // from scratch rather than re-picking what just failed.
            resolver.resetCachedHost()
            val rescued = runBlocking {
                kotlinx.coroutines.withTimeoutOrNull(ENSURE_CACHED_TIMEOUT_MS) {
                    refreshCache(channelId)
                }
            }
            if (rescued != null) {
                sourceDownStreak.remove(channelId)
                Log.i(
                    DIAG,
                    "PROXY ch=$channelId rescued on a fresh route after " +
                        "$streak failures — not backing off",
                )
                return rescued
            }
            sourceDownUntil[channelId] =
                System.currentTimeMillis() + SOURCE_DOWN_COOLDOWN_MS
            Log.w(
                DIAG,
                "PROXY ch=$channelId source DOWN after $streak consecutive " +
                    "failures — backing off ${SOURCE_DOWN_COOLDOWN_MS / 1000}s " +
                    "and reporting offline",
            )
            // Say something true instead of "Preparing player…".
            LiveStatus.note("This channel's source is down — try another")
        }
        return null
    }

    /** Why a channel can't be tried just now, and for how long. */
    data class Pause(val reason: String, val leftMs: Long)

    /** Where each channel's playlist last came from; kept through
     *  [invalidate], since that is when it is needed. */
    private val lastHost = ConcurrentHashMap<String, String>()

    /** Playlist hosts whose listed chunks we can't fetch, until when. */
    private val unreadableUntil = ConcurrentHashMap<String, Long>()

    /** Recent chunk 404s per channel: chunk name, when. */
    private val missingChunks = ConcurrentHashMap<String, ArrayDeque<Pair<String, Long>>>()

    /** Non-null while [channelId]'s server has asked us to wait, or lists
     *  chunks we can't fetch. Null too when a held server is due a check, so
     *  that one try goes through and finds out whether it lets us back in. */
    fun pauseFor(channelId: String): Pause? {
        val host = lastHost[channelId] ?: return null
        val held = HostGate.heldForMs(host)
        // A short wait ("Retry-After: 30" on a channel that is full) is a
        // reason to try another feed, not to sit and wait.
        // Waiting is all that is left only when no other route leads
        // elsewhere: ESPN was paused for an hour on the main server's ban
        // while hdm1 carried it (2026-11-18).
        if (held >= PAUSE_MIN_HOLD_MS && !HostGate.probeDue(host) && LiveResolver.allRoutesRefused()) {
            return Pause("The stream server asked us to wait", held)
        }
        val until = unreadableUntil[host] ?: return null
        val left = until - System.currentTimeMillis()
        if (left <= 0) {
            unreadableUntil.remove(host, until)
            return null
        }
        return Pause("This source's video isn't reaching us", left)
    }

    /** A chunk the playlist we just served lists came back 404. A few in a
     *  minute is not a blip: it is what a format change looks like (the
     *  edge sealed its chunk lines on 2026-11-07, and read the old way each
     *  line pointed at a file that isn't there). Reloading can't fix that and
     *  only asks the source again and again, so the host is paused instead. */
    private fun noteChunkMissing(channelId: String, segName: String, url: String) {
        val listed = innerState[channelId]?.lastGoodBody?.contains(segName) ?: false
        if (!listed) return
        val now = System.currentTimeMillis()
        val seen = missingChunks.getOrPut(channelId) { ArrayDeque() }
        val count = synchronized(seen) {
            seen.removeAll { now - it.second > MISSING_WINDOW_MS || it.first == segName }
            seen.addLast(segName to now)
            seen.size
        }
        Log.w(DIAG, "PROXY ch=$channelId SEG 404 on ${shortSeg(url)} host=${hostOf(url)} — " +
            "still listed ($count in ${MISSING_WINDOW_MS / 1000}s)")
        if (count < MISSING_TO_UNREADABLE) return
        val host = cache[channelId]?.innerUrl?.let(::hostOf) ?: lastHost[channelId] ?: return
        unreadableUntil[host] = now + UNREADABLE_PAUSE_MS
        synchronized(seen) { seen.clear() }
        cache.remove(channelId)
        Log.w(DIAG, "FORMAT ch=$channelId the chunks $host lists come back 404 — its format " +
            "has changed; pausing it ${UNREADABLE_PAUSE_MS / 60_000} min instead of reloading")
        LiveStatus.note("This source's video isn't reaching us")
        teach(channelId, host)
    }

    /** Where each channel's stream was last resolved to. */
    private val lastMaster = ConcurrentHashMap<String, String>()

    /** Set by whoever plays: start [channelId] again after a lesson. */
    @Volatile var onLearned: ((channelId: String) -> Unit)? = null

    /**
     * Have [SourceTeacher] watch [channelId]'s player and learn what [host]
     * now wants. At most once per host per [TEACH_EVERY_MS]; the page it
     * loads is the one the resolver found the stream on.
     */
    private fun teach(channelId: String, host: String) {
        val now = System.currentTimeMillis()
        val last = lastLesson[host] ?: 0L
        if (now - last < TEACH_EVERY_MS) return
        if (!lastLesson.replace(host, last, now) && lastLesson.putIfAbsent(host, now) != null) return
        val page = lastMaster[channelId]?.let { LiveResolver.playerPageFor(it) }
        if (page == null) {
            Log.w(DIAG, "LEARN $host: no player page known for ch=$channelId")
            return
        }
        scope.launch { teachNow(channelId, host, page.first, page.second) }
    }

    /** Run a lesson now (also for /api/debug/teach); the report it logged. */
    suspend fun teachNow(channelId: String, host: String, pageUrl: String, referer: String): SourceTeacher.Result {
        val result = SourceTeacher.learn(pageUrl, referer, host)
        val lesson = result.lesson ?: return result
        Lessons.save(lesson)
        unreadableUntil.remove(host)
        unreadableUntil.remove(lesson.host)
        missingChunks.remove(channelId)
        cache.remove(channelId)
        LiveStatus.note("Learned how the source changed — reconnecting")
        runCatching { onLearned?.invoke(channelId) }
        return result
    }

    /** For /api/debug/teach: the player page and host a channel was last
     *  resolved through. */
    fun lessonTargetFor(channelId: String): Triple<String, String, String>? {
        val master = lastMaster[channelId] ?: return null
        val page = LiveResolver.playerPageFor(master) ?: return null
        return Triple(hostOf(master), page.first, page.second)
    }

    /** Give a channel's source a clean slate. Called when the USER picks
     *  the channel, so a deliberate retry is always honoured even while a
     *  back-off is active. */
    fun clearSourceDown(channelId: String) {
        sourceDownStreak.remove(channelId)
        sourceDownUntil.remove(channelId)
    }

    /** When each channel's last lookup failed; see [ensureCached]. */
    private val lastResolveFail = ConcurrentHashMap<String, Long>()

    /** Consecutive resolve/master failures, per channel. */
    private val sourceDownStreak = ConcurrentHashMap<String, Int>()

    /** Wall-clock until which we stop re-resolving a dead source. */
    private val sourceDownUntil = ConcurrentHashMap<String, Long>()

    /** When each channel's link was last renewed in the background. */
    private val lastRenewAt = ConcurrentHashMap<String, Long>()

    /** Channels whose link is being renewed right now (since when). */
    private val renewing = ConcurrentHashMap<String, Long>()

    /** A channel's link that expired while playing, and when. */
    private val expiredLinks = ConcurrentHashMap<String, Pair<String, Long>>()

    /** A link whose renewal failed: its refusals go back to the old
     *  handling (blame the route, try another). */
    private val renewFailedFor = ConcurrentHashMap<String, String>()

    /**
     * Fetch a fresh link for [channelId] in the background: [RENEW_TRIES]
     * tries of up to [RENEW_BUDGET_MS] each, one renewal per channel at a
     * time. The cache entry is replaced only when a new link is in hand, so
     * until then everything goes on as before.
     */
    private fun startRenewal(channelId: String, why: String) {
        val t0 = System.currentTimeMillis()
        if (renewing.putIfAbsent(channelId, t0) != null) return
        scope.launch {
            val old = cache[channelId]?.innerUrl
            try {
                repeat(RENEW_TRIES) { n ->
                    val fresh = runCatching {
                        refreshCache(channelId, budgetMs = RENEW_BUDGET_MS, announce = false)
                    }.getOrNull()
                    // Looked up and answering since this renewal began. It
                    // may be the same link: the site hands one session out
                    // again for a while, and a link that answers now is good.
                    if (fresh != null && fresh.resolvedAtMs >= t0) {
                        Log.i(DIAG, "PROXY ch=$channelId RENEWED ($why) in " +
                            "${System.currentTimeMillis() - t0}ms try=${n + 1} " +
                            "host=${hostOf(fresh.innerUrl)}")
                        renewFailedFor.remove(channelId)
                        expiredLinks.remove(channelId)
                        return@launch
                    }
                    if (n + 1 < RENEW_TRIES) kotlinx.coroutines.delay(3_000)
                }
                if (old != null) renewFailedFor[channelId] = old
                Log.w(DIAG, "PROXY ch=$channelId RENEW failed ($why) after " +
                    "${System.currentTimeMillis() - t0}ms")
            } finally {
                renewing.remove(channelId)
            }
        }
    }

    /** The playlist this channel's player last got, served again. */
    private fun servePrevious(channelId: String): NanoHTTPD.Response? {
        val body = lastServed[channelId] ?: return null
        return NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, "application/vnd.apple.mpegurl", body,
        )
    }

    /** Re-resolve donis for this channel; populate the cache. Serialized
     *  per-channel via a Mutex so two concurrent refreshes don't double-fire
     *  donis. */
    private suspend fun refreshCache(
        channelId: String,
        budgetMs: Long = LiveResolver.RESOLVE_BUDGET_MS_DEFAULT,
        announce: Boolean = true,
    ): CacheEntry? {
        val lock = refreshLocks.getOrPut(channelId) { Mutex() }
        return lock.withLock {
            val current = cache[channelId]
            if (current != null &&
                System.currentTimeMillis() - current.resolvedAtMs < MIN_RESOLVE_INTERVAL_MS
            ) {
                // Another thread refreshed inside the lock; reuse that.
                return@withLock current
            }
            val masterUrl = resolver.resolveStream(channelId, budgetMs, announce)
                ?: return@withLock null
            lastHost[channelId] = hostOf(masterUrl)
            lastMaster[channelId] = masterUrl
            // Fetch master once to learn the inner URL + STREAM-INF line.
            val failCode = IntArray(1)
            val parsed = parseMaster(masterUrl, failCode)
            // The server asked us to wait: not the route's fault, and not a
            // reason to try every other route on it.
            if (parsed == null && HostGate.heldForMs(hostOf(masterUrl)) > 0) {
                return@withLock null
            }
            // Refused in a way that isn't "no such channel" and isn't a ban:
            // the source may want something new; let its player show us.
            // Only for what is being watched, never for background checks.
            if (announce && parsed == null && failCode[0] in setOf(400, 401, 403)) {
                teach(channelId, hostOf(masterUrl))
            }
            // A server refusing channel after channel: other routes first.
            if (parsed == null && failCode[0] in setOf(401, 403)) {
                LiveResolver.noteRefused(hostOf(masterUrl), channelId)
            }
            if (parsed != null) LiveResolver.noteServed(hostOf(masterUrl))
            if (parsed == null) {
                // 404/410 = this stream does not exist on the CDN (body:
                // "unknown channel"). That is the ROUTE's fault, not a blip:
                // re-resolving the same route returns the same dead URL.
                // 403 too: the token family this route hands out is refused,
                // and asking the same route again returns the same family.
                if (failCode[0] == 404 || failCode[0] == 410 || failCode[0] == 403) {
                    runCatching { resolver.reportDeadRoute(channelId) }
                }
                // Tell the resolver the CDN failed at the MASTER.
                //
                // Only an inner-playlist 401/403/410 used to reach
                // reportAuthFailure, and that call is the ONLY thing that
                // arms the global "avoid the dead family" cooldown. The
                // current outage fails one step earlier — the master returns
                // `503 Backend fetch failed` — so the cooldown was never
                // armed. Channel 8042 happened to carry an older inner-403 and
                // correctly took the working /hub/ route; every other channel
                // kept picking the dead origin even when a healthy alternate
                // had already come back from the race (measured: ch 1023 got
                // an akamaized URL at 2.9 s and still "won" on phantemlis at
                // 5.1 s). The resolver ignores hosts outside the dead family,
                // and single-CDN channels stay exempt via alternateless.
                runCatching { resolver.reportAuthFailure(channelId, hostOf(masterUrl)) }
                return@withLock null
            }
            val (innerUrl, streamInf) = parsed
            runCatching { resolver.reportRouteWorked(channelId) }
            val entry = CacheEntry(
                masterUrl = masterUrl,
                innerUrl = innerUrl,
                streamInfLine = streamInf,
                resolvedAtMs = System.currentTimeMillis(),
            )
            cache[channelId] = entry
            entry
        }
    }

    /**
     * NOTE (tried and REVERTED 2026-09-07): retrying the master fetch on a
     * 5xx before re-resolving looked like an easy win — a re-resolve costs
     * 3-4 s and re-asking the URL costs ~1 s. Measured over 7 cold starts it
     * did NOT pay: phantemlis holds the `500 Error fetching index playlist`
     * for seconds at a time rather than blipping, so the retry almost never
     * rescued the fetch and simply added ~1.3 s per occurrence before the
     * re-resolve happened anyway. One run reached 30.1 s with 3 retries.
     * Start time tracks the upstream 500 COUNT almost exactly (0 500s ->
     * 15.8 s; 3-4 500s -> 26-28 s or no start at all), which is the honest
     * shape of the problem: it is the origin, not our retry policy.
     */
    private fun parseMaster(
        masterUrl: String,
        failCode: IntArray? = null,
        tokenRetry: Boolean = true,
    ): Pair<String, String?>? {
        val req = buildCdnRequest(tokenized(masterUrl)).build()
        val t0 = System.currentTimeMillis()
        var retryWithToken = false
        val parsed = runCatching {
            clientFor(masterUrl).newCall(req).execute().use { resp ->
                val dt = System.currentTimeMillis() - t0
                if (!resp.isSuccessful) {
                    failCode?.set(0, resp.code)
                    val cfRay = resp.header("cf-ray").orEmpty()
                    val cfMit = resp.header("cf-mitigated").orEmpty()
                    val body = resp.body?.string().orEmpty()
                    if (tokenRetry && noteTokenRequired(masterUrl, resp.code, body)) {
                        retryWithToken = true
                        return@use null
                    }
                    Log.w(
                        DIAG,
                        "PROXY master HTTP ${resp.code} dt=${dt}ms " +
                            "host=${hostOf(masterUrl)} cf-ray=$cfRay cf-mit=$cfMit " +
                            "sent-referer=${req.header("Referer")} " +
                            "sent-origin=${req.header("Origin")} " +
                            "body-preview=${body.take(160).replace('\n', ' ')}",
                    )
                    return null
                }
                Log.i(DIAG, "PROXY master OK dt=${dt}ms host=${hostOf(masterUrl)}")
                LiveStatus.note("Buffering…")
                val body = resp.body?.string() ?: return null
                // Build the FULL variant table, then choose — rather than
                // taking whichever URL happened to come first.
                //
                // This is the only place a rendition choice actually exists.
                // handleMaster hands ExoPlayer a synthesised master with a
                // single STREAM-INF, so the player's track selector has
                // nothing to choose between and its max-bitrate constraint
                // is a no-op. Whatever we pick here IS the quality.
                //
                // Measured on this box: a 7630 kbps 720p rendition drained a
                // 21 s buffer to 8 s in ten seconds (consuming faster than
                // the link fills) and periodically stuck; the lighter rungs
                // of the same channels held ~18-20 s indefinitely.
                var streamInf: String? = null
                var rel: String? = null
                var sawSegmentTag = false
                val variants = ArrayList<Triple<Long, String, String>>() // bw, infLine, url
                var pendingInf: String? = null
                for (rawLine in body.lineSequence()) {
                    val line = rawLine.trim()
                    when {
                        line.startsWith("#EXT-X-STREAM-INF") -> {
                            streamInf = line
                            pendingInf = line
                        }
                        // Media-playlist markers: if the body carries these
                        // AND no STREAM-INF, the resolved URL is itself the
                        // media (variant) playlist, not a master.
                        line.startsWith("#EXTINF") ||
                            line.startsWith("#EXT-X-TARGETDURATION") ||
                            line.startsWith("#EXT-X-MEDIA-SEQUENCE") -> sawSegmentTag = true
                        line.isNotEmpty() && !line.startsWith("#") -> {
                            if (rel == null) rel = line
                            val inf = pendingInf
                            if (inf != null) {
                                variants.add(Triple(bandwidthOf(inf), inf, line))
                                pendingInf = null
                            }
                        }
                    }
                }
                // Prefer the richest rendition that still fits under the
                // ceiling; if every rung is above it (some channels only
                // publish one heavy variant) take the lightest available
                // rather than refusing to play.
                if (variants.size > 1) {
                    val underCap = variants.filter { it.first in 1..MAX_VARIANT_BPS }
                    val chosen = underCap.maxByOrNull { it.first }
                        ?: variants.minByOrNull { it.first }
                    if (chosen != null) {
                        rel = chosen.third
                        streamInf = chosen.second
                    }
                    Log.i(
                        DIAG,
                        "PROXY master variants=" +
                            variants.joinToString { "${it.first / 1000}k" } +
                            " cap=${MAX_VARIANT_BPS / 1000}k chose=" +
                            "${(chosen?.first ?: 0) / 1000}k host=${hostOf(masterUrl)}",
                    )
                }
                // MEDIA playlist (segments listed directly, no STREAM-INF):
                // the resolved URL IS the inner playlist. Several CDNs in the
                // dlhd-plus family (hiveatick.casadenoval.uk, icelanders,
                // etc.) serve the rolling media playlist straight from
                // `<channel>.m3u8` with no master indirection. The old
                // "first non-# line = inner URL" logic grabbed the OLDEST
                // SEGMENT (.ts) as the inner playlist; that segment 403/404s
                // the instant it rolls off the ~30 s live window, so the
                // proxy looped resolve → inner-403 → rotate → same CDN
                // forever and the channel never played. Point innerUrl at
                // the media playlist itself so every /inner/ poll re-fetches
                // the current rolling segment window (verified 200 on repeat
                // fetches). streamInf stays null → handleMaster supplies a
                // default STREAM-INF line, which is all ExoPlayer needs.
                if (streamInf == null && sawSegmentTag) {
                    Log.i(DIAG, "PROXY master is MEDIA playlist host=" +
                        "${hostOf(masterUrl)} — innerUrl=self")
                    return masterUrl to null
                }
                if (rel == null) return null
                val absolute = if (rel.startsWith("http")) rel
                else {
                    val base = masterUrl.substringBeforeLast('/')
                    "$base/$rel"
                }
                absolute to streamInf
            }
        }.getOrNull()
        if (retryWithToken) return parseMaster(masterUrl, failCode, tokenRetry = false)
        return parsed
    }

    // ---- Playlist tokens ---------------------------------------------------
    //
    // 2026-10-18: edge.cowedd4855ws.sbs — the server behind nearly every
    // channel — began answering playlist requests with `403 token required`,
    // and live TV stopped everywhere. The site's own player now first asks
    // `<edge>/api/playlist-token?slug=<channel>` for a short token bound to
    // the viewer's address ({"token": "...", "ttl": 120}), renews it in the
    // background past half its life, and adds `t=<token>` to every playlist
    // request. Segments need no token. Done the same way here: a host that
    // says "token required" once is remembered, and its playlist fetches
    // carry a token from then on.

    // 2026-11-07: the token answer gained a key ({"k": ..., "token": ...}),
    // and the playlists fetched with that token list every chunk as an
    // AES-CTR sealed line instead of its address. Read as an address, the
    // line pointed at the edge itself, every chunk came back 404, and the
    // retries that followed got this address banned for an hour. The
    // site's player opens each line with the key: AES-CTR, the counter's
    // last 8 bytes being the chunk's sequence number. See [unseal].

    private data class PlaylistToken(val value: String, val renewAt: Long, val validUntil: Long)

    /** True (and the host remembered) when [code]/[body] is the edge's
     *  "token required" refusal. */
    private fun noteTokenRequired(url: String, code: Int, body: String): Boolean {
        if (code != 403) return false
        val host = hostOf(url)
        if (body.contains("token required", ignoreCase = true)) {
            if (tokenHosts.add(host)) {
                Log.w(DIAG, "PROXY $host wants a playlist token — asking for one per channel")
                saveTokenHosts()
            }
            return true
        }
        // 2026-11-14: the edge stopped saying so. A playlist asked for
        // without a token got a bare "forbidden", a fresh start never learned
        // it needed one, and asked without one until the address was banned
        // (no token was asked for all day). So a plain refusal from a host
        // not known to want tokens is checked once: if the host hands out a
        // token for that playlist, it wants it. A ban answers the token call
        // with a wait too, which HostGate keeps.
        if (host in tokenHosts || HostGate.heldForMs(host) > 0) return false
        if (body.contains("unknown channel", ignoreCase = true)) return false
        val now = System.currentTimeMillis()
        if (now - (tokenCheckAt[host] ?: 0L) < TOKEN_CHECK_EVERY_MS) return false
        tokenCheckAt[host] = now
        val slug = url.substringAfter("//").substringAfter('/', "")
            .substringBefore('/').substringBefore('?')
        if (slug.isBlank() || playlistToken(host, slug, url) == null) return false
        tokenHosts.add(host)
        saveTokenHosts()
        Log.w(DIAG, "PROXY $host refused a playlist without a token and hands one out — asking for one per channel")
        return true
    }

    /** Hosts known to want tokens, kept across restarts: learning it again
     *  costs a refused request each time the app starts. */
    private fun saveTokenHosts() {
        runCatching {
            com.moviebox.tv.App.instance
                .getSharedPreferences(TOKEN_PREFS, android.content.Context.MODE_PRIVATE)
                .edit().putStringSet("hosts", tokenHosts.toSet()).apply()
        }
    }

    /** [url] with a playlist token when its host wants one; [url] itself
     *  otherwise, or when no token could be had. */
    private fun tokenized(url: String): String {
        val host = hostOf(url)
        val recipe = Lessons.forHost(host)?.token
        if (host !in tokenHosts && recipe == null) return url
        // "https://edge.../premium343/index.m3u8" -> "premium343"
        val slug = url.substringAfter("//").substringAfter('/', "")
            .substringBefore('/').substringBefore('?')
        if (slug.isBlank()) return url
        val token = playlistToken(host, slug, url) ?: return url
        val param = recipe?.param ?: "t"
        val base = url.substringBefore('?')
        val kept = url.substringAfter('?', "").split('&')
            .filter { it.isNotBlank() && !it.startsWith("$param=") && !it.startsWith("_=") }
        return base + "?" + (kept + ("$param=" + java.net.URLEncoder.encode(token, "UTF-8")))
            .joinToString("&")
    }

    /** The token for [slug] on [host]: cached until half its life, then
     *  fetched again; an older one is used while still valid if the fetch
     *  fails. Asked for the way [Lessons] says when the source has taught
     *  us, else the way the edge did on 2026-10-18. */
    private fun playlistToken(host: String, slug: String, refUrl: String): String? {
        val key = "$host|$slug"
        playlistTokens[key]?.let { if (System.currentTimeMillis() < it.renewAt) return it.value }
        synchronized(playlistTokenLock) {
            val now = System.currentTimeMillis()
            playlistTokens[key]?.let { if (now < it.renewAt) return it.value }
            val recipe = Lessons.forHost(host)?.token
            val tokenUrl = recipe?.url(slug) ?: ("https://$host/api/playlist-token?slug=" +
                java.net.URLEncoder.encode(slug, "UTF-8"))
            // Refused lately: asking again only adds to what got the
            // address banned (the main server put its tokens behind a bot
            // check on 2026-11-14 and refuses every token call since).
            if (now - (tokenRefusedAt[host] ?: 0L) < TOKEN_REFUSED_PAUSE_MS) {
                return playlistTokens[key]?.takeIf { now < it.validUntil }?.value
            }
            val json = runCatching {
                clientFor(refUrl).newCall(buildCdnRequest(tokenUrl).build()).execute().use { r ->
                    if (!r.isSuccessful) {
                        Log.w(DIAG, "PROXY token for $slug: HTTP ${r.code}")
                        if (r.code in 401..403) tokenRefusedAt[host] = now
                        null
                    } else org.json.JSONObject(r.body?.string().orEmpty())
                }
            }.getOrNull()
            val value = json?.optString(recipe?.tokenField ?: "token")?.takeIf { it.isNotBlank() }
            if (value != null) {
                val ttl = json.optInt(recipe?.ttlField ?: "ttl", 120).coerceAtLeast(20)
                playlistTokens[key] = PlaylistToken(value, now + ttl * 500L, now + ttl * 900L)
                // The whole answer, for opening sealed lines: kept past the
                // token's own life, as a fetch sent with it may come back
                // after it was renewed.
                tokenAnswers.values.removeIf { it.second < now }
                tokenAnswers[value] = json to now + ttl * 2000L
                return value
            }
            return playlistTokens[key]?.takeIf { now < it.validUntil }?.value
        }
    }

    /** [body] with each sealed chunk line opened into its address, when it
     *  was fetched as [sentUrl] with a token whose answer can open them; [body]
     *  itself otherwise. A line that does not open into an address is left
     *  as it was.
     *
     *  The rule comes from [Lessons] when the source has taught us one, else
     *  the edge's own of 2026-11-07. When neither opens lines that look
     *  sealed, [Seal.search] tries the usual ways against the token answer,
     *  and a rule that opens every line is kept and used at once: a source
     *  that renames the key field, changes the cipher, the counter or the
     *  encoding keeps playing without an update. */
    private fun unseal(body: String, sentUrl: String): String {
        val host = hostOf(sentUrl)
        val lesson = Lessons.forHost(host)
        val param = lesson?.token?.param ?: "t"
        val token = sentUrl.substringAfter('?', "").split('&')
            .firstOrNull { it.startsWith("$param=") }?.removePrefix("$param=")
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }
            ?: return body
        val answer = tokenAnswers[token]?.first ?: return body
        val rules = listOfNotNull(lesson?.seal, SealRule.BUILT_IN.takeUnless { debugNoBuiltInSeal })
        for (rule in rules) {
            openWith(rule, body, answer)?.let { opened ->
                if (unsealLogged.add(host)) {
                    Log.i(DIAG, "PROXY $host seals its chunk lines — opening them with $rule")
                }
                return opened
            }
        }
        if (body.lineSequence().none { Seal.looksSealed(it.trim()) }) return body
        // Sealed, and nothing we know opens it: work it out, at most once a
        // minute per host.
        val now = System.currentTimeMillis()
        if (now - (lastSealSearch[host] ?: 0L) < SEAL_SEARCH_EVERY_MS) return body
        lastSealSearch[host] = now
        val t0 = System.currentTimeMillis()
        val found = Seal.search(body, answer)
        if (found == null) {
            Log.w(DIAG, "LEARN $host: sealed lines no known rule opens; the search found none " +
                "in ${System.currentTimeMillis() - t0}ms (answer fields ${answer.keys().asSequence().toList()})")
            return body
        }
        Log.w(DIAG, "LEARN $host: worked out the new sealing in ${System.currentTimeMillis() - t0}ms — $found")
        Lessons.save(
            (lesson ?: Lesson(host, now, null, null, emptyMap())).copy(seal = found, learnedAt = now),
        )
        return openWith(found, body, answer) ?: body
    }

    /** [body] opened with [rule], or null when it opened no line. */
    private fun openWith(rule: SealRule, body: String, answer: org.json.JSONObject): String? {
        var seq = 0L
        var opened = 0
        val out = StringBuilder(body.length * 2)
        for (rawLine in body.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#")) {
                if (line.startsWith("#EXT-X-MEDIA-SEQUENCE:")) {
                    line.substringAfter(':').trim().toLongOrNull()?.let { seq = it }
                }
                out.append(line).append('\n')
                continue
            }
            val address = if (Seal.looksSealed(line)) Seal.open(rule, line, seq, answer) else null
            if (address != null) opened++
            out.append(address ?: line).append('\n')
            seq++
        }
        return if (opened > 0) out.toString() else null
    }

    /** BANDWIDTH=... off a #EXT-X-STREAM-INF line; 0 when absent. */
    private fun bandwidthOf(streamInf: String): Long {
        val m = Regex("""BANDWIDTH=(\d+)""").find(streamInf) ?: return 0L
        return m.groupValues[1].toLongOrNull() ?: 0L
    }

    private data class CacheEntry(
        val masterUrl: String,
        val innerUrl: String,
        val streamInfLine: String?,
        val resolvedAtMs: Long,
    )

    companion object {
        /** Hosts that answered "token required", and the tokens in hand —
         *  shared by every proxy (playback, the health sweep, the probes). */
        private val tokenHosts: MutableSet<String> = ConcurrentHashMap.newKeySet<String>().also { set ->
            runCatching {
                com.moviebox.tv.App.instance
                    .getSharedPreferences(TOKEN_PREFS, android.content.Context.MODE_PRIVATE)
                    .getStringSet("hosts", null)?.let { set.addAll(it) }
            }
        }
        private const val TOKEN_PREFS = "live_tokens"

        /** Servers seen deleting chunks as they leave their list (see
         *  [notePrunesDropped]), and when. Forgotten after
         *  [PRUNES_DROPPED_FOR_MS], so one stray 404 can't switch the extra
         *  cushion off for good on a server that keeps them. */
        private val prunedAt = ConcurrentHashMap<String, Long>().also { map ->
            runCatching {
                com.moviebox.tv.App.instance
                    .getSharedPreferences(KEEP_PREFS, android.content.Context.MODE_PRIVATE)
                    .getStringSet("pruned", null)?.forEach { e ->
                        val host = e.substringBefore('|')
                        e.substringAfter('|').toLongOrNull()?.let { map[host] = it }
                    }
            }
        }
        private const val KEEP_PREFS = "live_keep"
        private const val PRUNES_DROPPED_FOR_MS = 3 * 86_400_000L
        /** When a host was last checked for tokens after a bare refusal. */
        private val tokenCheckAt = ConcurrentHashMap<String, Long>()
        private const val TOKEN_CHECK_EVERY_MS = 10 * 60_000L
        /** After a token call is refused, no more to that host for this long. */
        private val tokenRefusedAt = ConcurrentHashMap<String, Long>()
        private const val TOKEN_REFUSED_PAUSE_MS = 10 * 60_000L
        private val playlistTokens = ConcurrentHashMap<String, PlaylistToken>()
        private val playlistTokenLock = Any()
        /** Token -> (the whole token answer, kept until). See [unseal]. */
        private val tokenAnswers = ConcurrentHashMap<String, Pair<org.json.JSONObject, Long>>()
        /** Hosts already reported as sealing; one log line each. */
        private val unsealLogged: MutableSet<String> = ConcurrentHashMap.newKeySet()
        /** When each host last had a lesson tried. */
        private val lastLesson = ConcurrentHashMap<String, Long>()
        private const val TEACH_EVERY_MS = 30 * 60_000L
        /** When [Seal.search] last ran for each host. */
        private val lastSealSearch = ConcurrentHashMap<String, Long>()
        private const val SEAL_SEARCH_EVERY_MS = 60_000L
        /** Test hook: forget the built-in seal rule, as if the source had
         *  just changed to something new. */
        @Volatile var debugNoBuiltInSeal = false

        /** See handleSegment: the channel whose next chunk is skipped. */
        @Volatile var debugSkipNext: String? = null
        /** Test hook: a server every fetch treats as refusing connections. */
        @Volatile var debugBlockedHost: String? = null
        /** Test hook: a host whose chunks come back 404 (see noteChunkMissing). */
        @Volatile var debugMissingHost: String? = null
        /** Test hook: treat this host as slow without waiting to find out. */
        @Volatile var debugSlowHost: String? = null
        /** Test hook: measure hosts on every probe instead of reusing a reading. */
        @Volatile var debugProbeFresh = false
        /** Test hook (/api/debug/linklife?refuse=): the channel whose next
         *  playlist request is answered 403, as when its link expires. */
        @Volatile var debugRefuseNext: String? = null

        /**
         * Rendition ceiling for live, applied where the choice actually
         * exists (see parseMaster). ~4.5 Mbps is what this box sustains:
         * measured, the 7.6-9 Mbps rungs drain the buffer faster than the
         * link refills it, while rungs at or below this held ~18-20 s of
         * buffer with near-zero rebuffering.
         */
        /** Re-asks of the SAME master URL after a 5xx, before falling back
         *  to a full (3-4 s) re-resolve. */
        const val MAX_VARIANT_BPS = 4_500_000L

        /** Consecutive resolve/master failures before we declare the
         *  source down and stop hammering it. Four is roughly 20-25 s of
         *  trying, which is long enough to ride out a transient blip and
         *  short enough that the user is not left guessing. */
        private const val SOURCE_DOWN_STREAK = 4

        /** Never sit more than this far behind the newest segment, however
         *  long the source's window is (CNN publishes ~60 s). */
        private const val HOLD_BACK_MAX_S = 30.0

        /** Chunks kept in front of the source's own window (see history):
         *  the player can then sit up to ~90 s behind live without falling
         *  out of the window. */
        private const val EXTRA_WINDOW_S = 60.0

        /** Distance kept from the back edge of the window. */
        private const val HOLD_BACK_MARGIN_S = 2.0

        /** How long to stop re-resolving a source we have declared down.
         *  Short enough that a recovered channel comes back on the next
         *  attempt without an app restart. */
        private const val SOURCE_DOWN_COOLDOWN_MS = 60_000L

        /** What the viewer reads while the internet is down. */
        const val OFFLINE_NOTE =
            "No internet connection. Playback resumes as soon as it's back."

        /** How many rolled-off segment names to remember per channel. */
        private const val DEAD_SEGMENT_MEMORY = 64

        /** Probe reads at most this much of one segment... */
        /** A re-sent chunk: the new segment starts 1-60 s before the last ended. */
        private const val REPEAT_MIN_TICKS = 90_000L
        private const val REPEAT_MAX_TICKS = 60L * 90_000L
        private const val REPEAT_WINDOW_MS = 3 * 60_000L
        private const val REPEATS_TO_BREAK = 2

        private const val PROBE_BYTES = 512L * 1024
        /** ...or this long, whichever comes first. Keeps a health check
         *  from stealing the bandwidth it is trying to measure. */
        private const val PROBE_MS = 2_500L
        /** How long one short read of a CDN host serves every feed on it. */
        private const val HOST_SPEED_KEEP_MS = 60_000L
        /** Real chunks kept per host, and how long they count: its speed
         *  swings within minutes. */
        private const val FETCHED_KEEP = 8
        private const val FETCHED_FRESH_MS = 120_000L
        /** A chunk asked for this recently means something is playing. */
        private const val PLAYING_WITHIN_MS = 20_000L
        /** Channel id on a chunk fetched only to measure its host. */
        private const val SPEED_TEST = "speed-test"

        private const val TAG = "LiveStreamProxy"
        /** Single-stream diagnostic tag. Grep `adb logcat | grep LiveDiag`
         *  to see every recovery event in chronological order across the
         *  proxy, the ViewModel, and the player. */
        private const val DIAG = "LiveDiag"
        /** Background-refresh the cached resolution after this much time.
         *  Donis tokens live ~60 min; refreshing at 40 min keeps a safe
         *  20-minute window of validity on every cache update. */
        private const val REFRESH_AT_MS: Long = 40L * 60 * 1000
        /** A background renewal that came back empty is tried again after
         *  this long, not on every playlist request. */
        private const val RENEW_RETRY_MS: Long = 60_000
        /** One renewal try may take this long: the cast route answers in
         *  3-9 s, but its site sometimes takes 20 s to accept a connection. */
        private const val RENEW_BUDGET_MS: Long = 30_000
        private const val RENEW_TRIES: Int = 2
        /** Minimum spacing between consecutive resolves for the same
         *  channel. Stops us from hammering donis if multiple requests
         *  race on a stale cache. */
        private const val MIN_RESOLVE_INTERVAL_MS: Long = 5_000
        /** Inner-playlist fetch retries before we return SERVICE_UNAVAILABLE.
         *  At 200/400/800 ms backoff the worst case takes ~1.4 s and we've
         *  given the upstream three chances. Stops a single Wi-Fi blip from
         *  cascading into a Source error on ExoPlayer's side. */
        private const val MAX_INNER_RETRIES: Int = 5

        /** Previous inner-fetch dt over this threshold flags the CDN as
         *  slow and enables stale-while-revalidate on the NEXT request.
         *  4 s picks up genuine hiccups (normal fetches are 200-800 ms)
         *  without triggering on transient jitter. */
        /** Stale-serves in a row before we stop believing the CDN will
         *  recover and re-resolve onto another one. Three keeps a genuine
         *  blip invisible while capping the damage at ~15 s. */
        private const val MAX_STALE_SERVES: Int = 3

        private const val SLOW_INNER_FETCH_MS: Long = 4_000L

        /** Cache age ceiling for the stale-while-revalidate stale-serve.
         *  Distinct from [LAST_GOOD_TTL_MS] (the GIVE_UP fallback) because
         *  we're intentionally serving BEFORE a fresh fetch runs. 6 s
         *  keeps us within the live-edge window — an HLS playlist advertises
         *  6 segments at ~4 s each = 24 s of content, and a 6 s stale body
         *  overlaps enough with the fresh one for ExoPlayer's segment
         *  loader to walk forward without seeing time reverse. */
        private const val FRESH_CACHE_STALE_SERVE_MS: Long = 6_000L
        /** Number of consecutive **request-level** 5xx failures before we
         *  commit to swapping to a different sibling. Each individual request
         *  already burns up to [MAX_INNER_RETRIES] attempts internally, so a
         *  value of 2 means ~10 fetches across 2 ExoPlayer polls (~12 s of
         *  wall-clock) before we rotate. Transient origin hiccups recover
         *  inside that window; only sustained failure crosses the line. */
        private const val ROTATE_AFTER_5XX_RUN: Int = 2
        /** How fresh the last-good cached body has to be before we'll
         *  reuse it instead of surfacing 503. 12 s = three segment-worth
         *  of grace, comfortably under the live-edge window so ExoPlayer
         *  never falls behind the playable range. */
        private const val LAST_GOOD_TTL_MS: Long = 12_000L
        /** Hard ceiling on how long [ensureCached] will block the NanoHTTPD
         *  client thread waiting for a fresh donis resolution. Sized to
         *  fit safely inside ExoPlayer's HLS source-timeout (default 8 s
         *  for OkHttpDataSource); anything longer surfaces as a broken
         *  pipe + stuck loading spinner. */
        // 10 s (was 7 s): the cold-start resolve chain is
        //   [LiveResolver.resolveStream]  (up to 3 s per probe race)
        //   + [parseMaster]                (0.5 - 1.5 s upstream fetch)
        // Comfortably fits in 10 s with headroom for a slow master fetch.
        // Previously 7 s and a 6.7 s resolver dt from a slow /plus/ probe
        // left < 400 ms for parseMaster; the withTimeoutOrNull tripped and
        // handleMaster returned 503 to ExoPlayer *just before* parseMaster
        // finished. ExoPlayer's default OkHttpDataSource read-timeout is
        // 8 s, but its LoadErrorHandlingPolicy retries with 1 s/2 s/4 s
        // backoff — so a socket timeout on the localhost proxy is still
        // recoverable via retry, whereas the premature 503 was pushing
        // the user onto AUTO_FAILOVER unnecessarily.
        // 14 s (was 10 s). The working embed routes are slower than the dead
        // donis answer: measured resolves on the TV of 9.1, 10.7, 13.7 and
        // 14.3 s. Every one past 10 s returned 503 to the player, stalled
        // it, and set auto-switch off — which then walked the viewer AWAY
        // from the feed that had been working. ExoPlayer waits 20 s on this
        // proxy (PlayerScreen setReadTimeoutMs), so 14 s is still inside it.
        // 26 s (was 14 s). Since 2026-10-18 a channel nobody is watching
        // makes the edge start publishing it on the first playlist request,
        // which answered after 12.4 s (warm: 0.3-3.8 s); the site's own
        // player allows 30 s. With the resolve in front of it, 14 s turned
        // every cold start into a failure and a retry. Still inside the 30 s
        // the player waits on the proxy.
        private const val ENSURE_CACHED_TIMEOUT_MS: Long = 26_000L
        /** A disguised chunk read is given up when less than this share of
         *  it has arrived after [SEG_SLOW_CHECK_MS]... */
        /** Look up a channel's backup routes after it has played this
         *  long; and how many unanswered playlist fetches in a row mean its
         *  server is gone (each waits up to the 8 s connect timeout). */
        private const val BACKUP_LOOKUP_AFTER_MS: Long = 60_000L
        private const val UNREACHABLE_AFTER: Int = 2
        private const val SEG_SLOW_MIN_FRACTION: Double = 0.4
        private const val SEG_SLOW_CHECK_MS: Long = 5_000L
        /** ...or when it hasn't finished this long after the request. */
        private const val SEG_BODY_BUDGET_MS: Long = 9_000L
        /** A chunk's first try must answer and send its first bytes within
         *  this (healthy ones: 0.2-2 s for all of a 2 MB chunk) or it is cut
         *  off for a fresh connection. */
        private const val SEG_FIRST_BYTES_MS: Long = 5_000L
        /** The fresh-connection retry, start to finish. With the first try
         *  this stays inside the player's 30 s wait on the proxy. */
        private const val SEG_RETRY_BUDGET_MS: Long = 7_000L
        /** The retry gives up early when it is as slow as the first try. */
        private const val FRESH_SLOW_CHECK_MS: Long = 3_500L
        private const val FRESH_SLOW_MIN_FRACTION: Double = 0.35
        /** How long one ask for a chunk waits on its pieces, counted from the
         *  request: inside the 30 s the player waits on the proxy. */
        private const val PIECES_WAIT_MS: Long = 26_000L
        /** A download nobody came back for is dropped after this. Long enough
         *  for the player's retry (8 s at most) and a second full wait. */
        private const val PIECES_KEEP_MS: Long = 60_000L
        /** See [noteChunkMissing]: this many listed chunks 404 within the
         *  window and the host is paused for [UNREADABLE_PAUSE_MS]. */
        private const val MISSING_TO_UNREADABLE: Int = 3
        private const val MISSING_WINDOW_MS: Long = 60_000L
        private const val UNREADABLE_PAUSE_MS: Long = 3 * 60_000L
        /** A server's wait at least this long pauses its channels outright. */
        private const val PAUSE_MIN_HOLD_MS: Long = 2 * 60_000L
        /** A channel whose lookup just failed isn't looked up again for this
         *  long; the player's own quick retries get the failure at once. */
        private const val RESOLVE_FAIL_HOLD_MS: Long = 8_000L
        /** Chunks on a slow host fetched ahead of the player (see
         *  [prefetchSlowChunks]), at most, and with how many connections
         *  each until the player asks for it. */
        private const val PREFETCH_AHEAD: Int = 2
        private const val PREFETCH_CONNECTIONS: Int = 8
        /** A chunk's length when its playlist doesn't say. */
        private const val DEFAULT_CHUNK_MS: Long = 6_000L
        private const val ASKED_CHUNKS_KEEP: Int = 32
        /** A chunk that arrives on the first try within this counts toward
         *  "the channel is fine" ([recentlyHealthy]). */
        private const val HEALTHY_SEG_MS: Long = 5_000L
        private const val HEALTHY_WINDOW_MS: Long = 90_000L
        private const val HEALTHY_MIN: Int = 2
        /** Skip at most one stuck chunk in this long (see handleSegment). */
        private const val SKIP_MIN_GAP_MS: Long = 60_000L
        /** Keep this many recent segment URIs per channel so we can detect
         *  overlap when the proxy crosses a sibling boundary. ExoPlayer's
         *  live buffer is ~60 s at 4 s segments → ~15 segments, so 20 is
         *  a comfortable ceiling that covers replays even when the proxy
         *  has been silent for a couple of refresh cycles. */
        private const val RECENT_SEGMENTS_KEEP: Int = 20
        // Desktop Chrome UA — matches the Sec-Ch-Ua-Platform="Windows"
        // sent by buildCdnRequest, so the full header set looks consistent
        // to Cloudflare's bot management. The prior Android-Mobile UA
        // combined with Windows-ish Sec-Ch hints would trip on mismatch.
        // dlhd.st's browser player is served to desktop Chrome tabs
        // (that's the origin flow we're impersonating), so this UA also
        // matches what the "working in browser" comparison presented.
        /** A backwards jump larger than this is upstream RESTARTING its
         *  numbering, not a sibling lagging a few segments behind. Real
         *  desyncs are a handful of segments; the observed reset was
         *  23024 -> 9905. */
        private const val RESET_DROP_SEGMENTS = 50L

        /** Never reject a playlist for longer than this, whatever the reason.
         *  Serving a frozen playlist indefinitely (which is what "keep the
         *  last good body" becomes when the guard can never clear) looks to
         *  the viewer like the channel buffering forever. */
        private const val REGRESSION_MAX_MS = 20_000L

        private const val CHROME_UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

        /** Pick the correct Referer for an outbound CDN request. DADDY LIVE
         *  CDNs (xameleon, vinix, and their siblings) are Cloudflare-fronted
         *  and gate requests by Referer + Origin — without the right pair
         *  they answer 403, which looks identical to origin overload but is
         *  really a token-binding check. Map each CDN family to the wrapper
         *  page the browser would legitimately send:
         *    - xameleon.phantemlis.top      ← hamis.romponalis.st       (PLAYER 1/3)
         *    - vinix.inproviszon.st         ← ritzembeds.pages.dev      (PLAYER 4)
         *  Everything else falls back to dlhd.st/ (safe generic).
         *  Missing these headers was the FOX USA freeze — resolver got a
         *  valid signed URL, proxy fetched it without Origin, xameleon 403'd
         *  every manifest + segment. Confirmed live-in-browser: fetch() from
         *  origin=dlhd.st 403s the same URL that the actual video element
         *  plays fine (its request has origin=hamis). */
        internal fun refererFor(streamUrl: String): String = originFor(streamUrl) + "/"

        /** Origin header for an outbound CDN request. Cloudflare treats the
         *  signed-URL token as bound to the requester's Origin — the token
         *  hamis mints for a browser inside its own iframe is valid only for
         *  requests presenting `Origin: https://hamis.romponalis.st`, and
         *  anything else 403s. Send this alongside [refererFor].
         *
         *  Simple string parse instead of [java.net.URI], because that class
         *  silently returns null for `.host` on URLs containing certain
         *  unencoded characters (e.g. a `[` from IPv6-lookalike segment
         *  names, but also some regex-signed paths) — falling through
         *  to the `dlhd.st` else branch was the FOX-USA-403-loop bug the
         *  diagnostic caught in v0.1.121. */
        internal fun originFor(streamUrl: String): String {
            val host = streamUrl.substringAfter("//", "")
                .substringBefore('/')
                .substringBefore(':')  // strip port if any
                .lowercase()
            return when {
                host.endsWith("phantemlis.top") -> "https://hamis.romponalis.st"
                host.endsWith("inproviszon.st") -> "https://ritzembeds.pages.dev"
                else -> "https://dlhd.st"
            }
        }
    }
}
