package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CinemaSurroundingsTest {
    @Test fun freshInstallDefaultsToPassthrough() {
        assertEquals(Surroundings.PASSTHROUGH, Surroundings.restore(null, legacyPassthrough = true))
    }

    @Test fun olderBuildsChoiceCarriesOver() {
        assertEquals(Surroundings.VOID, Surroundings.restore(null, legacyPassthrough = false))
        assertEquals(Surroundings.PASSTHROUGH, Surroundings.restore(null, legacyPassthrough = true))
    }

    @Test fun storedChoiceWinsAndUnknownValuesFallBack() {
        for (choice in Surroundings.values()) assertEquals(choice, Surroundings.restore(choice.key, legacyPassthrough = true))
        assertEquals(Surroundings.PASSTHROUGH, Surroundings.restore("planetarium", legacyPassthrough = true))
        assertEquals(Surroundings.VOID, Surroundings.restore("", legacyPassthrough = false))
    }

    @Test fun browserAlwaysShowsTheRealRoom() {
        for (choice in Surroundings.values()) for (available in listOf(true, false)) {
            val plan = SurroundingsPlan.of(watching = false, choice = choice, cinemaAvailable = available)
            assertEquals(SurroundingsPlan(passthrough = true, cinema = false), plan)
            assertEquals(Surroundings.PASSTHROUGH, plan.shown)
        }
    }

    @Test fun passthroughAndVoidKeepTheirExistingBehaviour() {
        for (available in listOf(true, false)) {
            assertEquals(SurroundingsPlan(true, false), SurroundingsPlan.of(true, Surroundings.PASSTHROUGH, available))
            assertEquals(SurroundingsPlan(false, false), SurroundingsPlan.of(true, Surroundings.VOID, available))
        }
    }

    @Test fun cinemaHidesPassthroughAndFallsBackToTheVoid() {
        val cinema = SurroundingsPlan.of(watching = true, choice = Surroundings.CINEMA, cinemaAvailable = true)
        assertTrue(cinema.cinema)
        assertFalse(cinema.passthrough)
        assertEquals(Surroundings.CINEMA, cinema.shown)

        val fallback = SurroundingsPlan.of(watching = true, choice = Surroundings.CINEMA, cinemaAvailable = false)
        assertEquals(SurroundingsPlan(passthrough = false, cinema = false), fallback)
        assertEquals(Surroundings.VOID, fallback.shown)
    }

    @Test fun cinemaNeverOverlaysPassthrough() {
        for (watching in listOf(true, false)) for (choice in Surroundings.values()) for (available in listOf(true, false)) {
            val plan = SurroundingsPlan.of(watching, choice, available)
            assertFalse("$watching $choice $available", plan.cinema && plan.passthrough)
        }
    }

    @Test fun keysAreStableForSavedPreferences() {
        assertEquals(listOf("passthrough", "void", "cinema"), Surroundings.values().map { it.key })
    }
}
