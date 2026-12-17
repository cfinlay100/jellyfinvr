package dev.jellyfinvr

import android.content.Context

/** How decoded PCM reaches the ears. */
enum class ListeningMode(val label: String) {
    /** Untouched: the player's own output, downmixed by Android if it has more channels than the headset. */
    ORIGINAL("Original"),
    /** Each channel rendered as a virtual speaker through a spherical-head model (time, level and shadow cues). */
    HEADPHONES("Headphones 3D"),
    /** Each channel panned between the headset's two speakers by where it sits around the head. */
    SPEAKERS("Headset speakers"),
}

/** Which part of the sound stays put on the screen when the head turns. */
enum class HeadTracking(val label: String) {
    /** The whole speaker layout stays fixed to the screen. */
    SCREEN("Whole room"),
    /** Only dialogue (the centre channel, or a stereo mix's centre) stays on the screen; the rest turns with the head. */
    DIALOGUE("Dialogue only"),
    /** Everything turns with the head, like ordinary headphones. */
    OFF("Off"),
}

/**
 * Listening options. Defaults leave Media3's audio exactly as it was before these controls
 * existed; nothing is processed until one of them is turned on. Only [Media3Engine] applies them.
 */
data class ListeningSettings(
    val mode: ListeningMode = ListeningMode.ORIGINAL,
    val tracking: HeadTracking = HeadTracking.SCREEN,
    /** Extra level for dialogue in dB, one of [BOOST_STEPS]. */
    val dialogueBoostDb: Int = 0,
    /** Night listening: quiet passages lifted, loud ones held down. */
    val night: Boolean = false,
) {
    fun safe(): ListeningSettings = copy(dialogueBoostDb = BOOST_STEPS.minBy { kotlin.math.abs(it - dialogueBoostDb) })

    /** True when the audio has to pass through the listening processor at all. */
    val processes get() = safe().let { it.mode != ListeningMode.ORIGINAL || it.dialogueBoostDb != 0 || it.night }

    /** Head yaw only moves anything in the two virtual modes, and only when tracking is on. */
    val usesHeadYaw get() = mode != ListeningMode.ORIGINAL && tracking != HeadTracking.OFF

    fun encode(): String = safe().let { listOf(VERSION, it.mode.name, it.tracking.name, it.dialogueBoostDb, it.night).joinToString("|") }

    companion object {
        private const val VERSION = "1"
        private const val PREFS = "listening"
        private const val KEY = "settings"
        val BOOST_STEPS = listOf(0, 3, 6, 9)

        /** Anything unreadable, from an older or damaged value, gives the defaults. */
        fun decode(text: String?): ListeningSettings {
            val parts = text?.split('|') ?: return ListeningSettings()
            if (parts.size != 5 || parts[0] != VERSION) return ListeningSettings()
            return runCatching {
                ListeningSettings(
                    ListeningMode.valueOf(parts[1]), HeadTracking.valueOf(parts[2]),
                    parts[3].toInt(), parts[4].toBooleanStrict(),
                ).safe()
            }.getOrDefault(ListeningSettings())
        }

        fun load(context: Context): ListeningSettings =
            decode(context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))

        fun save(context: Context, settings: ListeningSettings) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, settings.encode()).apply()
        }

        /** What the processor does with a source of [channels] PCM channels, for the panel and status line. */
        fun describe(settings: ListeningSettings, channels: Int?): String {
            val s = settings.safe()
            if (!s.processes) return "Original audio, unprocessed"
            val layout = when (channels) {
                null, 0 -> null
                1 -> "Mono"
                2 -> "Stereo"
                6 -> "5.1"
                7 -> "6.1"
                8 -> "7.1"
                else -> "${channels}ch"
            }
            if (channels == 1) return "Mono plays unprocessed"
            if (channels != null && channels > ListeningLayout.MAX_CHANNELS) return "$layout plays unprocessed"
            val render = when (s.mode) {
                ListeningMode.ORIGINAL -> "stereo downmix"
                ListeningMode.HEADPHONES -> "virtual speakers for headphones"
                ListeningMode.SPEAKERS -> "panned for headset speakers"
            }
            val tracked = if (s.usesHeadYaw) when (s.tracking) {
                HeadTracking.SCREEN -> ", fixed to the screen"
                HeadTracking.DIALOGUE -> ", dialogue on the screen"
                HeadTracking.OFF -> ""
            } else ""
            val extras = listOfNotNull(
                if (s.dialogueBoostDb != 0) "dialogue +${s.dialogueBoostDb} dB" else null,
                if (s.night) "night" else null,
            ).joinToString(" · ").let { if (it.isEmpty()) "" else " · $it" }
            return (layout?.let { "$it → " } ?: "") + render + tracked + extras
        }
    }
}
