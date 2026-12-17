package dev.jellyfinvr

import android.app.Activity
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Looper
import android.view.KeyEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.SeekBar
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** The controller's track chooser against scripted engines. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h720dp-mdpi")
class PlaybackTracksTest {
    private class FakeEngine(val mpv: Boolean) : Engine {
        override var onAspect: (Float) -> Unit = {}
        override var onTime: (Long, Long, Boolean) -> Unit = { _, _, _ -> }
        override var onEnded: () -> Unit = {}
        override var onFailed: (PlaybackFailure) -> Unit = {}
        override var onTracks: (TrackList) -> Unit = {}
        override val canDelaySubtitles get() = mpv
        override val canDelayAudio get() = mpv
        val audioDelays = mutableListOf<Long>()
        override fun setAudioDelay(delayMs: Long) { audioDelays += delayMs }
        val selections = mutableListOf<Pair<TrackKind, String?>>()
        val delays = mutableListOf<Long>()
        /** Volume changes and starts, in the order the controller sent them. */
        val events = mutableListOf<String>()
        var sound: ListeningSettings? = null
        var calibration: PictureSettings? = null
        override fun setListening(settings: ListeningSettings) { sound = settings }
        override fun setPicture(settings: PictureSettings) { calibration = settings }
        var toggles = 0
        var closed = false
        override fun play(uri: Uri, surface: Surface) { events += "play" }
        override fun playFrom(uri: Uri, surface: Surface, startMs: Long, reporter: ProgressReporter?) { events += "play" }
        override fun setVolume(percent: Int) { events += "volume $percent" }
        override fun toggle() { toggles++ }
        val skips = mutableListOf<Int>()
        override fun seekBy(seconds: Int) { skips += seconds }
        override fun seekTo(positionMs: Long) = Unit
        override fun setSpeed(speed: Float) = Unit
        override fun selectTrack(kind: TrackKind, id: String?) { selections += kind to id }
        override fun setSubtitleDelay(delayMs: Long) { delays += delayMs }
        override fun pause() = Unit
        override fun close() { closed = true }
    }

    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val controller = PlaybackController(activity).apply { decide = null }
    private val engines = mutableListOf<FakeEngine>()
    private val texture = SurfaceTexture(0)
    private lateinit var panel: View

    @Before fun setUp() {
        controller.createEngine = { useMpv, _, _, _ -> FakeEngine(useMpv).also { engines += it } }
        panel = controller.controls()
        activity.setContentView(panel)
        controller.surface(Surface(texture))
        idle()
    }

    @After fun tearDown() {
        controller.close()
        idle()
        texture.release()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun views(root: View = panel): List<View> =
        if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } + root else listOf(root)

    private fun buttons() = views().filterIsInstance<Button>().filter { it.isShown }
    private fun tap(label: String) {
        buttons().single { it.text.toString() == label || it.text.toString().startsWith("$label\n") }.performClick()
        idle()
    }
    private fun icon(label: String) = buttons().single { it.contentDescription == label }
    private fun shown() = views().filter { it.isShown }.filterIsInstance<TextView>().map { it.text.toString() }

    private fun audio(id: String, language: String, codec: String, channels: Int, selected: Boolean = false) =
        MediaTrack(TrackKind.AUDIO, id, language, null, codec, channels, selected = selected)

    private fun sub(id: String, language: String, codec: String, selected: Boolean = false) =
        MediaTrack(TrackKind.SUBTITLE, id, language, null, codec, selected = selected)

    private val mpvTracks = TrackList(
        audio = listOf(audio("1", "eng", "ac3", 6, selected = true), audio("2", "jpn", "aac", 2)),
        subtitles = listOf(sub("1", "eng", "subrip", selected = true), sub("2", "jpn", "ass")),
    )

    @Test fun diagnosticsReadTheCurrentDisplayRateAndOmitUnavailableSamples() {
        lateinit var report: (String) -> Unit
        controller.createEngine = { mpv, status, _, _ -> report = status; FakeEngine(mpv) }
        controller.lab(false)
        tap("mpv")
        for (rate in listOf(72f, 90f, Float.NaN, 0f, null)) {
            controller.displayHz = { rate }
            report("decoder ready")
            val line = shown().single { it.endsWith("decoder ready") }
            assertEquals(rate != null && rate > 0, " Hz" in line)
            if (rate != null && rate > 0) assertTrue("${rate.toInt()} Hz" in line)
        }
        controller.displayHz = { error("session ended") }
        report("still running")
        assertTrue(shown().any { it.endsWith("still running") && " Hz" !in it })
    }

    @Test fun engineSwitchKeepsSoundAndPictureSettingsOnTheirOwnPlayers() {
        controller.lab(false)
        tap("Media3")
        assertTrue(controller.listening.supported)
        assertTrue(!controller.picture.mpv)
        views(controller.listening).filterIsInstance<Button>().single { it.text == "Headphones 3D" }.performClick()
        assertEquals(ListeningMode.HEADPHONES, engines.last().sound?.mode)
        tap("mpv")
        assertTrue(!controller.listening.supported)
        assertTrue(controller.picture.mpv)
        views(controller.picture).filterIsInstance<Button>().single { it.text == "Hable" }.performClick()
        assertEquals(ToneCurve.HABLE, engines.last().calibration?.curve)
        tap("Media3")
        assertEquals(ListeningMode.HEADPHONES, engines.last().sound?.mode)
        tap("mpv")
        assertEquals(ToneCurve.HABLE, engines.last().calibration?.curve)
    }

    @Test fun audioDelayRemainsIndependentAndResetsOnNewTitle() {
        controller.lab(false)
        tap("mpv")
        val mpv = engines.single()
        mpv.onTracks(mpvTracks)
        tap("Audio")
        tap("+0.5 s")
        tap("−0.1 s")
        assertEquals(listOf(500L, 400L), mpv.audioDelays)
        assertTrue(mpv.delays.isEmpty())
        tap("Media3")
        assertTrue(shown().none { it.contains("Audio delay needs") })
        tap("mpv")
        assertEquals(listOf(400L), engines.last().audioDelays)
        java.io.File(activity.filesDir, "reference.mkv").writeBytes(ByteArray(16))
        tap("Demo")
        tap("mpv")
        assertTrue(engines.last().audioDelays.isEmpty())
    }

    @Test fun preferredTracksApplyWhenAudioAndSubtitlesArriveSeparately() {
        controller.lab(false)
        tap("mpv")
        engines.single().onTracks(mpvTracks)
        tap("Audio")
        tap("Japanese")
        tap("Prefer Japanese")
        tap("Subtitles")
        tap("Forced only")
        java.io.File(activity.filesDir, "reference.mkv").writeBytes(ByteArray(16))
        tap("Demo")
        tap("mpv")
        val next = engines.last()
        next.onTracks(TrackList(audio = mpvTracks.audio))
        next.onTracks(mpvTracks)
        next.onTracks(mpvTracks)
        assertEquals(listOf(TrackKind.AUDIO to "2", TrackKind.SUBTITLE to null), next.selections)
    }

    @Test fun captionControlsApplyLiveAndPersistWithinBounds() {
        var applied = CaptionStyle()
        controller.onCaptionStyle = { applied = it }
        controller.lab(false)
        tap("Media3")
        engines.single().onTracks(mpvTracks)
        tap("Subtitles")
        tap("Larger")
        tap("Higher")
        assertEquals(CaptionStyle(110, 5), applied)
        assertEquals(applied, PlaybackDefaults(activity).captions)
        tap("Text 110%")
        tap("Lift 5%")
        assertEquals(CaptionStyle(), applied)
        assertEquals(CaptionStyle(70, 30), CaptionStyle(-10, 500).safe())
    }

    @Test fun changingBufferOnlyAffectsLaterStarts() {
        controller.lab(false)
        tap("mpv")
        tap("Buffer: Default")
        assertEquals(BufferChoice.SHORT, PlaybackDefaults(activity).buffer)
        assertEquals(1, engines.size)
        assertEquals(false, engines.single().closed)
    }

    @Test fun chooserListsTracksAndSwitchesInPlace() {
        tap("Audio")
        assertTrue("Start playback to choose an audio track." in shown())

        controller.lab(demo = false)
        tap("mpv")
        val engine = engines.single()
        assertTrue("Reading tracks…" in shown())

        engine.onTracks(mpvTracks)
        assertEquals("✓ English\nAC3 · 5.1", buttons().single { it.text.startsWith("✓") }.text.toString())
        tap("Japanese")
        assertEquals(listOf(TrackKind.AUDIO to "2"), engine.selections)
        // Shown as current immediately, without a restart.
        assertEquals("✓ Japanese\nAAC · Stereo", buttons().single { it.text.startsWith("✓") }.text.toString())
        assertEquals(false, engine.closed)
        assertEquals(1, engines.size)

        tap("Subtitles")
        tap("Off")
        assertEquals(TrackKind.SUBTITLE to null, engine.selections.last())
        tap("+0.5 s")
        tap("−0.1 s")
        assertEquals(listOf(500L, 400L), engine.delays)
        assertTrue(buttons().any { it.text.toString() == "Delay +0.4 s" })

        tap("Done")
        assertTrue(buttons().none { it.text.startsWith("Off") })
    }

    @Test fun choicesAndDelaySurviveSwitchingEngines() {
        controller.lab(demo = false)
        tap("mpv")
        val mpv = engines.single()
        mpv.onTracks(mpvTracks)
        tap("Audio")
        tap("Japanese")
        tap("Subtitles")
        tap("Off")
        tap("+0.1 s")

        tap("Media3")
        val media3 = engines.last()
        assertTrue(mpv.closed)
        // Late reports from the closed engine are ignored.
        mpv.onTracks(mpvTracks)
        assertTrue("Reading tracks…" in shown())
        // Media3 can't shift subtitles, so the delay isn't sent and the chooser hides delay controls.
        assertEquals(emptyList<Long>(), media3.delays)
        media3.onTracks(TrackList(
            audio = listOf(audio("0:0:1", "en", "audio/ac3", 6, selected = true), audio("1:0:2", "ja", "audio/mp4a-latm", 2)),
            subtitles = listOf(sub("2:0:3", "en", "application/x-subrip", selected = true)),
        ))
        assertEquals(listOf(TrackKind.AUDIO to "1:0:2", TrackKind.SUBTITLE to null), media3.selections)
        assertTrue(shown().none { it.contains("Subtitle delay needs") })
        assertTrue(buttons().any { it.text.toString() == "✓ Off\nNo subtitles" })

        // Back on mpv, the delay is applied to the new player as soon as it loads.
        tap("mpv")
        assertEquals(listOf(100L), engines.last().delays)
    }

    @Test fun anotherClipStartsWithItsOwnChoices() {
        controller.lab(demo = false)
        tap("mpv")
        engines.last().onTracks(mpvTracks)
        tap("Audio")
        tap("Japanese")
        tap("Subtitles")
        tap("+0.1 s")

        // Replaying the same clip keeps the choices...
        controller.lab(demo = true)
        engines.last().onTracks(mpvTracks)
        assertEquals(listOf(TrackKind.AUDIO to "2"), engines.last().selections)
        // ...another clip doesn't.
        controller.lab(demo = false)
        java.io.File(activity.filesDir, "reference.mkv").writeBytes(ByteArray(16))
        tap("Demo")
        tap("mpv")
        val fresh = engines.last()
        assertEquals(3, engines.size)
        fresh.onTracks(mpvTracks)
        assertEquals(emptyList<Pair<TrackKind, String?>>(), fresh.selections)
        assertEquals(emptyList<Long>(), fresh.delays)
    }

    @Test fun quickToggleOnlyPausesWhatIsAlreadyLaunched() {
        controller.lab(demo = false)
        controller.quickToggle()
        // Nothing was launched, so nothing starts.
        assertTrue(engines.isEmpty())

        tap("mpv")
        controller.quickToggle()
        controller.quickToggle()
        assertEquals(2, engines.single().toggles)
        // The glyph follows the engine's reports, not the shortcut.
        assertEquals(Glyph.PAUSE, icon("Pause").glyph)
    }

    @Test fun compactAudioAndSubtitleIconsOpenSettingsOnTheirList() {
        var settings = 0
        controller.onMore = { settings++; controller.compact(false) }
        controller.compact(true)
        assertTrue(buttons().none { it.text.toString() == "Audio" })

        icon("Subtitles").performClick()
        idle()
        assertEquals(1, settings)
        assertTrue("Start playback to choose subtitles." in shown())
        // Settings shows its own labelled buttons; the quick icons step aside.
        assertTrue(buttons().none { it.contentDescription == "Subtitles" })
        tap("Audio")
        assertTrue("Start playback to choose an audio track." in shown())
    }

    private fun lowerVolume(steps: Int) {
        val slider = views().filterIsInstance<SeekBar>().single { it.isShown && it.contentDescription == "Volume" }
        repeat(steps) {
            slider.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT))
        }
        idle()
    }

    @Test fun volumeIsSetBeforeEveryStartAndRemembered() {
        controller.lab(demo = false)
        tap("mpv")
        assertEquals(listOf("volume 100", "play"), engines.single().events)

        controller.compact(true)
        icon("Audio").performClick()
        idle()
        lowerVolume(3)
        // Applied live to the running player, and saved.
        assertEquals("volume 85", engines.single().events.last())
        assertTrue("85%" in shown())
        assertEquals(85, VolumeStore(activity).load())

        // Another engine and another clip start at the saved level, before any sound.
        controller.compact(false)
        tap("Media3")
        assertEquals(listOf("volume 85", "play"), engines.last().events)
        controller.lab(demo = true)
        assertEquals(listOf("volume 85", "play"), engines.last().events)

        // So does the next session.
        val fresh = mutableListOf<FakeEngine>()
        val next = PlaybackController(activity).apply { decide = null }
        next.createEngine = { useMpv, _, _, _ -> FakeEngine(useMpv).also { fresh += it } }
        next.controls()
        next.surface(Surface(texture))
        next.lab(demo = true)
        idle()
        assertEquals(listOf("volume 85", "play"), fresh.single().events)
        next.close()
        idle()
    }

    @Test fun volumeStaysWithinTheSourceLevel() {
        controller.compact(true)
        icon("Audio").performClick()
        idle()
        val slider = views().filterIsInstance<SeekBar>().single { it.isShown && it.contentDescription == "Volume" }
        assertEquals(100, slider.max)
        slider.onKeyDown(KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_RIGHT))
        idle()
        assertEquals(100, slider.progress)
        lowerVolume(25)
        assertTrue("Muted" in shown())
        assertEquals(0, VolumeStore(activity).load())
    }

    @Test fun skipIntervalsAreChosenInSettingsAndRemembered() {
        controller.lab(demo = false)
        tap("mpv")
        tap("Skip back 10 s")
        tap("Skip back 15 s")
        tap("Skip forward 10 s")
        repeat(3) { tap(buttons().single { it.text.startsWith("Skip forward") }.text.toString()) }
        assertTrue(buttons().any { it.text.toString() == "Skip back 30 s" })
        // 10 → 15 → 30 → 60 → 5, wrapping round.
        assertTrue(buttons().any { it.text.toString() == "Skip forward 5 s" })

        controller.compact(true)
        icon("−30 s").performClick()
        icon("+5 s").performClick()
        idle()
        assertEquals(listOf(-30, 5), engines.single().skips)

        // A new session starts with the same arrows.
        val next = PlaybackController(activity).apply { decide = null }
        val labels = (next.controls() as ViewGroup).let { views(it) }.filterIsInstance<Button>()
            .mapNotNull { it.contentDescription?.toString() }
        assertTrue("−30 s" in labels && "+5 s" in labels)
        next.close()
        idle()
    }
}
