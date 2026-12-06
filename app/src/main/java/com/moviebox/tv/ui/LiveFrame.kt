package com.moviebox.tv.ui

import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.PixelCopy
import android.view.SurfaceView
import android.view.TextureView
import android.view.View
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.lang.ref.WeakReference

/**
 * The last picture of a live channel, kept on screen while the next one
 * starts.
 *
 * Switching channel (the viewer's pick, Other feeds, an automatic switch off
 * a broken feed, a stuck-player restart) clears the stream and builds a new
 * player, and the screen went black for the 3-10 s the new channel takes to
 * show its first frame (2026-12-05, Hub Premier 5 to Astro SuperSport 3:
 * ~6 s of black in the middle of a match). The picture is copied from the
 * video view just before the switch and drawn where the video was, under the
 * status, until the new channel draws (PlayerScreen, KeptFrameOverlay).
 */
object LiveFrame {
    private const val TAG = "LiveDiag"

    /** Widest copy kept. The streams are 720p or 1080p; 1280 looks the same
     *  for a few seconds and halves the copy time and memory. */
    private const val MAX_WIDTH = 1280

    /** Brightest sampled pixel below this = a black frame, not worth keeping. */
    private const val BLANK_LUMA = 24

    class Kept(
        val image: ImageBitmap,
        /** SystemClock.elapsedRealtime() when it was taken. */
        val takenAt: Long,
        /** Where the video view was, in window pixels, so the picture lands
         *  exactly where the video was in every resize mode. */
        val left: Int,
        val top: Int,
        val width: Int,
        val height: Int,
    )

    /** The kept picture, or null. Compose state: PlayerScreen draws it. */
    val kept = mutableStateOf<Kept?>(null)

    private var view: WeakReference<View>? = null
    private val main = Handler(Looper.getMainLooper())

    /** The player's video view (TextureView or SurfaceView) while it exists. */
    fun attach(v: View?) {
        view = v?.let { WeakReference(it) }
    }

    fun detach(v: View?) {
        if (view?.get() === v) view = null
    }

    /** Copies the current video picture. Call just before the player is torn
     *  down; it reads the view synchronously (TextureView) or queues the copy
     *  ahead of the next frame (SurfaceView), so the old view is still there. */
    fun grab() {
        if (Looper.myLooper() != Looper.getMainLooper()) {
            main.postAtFrontOfQueue { grab() }
            return
        }
        val v = view?.get() ?: return
        if (!v.isAttachedToWindow || v.width <= 0 || v.height <= 0) return
        val scale = minOf(1f, MAX_WIDTH.toFloat() / v.width)
        val w = (v.width * scale).toInt().coerceAtLeast(1)
        val h = (v.height * scale).toInt().coerceAtLeast(1)
        val at = IntArray(2).also { v.getLocationInWindow(it) }
        val t0 = SystemClock.elapsedRealtime()
        when (v) {
            is TextureView -> {
                if (!v.isAvailable) return
                val bmp = runCatching { v.getBitmap(w, h) }.getOrNull() ?: return
                publish(bmp, t0, at, v, "texture")
            }
            is SurfaceView -> {
                if (!v.holder.surface.isValid) return
                val bmp = runCatching {
                    Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                }.getOrNull() ?: return
                runCatching {
                    PixelCopy.request(v, bmp, { result ->
                        if (result == PixelCopy.SUCCESS) publish(bmp, t0, at, v, "surface")
                        else Log.i(TAG, "FRAME surface copy failed ($result) - nothing kept")
                    }, main)
                }
            }
        }
    }

    fun clear(only: Kept? = null) {
        if (only == null || kept.value === only) kept.value = null
    }

    private fun publish(bmp: Bitmap, t0: Long, at: IntArray, v: View, from: String) {
        if (looksBlank(bmp)) {
            Log.i(TAG, "FRAME $from picture is black - nothing kept")
            return
        }
        kept.value = Kept(
            image = bmp.asImageBitmap(),
            takenAt = t0,
            left = at[0], top = at[1], width = v.width, height = v.height,
        )
        Log.i(
            TAG,
            "FRAME kept ${bmp.width}x${bmp.height} from $from in " +
                "${SystemClock.elapsedRealtime() - t0}ms",
        )
    }

    private fun looksBlank(b: Bitmap): Boolean {
        var brightest = 0
        for (i in 1..7) for (j in 1..7) {
            val p = b.getPixel(b.width * i / 8, b.height * j / 8)
            val luma = (299 * ((p shr 16) and 0xFF) + 587 * ((p shr 8) and 0xFF) +
                114 * (p and 0xFF)) / 1000
            if (luma > brightest) brightest = luma
        }
        return brightest < BLANK_LUMA
    }
}
