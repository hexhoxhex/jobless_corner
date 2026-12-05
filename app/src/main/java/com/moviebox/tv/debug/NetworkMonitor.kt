package com.moviebox.tv.debug

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Single source of truth for "do we have internet?".
 *
 * Three states, derived from ConnectivityManager + how long we've been in
 * each state:
 *
 *  - **[State.Online]** — we have a usable network. UI shows nothing.
 *  - **[State.Checking]** — connectivity dropped, we're <3 minutes in. UI
 *    shows a quiet banner "Checking your connection…". The user shouldn't
 *    be hit with a giant error page for a 30-second Wi-Fi blip.
 *  - **[State.OfflineLong]** — still offline after 3 minutes. UI shows a
 *    full-page clean error explaining the problem. After [LONG_FAIL_MS]
 *    (1 hour) we add "still no connection — try moving closer to the
 *    router or restarting it" guidance.
 *
 * Internally we listen on [ConnectivityManager.NetworkCallback]. Android
 * fires `onAvailable` / `onLost` reliably; we don't need to poll, the
 * system already polls for us. The Telemetry hooks log every transition
 * for the Debug pane.
 */
object NetworkMonitor {

    enum class State { Online, Checking, OfflineLong }

    private val _state = MutableStateFlow(State.Online)
    val state: StateFlow<State> = _state.asStateFlow()

    /** When did we enter the current state? Used by the UI to render
     *  "still no connection after Xs" copy. */
    @Volatile private var enteredAtMs: Long = SystemClock.elapsedRealtime()

    fun timeInStateMs(): Long = SystemClock.elapsedRealtime() - enteredAtMs

    fun start(context: Context) {
        if (started) return
        started = true
        val cm = context.applicationContext
            .getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return
        // Validated capability == the OS has confirmed reachability of
        // captive-portal probe, not just an attached IP. Matters for hotels.
        val req = NetworkRequest.Builder()
            .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .addCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            .build()
        cm.registerNetworkCallback(req, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                usable.add(network)
                transitionTo(State.Online)
            }
            override fun onLost(network: Network) {
                usable.remove(network)
                // Another usable network is still up (Android moving between
                // Wi-Fi and mobile data loses one while the other carries on):
                // nothing was lost. Taking every loss as "offline" put
                // "Connection is back" over a match that never stopped.
                if (usable.isNotEmpty()) return
                if (_state.value == State.Online) transitionTo(State.Checking)
                // Our own checks notice the way back at once, whatever
                // Android's callbacks do.
                checkSoon(force = true)
            }
            override fun onUnavailable() {
                if (_state.value == State.Online) transitionTo(State.Checking)
                checkSoon(force = true)
            }
        })
        // Seed: query the current state synchronously so we don't show
        // "Online" for an extra second before the first callback fires.
        val active = cm.activeNetwork
        val caps = active?.let { cm.getNetworkCapabilities(it) }
        val haveNet = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
        transitionTo(if (haveNet) State.Online else State.Checking)
        if (!haveNet) checkSoon(force = true)
    }

    /** Promote Checking → OfflineLong once the soft window has elapsed.
     *  Called from a periodic tick on the main thread (cheap; just reads
     *  state.value and a long). */
    fun tick() {
        if (_state.value == State.Checking && timeInStateMs() >= SOFT_FAIL_MS) {
            transitionTo(State.OfflineLong)
        }
    }

    /** True while the internet is known to be down. */
    fun isOffline(): Boolean = _state.value != State.Online

    /**
     * A request failed in a way that can mean the whole connection is down:
     * the name lookup failed, or the server could not be reached at all.
     * Check the internet once (at most every [CHECK_GAP_MS]); if that check
     * fails too, the app is offline until a later check succeeds.
     *
     * Why: on 2026-12-05 the home Wi-Fi lost the internet for six minutes
     * during a match. Android still called the network usable, so the app
     * blamed the channel: it tried seven other feeds (all "failed"), called
     * the source down for a minute and used up its retries, any of which
     * could have ended the match for good on a longer outage.
     */
    fun noteNetworkError(t: Throwable?) {
        if (!looksLikeNoNetwork(t)) return
        checkSoon(force = false)
    }

    /** The error says nothing answered at all, as with no internet. */
    fun looksLikeNoNetwork(t: Throwable?): Boolean {
        var c = t
        var depth = 0
        while (c != null && depth < 8) {
            if (c is java.net.UnknownHostException ||
                c is java.net.ConnectException ||
                c is java.net.NoRouteToHostException ||
                c is java.net.SocketTimeoutException
            ) return true
            c = c.cause
            depth++
        }
        return false
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var checking = false
    @Volatile private var lastCheckAt = 0L

    private val checkClient by lazy {
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(4, java.util.concurrent.TimeUnit.SECONDS)
            .callTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    /** Any answer at all from either address means the internet works:
     *  the failing request's own server is the problem then. */
    private fun internetAnswers(): Boolean = CHECK_URLS.any { url ->
        runCatching {
            checkClient.newCall(okhttp3.Request.Builder().url(url).build())
                .execute().use { true }
        }.getOrDefault(false)
    }

    private fun checkSoon(force: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (checking || (!force && now - lastCheckAt < CHECK_GAP_MS)) return
        checking = true
        scope.launch {
            try {
                lastCheckAt = SystemClock.elapsedRealtime()
                if (internetAnswers()) {
                    if (_state.value != State.Online) {
                        Log.i(TAG, "NET check answered — online")
                        transitionTo(State.Online)
                    }
                    return@launch
                }
                Log.w(TAG, "NET check failed — no internet; checking every ${RECHECK_MS / 1000}s")
                val downAt = SystemClock.elapsedRealtime()
                if (_state.value == State.Online) transitionTo(State.Checking)
                while (true) {
                    delay(RECHECK_MS)
                    lastCheckAt = SystemClock.elapsedRealtime()
                    if (internetAnswers()) break
                    if (_state.value == State.Online) transitionTo(State.Checking)
                    tick()
                }
                Log.i(
                    TAG,
                    "NET check answered — internet is back after " +
                        "${(SystemClock.elapsedRealtime() - downAt) / 1000}s",
                )
                transitionTo(State.Online)
            } finally {
                checking = false
            }
        }
    }

    private fun transitionTo(next: State) {
        if (_state.value == next) return
        enteredAtMs = SystemClock.elapsedRealtime()
        _state.value = next
        Log.i(TAG, "NET state ${next.name}")
        Telemetry.note(
            when (next) {
                State.Online       -> Telemetry.Severity.INFO
                State.Checking     -> Telemetry.Severity.WARN
                State.OfflineLong  -> Telemetry.Severity.ERROR
            },
            "Network: ${next.name}",
        )
    }

    @Volatile private var started = false

    /** Networks Android currently calls usable (validated internet). */
    private val usable: MutableSet<Network> =
        java.util.concurrent.ConcurrentHashMap.newKeySet()

    /** Move from "Checking" to "OfflineLong" after this much time. The UI
     *  switches from a quiet banner to a full-screen clean error page
     *  at this threshold. 3 minutes — long enough for a router reboot to
     *  recover transparently, short enough that an actually-offline user
     *  knows the app noticed. */
    const val SOFT_FAIL_MS: Long = 3L * 60 * 1000

    /** After this much time we change the OfflineLong copy to include
     *  troubleshooting guidance. 1 hour — at this point it's clearly
     *  not a transient blip. */
    const val LONG_FAIL_MS: Long = 60L * 60 * 1000

    /** Logged under the live tag so a shared log shows outages beside the
     *  stream's own lines. */
    private const val TAG = "LiveDiag"

    /** At most one internet check this often from failing requests. */
    private const val CHECK_GAP_MS: Long = 5_000

    /** While offline, check again this often. */
    private const val RECHECK_MS: Long = 3_000

    private val CHECK_URLS = listOf(
        "https://www.gstatic.com/generate_204",
        "https://cp.cloudflare.com/generate_204",
    )
}
