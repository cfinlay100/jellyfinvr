package dev.jellyfinvr

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PlaybackDefaultsTest {
    private val app = RuntimeEnvironment.getApplication()
    private val settings = PlaybackDefaults(app)
    private val sub = TrackKind.SUBTITLE
    private val forced = MediaTrack(sub, "1", "eng", isForced = true, selected = true)
    private val full = MediaTrack(sub, "2", "en-US")
    private val available = listOf(forced, full)

    @Test fun forcedAndFullLanguagesRemainDistinct() {
        assertNull(settings.match(sub, available))
        settings.remember(sub, "en")
        assertEquals(full, PlaybackDefaults(app).match(sub, available)?.track)
        settings.remember(sub, PlaybackDefaults.FORCED)
        assertEquals(forced, settings.match(sub, available)?.track)
        assertEquals(TrackPick(null), settings.match(sub, listOf(full)))
        settings.remember(sub, PlaybackDefaults.OFF)
        assertEquals(TrackPick(null), settings.match(sub, available))
        settings.remember(sub, null)
        assertNull(settings.match(sub, available))
    }

    @Test fun unavailableAndUnsupportedLanguagesLeaveSelectionAlone() {
        settings.remember(sub, "ja")
        assertNull(settings.match(sub, available + full.copy(language = "jpn", supported = false)))
        assertThrows(IllegalArgumentException::class.java) { settings.remember(sub, "https://example.org") }
    }

    @Test fun bufferCyclesAndPersists() {
        assertEquals(BufferChoice.DEFAULT, settings.buffer)
        for (choice in BufferChoice.entries) {
            settings.buffer = choice.next()
            assertEquals(choice.next(), PlaybackDefaults(app).buffer)
        }
        assertEquals(BufferChoice.DEFAULT, settings.buffer)
    }

    @Test fun missingMeasurementsNeverLookLikeRealNumbers() {
        assertEquals("— · video — · buffered —", streamStats(-1, 0, -1.0, Double.NaN))
        assertEquals("1920×1080 · video 8.50 Mbps · buffered 0.0 s", streamStats(1920, 1080, 8500000.0, 0.0))
    }
}
