package dev.jellyfinvr

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h720dp-mdpi")
class TrackChooserTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val picks = mutableListOf<Pair<TrackKind, String?>>()
    private val delays = mutableListOf<Long>()
    private var closed = 0
    private val chooser = TrackChooser(activity, { kind, id -> picks += kind to id }, { delays += it }, { closed++ })

    private fun views(root: View = chooser): List<View> =
        if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } + root else listOf(root)

    private fun button(label: String): Button =
        views().filterIsInstance<Button>().single { it.text.toString().startsWith(label) }

    private fun texts() = views().filterIsInstance<TextView>().map { it.text.toString() }

    private val english = MediaTrack(TrackKind.AUDIO, "1", "eng", null, "ac3", 6, isDefault = true, selected = true)
    private val japanese = MediaTrack(TrackKind.AUDIO, "2", "jpn", "Original", "aac", 2)
    private val truehd = MediaTrack(TrackKind.AUDIO, "3", "eng", null, "truehd", 8, supported = false)

    @Test fun audioRowsShowLanguageDetailsAndTheCurrentTrack() {
        chooser.show(TrackChooser.State(TrackKind.AUDIO, playing = true, known = true,
            tracks = listOf(english, japanese, truehd), delayMs = null))
        assertEquals(View.VISIBLE, chooser.visibility)
        assertEquals("✓ English\nAC3 · 5.1 · Default", button("✓ English").text.toString())
        assertEquals("Japanese\nOriginal · AAC · Stereo", button("Japanese").text.toString())
        assertFalse(button("English\nTrueHD").isEnabled)
        // Media3 audio has no Off row or delay controls.
        assertTrue(texts().none { it.startsWith("Off") || it.startsWith("Delay") })

        button("Japanese").performClick()
        button("✓ English").performClick()
        button("English\nTrueHD").performClick()
        assertEquals(listOf(TrackKind.AUDIO to "2"), picks)

        button("Done").performClick()
        assertEquals(1, closed)
    }

    @Test fun subtitlesOfferOffAndNativeDelay() {
        val subs = listOf(
            MediaTrack(TrackKind.SUBTITLE, "1", "eng", null, "hdmv_pgs_subtitle", isForced = true),
            MediaTrack(TrackKind.SUBTITLE, "2", "eng", "SDH", "subrip", selected = true),
        )
        chooser.show(TrackChooser.State(TrackKind.SUBTITLE, playing = true, known = true, tracks = subs, delayMs = -300))
        assertEquals("Off\nNo subtitles", button("Off").text.toString())
        assertEquals("✓ English\nSDH · SRT", button("✓ English").text.toString())
        button("Off").performClick()
        button("English\nPGS").performClick()
        assertEquals(listOf(TrackKind.SUBTITLE to null, TrackKind.SUBTITLE to "1"), picks)

        button("+0.1 s").performClick()
        button("−0.5 s").performClick()
        button("Delay −0.3 s").performClick()
        assertEquals(listOf(100L, -500L, 0L), delays)
    }

    @Test fun engineWithoutDelaySaysSoInsteadOfOfferingIt() {
        chooser.show(TrackChooser.State(TrackKind.SUBTITLE, playing = true, known = true, tracks = emptyList(), delayMs = null))
        assertTrue("Subtitle delay needs mpv" in texts())
        assertTrue("This video has no subtitle tracks." in texts())
        assertTrue(views().filterIsInstance<Button>().none { it.text.startsWith("+0.1") })
        // Off is still there (and current).
        assertTrue(button("✓ Off").text.isNotEmpty())
    }

    @Test fun waitingStatesExplainThemselves() {
        chooser.show(TrackChooser.State(TrackKind.AUDIO, playing = false, known = false, tracks = emptyList(), delayMs = null))
        assertTrue("Start playback to choose an audio track." in texts())
        chooser.show(TrackChooser.State(TrackKind.SUBTITLE, playing = true, known = false, tracks = emptyList(), delayMs = 0))
        assertTrue("Reading tracks…" in texts())
        chooser.hide()
        assertEquals(View.GONE, chooser.visibility)
        assertEquals(null, chooser.state)
    }

    @Test fun manyTracksWrapIntoThreeColumns() {
        val many = (1..7).map { MediaTrack(TrackKind.SUBTITLE, "$it", "eng", "Part $it", "ass") }
        chooser.show(TrackChooser.State(TrackKind.SUBTITLE, playing = true, known = true, tracks = many, delayMs = 0))
        // Header, then Off + 7 tracks in rows of three.
        assertEquals(1 + 3 + 3, chooser.childCount)
        assertEquals(8, views().filterIsInstance<Button>().count { it.text.contains("Off") || it.text.contains("Part") })
    }
}
