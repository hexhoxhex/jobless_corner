package com.moviebox.tv.ui

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.exoplayer.source.TrackGroupArray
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
                val (lang, name) = describe(g.getTrackFormat(i))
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

    /** One audio format's language (ISO 639-1, or null when it can't be
     *  told) and the name the menu shows for it. */
    private fun describe(f: Format): Pair<String?, String> {
        // "English DD 5.1 ~ 4kHdHub.com": the site's signature off.
        val label = f.label?.substringBefore(" ~ ")?.trim()
            ?.takeIf { it.isNotEmpty() && !it.equals("und", true) }
        // A label that is itself a code: Kung Fu Hustle's Cantonese track is
        // labelled just "yue" (2026-12-17), which read as no language at all,
        // so the check never looked for English.
        val labelCode = label?.takeIf { codeFromName(it) == null }?.let(::codeOf)
        val lang = codeOf(f.language) ?: codeFromName(label) ?: labelCode
        val name = (if (labelCode != null) displayName(label!!) else label)
            ?: lang?.let(::nameOf)
            ?: "Default"
        return lang to name
    }

    /** An audio track as the language check sees it. */
    data class Heard(val lang: String?, val name: String, val selected: Boolean)

    /**
     * The audio tracks of a stream nobody is playing (read by
     * MetadataRetriever, for the source check), with the one the player would
     * start on marked as selected: English by its code, as the player
     * prefers it, else the track flagged default, else the first.
     */
    fun heardOf(groups: TrackGroupArray): List<Heard> {
        val all = ArrayList<Pair<Format, Pair<String?, String>>>()
        for (g in 0 until groups.length) {
            val tg = groups[g]
            if (tg.type != C.TRACK_TYPE_AUDIO) continue
            for (i in 0 until tg.length) tg.getFormat(i).let { all += it to describe(it) }
        }
        val start = all.indexOfFirst { codeOf(it.first.language) == "en" }.takeIf { it >= 0 }
            ?: all.indexOfFirst { it.first.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0 }
                .takeIf { it >= 0 }
            ?: 0
        return all.mapIndexed { i, (_, d) -> Heard(d.first, d.second, i == start) }
    }

    /** What the language check does about a stream. */
    sealed interface Decision {
        /** Leave it: it plays a wanted language ([heard]). */
        data class Fine(val heard: String) : Decision
        /** Leave it: there is no telling ([why]). */
        data class Unsure(val why: String) : Decision
        /** Play track [index] of this stream instead, which is in [lang]. */
        data class PickTrack(val index: Int, val lang: String) : Decision
        /** Ask the same source for its [name] dub. */
        data class PickDub(val name: String) : Decision
        /** No wanted language here: ask the other sources for [want]. */
        data class LookElsewhere(val want: String, val heard: String) : Decision
        /** [heard] will do (the title's own language), but [want] is
         *  preferred: look for it elsewhere without leaving this stream,
         *  and move only to a copy that has it. */
        data class TryForBetter(val want: String, val heard: String) : Decision
    }

    /**
     * The language check, in one place for the player and the source check.
     *
     * [tracks] are the stream's audio tracks, one marked as playing; [dubs]
     * the source's own language copies (MovieBox lists them); [original] the
     * language the title was made in (TMDB's code); [tagged] the language
     * its name asks for ([taggedLanguage]). Wanted: [tagged] alone if set,
     * else English, then the original. Never over a dub the viewer picked,
     * and only when the language playing is known.
     *
     * English first, the original only when no copy has English (the
     * user's choice, 2026-12-17: an English dub over Korean or Japanese
     * with subtitles). So: the preferred language from this stream's tracks,
     * then from the source's own dubs; if what plays is the original, keep
     * it and look for English elsewhere ([Decision.TryForBetter]); if it is
     * neither, the original from this stream, then the other sources.
     */
    fun decide(
        tracks: List<Heard>, dubs: List<String>, selectedDub: String,
        original: String?, tagged: String?,
    ): Decision {
        if (original == null && tagged == null) return Decision.Unsure("title's language unknown")
        if (tracks.isEmpty()) return Decision.Unsure("no audio tracks")
        if (dubs.size > 1 && !com.moviebox.tv.data.Repository.isOriginalLanguage(selectedDub)) {
            return Decision.Unsure("the '$selectedDub' copy was asked for")
        }
        val wanted = wantedLanguages(original, tagged)
        val playing = tracks.firstOrNull { it.selected } ?: return Decision.Unsure("no track playing")
        val heard = playing.lang ?: return Decision.Unsure("'${playing.name}' is in no known language")
        val preferred = wanted.first()
        if (heard == preferred) return Decision.Fine(heard)
        fun track(w: String) = tracks.indexOfFirst { it.lang == w }.takeIf { it >= 0 }
        // Not "<language> sub" entries: subtitled copies, the audio stays.
        fun dub(w: String) = dubs.firstOrNull { d ->
            !d.equals(selectedDub, true) && !d.contains(" sub", true) && codeFromName(d) == w
        }
        track(preferred)?.let { return Decision.PickTrack(it, preferred) }
        dub(preferred)?.let { return Decision.PickDub(it) }
        if (heard in wanted) return Decision.TryForBetter(preferred, heard)
        for (w in wanted.drop(1)) {
            track(w)?.let { return Decision.PickTrack(it, w) }
            dub(w)?.let { return Decision.PickDub(it) }
        }
        return Decision.LookElsewhere(preferred, heard)
    }

    /**
     * Whether [info]'s source really has [want] to hear: in its stream's
     * tracks, or as one of its own dubs, opened and checked (MovieBox lists
     * an "English" Kung Fu Hustle with no file behind it). Null when it
     * doesn't; else the dub to ask for, "" when the stream itself has it.
     */
    suspend fun findIn(
        ctx: android.content.Context,
        info: com.moviebox.tv.data.PlayInfo, want: String,
        resolveDub: suspend (String) -> com.moviebox.tv.data.PlayInfo?,
    ): String? {
        val tracks = runCatching { tracksOf(ctx, info) }.getOrDefault(emptyList())
        if (tracks.any { it.lang == want }) return ""
        val dub = info.dubs.firstOrNull {
            !it.name.contains(" sub", true) && !it.name.equals(info.selectedDub, true) &&
                codeFromName(it.name) == want
        } ?: return null
        val copy = runCatching { resolveDub(dub.name) }.getOrNull() ?: return null
        if (!copy.selectedDub.contains(dub.name, true)) return null
        val dubTracks = runCatching { tracksOf(ctx, copy) }.getOrDefault(emptyList())
        // A dub's track often names no language: the dub's name says it.
        return dub.name.takeIf { dubTracks.isNotEmpty() && dubTracks.none { it.lang != null && it.lang != want } }
    }

    /** The audio tracks of [info]'s stream as the player would see them,
     *  without playing it (MetadataRetriever over the player's headers). */
    suspend fun tracksOf(
        ctx: android.content.Context, info: com.moviebox.tv.data.PlayInfo,
    ): List<Heard> = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val client = okhttp3.OkHttpClient.Builder()
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
        val http = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(client)
            .setDefaultRequestProperties(com.moviebox.tv.net.Constants.mediaHeadersFor(info.headers))
        val factory = androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
            androidx.media3.datasource.DefaultDataSource.Factory(ctx, http),
        )
        val url = info.mediaUrl
        val path = url.substringBefore('?').lowercase()
        val item = androidx.media3.common.MediaItem.Builder().setUri(url).apply {
            when {
                info.hls || path.endsWith(".m3u8") ->
                    setMimeType(androidx.media3.common.MimeTypes.APPLICATION_M3U8)
                path.endsWith(".mpd") || "playstream.mpd" in path ->
                    setMimeType(androidx.media3.common.MimeTypes.APPLICATION_MPD)
            }
        }.build()
        heardOf(
            androidx.media3.exoplayer.MetadataRetriever.retrieveMetadata(factory, item)
                .get(45, java.util.concurrent.TimeUnit.SECONDS),
        )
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
    fun searches(
        options: List<Option>, original: String?, tagged: String? = null,
    ): List<Pair<String, String>> {
        if (options.isEmpty()) return emptyList()
        val playing = options.firstOrNull { it.selected }?.lang
        val wanted = wantedLanguages(original, tagged)
        if (playing != null && playing in wanted) return emptyList()
        return wanted.filter { w -> options.none { it.lang == w } }
            .map { "Find ${nameOf(it)} on another source" to "$FIND$it" }
    }

    /**
     * The languages a viewer of this title wants to hear, best first: the
     * one its name asks for ("Kung Fu Hustle [English]" is MovieBox's
     * English version, picked as such), else English, then the language it
     * was made in.
     */
    fun wantedLanguages(original: String?, tagged: String?): List<String> =
        if (tagged != null) listOf(tagged)
        else listOfNotNull("en", normalize(original)?.takeIf { it != "en" })

    /** The language a title's name asks for: "Kung Fu Hustle [English]" ->
     *  "en", "Hulk [Hindi Dubbed]" -> "hi". Only a tag that is nothing but
     *  a language: a file name's "[Hindi DDP 5.1 + English DD 5.1]" lists
     *  what's in the file, it asks for nothing. Null for "[CAM]", "[4K]". */
    fun taggedLanguage(title: String?): String? =
        Regex("\\[([^\\]]+)\\]").findAll(title.orEmpty()).firstNotNullOfOrNull { m ->
            val words = m.groupValues[1].lowercase().split(' ')
                .map { it.trim() }.filter { it.isNotEmpty() && it !in TAG_FILLER }
            words.singleOrNull()?.let { NAME_TO_CODE[it] }
        }

    private val TAG_FILLER = setOf("dub", "dubbed", "version", "audio")

    /** A title's language as TMDB gives it, in the codes tracks use. TMDB
     *  says "cn" for Cantonese, which is no ISO code; tracks say "yue" or
     *  "zh", both of which read as "zh" here. */
    fun normalize(code: String?): String? = when (val c = code?.trim()?.lowercase()) {
        null, "" -> null
        "cn" -> "zh"
        else -> codeOf(c) ?: c
    }

    /** "yue" -> "Cantonese": a code shown as the language's name. */
    private fun displayName(code: String): String =
        Locale(code.lowercase()).getDisplayLanguage(Locale.ENGLISH)
            .takeIf { it.isNotBlank() && !it.equals(code, true) }
            ?: codeOf(code)?.let(::nameOf) ?: code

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
                // Chinese by its spoken forms: Cantonese, Mandarin.
                "yue" to "zh", "cmn" to "zh",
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
