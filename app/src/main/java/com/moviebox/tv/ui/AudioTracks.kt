package com.moviebox.tv.ui

import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import java.util.Locale

/**
 * The audio tracks of what's playing, in words a viewer can pick from, and
 * the language each one is in.
 *
 * Sources name languages in different ways: a language code on the track
 * ("hi", "hin"), only a name ("English" in BigBang's playlist, which has no
 * LANGUAGE attribute), or nothing at all. The audio menu used to list only
 * tracks with a code, so a stream whose tracks have names only showed no
 * menu, and a one-track dub (The Truman Show in Hindi, 2026-12-17) left the
 * viewer with no way to change the language.
 */
object AudioTracks {

    /** One audio track. [key] identifies it within the current tracks;
     *  [lang] is ISO 639-1 ("en") when it can be told, else null. */
    data class Option(
        val key: String,
        val name: String,
        val lang: String?,
        val selected: Boolean,
        internal val group: Tracks.Group,
        internal val index: Int,
    )

    /** Menu value prefixes: a track of this stream, or a search of the other
     *  sources for a language. */
    const val TRACK = "trk:"
    const val FIND = "find:"

    fun optionsOf(tracks: Tracks): List<Option> {
        val out = ArrayList<Option>()
        tracks.groups.forEachIndexed { gi, g ->
            if (g.type != C.TRACK_TYPE_AUDIO) return@forEachIndexed
            for (i in 0 until g.length) {
                if (!g.isTrackSupported(i)) continue
                val f = g.getTrackFormat(i)
                val lang = codeOf(f.language) ?: codeFromName(f.label)
                val name = f.label?.trim()?.takeIf { it.isNotEmpty() && !it.equals("und", true) }
                    ?: lang?.let(::nameOf)
                    ?: "Default"
                out += Option("$gi:$i", name, lang, g.isTrackSelected(i), g, i)
            }
        }
        // Two tracks with one name (BigBang lists "Spanish" twice): number
        // the later ones so both the TV menu and the phone can tell them apart.
        val seen = HashMap<String, Int>()
        return out.map { o ->
            val n = (seen[o.name] ?: 0) + 1
            seen[o.name] = n
            if (n == 1) o else o.copy(name = "${o.name} ($n)")
        }
    }

    /** Play [option] of this stream. An override, not a language preference:
     *  a track with a name but no language code can't be reached by one. */
    fun select(player: Player, option: Option) {
        player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
            .setOverrideForType(TrackSelectionOverride(option.group.mediaTrackGroup, option.index))
            .build()
    }

    /** Languages to look for on the other sources, as (menu label, value):
     *  English when this stream has none, and the title's own language
     *  ([original]) when that is another one and this stream lacks it. Only
     *  once the tracks are known, and not when what plays is already one of
     *  those. */
    fun searches(options: List<Option>, original: String?): List<Pair<String, String>> {
        if (options.isEmpty()) return emptyList()
        val playing = options.firstOrNull { it.selected }?.lang
        val wanted = listOfNotNull("en", original?.takeIf { it != "en" })
        if (playing != null && playing in wanted) return emptyList()
        return wanted.filter { w -> options.none { it.lang == w } }
            .map { "Find ${nameOf(it)} on another source" to "$FIND$it" }
    }

    /** ISO 639-1 for a code as the player reports it ("hin", "en-US",
     *  "eng"); null for "und" or anything unrecognised. */
    fun codeOf(code: String?): String? {
        val c = code?.trim()?.lowercase()?.substringBefore('-')?.substringBefore('_')
            ?.takeIf { it.length in 2..3 && it != "und" && it != "mul" && it != "zxx" }
            ?: return null
        if (c.length == 2) return c.takeIf { it in TWO_LETTER }
        return THREE_TO_TWO[c]
    }

    /** "English" -> "en", "European Spanish" -> "es", "Original" -> null. */
    fun codeFromName(label: String?): String? {
        val words = label.orEmpty().lowercase()
            .split(' ', '(', ')', '[', ']', '-', '·', ',', '/', '|')
            .map { it.trim() }.filter { it.length >= 3 }
        return words.firstNotNullOfOrNull { NAME_TO_CODE[it] }
    }

    /** "hi" -> "Hindi". */
    fun nameOf(code: String): String =
        Locale(code).getDisplayLanguage(Locale.ENGLISH).takeIf { it.isNotBlank() && it != code }
            ?: code.uppercase()

    private val TWO_LETTER: Set<String> = Locale.getISOLanguages().toSet()

    private val THREE_TO_TWO: Map<String, String> = buildMap {
        for (two in Locale.getISOLanguages()) {
            runCatching { Locale(two).isO3Language }.getOrNull()
                ?.takeIf { it.isNotBlank() }?.let { put(it, two) }
        }
        // Bibliographic forms some files use.
        putAll(
            mapOf(
                "ger" to "de", "fre" to "fr", "chi" to "zh", "dut" to "nl", "cze" to "cs",
                "gre" to "el", "per" to "fa", "rum" to "ro", "slo" to "sk", "wel" to "cy",
                "alb" to "sq", "arm" to "hy", "baq" to "eu", "bur" to "my", "geo" to "ka",
                "ice" to "is", "mac" to "mk", "mao" to "mi", "may" to "ms", "tib" to "bo",
            ),
        )
    }

    private val NAME_TO_CODE: Map<String, String> = buildMap {
        for (two in Locale.getISOLanguages()) {
            val n = Locale(two).getDisplayLanguage(Locale.ENGLISH).lowercase()
            if (n.isNotBlank() && n != two) putIfAbsent(n, two)
        }
        putAll(
            mapOf(
                "castilian" to "es", "latino" to "es", "mandarin" to "zh",
                "cantonese" to "zh", "farsi" to "fa", "brazilian" to "pt", "flemish" to "nl",
            ),
        )
    }
}
