package dev.jellyfinvr

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.SeekBar
import android.widget.TextView
import java.io.File
import java.time.Duration
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h720dp-mdpi")
class PlayerDeckTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val playback = PlaybackController(activity).apply { decide = null }
    private val main = shadowOf(Looper.getMainLooper())
    private val changes = mutableListOf<Boolean>()
    private var left = false
    private var layout = ScreenLayout()
    private val adjustments = ScreenAdjustments(activity,
        { layout = layout.copy(size = it) },
        { layout = layout.copy(distance = it) },
        { layout = layout.copy(elevation = it) })
    private val screen = ScreenPages(activity) {}.apply {
        get(ScreenTab.SIZE).addView(adjustments)
        adjustments.display(layout)
    }
    private val room = HouseLights(activity, 65) {}
    private val deck = PlayerDeck(activity, playback, screen, room, { changes.add(it) }, {}) { left = true }
    private val frame = FrameLayout(activity).apply { addView(deck, FrameLayout.LayoutParams(-1, -2)) }

    init {
        activity.setContentView(frame)
        deck.open(false)
        playback.lab(false)
        main.idle()
    }

    private fun views(root: View): List<View> = if (root is ViewGroup)
        (0 until root.childCount).flatMap { views(root.getChildAt(it)) } else listOf(root)

    private fun visible() = views(frame).filterIsInstance<Button>().filter { it.isShown }
    private fun Button.label() = contentDescription?.toString() ?: text.toString()
    private fun tap(label: String) {
        visible().single { it.label() == label }.performClick()
        main.idle()
    }

    @Test fun cinemaShortcutGoesStraightBackToTheFilm() {
        tap("Cinema")
        assertTrue(room.isShown)
        assertFalse("Settings menu" in visible().map { it.label() })
        deck.goBack()
        assertFalse(room.isShown)
        assertFalse(left)
        tap("Cinema")
        tap("Close settings")
        assertTrue("More" in visible().map { it.label() })
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun sizingShowsOnlyItsOwnAdjustmentsAndReflectsTheActualZoom() {
        tap("More")
        tap("Screen")
        snapshot("screen-sizing")
        assertTrue(deck.height < 600)
        tap("Increase Size")
        tap("Decrease Distance")
        tap("Increase Tilt")
        assertEquals(ScreenLayout(size = 1.05f, distance = 2.75f, elevation = 5f), layout)
        adjustments.display(layout.copy(size = 1.23f))
        assertTrue("123%" in texts())
        assertEquals(1.05f, layout.size, 0.001f)
        tap("Presets")
        assertFalse(adjustments.isShown)
        tap("Size & tilt")
        assertTrue(adjustments.isShown)
    }

    @Test fun compactKeepsTransportAndPagesReachable() {
        assertEquals(listOf("Back", "Hide", "Cinema", "−10 s", "Play", "+10 s", "Audio", "Subtitles", "More"), visible().map { it.label() })
        tap("More")
        assertFalse(visible().any { it.label() in listOf("Picture", "Media3", "mpv") })
        tap("Sound")
        assertTrue(playback.listening.isShown)
        assertFalse(playback.picture.isShown)
        tap("Settings menu")
        tap("Cinema")
        assertTrue(room.isShown)
        tap("Settings menu")
        tap("Screen")
        assertTrue(screen.isShown)
        tap("Close settings")
        assertFalse(room.isShown)
        tap("Hide")
        assertEquals(listOf(true), changes)
        tap("Back")
        assertTrue(left)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun libraryHidesPlayerChoiceUntilAdvancedAndRemembersItForTheNextTitle() {
        val account = Account("http://127.0.0.1:9", "a".repeat(32), "Viewer", "b".repeat(32), "quest")
        val film = Title("c".repeat(32), "Arrival", "Movie", "", null, 0, 7200000, false, false, "")
        playback.extras = { _, _ -> PlaybackController.Extras(emptyList(), null) }
        playback.openTitle(account, film, false)
        fun labels() = visible().map { it.label() }
        tap("More")
        snapshot("library-settings")
        assertTrue("Sound" in labels() && "Picture" !in labels())
        tap("Playback")
        snapshot("library-playback")
        assertFalse(labels().any { it in listOf("Media3", "mpv", "Compatibility", "Increase Speed", "Back", "Hide") })
        tap("Speed 1×")
        assertTrue("Increase Speed" in labels())
        assertFalse("SyncPlay" in labels())
        tap("1.5×")
        snapshot("speed")
        assertEquals(2, texts().count { it == "1.5×" })
        tap("Normal")
        tap("Settings menu")
        tap("Speed 1×")
        deck.goBack()
        assertFalse("Increase Speed" in labels())
        deck.goBack()
        tap("Advanced settings")
        snapshot("advanced")
        tap("mpv")
        assertTrue(PlaybackDefaults(activity).alternatePlayer)
        deck.goBack()
        assertTrue("Picture" in labels() && "Sound" !in labels())
        tap("Close settings")
        playback.openTitle(account, film.copy(id = "d".repeat(32)), false)
        assertTrue(playback.alternatePlayer)
        tap("More")
        tap("Advanced settings")
        tap("Media3")
        assertFalse(PlaybackDefaults(activity).alternatePlayer)
        playback.close()
    }

    @Test fun compactTrackButtonsReachTheirChooser() {
        tap("Subtitles")
        assertTrue(visible().any { it.text == "Done" })
        assertTrue(views(deck).filterIsInstance<TextView>().any { it.isShown && it.text.startsWith("Start playback to choose subtitles") })
        tap("Close settings")
        // The speaker shows volume first; its second tap opens the audio tracks.
        tap("Audio")
        tap("Audio")
        assertTrue(visible().any { it.text == "Done" })
        assertTrue(views(deck).filterIsInstance<TextView>().any { it.isShown && it.text.startsWith("Start playback to choose an audio") })
    }

    @Test fun backDismissesTheTopmostLayerBeforeLeavingPlayback() {
        tap("Audio")
        deck.goBack()
        assertNull(slider())
        tap("Subtitles")
        deck.goBack()
        assertTrue(visible().none { it.text == "Done" })
        assertTrue(visible().any { it.label() == "Close settings" })
        deck.goBack()
        assertTrue(visible().any { it.label() == "Screen" })
        deck.goBack()
        assertFalse(left)
        assertTrue(visible().any { it.label() == "More" })
        deck.goBack()
        assertTrue(left)
    }

    @Test fun labExposesSourceControlsRightAway() {
        deck.open(true)
        assertTrue(visible().any { it.text == "mpv" })
        assertTrue(visible().any { it.text == "Media3" })
    }

    @Test fun hideOnlyWhilePlayingAndIdle() {
        playback.onPlaying(true)
        main.idleFor(Duration.ofSeconds(5))
        assertTrue(changes.isEmpty())
        tap("More")
        main.idleFor(Duration.ofSeconds(10))
        assertTrue(changes.isEmpty())
        tap("Close settings")
        main.idleFor(Duration.ofSeconds(6))
        assertEquals(listOf(true), changes)
        playback.onPlaying(false)
        main.idleFor(Duration.ofSeconds(10))
        assertEquals(listOf(true), changes)
        playback.onPlaying(true)
        deck.exit()
        main.idleFor(Duration.ofSeconds(10))
        assertEquals(listOf(true), changes)
    }

    @Test fun grabbingHoldsControlsUntilReleased() {
        playback.onPlaying(true)
        deck.setGrabbing(true)
        main.idleFor(Duration.ofSeconds(10))
        assertTrue(changes.isEmpty())
        deck.setGrabbing(false)
        main.idleFor(Duration.ofSeconds(6))
        assertEquals(listOf(true), changes)
    }

    @Test fun playbackEndingOrFailingRestoresControls() {
        playback.onPlaying(true)
        main.idleFor(Duration.ofSeconds(6))
        playback.onPlaying(false)
        playback.onAttention()
        assertEquals(listOf(true, false), changes)
    }

    @Test fun quickPauseAndResumeDoNotRevealTheBar() {
        playback.onPlaying(true)
        main.idleFor(Duration.ofSeconds(6))
        playback.onPlaying(false)
        playback.onPlaying(true)
        assertEquals(listOf(true), changes)
    }

    private fun touch(view: View, action: Int, x: Float) {
        val event = MotionEvent.obtain(0, 0, action, x, view.height / 2f, 0)
        try { view.dispatchTouchEvent(event) } finally { event.recycle() }
    }

    private fun hover(action: Int) {
        val event = MotionEvent.obtain(0, 0, action, 150f, 120f, 0)
        event.source = android.view.InputDevice.SOURCE_MOUSE
        try { deck.dispatchGenericMotionEvent(event) } finally { event.recycle() }
    }

    @Test fun aimingAtControlsHoldsBarUntilSixSecondsAfterExit() {
        playback.onPlaying(true)
        main.idleFor(Duration.ofSeconds(5))
        hover(MotionEvent.ACTION_HOVER_ENTER)
        hover(MotionEvent.ACTION_HOVER_MOVE)
        main.idleFor(Duration.ofSeconds(9))
        assertTrue(changes.isEmpty())
        hover(MotionEvent.ACTION_HOVER_EXIT)
        main.idleFor(Duration.ofSeconds(5))
        assertTrue(changes.isEmpty())
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(true), changes)
    }

    @Test fun manualHideWhileAimingCannotLeaveTimerStuckAfterRestore() {
        playback.onPlaying(true)
        hover(MotionEvent.ACTION_HOVER_ENTER)
        tap("Hide")
        deck.restored()
        main.idleFor(Duration.ofSeconds(6))
        assertEquals(listOf(true, true), changes)
    }

    @Test fun longScrubDefersHidingUntilRelease() {
        playback.onPlaying(true)
        touch(deck, MotionEvent.ACTION_DOWN, 150f)
        main.idleFor(Duration.ofSeconds(9))
        assertTrue(changes.isEmpty())
        touch(deck, MotionEvent.ACTION_CANCEL, 150f)
        main.idleFor(Duration.ofSeconds(6))
        assertEquals(listOf(true), changes)
    }

    @Test fun brightnessIsCommittedOnlyOnRelease() {
        val levels = mutableListOf<Int>()
        val bar = views(HouseLights(activity, 65) { levels.add(it) }).filterIsInstance<SeekBar>().single()
        bar.layout(0, 0, 600, 80)
        touch(bar, MotionEvent.ACTION_DOWN, 100f)
        touch(bar, MotionEvent.ACTION_MOVE, 300f)
        assertTrue(levels.isEmpty())
        touch(bar, MotionEvent.ACTION_UP, 300f)
        assertEquals(listOf(50), levels)
    }

    @Test fun houseLightsClampAndShowSavedLevel() {
        assertEquals(65, views(room).filterIsInstance<SeekBar>().single().progress)
        assertEquals(100, views(HouseLights(activity, 500) {}).filterIsInstance<SeekBar>().single().progress)
    }

    private fun slider() = views(frame).filterIsInstance<SeekBar>().singleOrNull { it.isShown && it.contentDescription == "Volume" }
    private fun texts() = views(frame).filterIsInstance<TextView>().filter { it.isShown }.map { it.text.toString() }

    @Test fun speakerShowsVolumeFirstThenAudioTracks() {
        tap("Audio")
        assertNotNull(slider())
        assertTrue("100%" in texts())
        // Still the compact bar: settings stays closed.
        assertTrue(visible().none { it.label() == "Close settings" })
        tap("Audio")
        assertNull(slider())
        assertTrue(visible().any { it.label() == "Close settings" })
        assertTrue(texts().any { it.startsWith("Start playback to choose an audio track") })
        // Back on the compact bar, the speaker starts with the slider again.
        tap("Close settings")
        tap("Audio")
        assertNotNull(slider())
    }

    @Test fun quickVolumeIsDismissibleAndClosesWithTheBar() {
        tap("Audio")
        tap("Close volume")
        assertNull(slider())
        tap("Audio")
        playback.onPlaying(true)
        main.idleFor(Duration.ofSeconds(5))
        assertNotNull(slider())
        main.idleFor(Duration.ofSeconds(1))
        assertEquals(listOf(true), changes)
        deck.restored()
        assertNull(slider())
        tap("Audio")
        tap("Hide")
        assertNull(slider())
        tap("Audio")
        tap("More")
        assertNull(slider())
    }

    @Test fun draggingVolumeHoldsTheBar() {
        tap("Audio")
        playback.onPlaying(true)
        touch(deck, MotionEvent.ACTION_DOWN, 150f)
        main.idleFor(Duration.ofSeconds(9))
        assertTrue(changes.isEmpty())
        assertNotNull(slider())
        touch(deck, MotionEvent.ACTION_CANCEL, 150f)
        main.idleFor(Duration.ofSeconds(6))
        assertEquals(listOf(true), changes)
    }

    private fun snapshot(name: String) {
        frame.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        frame.layout(0, 0, 1200, 720)
        val image = Bitmap.createBitmap(1200, deck.height, Bitmap.Config.ARGB_8888)
        frame.draw(Canvas(image))
        val file = File("build/reports/panels/$name.png")
        file.parentFile!!.mkdirs()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun quickVolumeStaysUnderSpeakerWithoutMovingTransport() {
        val timeline = views(deck).filterIsInstance<SeekBar>().single { it.isShown }.parent as Timeline
        timeline.update(3_675_000L, 8_107_000L)
        fun centre(view: View): Pair<Int, Int> {
            val xy = IntArray(2)
            view.getLocationInWindow(xy)
            return (xy[0] + view.width / 2) to (xy[1] + view.height / 2)
        }
        val speaker = visible().single { it.label() == "Audio" }
        snapshot("before-volume")
        val before = centre(speaker)
        val originalHeight = deck.height
        tap("Audio")
        val bar = slider()!!
        repeat(7) { bar.onKeyDown(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_DPAD_LEFT)) }
        main.idle()
        snapshot("quick-volume")
        assertTrue("65%" in texts())
        assertTrue(bar.height >= 76)
        assertTrue(visible().all { it.height >= 76 })
        val popup = bar.parent.parent as QuickVolume
        assertEquals(before, centre(speaker))
        assertEquals(before.first, centre(popup).first)
        assertTrue(popup.width <= 400)
        assertTrue(popup.height <= 90)
        assertEquals(originalHeight, deck.height - popup.height - deck.paddingBottom)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun compactKeepsLargeTargetsInAShortBar() {
        val timeline = views(deck).filterIsInstance<SeekBar>().single { it.isShown }.parent as Timeline
        timeline.update(3_675_000L, 8_107_000L)
        snapshot("compact")
        val clocks = views(timeline).filterIsInstance<TextView>()
        assertEquals(listOf("1:01:15", "2:15:07"), clocks.map { it.text.toString() })
        assertTrue(clocks.all { it.layout.getLineEnd(0) == it.text.length && it.layout.getLineWidth(0) <= it.width })
        assertTrue(deck.height in 150..260)
        assertTrue(visible().all { it.height >= 76 })
        tap("More")
        snapshot("settings")
        tap("Sound")
        snapshot("listening")
        tap("Settings menu")
        tap("Playback")
        tap("mpv")
        tap("Settings menu")
        tap("Picture")
        snapshot("picture")
    }
}
