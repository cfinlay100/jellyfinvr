package dev.jellyfinvr

/** Where a viewing preset is persisted; backed by SharedPreferences on the headset. */
internal interface PresetStorage {
    fun get(key: String): String?
    fun put(key: String, value: String)
    fun remove(key: String)
}

/** The parts of a [ScreenLayout] a seat or posture defines. Aspect is per-title and never saved. */
internal data class ViewingPreset(
    val size: Float,
    val distance: Float,
    val elevation: Float,
    val subtitleOffset: Float,
) {
    /** Apply to [layout], keeping its aspect and forcing everything into safe bounds. */
    fun applyTo(layout: ScreenLayout): ScreenLayout =
        layout.copy(size = size, distance = distance, elevation = elevation, subtitleOffset = subtitleOffset).clamped()

    fun encode(): String = listOf(VERSION, size, distance, elevation, subtitleOffset).joinToString("|")

    companion object {
        private const val VERSION = "1"

        fun of(layout: ScreenLayout) =
            layout.clamped().let { ViewingPreset(it.size, it.distance, it.elevation, it.subtitleOffset) }

        /** Null for anything that is not a well-formed preset; out-of-range numbers are clamped, not rejected. */
        fun decode(text: String?): ViewingPreset? {
            val parts = text?.split('|') ?: return null
            if (parts.size != 5 || parts[0] != VERSION) return null
            val numbers = parts.drop(1).map { it.toFloatOrNull()?.takeIf(Float::isFinite) ?: return null }
            val base = ScreenLayout(size = numbers[0], distance = numbers[1], elevation = numbers[2], subtitleOffset = numbers[3])
            return of(base)
        }
    }
}

internal enum class PresetSlot(val label: String, val default: ViewingPreset) {
    COUCH("Couch", ViewingPreset(size = 1.0f, distance = 3.0f, elevation = 0f, subtitleOffset = 0.4f)),
    DESK("Desk", ViewingPreset(size = 0.8f, distance = 2.5f, elevation = 0f, subtitleOffset = 0.3f)),
    // Bed: lying back, screen tilted well up (not straight overhead) and a little closer.
    BED("Bed", ViewingPreset(size = 1.1f, distance = 3.0f, elevation = 60f, subtitleOffset = 0.4f)),
    // Cinema: a big screen set well back, like a seat in the middle of a theatre.
    CINEMA("Cinema", ViewingPreset(size = 1.4f, distance = 4.5f, elevation = 0f, subtitleOffset = 0.6f)),
    ;

    val key get() = "preset.${name.lowercase()}"
}

internal class PresetBank(private val storage: PresetStorage) {
    fun load(slot: PresetSlot): ViewingPreset = ViewingPreset.decode(storage.get(slot.key)) ?: slot.default

    fun save(slot: PresetSlot, layout: ScreenLayout) = storage.put(slot.key, ViewingPreset.of(layout).encode())

    fun isCustom(slot: PresetSlot) = load(slot) != slot.default

    fun resetAll() = PresetSlot.values().forEach { storage.remove(it.key) }
}
