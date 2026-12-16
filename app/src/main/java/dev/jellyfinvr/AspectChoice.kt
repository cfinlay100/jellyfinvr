package dev.jellyfinvr

import kotlin.math.min

/** Original fits the whole source. Fill crops centrally, while fixed ratios correct squeezed files. */
internal enum class AspectChoice(val key: String, val label: String, private val ratio: Float?) {
    ORIGINAL("original", "Original", null),
    FILL("fill", "Fill", ScreenLayout.BASE_ASPECT),
    WIDE("16:9", "16:9", 16f / 9f),
    CLASSIC("4:3", "4:3", 4f / 3f),
    FLAT("1.85", "1.85:1", 1.85f),
    SCOPE("2.39", "2.39:1", 2.39f),
    CUSTOM("custom", "Custom", null);

    fun applied(source: Float, custom: Float = ScreenLayout.BASE_ASPECT): Float = when (this) {
        CUSTOM -> custom.takeIf { it.isFinite() }?.coerceIn(1f, 3f) ?: ScreenLayout.BASE_ASPECT
        else -> ratio ?: source
    }

    /** Fraction removed from EACH side of the compositor's source texture. */
    fun crop(source: Float, zoomPercent: Int): Crop {
        val zoom = zoomPercent.coerceIn(100, 150) / 100f
        val relative = if (this == FILL && source.isFinite() && source > .1f)
            source / ScreenLayout.BASE_ASPECT else 1f
        return Crop((1f - min(1f, 1f / relative) / zoom) / 2f, (1f - min(1f, relative) / zoom) / 2f)
    }

    companion object {
        const val PREF = "aspect"
        const val CUSTOM_PREF = "customAspect"
        const val CROP_PREF = "cropZoom"
        fun restore(key: String?): AspectChoice = entries.firstOrNull { it.key == key } ?: ORIGINAL
    }
}

internal data class Crop(val horizontal: Float, val vertical: Float)
