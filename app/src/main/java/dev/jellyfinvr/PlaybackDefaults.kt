package dev.jellyfinvr

import android.content.Context
import java.util.Locale

/** Buffer limits are read when creating a player. Keep each engine's normal defaults initially. */
internal enum class BufferChoice(val label: String, val seconds: Int?) {
    DEFAULT("Default", null), SHORT("10 s", 10), MEDIUM("30 s", 30), LONG("60 s", 60);

    fun next() = entries[(ordinal + 1) % entries.size]
}

/** Store language codes only, never media-specific titles or engine track ids. */
internal class PlaybackDefaults(context: Context) {
    private val prefs = context.getSharedPreferences("playback", Context.MODE_PRIVATE)

    var alternatePlayer: Boolean
        get() = prefs.getBoolean("alternatePlayer", false)
        set(value) = prefs.edit().putBoolean("alternatePlayer", value).apply()

    var autoFallback: Boolean
        get() = prefs.getBoolean("autoFallback", true)
        set(value) = prefs.edit().putBoolean("autoFallback", value).apply()

    var buffer: BufferChoice
        get() = BufferChoice.entries.firstOrNull { it.name == prefs.getString("buffer", null) }
            ?: BufferChoice.DEFAULT
        set(value) = prefs.edit().putString("buffer", value.name).apply()

    var captions: CaptionStyle
        get() = CaptionStyle(prefs.getInt("captionSize", 100), prefs.getInt("captionLift", 0)).safe()
        set(value) {
            val safe = value.safe()
            prefs.edit().putInt("captionSize", safe.size).putInt("captionLift", safe.lift).apply()
        }

    private fun key(kind: TrackKind) = "preferred-${kind.name}"
    fun preference(kind: TrackKind) = prefs.getString(key(kind), null)

    fun remember(kind: TrackKind, value: String?) {
        require(value == null || value.matches(Regex("[a-z]{2,3}")) ||
            (kind == TrackKind.SUBTITLE && value in listOf(OFF, FORCED)))
        prefs.edit().putString(key(kind), value).apply()
    }

    fun match(kind: TrackKind, tracks: List<MediaTrack>): TrackPick? {
        val saved = preference(kind) ?: return null
        if (kind == TrackKind.SUBTITLE && saved == OFF) return TrackPick(null)
        val forced = kind == TrackKind.SUBTITLE && saved == FORCED
        val best = tracks.filter { it.kind == kind && it.supported &&
            (if (forced) it.isForced else TrackUi.languageKey(it.language) == saved) }
            .maxByOrNull { (if (!it.isForced) 4 else 0) + (if (it.isDefault) 2 else 0) + (if (it.selected) 1 else 0) }
        return when {
            best != null -> TrackPick(best)
            forced -> TrackPick(null)
            else -> null
        }
    }

    companion object {
        const val OFF = "OFF"
        const val FORCED = "FORCED"
        fun label(value: String?) = when (value) {
            OFF -> "Off"
            FORCED -> "Forced only"
            else -> TrackUi.languageName(value) ?: "Player default"
        }
    }
}

internal fun videoStats(width: Int?, height: Int?, bitrate: Double?): String {
    val size = if (width != null && width > 0 && height != null && height > 0) "${width}×$height" else "—"
    val rate = bitrate?.takeIf { it.isFinite() && it > 0 }?.let {
        String.format(Locale.ROOT, "%.2f Mbps", it / 1_000_000)
    } ?: "—"
    return "$size · video $rate"
}

internal fun streamStats(width: Int?, height: Int?, bitrate: Double?, aheadSeconds: Double?): String {
    val buffer = aheadSeconds?.takeIf { it.isFinite() && it >= 0 }?.let {
        String.format(Locale.ROOT, "%.1f s", it)
    } ?: "—"
    return "${videoStats(width, height, bitrate)} · buffered $buffer"
}

/** Relative text size in percent and extra bottom margin in percentage points. */
internal data class CaptionStyle(val size: Int = 100, val lift: Int = 0) {
    fun safe() = CaptionStyle(size.coerceIn(70, 160), lift.coerceIn(0, 30))
    val scale get() = size / 100f
}
