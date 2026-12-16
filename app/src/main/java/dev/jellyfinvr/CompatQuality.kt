package dev.jellyfinvr

import android.content.Context

/**
 * The ceiling for server-converted (Compatibility) playback. Every choice stays H.264 SDR so the
 * profile only promises what the headset is known to decode; lower choices help slow networks
 * or a busy server.
 */
enum class CompatQuality(val label: String, val width: Int, val height: Int, val bitrate: Int) {
    HIGH("1080p · 20 Mbps", 1920, 1080, 20_000_000),
    STANDARD("1080p · 10 Mbps", 1920, 1080, 10_000_000),
    MEDIUM("720p · 4 Mbps", 1280, 720, 4_000_000),
    LOW("480p · 1.5 Mbps", 854, 480, 1_500_000);

    /** The next choice down, wrapping from the lowest back to the highest. */
    fun next(): CompatQuality = entries[(ordinal + 1) % entries.size]

    companion object {
        val DEFAULT = STANDARD

        fun restore(name: String?): CompatQuality = entries.firstOrNull { it.name == name } ?: DEFAULT
    }
}

/** Remembers the Compatibility ceiling across titles and sessions. */
internal class CompatQualityStore(context: Context) {
    private val prefs = context.getSharedPreferences("playback", Context.MODE_PRIVATE)

    var quality: CompatQuality
        get() = CompatQuality.restore(prefs.getString(KEY, null))
        set(value) = prefs.edit().putString(KEY, value.name).apply()

    private companion object {
        const val KEY = "compatQuality"
    }
}
