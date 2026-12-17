package dev.jellyfinvr

import java.util.Locale

enum class TrackKind { AUDIO, SUBTITLE }

/**
 * One audio or subtitle track as an engine reports it. [id] is opaque and only meaningful to
 * the engine that published it; the other fields are display metadata from the container.
 */
data class MediaTrack(
    val kind: TrackKind,
    val id: String,
    val language: String? = null,
    val title: String? = null,
    /** A MIME type (Media3) or an FFmpeg codec name (mpv). */
    val codec: String? = null,
    val channels: Int? = null,
    val isDefault: Boolean = false,
    val isForced: Boolean = false,
    val hearingImpaired: Boolean = false,
    val external: Boolean = false,
    val supported: Boolean = true,
    val selected: Boolean = false,
)

data class TrackList(
    val audio: List<MediaTrack> = emptyList(),
    val subtitles: List<MediaTrack> = emptyList(),
) {
    fun of(kind: TrackKind) = if (kind == TrackKind.AUDIO) audio else subtitles
}

/** What the viewer chose for one kind; a null [track] means subtitles off. */
data class TrackPick(val track: MediaTrack?)

/** Pure decisions behind the track chooser, kept separate so they can be unit tested. */
internal object TrackUi {
    const val DELAY_STEP_MS = 100L
    const val DELAY_JUMP_MS = 500L
    const val MAX_DELAY_MS = 60_000L
    private const val MAX_TITLE = 40

    /** Shifted by [deltaMs], or back to zero for a delta of 0; limited to ±[MAX_DELAY_MS]. */
    fun stepDelay(currentMs: Long, deltaMs: Long): Long =
        if (deltaMs == 0L) 0L else (currentMs + deltaMs).coerceIn(-MAX_DELAY_MS, MAX_DELAY_MS)

    /** "0.0 s", "+0.3 s", "−1.5 s" (a typographic minus, matching the seek buttons). */
    fun delayLabel(delayMs: Long): String {
        val text = String.format(Locale.ROOT, "%.1f s", kotlin.math.abs(delayMs) / 1000.0)
        return when {
            delayMs > 0 -> "+$text"
            delayMs < 0 -> "−$text"
            else -> text
        }
    }

    /** English name for a BCP 47 or ISO 639-1/2 code; null when the track doesn't say. */
    fun languageName(code: String?): String? {
        val tag = languageTag(code) ?: return null
        val locale = Locale.forLanguageTag(tag)
        val name = locale.getDisplayName(Locale.ENGLISH)
        return name.takeIf { it.isNotBlank() && !it.equals(tag, ignoreCase = true) }
            ?: code?.trim()?.uppercase(Locale.ROOT)
    }

    /** The base language as a 2-letter code where one exists, so "eng", "en" and "en-US" match. */
    fun languageKey(code: String?): String? = languageTag(code)?.substringBefore('-')

    private fun languageTag(code: String?): String? {
        val raw = code?.trim()?.replace('_', '-')?.takeIf { it.isNotEmpty() } ?: return null
        val parts = raw.split('-')
        val base = parts[0].lowercase(Locale.ROOT)
        if (base in UNKNOWN_LANGUAGES || !base.all { it in 'a'..'z' }) return null
        val short = if (base.length == 3) ISO3_TO_ISO1[BIBLIOGRAPHIC[base] ?: base] ?: base else base
        return (listOf(short) + parts.drop(1)).joinToString("-")
    }

    fun codecName(codec: String?): String? {
        val original = codec?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val raw = original.lowercase(Locale.ROOT)
        CODECS[raw]?.let { return it }
        if (raw.startsWith("pcm") || raw == "audio/raw") return "PCM"
        if ('/' !in raw) return if (raw.length <= 5) raw.uppercase(Locale.ROOT) else original.take(16)
        val bare = raw.substringAfter('/').removePrefix("x-").removePrefix("vnd.")
        return if (bare.length <= 5) bare.uppercase(Locale.ROOT) else bare.take(16)
    }

    fun channelsName(channels: Int?): String? = when (channels) {
        null -> null
        in Int.MIN_VALUE..0 -> null
        1 -> "Mono"
        2 -> "Stereo"
        3 -> "2.1"
        6 -> "5.1"
        7 -> "6.1"
        8 -> "7.1"
        else -> "$channels ch"
    }

    /**
     * A container title fit to show: one line, bounded, and never anything that looks like a
     * URL or credential (titles are untrusted file metadata).
     */
    fun cleanTitle(title: String?): String? {
        val text = title?.replace(Regex("\\s+"), " ")?.filterNot { it.isISOControl() }?.trim()
            ?.takeIf { it.isNotEmpty() } ?: return null
        if ("://" in text || SECRET.containsMatchIn(text)) return null
        return if (text.length > MAX_TITLE) text.take(MAX_TITLE - 1).trimEnd() + "…" else text
    }

    /** First line of a chooser row: the language, else the title, else the track's position. */
    fun primaryLabel(track: MediaTrack, position: Int): String =
        languageName(track.language) ?: cleanTitle(track.title) ?: "Track $position"

    /** Second line: title (when the language led), codec, channels and flags. */
    fun detailLabel(track: MediaTrack): String {
        val language = languageName(track.language)
        val title = cleanTitle(track.title)?.takeIf { language != null && !it.equals(language, ignoreCase = true) }
        return listOfNotNull(
            title,
            codecName(track.codec),
            if (track.kind == TrackKind.AUDIO) channelsName(track.channels) else null,
            "Default".takeIf { track.isDefault },
            "Forced".takeIf { track.isForced },
            "SDH".takeIf { track.hearingImpaired },
            "External".takeIf { track.external },
            "Can't play".takeIf { !track.supported },
        ).joinToString(" · ")
    }

    /** A short name for the selected track, for status lines. */
    fun currentLabel(tracks: List<MediaTrack>, kind: TrackKind): String {
        val index = tracks.indexOfFirst { it.selected }
        return if (index < 0) (if (kind == TrackKind.AUDIO) "none" else "off")
            else primaryLabel(tracks[index], index + 1)
    }

    /**
     * The track among [candidates] that best matches an earlier choice, possibly from the other
     * engine (whose ids differ). Language must agree when both sides have one.
     */
    fun match(wanted: MediaTrack, candidates: List<MediaTrack>): MediaTrack? {
        val language = languageKey(wanted.language)
        val title = cleanTitle(wanted.title)?.lowercase(Locale.ROOT)
        val codec = codecName(wanted.codec)
        return candidates.filter { it.supported && it.kind == wanted.kind }
            .mapNotNull { candidate ->
                val sameLanguage = languageKey(candidate.language) == language
                val sameTitle = title != null && cleanTitle(candidate.title)?.lowercase(Locale.ROOT) == title
                if (!sameLanguage && !(language == null && sameTitle)) return@mapNotNull null
                var score = 0
                if (sameTitle) score += 8
                if (codec != null && codecName(candidate.codec) == codec) score += 4
                if (wanted.channels != null && candidate.channels == wanted.channels) score += 2
                if (candidate.isForced == wanted.isForced) score += 2
                if (candidate.hearingImpaired == wanted.hearingImpaired) score += 1
                if (candidate.id == wanted.id) score += 1
                candidate to score
            }
            .maxByOrNull { it.second }?.first
    }

    /**
     * Selections to send a newly loaded source so the viewer's earlier choices survive a
     * restart (another engine, a new surface, a replay). Nothing for choices it can't honour.
     */
    fun restore(audio: TrackPick?, subtitles: TrackPick?, tracks: TrackList): List<Pair<TrackKind, String?>> {
        val actions = mutableListOf<Pair<TrackKind, String?>>()
        audio?.track?.let { wanted ->
            match(wanted, tracks.audio)?.takeIf { !it.selected }?.let { actions += TrackKind.AUDIO to it.id }
        }
        when {
            subtitles == null -> Unit
            subtitles.track == null ->
                if (tracks.subtitles.any { it.selected }) actions += TrackKind.SUBTITLE to null
            else -> match(subtitles.track, tracks.subtitles)?.takeIf { !it.selected }
                ?.let { actions += TrackKind.SUBTITLE to it.id }
        }
        return actions
    }

    /** [tracks] as they will be once [id] of [kind] is selected (null: subtitles off). */
    fun withSelection(tracks: TrackList, kind: TrackKind, id: String?): TrackList {
        val updated = tracks.of(kind).map { it.copy(selected = it.id == id) }
        return if (kind == TrackKind.AUDIO) tracks.copy(audio = updated) else tracks.copy(subtitles = updated)
    }

    private val SECRET = Regex("(?i)(api[_-]?key|access[_-]?token|token|password|secret)\\s*[=:]")
    private val UNKNOWN_LANGUAGES = setOf("und", "zxx", "mis", "qaa", "xx")

    /** ISO 639-2/B codes that differ from the 639-2/T codes Java knows. */
    private val BIBLIOGRAPHIC = mapOf(
        "alb" to "sqi", "arm" to "hye", "baq" to "eus", "bur" to "mya", "chi" to "zho",
        "cze" to "ces", "dut" to "nld", "fre" to "fra", "geo" to "kat", "ger" to "deu",
        "gre" to "ell", "ice" to "isl", "mac" to "mkd", "mao" to "mri", "may" to "msa",
        "per" to "fas", "rum" to "ron", "slo" to "slk", "tib" to "bod", "wel" to "cym",
    )

    private val ISO3_TO_ISO1: Map<String, String> by lazy {
        Locale.getISOLanguages().mapNotNull { code ->
            runCatching { Locale(code).isO3Language }.getOrNull()?.takeIf { it.isNotEmpty() }?.let { it to code }
        }.toMap()
    }

    private val CODECS = mapOf(
        "audio/mp4a-latm" to "AAC", "aac" to "AAC",
        "audio/ac3" to "AC3", "ac3" to "AC3",
        "audio/eac3" to "E-AC3", "eac3" to "E-AC3", "audio/eac3-joc" to "E-AC3 Atmos",
        "audio/ac4" to "AC4", "ac4" to "AC4",
        "audio/vnd.dts" to "DTS", "dts" to "DTS", "dca" to "DTS",
        "audio/vnd.dts.hd" to "DTS-HD", "audio/vnd.dts.uhd;profile=p2" to "DTS:X",
        "audio/true-hd" to "TrueHD", "truehd" to "TrueHD", "mlp" to "MLP",
        "audio/flac" to "FLAC", "flac" to "FLAC",
        "audio/opus" to "Opus", "opus" to "Opus",
        "audio/vorbis" to "Vorbis", "vorbis" to "Vorbis",
        "audio/mpeg" to "MP3", "mp3" to "MP3", "audio/mpeg-l2" to "MP2", "mp2" to "MP2",
        "audio/alac" to "ALAC", "alac" to "ALAC",
        "application/x-subrip" to "SRT", "subrip" to "SRT", "srt" to "SRT",
        "text/x-ssa" to "ASS", "ass" to "ASS", "ssa" to "SSA",
        "application/pgs" to "PGS", "hdmv_pgs_subtitle" to "PGS",
        "application/vobsub" to "VobSub", "dvd_subtitle" to "VobSub",
        "application/dvbsubs" to "DVB", "dvb_subtitle" to "DVB",
        "text/vtt" to "WebVTT", "webvtt" to "WebVTT",
        "application/x-quicktime-tx3g" to "Text", "mov_text" to "Text", "text/plain" to "Text",
        "application/ttml+xml" to "TTML", "ttml" to "TTML",
        "application/cea-608" to "CEA-608", "application/x-mp4-cea-608" to "CEA-608", "eia_608" to "CEA-608",
        "application/cea-708" to "CEA-708",
    )
}
