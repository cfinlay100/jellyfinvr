package dev.jellyfinvr

/** What the viewer sees around the picture while watching. The browser always uses passthrough. */
internal enum class Surroundings(val key: String, val label: String) {
    PASSTHROUGH("passthrough", "Passthrough"),
    VOID("void", "Void"),
    CINEMA("cinema", "Cinema"),
    ;

    companion object {
        const val PREF = "surroundings"
        /** Written alongside [PREF] so an older build still reads a sensible choice. */
        const val LEGACY_PREF = "passthrough"

        /** Unknown or missing values fall back to the older passthrough flag, which defaults to on. */
        fun restore(stored: String?, legacyPassthrough: Boolean): Surroundings =
            values().firstOrNull { it.key == stored } ?: if (legacyPassthrough) PASSTHROUGH else VOID
    }
}

/** What the compositor and the room should show right now. */
internal data class SurroundingsPlan(val passthrough: Boolean, val cinema: Boolean) {
    /** The option shown as active in the controls. */
    val shown: Surroundings
        get() = when {
            cinema -> Surroundings.CINEMA
            passthrough -> Surroundings.PASSTHROUGH
            else -> Surroundings.VOID
        }

    companion object {
        /**
         * Browsing always shows the real room. A cinema that cannot be built falls back to the void,
         * the closest dark surroundings, rather than leaving the viewer with neither.
         */
        fun of(watching: Boolean, choice: Surroundings, cinemaAvailable: Boolean): SurroundingsPlan = when {
            !watching -> SurroundingsPlan(passthrough = true, cinema = false)
            choice == Surroundings.PASSTHROUGH -> SurroundingsPlan(passthrough = true, cinema = false)
            choice == Surroundings.CINEMA && cinemaAvailable -> SurroundingsPlan(passthrough = false, cinema = true)
            else -> SurroundingsPlan(passthrough = false, cinema = false)
        }
    }
}
