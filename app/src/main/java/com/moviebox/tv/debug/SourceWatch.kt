package com.moviebox.tv.debug

import android.content.Context
import android.util.Log
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import com.moviebox.tv.remote.RemoteController
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The source check ([SourceCheck]), once a day on the TV while nobody is
 * watching, kept for the web remote's Debug page.
 *
 * Why (2026-12-17): MovieBox and 4KHDHub broke for every title on the same
 * day and the first anyone knew was a viewer hearing Hindi. A source that
 * stops serving should show up here within a day, as a red line, before
 * viewers find it.
 *
 * Each run: every source asked for [SOURCE_TITLES] titles (not MovieBox,
 * which rations free plays per household), then the language a viewer ends
 * up hearing for [VERDICT_TITLES] titles plus a few from Trending (the real
 * chain, so MovieBox is asked where the others miss). Never while something
 * plays: the run stops if a viewer starts watching. Bounded well inside
 * WorkManager's ten minutes.
 */
class SourceWatchWorker(
    context: Context,
    params: WorkerParameters,
) : CoroutineWorker(context, params) {

    override suspend fun doWork(): Result {
        if (RemoteController.isPlaying) {
            Log.i(SourceWatch.TAG, "skipped — something is playing; trying again later")
            return Result.retry()
        }
        if (SourceCheck.running || SourceCheck.judging) return Result.success()
        val started = System.currentTimeMillis()
        val deadline = started + RUN_LIMIT_MS

        SourceCheck.start(titles = SourceCheck.TITLES.take(SOURCE_TITLES))
        while (SourceCheck.running) {
            if (System.currentTimeMillis() > deadline || RemoteController.isPlaying) {
                SourceCheck.stop()
                break
            }
            delay(2_000)
        }
        val verdictsRan = !RemoteController.isPlaying &&
            System.currentTimeMillis() < deadline - 60_000 &&
            SourceCheck.startVerdicts(
                applicationContext,
                titles = SourceCheck.TITLES.filter { it.title in VERDICT_TITLES },
                trending = TRENDING,
            )
        while (verdictsRan && SourceCheck.judging) {
            if (System.currentTimeMillis() > deadline) {
                SourceCheck.stopVerdicts()
                break
            }
            delay(2_000)
        }
        SourceWatch.save(applicationContext, started, verdictsRan)
        return Result.success()
    }

    companion object {
        private const val PERIODIC = "source_watch"
        private const val NOW = "source_watch_now"
        private const val RUN_LIMIT_MS = 9 * 60_000L
        private const val SOURCE_TITLES = 12
        private const val TRENDING = 3
        /** Mainstream and non-English originals, series too. */
        private val VERDICT_TITLES = setOf(
            "The Truman Show", "Kung Fu Hustle", "The Matrix", "Spirited Away",
            "Squid Game", "Game of Thrones", "Family Guy",
        )
        private val NETWORK = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()

        fun schedule(context: Context) {
            runCatching {
                WorkManager.getInstance(context).enqueueUniquePeriodicWork(
                    PERIODIC,
                    ExistingPeriodicWorkPolicy.UPDATE,
                    PeriodicWorkRequestBuilder<SourceWatchWorker>(24, TimeUnit.HOURS)
                        .setConstraints(NETWORK)
                        .setInitialDelay(3, TimeUnit.HOURS)
                        // Busy at check time: try again in an hour.
                        .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.HOURS)
                        .build(),
                )
            }
        }

        /** One run now — POST /api/sources/health/run. */
        fun runNow(context: Context) {
            runCatching {
                WorkManager.getInstance(context).enqueueUniqueWork(
                    NOW,
                    ExistingWorkPolicy.KEEP,
                    OneTimeWorkRequestBuilder<SourceWatchWorker>()
                        .setConstraints(NETWORK)
                        .build(),
                )
            }
        }
    }
}

/** The last runs of [SourceWatchWorker], kept as a file for the remote. */
object SourceWatch {

    const val TAG = "SourceWatch"
    private const val FILE = "source_watch.json"

    /** The last run, as the remote reads it; "{}" before the first. */
    fun json(context: Context): String =
        runCatching { File(context.filesDir, FILE).readText() }.getOrDefault("{}")

    /**
     * Keep this run's results, and log (as a warning, so it reaches a shared
     * log) every source that served before and serves nothing now.
     */
    fun save(context: Context, startedAt: Long, withVerdicts: Boolean) {
        val now = JSONObject(SourceCheck.json())
        val previous = runCatching { JSONObject(json(context)) }.getOrNull()
        val bySource = now.optJSONObject("bySource") ?: JSONObject()
        val before = previous?.optJSONObject("bySource")
        val down = JSONArray()
        bySource.keys().forEach { s ->
            val served = bySource.optString(s).substringBefore('/').toIntOrNull() ?: 0
            val earlier = before?.optString(s)?.substringBefore('/')?.toIntOrNull()
            val off = s in com.moviebox.tv.data.ProviderConfig.switchedOff
            if (off && served > 0) {
                Log.w(TAG, "SOURCE BACK: $s serves again ($served) but is switched off in providers.json")
            }
            if (!off && served == 0 && earlier != null && earlier > 0) {
                down.put(s)
                Log.w(TAG, "SOURCE DOWN: $s serves nothing now (served $earlier the last time)")
            }
        }
        val out = JSONObject()
            .put("at", System.currentTimeMillis())
            .put("tookMs", System.currentTimeMillis() - startedAt)
            .put("bySource", bySource)
            .put("newlyDown", down)
            .put("switchedOff", JSONArray(com.moviebox.tv.data.ProviderConfig.switchedOff.toList()))
            .put("rows", now.optJSONArray("rows") ?: JSONArray())
        if (withVerdicts) out.put("verdicts", JSONObject(SourceCheck.verdictsJson()))
        else previous?.optJSONObject("verdicts")?.let { out.put("verdicts", it) }
        runCatching { File(context.filesDir, FILE).writeText(out.toString()) }
        Log.i(
            TAG,
            "run kept: $bySource" + (out.optJSONObject("verdicts")?.let {
                " · language right ${it.optInt("right")}/${it.optInt("done")}, " +
                    "English ${it.optInt("best")}"
            } ?: ""),
        )
    }
}
