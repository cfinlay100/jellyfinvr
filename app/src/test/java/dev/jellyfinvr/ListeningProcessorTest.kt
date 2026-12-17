package dev.jellyfinvr

import android.app.Activity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.nio.ByteBuffer
import java.nio.ByteOrder

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h720dp-mdpi")
class ListeningProcessorTest {
    private val state = ListeningState()
    private val processor = ListeningProcessor(state)

    private fun configure(channels: Int, encoding: Int = C.ENCODING_PCM_16BIT): AudioProcessor.AudioFormat {
        val out = processor.configure(AudioProcessor.AudioFormat(48000, channels, encoding))
        processor.flush()
        return out
    }

    private fun shorts(vararg values: Int): ByteBuffer =
        ByteBuffer.allocateDirect(values.size * 2).order(ByteOrder.nativeOrder()).apply {
            values.forEach { putShort(it.toShort()) }
            flip()
        }

    private fun drain(): ShortArray {
        val out = processor.output
        return ShortArray(out.remaining() / 2) { out.short }
    }

    @Test fun multichannelIsUntouchedUntilSomethingIsTurnedOn() {
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, configure(6))
        assertFalse(processor.isActive)
        assertTrue(processor.needsReconfigure(ListeningSettings(mode = ListeningMode.HEADPHONES)))
        assertFalse(processor.needsReconfigure(ListeningSettings()))
    }

    @Test fun multichannelBecomesStereoWhenProcessing() {
        state.settings = ListeningSettings(mode = ListeningMode.HEADPHONES)
        val out = configure(8)
        assertEquals(2, out.channelCount)
        assertTrue(processor.isActive)
        assertTrue(processor.needsReconfigure(ListeningSettings()))
        processor.queueInput(shorts(1000, 1000, 1000, 0, 0, 0, 0, 0, 2000, 2000, 2000, 0, 0, 0, 0, 0))
        assertEquals(4, drain().size)
    }

    @Test fun stereoPassesThroughBitExactWhileOff() {
        val out = configure(2)
        assertEquals(2, out.channelCount)
        assertFalse(processor.needsReconfigure(ListeningSettings(night = true)))
        val samples = intArrayOf(1, -1, 32767, -32768, 1234, -4321)
        processor.queueInput(shorts(*samples))
        assertEquals(samples.toList(), drain().map { it.toInt() })
    }

    @Test fun stereoChangesWithoutReconfiguring() {
        configure(2)
        state.settings = ListeningSettings(dialogueBoostDb = 6)
        processor.queueInput(shorts(*IntArray(2 * 4800) { 1000 }))
        val out = drain()
        // Centre boosted by about 6 dB once the limiter's release has settled.
        assertEquals(1995.0, out[out.size - 2].toDouble(), 30.0)
    }

    @Test fun floatPcmIsProcessedToo() {
        state.settings = ListeningSettings(mode = ListeningMode.SPEAKERS)
        assertEquals(C.ENCODING_PCM_FLOAT, configure(6, C.ENCODING_PCM_FLOAT).encoding)
    }

    @Test fun monoAndOtherEncodingsAreLeftAlone() {
        state.settings = ListeningSettings(mode = ListeningMode.HEADPHONES)
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, configure(1))
        assertEquals(AudioProcessor.AudioFormat.NOT_SET, configure(6, C.ENCODING_PCM_24BIT))
        assertFalse(processor.needsReconfigure(ListeningSettings()))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h720dp-mdpi")
class ListeningPanelTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val reports = mutableListOf<ListeningSettings>()

    private fun views(root: View): List<View> =
        if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } + root else listOf(root)

    private fun button(panel: ListeningPanel, label: String): Button =
        views(panel).filterIsInstance<Button>().single { it.text.toString().removePrefix("✓ ") == label }

    @Test fun defaultsLeaveAudioAlone() {
        val panel = ListeningPanel(activity) { reports += it }
        assertEquals(ListeningSettings(), panel.settings)
        assertFalse(panel.settings.processes)
        assertFalse(button(panel, "Whole room").isEnabled)
    }

    @Test fun choicesAreReportedAndRemembered() {
        val panel = ListeningPanel(activity) { reports += it }
        button(panel, "Headphones 3D").performClick()
        button(panel, "Dialogue only").performClick()
        button(panel, "+6 dB").performClick()
        button(panel, "Quieter peaks").performClick()
        val expected = ListeningSettings(ListeningMode.HEADPHONES, HeadTracking.DIALOGUE, 6, true)
        assertEquals(expected, panel.settings)
        assertEquals(expected, reports.last())
        assertEquals(4, reports.size)
        assertEquals(expected, ListeningPanel(activity) {}.settings)
    }

    @Test fun mpvGetsAnExplanationInsteadOfControls() {
        val panel = ListeningPanel(activity) {}
        panel.supported = false
        assertTrue(views(panel).filterIsInstance<Button>().isEmpty())
        assertTrue(views(panel).filterIsInstance<TextView>().any { it.text.contains("mpv plays audio unprocessed") })
    }

    @Test fun describesTheCurrentSource() {
        val panel = ListeningPanel(activity) {}
        button(panel, "Headphones 3D").performClick()
        panel.channels = 8
        assertTrue(views(panel).filterIsInstance<TextView>().any {
            it.text.toString() == "7.1 → virtual speakers for headphones, fixed to the screen"
        })
    }
}

class ListeningSettingsTest {
    @Test fun encodeRoundTripsAndBadValuesGiveDefaults() {
        val s = ListeningSettings(ListeningMode.SPEAKERS, HeadTracking.OFF, 9, true)
        assertEquals(s, ListeningSettings.decode(s.encode()))
        assertEquals(ListeningSettings(), ListeningSettings.decode(null))
        assertEquals(ListeningSettings(), ListeningSettings.decode("1|LOUD|OFF|0|false"))
        assertEquals(ListeningSettings(), ListeningSettings.decode("2|SPEAKERS|OFF|0|false"))
        assertEquals(3, ListeningSettings(dialogueBoostDb = 4).safe().dialogueBoostDb)
    }

    @Test fun onlyVirtualModesWithTrackingUseYaw() {
        assertFalse(ListeningSettings().usesHeadYaw)
        assertTrue(ListeningSettings(mode = ListeningMode.SPEAKERS).usesHeadYaw)
        assertFalse(ListeningSettings(mode = ListeningMode.HEADPHONES, tracking = HeadTracking.OFF).usesHeadYaw)
    }

    @Test fun descriptionsNameWhatIsUnsupported() {
        val on = ListeningSettings(mode = ListeningMode.HEADPHONES)
        assertEquals("Original audio, unprocessed", ListeningSettings.describe(ListeningSettings(), 6))
        assertEquals("Mono plays unprocessed", ListeningSettings.describe(on, 1))
        assertEquals("Stereo → virtual speakers for headphones, fixed to the screen · night",
            ListeningSettings.describe(on.copy(night = true), 2))
    }
}
