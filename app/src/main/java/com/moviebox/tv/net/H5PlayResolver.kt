package com.moviebox.tv.net

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import com.moviebox.tv.App
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import kotlin.coroutines.resume

/**
 * Headless WebView resolver for movie playback.
 *
 * The themoviebox.org proxy refuses to return streams for any title the
 * client hasn't reached via a full browser session — a raw HTTP request to
 * the subject/play endpoint gets `hasResource:false` regardless of cookies or
 * tokens. The unlock is the page's Nuxt JS executing in a real browser
 * engine, which mints per-(IP, subjectId) server-side session state, and
 * THEN the proxy's play call returns the signed stream URLs.
 *
 * Replicating that with raw HTTP doesn't work. So we use the platform's own
 * WebView as an embedded headless browser: load the movie page off-screen,
 * intercept the `/wefeed-h5api-bff/subject/play` response, parse its streams,
 * and hand the highest-quality URL back via a suspending function. The
 * WebView is torn down as soon as we have a hit (or the timeout fires).
 */
object H5PlayResolver {

    private const val TAG = "H5Resolver"
    // TV-show episodes can take ~12-18s to trigger the play call (the SPA
    // resolves season/episode metadata first); movies typically fire it in
    // <4s. 25s covers both with headroom.
    private const val MAX_WAIT_MS = 25_000L

    /** How often to look for the in-page play answer, and how long to wait
     *  for it. The call itself came back in well under a second in testing;
     *  this is slack for a slow page, well inside [MAX_WAIT_MS]. */
    private const val PLAY_POLL_MS = 500L
    private const val PLAY_FETCH_TIMEOUT_MS = 12_000L

    /** Gaps before asking the page again after an answer with no streams.
     *  On the TV (2026-10-09) the one ask went out 1.4 s into the page load,
     *  before the page's own scripts had run, and came back empty for Rick
     *  and Morty, while the same ask a moment later in a fresh emulator
     *  session returned 3 streams. With one ask and no retry, the resolver
     *  then sat out the whole [MAX_WAIT_MS] for nothing - twice per title,
     *  counting the subject-level fallback. Five asks over ~13 s, then give up. */
    private val ASK_AGAIN_AFTER_MS = longArrayOf(1_500, 2_500, 3_500, 4_500)
    /** Startup warm: poll CookieManager every [WARM_POLL_MS] up to
     *  [WARM_MAX_WAIT_MS] for the SPA to mint mb_token. */
    private const val WARM_POLL_MS = 400L
    private const val WARM_MAX_WAIT_MS = 12_000L
    private const val BROWSER_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/149.0.0.0 Safari/537.36"

    /** Startup session warm. The premium `atp:3 mb_token` bearer — the one
     *  that unlocks full search + a title's real season list — is minted only
     *  by the themoviebox.org SPA's JS running in a real browser engine; no
     *  raw HTTP warm can obtain it (the app's old `country-code` x-user path
     *  is dead). Without this, the FIRST search/detail after a cold launch
     *  runs bearer-less until a *play* happens to mint it — surfacing as
     *  "search shows nothing / a show says it doesn't exist." Here we load the
     *  SPA home off-screen once at startup, poll [CookieManager] until it
     *  mints `mb_token`, then bridge the cookies into OkHttp via
     *  [H5Client.pushCookies] (which now prefers mb_token). Best-effort and
     *  idempotent-enough — a redundant call just re-harvests the same token. */
    @SuppressLint("SetJavaScriptEnabled")
    fun warmSession() {
        val main = Handler(Looper.getMainLooper())
        // Settle which origin the site is on BEFORE opening a WebView on it.
        // Off this thread because it is a network call, and ahead of the
        // WebView because warm's own cookie check wins a race it should lose
        // and would otherwise pin us to a dead domain for the whole session
        // (see H5Client.refreshSiteBase).
        Thread({
            H5Client.refreshSiteBase()
            main.post { warmOnMain() }
        }, "h5-warm-base").start()
    }

    /** The WebView half of the warm, on the main thread where it must run. */
    private fun warmOnMain() {
        val main = Handler(Looper.getMainLooper())
        run {
            runCatching {
                val cm = android.webkit.CookieManager.getInstance()
                cm.setAcceptCookie(true)
                val wv = WebView(App.instance).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.userAgentString = BROWSER_UA
                    webViewClient = WebViewClient()
                }
                wv.loadUrl(H5Client.PROXY_BASE + "/")
                fun harvest() {
                    // Harvest from where the page ACTUALLY ended up. The site
                    // rotates domains (themoviebox.org -> officialmoviebox.com
                    // on 2026-09-18) and mints mb_token on the new host, so a
                    // fixed host list silently collects nothing and the whole
                    // catalog drops to "invalid token".
                    runCatching { wv.url }.getOrNull()?.let { H5Client.noteSiteBase(it) }
                    for (host in H5Client.cookieHosts()) {
                        cm.getCookie("https://$host/")?.let { H5Client.pushCookies(host, it) }
                    }
                    runCatching { wv.stopLoading(); wv.loadUrl("about:blank"); wv.destroy() }
                }
                var elapsed = 0L
                val poll = object : Runnable {
                    override fun run() {
                        elapsed += WARM_POLL_MS
                        val current = runCatching { wv.url }.getOrNull()
                            ?.takeIf { it.startsWith("http") }
                            ?: (H5Client.PROXY_BASE + "/")
                        val minted = cm.getCookie(current)?.contains("mb_token") == true
                        if (minted) {
                            Log.i(TAG, "warmSession: mb_token minted after ${elapsed}ms")
                            harvest()
                        } else if (elapsed >= WARM_MAX_WAIT_MS) {
                            Log.w(TAG, "warmSession: no mb_token in ${elapsed}ms — harvesting anyway")
                            harvest()
                        } else main.postDelayed(this, WARM_POLL_MS)
                    }
                }
                main.postDelayed(poll, WARM_POLL_MS)
            }.onFailure { Log.w(TAG, "warmSession failed: ${it.message}") }
        }
    }

    /** Resolve playable streams for [subjectId] by driving a headless WebView
     *  through themoviebox.org's movie page. Returns the parsed streams from
     *  the first `subject/play` response that carries any. Empty list if the
     *  page never produced a hit before [MAX_WAIT_MS]. */
    suspend fun resolve(
        subjectId: String,
        detailPath: String,
        season: Int = 0,
        episode: Int = 0,
    ): List<H5Api.PlayStream> = suspendCancellableCoroutine { cont ->
        val main = Handler(Looper.getMainLooper())
        main.post {
            try {
                runResolve(subjectId, detailPath, season, episode) { result ->
                    if (cont.isActive) cont.resume(result)
                }
            } catch (e: Throwable) {
                Log.w(TAG, "resolve crash: ${e.message}", e)
                if (cont.isActive) cont.resume(emptyList())
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun runResolve(
        subjectId: String,
        detailPath: String,
        season: Int,
        episode: Int,
        onDone: (List<H5Api.PlayStream>) -> Unit,
    ) {
        val ctx = App.instance
        var finished = false
        var webView: WebView? = null
        val main = Handler(Looper.getMainLooper())

        fun finish(streams: List<H5Api.PlayStream>) {
            if (finished) return
            finished = true
            main.post {
                // Sync the WebView's cookies into OkHttp BEFORE destroying —
                // this is what makes the next direct play call (no WebView)
                // work. Android's CookieManager is a separate store from our
                // OkHttp cookie jar; without the bridge, every play re-runs
                // the WebView (slow, defeats the cache).
                runCatching {
                    val cm = android.webkit.CookieManager.getInstance()
                    // Current origin FIRST, then the legacy names. This
                    // list used to be hardcoded to moviebox.ph /
                    // themoviebox.org — both of which now only 301 — so the
                    // cookies the WebView had just been granted on
                    // officialmoviebox.com were never bridged, and the
                    // "next direct play call" this block exists to enable
                    // went out unentitled every time.
                    for (host in H5Client.cookieHosts()) {
                        val raw = cm.getCookie("https://$host/") ?: continue
                        H5Client.pushCookies(host, raw)
                    }
                }
                runCatching {
                    webView?.stopLoading()
                    webView?.loadUrl("about:blank")
                    webView?.destroy()
                }
                onDone(streams)
            }
        }

        // Timeout safety net.
        main.postDelayed({ finish(emptyList()) }, MAX_WAIT_MS)

        val ok = OkHttpClient.Builder()
            .followRedirects(true)
            .build()

        val wv = WebView(ctx).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = BROWSER_UA
            // Autoplay stays BLOCKED here. This WebView is never attached to
            // any layout — the viewer cannot see it — but it loads an
            // ad-heavy page, and with autoplay allowed an ad starts playing
            // audio from a window that does not exist. Reported as "music is
            // coming from somewhere, maybe YouTube" while trying to start a
            // film. Nothing here needs playback: this resolver watches for
            // the play API call the site's own JS makes, which is an XHR.
            settings.mediaPlaybackRequiresUserGesture = true
            // No layout — never attached. We only need its JS engine + cookie jar.
        }
        webView = wv

        // Ask the page for the streams rather than waiting for it to ask.
        //
        // Measured in a real browser on 2026-09-26: the SAME play request
        // that answers `hasResource:false streams:0` from anywhere else
        // answers `hasResource:true` with a 480p and a 1080p MP4 when it is
        // issued FROM the title's own page. The entitlement is minted per
        // title by visiting it — which is why our direct call, which runs
        // BEFORE this WebView opens the page, only ever saw the unentitled
        // answer.
        //
        // This resolver was then supposed to catch the SPA's own play XHR,
        // but the SPA does not reliably fire one (the page logs
        // ERR_BLOCKED_BY_ORB and the nudge's click targets no longer match),
        // so every MovieBox title fell through to the backup providers —
        // which is how Spider-Man ended up playing in Hindi, and how titles
        // the backups do not carry came back as "no source has this title".
        //
        // So make the call ourselves, in the page, where it works.
        val playQuery = "subjectId=$subjectId" +
            "&se=${if (season > 0) season else 0}" +
            "&ep=${if (episode > 0) episode else 0}" +
            "&detailPath=$detailPath"
        var asked = false
        var asks = 0

        fun askOnce() {
            if (finished) return
            asks++
            val n = asks
            val of = ASK_AGAIN_AFTER_MS.size + 1
            // Ask again after a pause, or stop waiting once every ask is used.
            fun again() {
                if (finished) return
                val gap = ASK_AGAIN_AFTER_MS.getOrNull(n - 1)
                if (gap == null) {
                    Log.w(TAG, "no streams after $n asks — giving up early")
                    finish(emptyList())
                } else {
                    main.postDelayed({ askOnce() }, gap)
                }
            }
            runCatching {
                wv.evaluateJavascript(playScript(subjectId, season, episode, playQuery), null)
            }
            val poll = object : Runnable {
                private var waited = 0L
                override fun run() {
                    if (finished) return
                    val self = this
                    runCatching {
                        wv.evaluateJavascript("window.__mbPlay") { quoted ->
                            // evaluateJavascript hands back a JSON-encoded
                            // value, so unwrap it before parsing.
                            val body = runCatching {
                                org.json.JSONTokener(quoted).nextValue() as? String
                            }.getOrNull()
                            when {
                                body == null || body == "PENDING" -> {
                                    waited += PLAY_POLL_MS
                                    if (waited < PLAY_FETCH_TIMEOUT_MS) {
                                        main.postDelayed(self, PLAY_POLL_MS)
                                    } else {
                                        again()
                                    }
                                }
                                body.startsWith("ERR:") -> {
                                    Log.w(TAG, "in-page play failed: ${body.take(120)}")
                                    again()
                                }
                                else -> {
                                    val json = runCatching {
                                        org.json.JSONObject(body)
                                    }.getOrNull()
                                    val data = json?.optJSONObject("data")
                                    val streams = runCatching {
                                        parseStreams(data)
                                    }.getOrDefault(emptyList())
                                    if (streams.isNotEmpty()) {
                                        Log.i(
                                            TAG,
                                            "in-page play -> ${streams.size} stream(s), ask $n/$of " +
                                                "(limited=${data?.opt("limited")} " +
                                                "freeNum=${data?.opt("freeNum")})",
                                        )
                                        finish(streams)
                                    } else if (data?.optBoolean("limited") == true) {
                                        // Free plays used up: asking again
                                        // only makes the viewer wait.
                                        H5Api.noteLimited(data.opt("freeNum"))
                                        finish(emptyList())
                                    } else {
                                        // Say what the site answered, so the
                                        // next "not available" explains itself.
                                        Log.i(
                                            TAG,
                                            "in-page play -> 0 stream(s), ask $n/$of " +
                                                "(code=${json?.opt("code")} " +
                                                "msg=${json?.optString("message")?.take(60)} " +
                                                "hasResource=${data?.opt("hasResource")} " +
                                                // limited=true + freeNum: MovieBox rations
                                                // free plays per session (seen 2026-10-11).
                                                // Not limitedCode: it carries the viewer's
                                                // uid and public IP.
                                                "limited=${data?.opt("limited")} " +
                                                "freeNum=${data?.opt("freeNum")} " +
                                                "vipLocked=${data?.opt("vipLocked")} " +
                                                // The answer's shape, when the
                                                // site changes it again.
                                                "keys=${data?.keys()?.asSequence()?.toList()})",
                                        )
                                        again()
                                    }
                                }
                            }
                        }
                    }
                }
            }
            main.postDelayed(poll, PLAY_POLL_MS)
        }

        fun askPageForStreams() {
            if (finished || asked) return
            asked = true
            askOnce()
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView, request: WebResourceRequest,
            ): WebResourceResponse? {
                val url = request.url.toString()
                // Watch only for the play call themoviebox.org's JS makes after
                // page render. Refetch it on our own OkHttp so the body is ours
                // to read (WebView doesn't expose response bodies via this
                // hook — we re-issue the same GET, which the proxy answers
                // identically while the session state is fresh).
                // Match the play call regardless of which mirror the
                // WebView happens to be on (moviebox.ph is canonical but
                // themoviebox.org still works as a legacy fallback).
                if ("/wefeed-h5api-bff/subject/play" in url && (
                        "moviebox.ph" in url || "themoviebox.org" in url
                    )) {
                    Thread {
                        runCatching {
                            val refetch = Request.Builder()
                                .url(url)
                                .header("Accept", "application/json")
                                .header("User-Agent", BROWSER_UA)
                                .header("Referer", PAGE_URL(detailPath, subjectId))
                                .header("X-Client-Info", """{"timezone":"Africa/Nairobi"}""")
                                .header("X-Source", "")
                                .get().build()
                            ok.newCall(refetch).execute().use { r ->
                                val raw = r.body?.string().orEmpty()
                                val data = JSONObject(raw).optJSONObject("data")
                                val streams = parseStreams(data)
                                Log.i(TAG, "play intercept $subjectId -> ${streams.size} streams")
                                // Dump the raw streams array once so we can
                                // see whether the API is offering multiple
                                // resolutions (720/1080/2160) or a single URL
                                // — the current parseStreams only reads the
                                // top-level url per stream, which loses lower
                                // resolutions that would be a viable fallback
                                // when the top-quality file has a
                                // channelCount=0 track the TV can't decode.
                                Log.i(TAG, "raw streams JSON: " +
                                    (data?.optJSONArray("streams")?.toString()?.take(800)
                                        ?: "(no streams array)"))
                                if (streams.isNotEmpty()) finish(streams)
                            }
                        }.onFailure { Log.w(TAG, "refetch failed: ${it.message}") }
                    }.start()
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onReceivedError(
                view: WebView?, request: WebResourceRequest?,
                error: android.webkit.WebResourceError?,
            ) {
                Log.w(TAG, "page error: ${error?.errorCode} ${error?.description}")
                super.onReceivedError(view, request, error)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (finished) return
                // Fast-fail a dead subjectId. When the id has rotated out
                // of the catalog the SPA redirects to /404 (or renders a
                // 404 title) and NO subject/play call ever fires — so
                // without this we'd sit through the full MAX_WAIT_MS
                // timeout for nothing. Detecting the 404 lets resolvePlay's
                // title-re-resolve kick in ~2 s after load instead of 25 s.
                val landed = url ?: view?.url ?: ""
                val title = view?.title.orEmpty()
                if ("/404" in landed || title.endsWith("/404") ||
                    title.equals("404", ignoreCase = true)
                ) {
                    Log.w(TAG, "page is 404 ($landed) — dead subjectId, bailing early")
                    finish(emptyList())
                } else if (landed.contains("/movies/")) {
                    // The title page is up, so the entitlement exists now.
                    askPageForStreams()
                }
            }
        }

        val pageUrl = PAGE_URL(detailPath, subjectId, season, episode)
        Log.i(TAG, "loading $pageUrl")
        wv.loadUrl(pageUrl)

        // Nudge the page after a few seconds: some titles (esp. TV episodes)
        // wait for a user gesture before firing subject/play. Programmatically
        // click likely play targets + force any <video> to play().
        main.postDelayed({
            if (finished) return@postDelayed
            runCatching {
                wv.evaluateJavascript(
                    """
                    (function(){
                      try {
                        document.querySelectorAll('video').forEach(v=>{try{v.muted=true; v.play()}catch(e){}});
                        var sels = ['.video-play','.play-btn','[class*="play-icon"]','[class*="poster"]','button[aria-label*="play" i]'];
                        for (var s of sels) {
                          var els = document.querySelectorAll(s);
                          for (var e of els) { try { e.click() } catch(_){} }
                        }
                      } catch(e){}
                    })();
                    """.trimIndent(),
                    null,
                )
            }
        }, 5_000)
    }

    /**
     * The in-page ask for this title's streams. Leaves the answer (JSON
     * text, or "ERR:<reason>") in window.__mbPlay.
     *
     * 2026-12-17: the site moved play to `/subject/play/v2`, and the old
     * call now answers 403 PLAY_V2_REQUIRED, so every MovieBox title failed.
     * v2 is a key exchange with the server, a signed request and an
     * encrypted answer, all done by the site's own player module in the
     * page. So the ask goes through that module: the same function the
     * site's play button calls, run in the title's own page. The module's
     * file name changes with every site release and its exports are
     * minified, so it is found by what it contains (the v2 path) and the
     * function by what it does (calls getPlay with streamSignType). If the
     * site ever drops the module, the old call is tried as before.
     */
    private fun playScript(subjectId: String, season: Int, episode: Int, playQuery: String): String {
        val se = if (season > 0) season else 0
        val ep = if (episode > 0) episode else 0
        return """
            (function () {
              window.__mbPlay = 'PENDING';
              function done(v) { window.__mbPlay = v; }
              function legacy() {
                fetch('/wefeed-h5api-bff/subject/play?$playQuery', { credentials: 'include' })
                  .then(function (r) { return r.text(); })
                  .then(done)
                  .catch(function (e) { done('ERR:' + e); });
              }
              async function findPlay() {
                if (window.__mbPlayFn) return window.__mbPlayFn;
                var urls = new Set();
                performance.getEntriesByType('resource').forEach(function (e) { urls.add(e.name); });
                document.querySelectorAll('script[src],link[href]').forEach(function (e) {
                  urls.add(e.src || e.href);
                });
                var list = Array.from(urls).filter(function (u) {
                  return /\/_nuxt\/[^\/?#]+\.js(\?|$)/.test(u);
                });
                for (var i = 0; i < list.length; i++) {
                  var text = '';
                  try { text = await (await fetch(list[i])).text(); } catch (e) { continue; }
                  if (text.indexOf('subject/play/v2') < 0) continue;
                  var mod = await import(list[i]);
                  for (var k in mod) {
                    var f = mod[k];
                    if (typeof f === 'function' && /getPlay\(/.test(String(f)) &&
                        /streamSignType/.test(String(f))) {
                      window.__mbPlayFn = f;
                      return f;
                    }
                  }
                }
                return null;
              }
              findPlay().then(function (play) {
                if (!play) { legacy(); return; }
                return Promise.resolve(play('$subjectId', $se, $ep))
                  .then(function (r) { done(JSON.stringify(r)); })
                  .catch(function (e) {
                    // A refusal the site explains (free plays used up and
                    // the like) comes back as the error's body: hand that on
                    // so the caller reads it like any answer.
                    if (e && e.body && typeof e.body === 'object') done(JSON.stringify(e.body));
                    else done('ERR:' + ((e && (e.reason || e.message)) || e));
                  });
              }).catch(function (e) { done('ERR:find ' + ((e && e.message) || e)); });
            })();
        """.trimIndent()
    }

    @Suppress("FunctionName")
    private fun PAGE_URL(
        detailPath: String, subjectId: String, season: Int = 0, episode: Int = 0,
    ): String {
        // moviebox.ph is the canonical main domain (was themoviebox.org until
        // 2026-07-15 when the user reported themoviebox.org's play proxy was
        // handing back a 4K master with broken audio for Scary Movie while
        // moviebox.ph served the correct file with working audio). BOTH
        // domains serve movies and series under /movies/ with the same URL
        // shape (type=/movie/detail, detailSe/detailEp for episode selection);
        // only the file-mirror routing differs behind the /wefeed-h5api-bff
        // play proxy. See H5Client.PROXY_BASE for the full rationale.
        val seParam = "&detailSe=${if (season > 0) season else ""}" +
            "&detailEp=${if (episode > 0) episode else ""}"
        return "${H5Client.PROXY_BASE}/movies/$detailPath?id=$subjectId&type=/movie/detail$seParam&lang=en"
    }

    private fun parseStreams(data: JSONObject?): List<H5Api.PlayStream> {
        if (data == null) return emptyList()
        val arr = data.optJSONArray("streams") ?: return emptyList()
        val out = mutableListOf<H5Api.PlayStream>()
        for (i in 0 until arr.length()) {
            val s = arr.getJSONObject(i)
            val u = s.optString("url").takeIf { it.isNotBlank() } ?: continue
            val res = s.optString("resolutions").filter { it.isDigit() }.toIntOrNull() ?: 0
            out.add(
                H5Api.PlayStream(
                    url = u,
                    resolution = res,
                    format = s.optString("format"),
                    id = s.optString("id"),
                    durationSec = s.optInt("duration"),
                )
            )
        }
        return out
    }
}
