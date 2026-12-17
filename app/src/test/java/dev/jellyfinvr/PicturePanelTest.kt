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
class PicturePanelTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val reported = mutableListOf<PictureSettings>()
    private val panel = PicturePanel(activity, { reported += it })

    private fun views(root: View = panel): List<View> =
        if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } + root else listOf(root)

    private fun button(label: String): Button =
        views().filterIsInstance<Button>().single { it.contentDescription == label }

    private fun texts() = views().filterIsInstance<TextView>().map { it.text.toString() }

    @Test fun changesApplyLiveAndAreSavedPerTitle() {
        panel.bind("film-a")
        assertEquals(listOf(PictureSettings()), reported)
        assertTrue("Defaults for this title" in texts())
        assertFalse(button("Reset").isEnabled)

        button("More exposure").performClick()
        button("More exposure").performClick()
        button("Hable").performClick()
        button("Less shadows").performClick()
        button("More saturation").performClick()
        val expected = PictureSettings(ToneCurve.HABLE, exposure = 0.5f, shadows = -10, saturation = 5)
        assertEquals(expected, panel.settings)
        assertEquals(expected, reported.last())
        assertEquals(6, reported.size)
        assertTrue("Exposure +0.5 EV" in texts())
        assertTrue("Saved for this title" in texts())

        // Another title starts from defaults; the first comes back as it was left.
        panel.bind("film-b")
        assertEquals(PictureSettings(), panel.settings)
        panel.bind("film-a")
        assertEquals(expected, panel.settings)
        assertEquals(expected, reported.last())

        // A new panel (next launch) reads the same saved settings.
        val later = PicturePanel(activity, {})
        later.bind("film-a")
        assertEquals(expected, later.settings)
    }

    @Test fun valueButtonsResetOneControlAndResetClearsTheTitle() {
        panel.bind("film-a")
        button("More contrast").performClick()
        button("Less peak").performClick()
        button("More gamma").performClick()
        assertEquals(PictureSettings(peakNits = 75, contrast = 5, gamma = 5), panel.settings)

        button("Contrast +5").performClick()
        assertEquals(PictureSettings(peakNits = 75, gamma = 5), panel.settings)
        button("Peak 75 nits").performClick()
        assertEquals(PictureSettings(gamma = 5), panel.settings)

        button("Reset").performClick()
        assertEquals(PictureSettings(), panel.settings)
        assertEquals(PictureSettings(), reported.last())
        PicturePanel(activity, {}).apply { bind("film-a") }.let { assertEquals(PictureSettings(), it.settings) }
    }

    @Test fun stepsStopAtTheirLimitsWithoutRepeatReports() {
        panel.bind(null)
        repeat(20) { button("More exposure").performClick() }
        assertEquals(2f, panel.settings.exposure)
        assertEquals(1 + 8, reported.size)
        assertTrue("Exposure +2 EV" in texts())
        repeat(30) { button("Less highlights").performClick() }
        assertEquals(-100, panel.settings.highlights)
        assertTrue("Highlights −100" in texts())
    }

    @Test fun labIsNeverSaved() {
        panel.bind(null)
        assertTrue("Lab · not saved" in texts())
        button("More saturation").performClick()
        assertEquals(5, panel.settings.saturation)
        panel.bind(null)
        assertEquals(PictureSettings(), panel.settings)
        assertTrue(activity.getSharedPreferences("picture", 0).all.isEmpty())
    }

    @Test fun media3ExplainsWhyControlsAreOff() {
        panel.bind("film-a")
        panel.mpv = false
        assertTrue(texts().any { it.startsWith("Picture controls need mpv.") })
        assertFalse(button("More exposure").isEnabled)
        button("More exposure").performClick()
        button("Clip").performClick()
        assertEquals(PictureSettings(), panel.settings)

        panel.mpv = true
        assertTrue(texts().none { it.startsWith("Picture controls need mpv.") })
        assertTrue(button("More exposure").isEnabled)
    }

    @Test fun exposureLabelsReadNaturally() {
        assertEquals("Exposure 0 EV", PicturePanel.exposureLabel(0f))
        assertEquals("Exposure +0.25 EV", PicturePanel.exposureLabel(0.25f))
        assertEquals("Exposure −1.5 EV", PicturePanel.exposureLabel(-1.5f))
        assertEquals("Exposure +2 EV", PicturePanel.exposureLabel(2f))
    }
}
