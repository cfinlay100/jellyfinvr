package dev.jellyfinvr

import android.content.Context
import java.util.Locale
import kotlin.math.roundToInt

/**
 * HDR tone mapping curves that libmpv's `vo=gpu` renderer implements itself. It quietly falls
 * back to another curve for spline, bt.2446a and st2094-*, so those are not offered.
 */
enum class ToneCurve(val mpv: String, val label: String) {
    BT2390("bt.2390", "BT.2390"),
    HABLE("hable", "Hable"),
    MOBIUS("mobius", "Mobius"),
    REINHARD("reinhard", "Reinhard"),
    CLIP("clip", "Clip"),
}

/**
 * Picture adjustments for one title. Every field is in display terms: exposure in stops, peak
 * in nits, the rest from −100 to +100 with 0 meaning unchanged. Defaults leave mpv's picture
 * exactly as it was before these controls existed.
 */
data class PictureSettings(
    val curve: ToneCurve = ToneCurve.BT2390,
    val exposure: Float = 0f,
    val peakNits: Int = DEFAULT_PEAK,
    val highlights: Int = 0,
    val shadows: Int = 0,
    val contrast: Int = 0,
    val gamma: Int = 0,
    val saturation: Int = 0,
) {
    /** Forced onto the control steps and into range, so stored or typed values can't misbehave. */
    fun safe(): PictureSettings = copy(
        exposure = ((if (exposure.isFinite()) exposure else 0f).coerceIn(-MAX_EXPOSURE, MAX_EXPOSURE) / EXPOSURE_STEP)
            .roundToInt() * EXPOSURE_STEP,
        peakNits = snap(peakNits, MIN_PEAK, MAX_PEAK, PEAK_STEP),
        highlights = snap(highlights, -100, 100, TONE_STEP),
        shadows = snap(shadows, -100, 100, TONE_STEP),
        contrast = snap(contrast, -100, 100, COLOUR_STEP),
        gamma = snap(gamma, -100, 100, COLOUR_STEP),
        saturation = snap(saturation, -100, 100, COLOUR_STEP),
    )

    val isDefault get() = safe() == PictureSettings()

    /** True when any adjustment needs the picture shader; the curve and peak are mpv options. */
    val needsShader get() = safe().let { it.exposure != 0f || it.highlights != 0 || it.shadows != 0 ||
        it.contrast != 0 || it.gamma != 0 || it.saturation != 0 }

    fun encode(): String = safe().let {
        listOf(VERSION, it.curve.name, it.exposure, it.peakNits, it.highlights, it.shadows, it.contrast, it.gamma, it.saturation)
            .joinToString("|")
    }

    companion object {
        private const val VERSION = "1"
        const val DEFAULT_PEAK = 100
        const val MIN_PEAK = 50
        const val MAX_PEAK = 400
        const val PEAK_STEP = 25
        const val MAX_EXPOSURE = 2f
        const val EXPOSURE_STEP = 0.25f
        const val TONE_STEP = 10
        const val COLOUR_STEP = 5

        private fun snap(value: Int, min: Int, max: Int, step: Int) =
            (value.coerceIn(min, max).toFloat() / step).roundToInt() * step

        /** Null for anything that is not a well-formed record; out-of-range numbers are clamped. */
        fun decode(text: String?): PictureSettings? {
            val parts = text?.split('|') ?: return null
            if (parts.size != 9 || parts[0] != VERSION) return null
            val curve = ToneCurve.values().firstOrNull { it.name == parts[1] } ?: return null
            val exposure = parts[2].toFloatOrNull()?.takeIf { it.isFinite() } ?: return null
            val numbers = parts.drop(3).map { it.toIntOrNull() ?: return null }
            return PictureSettings(curve, exposure, numbers[0], numbers[1], numbers[2], numbers[3], numbers[4], numbers[5]).safe()
        }
    }
}

/** Per-title picture settings, keyed by an opaque title identifier. Defaults are never stored. */
internal class PictureStore(private val storage: PresetStorage) {
    constructor(context: Context) : this(context.getSharedPreferences("picture", Context.MODE_PRIVATE).let { prefs ->
        object : PresetStorage {
            override fun get(key: String) = prefs.getString(key, null)
            override fun put(key: String, value: String) = prefs.edit().putString(key, value).apply()
            override fun remove(key: String) = prefs.edit().remove(key).apply()
        }
    })

    fun load(title: String): PictureSettings = PictureSettings.decode(storage.get(key(title))) ?: PictureSettings()

    fun save(title: String, settings: PictureSettings) {
        if (settings.isDefault) storage.remove(key(title)) else storage.put(key(title), settings.encode())
    }

    private fun key(title: String) = "title.$title"
}

/**
 * How [PictureSettings] reach libmpv. The curve and peak are mpv's own tone mapping options.
 * The rest are one generated GLSL shader on mpv's OUTPUT hook, after tone mapping, so they work
 * the same for SDR and HDR and whether MediaCodec hands mpv YUV or already-converted RGB
 * (mpv's own contrast and saturation equalizer only acts on a YUV matrix).
 */
internal object PictureShader {
    /** mpv caches shaders by path, so each distinct adjustment gets its own file name. */
    fun fileName(settings: PictureSettings): String = settings.safe().let {
        "picture_e${(it.exposure / PictureSettings.EXPOSURE_STEP).roundToInt()}_h${it.highlights}_s${it.shadows}" +
            "_c${it.contrast}_g${it.gamma}_v${it.saturation}.glsl"
    }

    /** Option values for [settings]; [shaderPath] is the written shader, or null when none is needed. */
    fun properties(settings: PictureSettings, shaderPath: String?): List<Pair<String, String>> {
        val safe = settings.safe()
        return listOf(
            "tone-mapping" to safe.curve.mpv,
            "target-peak" to safe.peakNits.toString(),
            "glsl-shaders" to (shaderPath?.takeIf { safe.needsShader } ?: ""),
        )
    }

    fun source(settings: PictureSettings): String {
        val s = settings.safe()
        fun f(value: Float) = String.format(Locale.US, "%.4f", value)
        // Shadows and highlights are cubic bumps that are zero at black and white, so neither end
        // moves; 0.9 keeps the curve rising at ±100. Gamma bends the midtones, ±1 stop at ±100.
        return """
            //!HOOK OUTPUT
            //!BIND HOOKED
            //!DESC JellyfinVR picture
            vec4 hook() {
                vec4 color = HOOKED_texOff(0);
                vec3 x = clamp(color.rgb, 0.0, 1.0);
                x = pow(clamp(pow(x, vec3(2.4)) * ${f(Math.pow(2.0, s.exposure.toDouble()).toFloat())}, 0.0, 1.0), vec3(1.0 / 2.4));
                vec3 inv = 1.0 - x;
                x += ${f(0.9f * s.shadows / 100f)} * x * inv * inv + ${f(0.9f * s.highlights / 100f)} * x * x * inv;
                x = clamp(0.5 + (x - 0.5) * ${f(1f + s.contrast / 100f)}, 0.0, 1.0);
                x = pow(x, vec3(${f(Math.pow(2.0, -s.gamma / 100.0).toFloat())}));
                float luma = dot(x, vec3(0.2126, 0.7152, 0.0722));
                color.rgb = clamp(mix(vec3(luma), x, ${f(1f + s.saturation / 100f)}), 0.0, 1.0);
                return color;
            }
        """.trimIndent() + "\n"
    }
}
