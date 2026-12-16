package dev.jellyfinvr

/**
 * The picture's shape. Original follows the source; the others force a ratio for sources whose
 * shape is flagged wrongly, such as anamorphic files shown squeezed. The whole frame is always
 * shown, so a forced ratio stretches rather than crops.
 */
internal enum class AspectChoice(val key: String, val label: String, private val ratio: Float?) {
    ORIGINAL("original", "Original", null),
    WIDE("16:9", "16:9", 16f / 9f),
    CLASSIC("4:3", "4:3", 4f / 3f),
    FLAT("1.85", "1.85:1", 1.85f),
    SCOPE("2.39", "2.39:1", 2.39f);

    /** The ratio to show for a source of [source] width over height. */
    fun applied(source: Float): Float = ratio ?: source

    companion object {
        const val PREF = "aspect"

        fun restore(key: String?): AspectChoice = values().firstOrNull { it.key == key } ?: ORIGINAL
    }
}
