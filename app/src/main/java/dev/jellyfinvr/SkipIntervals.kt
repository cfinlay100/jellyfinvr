package dev.jellyfinvr

import android.content.Context

/** The ten-second style skips on the transport, chosen separately for back and forward. */
internal object SkipIntervals {
    val CHOICES = intArrayOf(5, 10, 15, 30, 60)
    const val DEFAULT = 10

    /** The next choice after [seconds], wrapping round; an unknown value starts over. */
    fun next(seconds: Int): Int = CHOICES.firstOrNull { it > seconds } ?: CHOICES.first()

    fun valid(seconds: Int): Int = if (seconds in CHOICES) seconds else DEFAULT
}

/** Remembers both skip intervals across titles and sessions. */
internal class SkipStore(context: Context) {
    private val prefs = context.getSharedPreferences("playback", Context.MODE_PRIVATE)

    var back: Int
        get() = SkipIntervals.valid(prefs.getInt(BACK, SkipIntervals.DEFAULT))
        set(value) = prefs.edit().putInt(BACK, SkipIntervals.valid(value)).apply()

    var forward: Int
        get() = SkipIntervals.valid(prefs.getInt(FORWARD, SkipIntervals.DEFAULT))
        set(value) = prefs.edit().putInt(FORWARD, SkipIntervals.valid(value)).apply()

    private companion object {
        const val BACK = "skipBack"
        const val FORWARD = "skipForward"
    }
}
