package dev.jellyfinvr

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.SeekBar
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.concurrent.Executor

/** Timeline drag previews and chapter list stills against a scripted engine and a fake server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h720dp-mdpi")
class PreviewPlaybackTest {
    private class FakeEngine : Engine {
        override var onAspect: (Float) -> Unit = {}
        override var onTime: (Long, Long, Boolean) -> Unit = { _, _, _ -> }
        override var onEnded: () -> Unit = {}
        override var onFailed: (PlaybackFailure) -> Unit = {}
        override var onTracks: (TrackList) -> Unit = {}
        override val canDelaySubtitles = false
        val seeks = mutableListOf<Long>()
        override fun play(uri: Uri, surface: Surface) = Unit
        override fun playFrom(uri: Uri, surface: Surface, startMs: Long, reporter: ProgressReporter?) = Unit
        override fun toggle() = Unit
        override fun seekBy(seconds: Int) = Unit
        override fun seekTo(positionMs: Long) { seeks += positionMs }
        override fun setSpeed(speed: Float) = Unit
        override fun selectTrack(kind: TrackKind, id: String?) = Unit
        override fun setSubtitleDelay(delayMs: Long) = Unit
        override fun pause() = Unit
        override fun close() = Unit
    }

    /** Answers like a server; every request is recorded. */
    private class FakeServer : PreviewSource {
        val asked = mutableListOf<String>()
        override fun chapter(image: ChapterImage): ByteArray? {
            asked += "chapter ${image.index}"
            return if (image.index == 2) null else byteArrayOf(image.index.toByte())
        }
        override fun tile(index: Int): ByteArray? {
            asked += "tile $index"
            return byteArrayOf(index.toByte())
        }
    }

    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val controller = PlaybackController(activity).apply { decide = null }
    private val engines = mutableListOf<FakeEngine>()
    private val account = Account("http://127.0.0.1:9", "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d", "alice",
        "3f6c1a9e2b8d4f7a0c5e1b9d2a6f8c40", "quest-0f1e2d3c")
    private val film = Title("a1b2c3d4e5f60718293a4b5c6d7e8f90", "Signal", "Movie", "", null, 0, 3_600_000,
        false, false, "2024")
    private val chapters = listOf(
        Chapter("Opening", 0, ChapterImage(0, "aa")),
        Chapter("Heist", 754_000, ChapterImage(1, "bb")),
        Chapter("", 2_000_000, ChapterImage(2, "cc")),
        Chapter("No still", 3_000_000),
    )
    private var extras = PlaybackController.Extras(emptyList(), null, chapters)
    private val servers = mutableListOf<FakeServer>()
    private val loaders = mutableListOf<PreviewLoader>()
    private var lookedUp = false
    private lateinit var panel: View

    /** A distinct colour per request, so a test can tell stills apart. */
    private fun still(bytes: ByteArray): Bitmap = Bitmap.createBitmap(64, 36, Bitmap.Config.ARGB_8888).apply {
        eraseColor(listOf(Color.rgb(200, 90, 40), Color.rgb(40, 140, 200), Color.rgb(90, 180, 90))[bytes[0] % 3])
    }

    @Before fun setUp() {
        controller.createEngine = { _, _, _, _ -> FakeEngine().also { engines += it } }
        controller.extras = { _, _ -> extras.also { lookedUp = true } }
        controller.previewLoader = { _, _, found ->
            if (found.trickplay == null && found.chapters.none { it.image != null }) null
            else FakeServer().let { server ->
                servers += server
                PreviewLoader(server, Executor { it.run() }) { bytes, _ -> still(bytes) }.also { loaders += it }
            }
        }
        panel = controller.controls()
        activity.setContentView(panel)
        controller.surface(Surface(SurfaceTexture(0)))
        idle()
    }

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    private fun open(title: Title) {
        lookedUp = false
        controller.openTitle(account, title, resume = false)
        repeat(200) {
            idle()
            if (lookedUp) {
                Thread.sleep(20)
                idle()
                return
            }
            Thread.sleep(5)
        }
    }

    private fun views(root: View = panel): List<View> =
        if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } + root else listOf(root)

    private fun timeline() = views().filterIsInstance<Timeline>().single()
    private fun slider() = views(timeline()).filterIsInstance<SeekBar>().single()

    private fun tap(label: String) {
        views().filterIsInstance<Button>().single { it.isShown && it.text.toString() == label }.performClick()
        idle()
    }

    /** Presses the slider at [from] of its track, drags to each of [to], and lets go unless [hold]. */
    private fun drag(from: Float, vararg to: Float, hold: Boolean = false) {
        val bar = slider()
        val y = bar.height / 2f
        fun x(fraction: Float) = bar.paddingLeft + (bar.width - bar.paddingLeft - bar.paddingRight) * fraction
        val down = SystemClock.uptimeMillis()
        fun send(action: Int, fraction: Float) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x(fraction), y, 0)
            bar.dispatchTouchEvent(event)
            event.recycle()
        }
        send(MotionEvent.ACTION_DOWN, from)
        to.forEach { send(MotionEvent.ACTION_MOVE, it) }
        if (!hold) send(MotionEvent.ACTION_UP, to.last())
        idle()
    }

    @Test fun draggingTheTimelineShowsChapterStillsThenSeeks() {
        open(film)
        val engine = engines.single()
        engine.onTime(60_000, 3_600_000, false)
        idle()
        assertFalse(timeline().previewShown)

        // 0.25 of an hour is 15:00, inside "Heist".
        drag(0.1f, 0.25f, hold = true)
        assertTrue(timeline().previewShown)
        assertEquals("15:00  ·  Heist", timeline().previewCaption)
        assertNotNull(timeline().previewStill)
        // Pressing at 6:00 asked for the opening's still first.
        assertEquals(listOf("chapter 0", "chapter 1"), servers.single().asked)
        // Nothing seeks until the viewer lets go.
        assertEquals(emptyList<Long>(), engine.seeks)

        // Chapter 3's still is missing on the server: only the time shows; then a chapter with no still.
        drag(0.25f, 0.6f, hold = true)
        assertEquals("36:00", timeline().previewCaption)
        assertNull(timeline().previewStill)
        drag(0.6f, 0.9f)
        assertFalse(timeline().previewShown)
        assertEquals(1, engine.seeks.size)
        assertTrue(engine.seeks.single() in 3_200_000L..3_280_000L)
        assertEquals(listOf("chapter 0", "chapter 1", "chapter 2"), servers.single().asked)
    }

    @Test fun chapterListShowsStillsAndLoadsNothingAfterClosing() {
        open(film)
        engines.single().onTime(800_000, 3_600_000, false)
        tap("Chapters")
        idle()
        val rows = views().filterIsInstance<Button>().filter { it.isShown && it.text.contains("   ") }
        assertEquals(4, rows.size)
        val stills = rows.map { (it.compoundDrawablesRelative[0] as StillDrawable).still }
        assertNotNull(stills[0])
        assertNotNull(stills[1])
        // Missing and absent stills keep an empty frame so the rows stay aligned.
        assertNull(stills[2])
        assertNull(stills[3])
        assertEquals(listOf("chapter 0", "chapter 1", "chapter 2"), servers.single().asked)

        // Reopening uses the cache; a missing still isn't asked for again.
        tap("Chapters")
        tap("Chapters")
        assertEquals(3, servers.single().asked.size)
    }

    @Test fun titlesWithoutStillsAndTheLabNeverAskTheServer() {
        extras = PlaybackController.Extras(emptyList(), null, listOf(Chapter("Opening", 0), Chapter("Two", 60_000)))
        open(film)
        engines.single().onTime(10_000, 3_600_000, false)
        drag(0.1f, 0.5f, hold = true)
        assertFalse(timeline().previewShown)
        drag(0.5f, 0.6f)
        tap("Chapters")
        assertTrue(views().filterIsInstance<Button>().filter { it.isShown && it.text.contains("   ") }
            .all { it.compoundDrawablesRelative[0] == null })
        assertTrue(servers.isEmpty())

        // A title with stills, then the lab: its loader closes and the lab shows no preview.
        extras = PlaybackController.Extras(emptyList(), null, chapters)
        open(film.copy(id = "b1b2c3d4e5f60718293a4b5c6d7e8f90"))
        controller.lab(demo = true)
        idle()
        engines.last().onTime(5_000, 60_000, false)
        drag(0.1f, 0.5f, hold = true)
        assertFalse(timeline().previewShown)
        drag(0.5f, 0.6f)
        assertEquals(emptyList<String>(), servers.single().asked)
        var late: Bitmap? = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        loaders.single().load(PreviewFrame.ChapterStill(ChapterImage(0, "aa")), PreviewLoader.Channel.LIST) { late = it }
        assertNull(late)
    }

    @Test fun trickplayIsPreferredAndTilesAreShared() {
        extras = PlaybackController.Extras(emptyList(), null, chapters,
            Trickplay(film.id, 320, 180, 10, 10, 360, 10_000))
        open(film)
        engines.single().onTime(0, 3_600_000, false)
        drag(0.0f, 0.10f, 0.11f, 0.12f, 0.5f, hold = true)
        assertEquals("30:00  ·  Heist", timeline().previewCaption)
        assertNotNull(timeline().previewStill)
        // 6:00, 6:36 and 7:12 share tile 0; 30:00 is in tile 1. Chapter stills are not needed.
        assertEquals(listOf("tile 0", "tile 1"), servers.single().asked)
        drag(0.5f, 0.5f)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun snapshotOfTheDragPreviewAndChapterStills() {
        controller.compact(true)
        val reader = android.media.ImageReader.newInstance(64, 64, android.graphics.PixelFormat.RGBA_8888, 2)
        controller.surface(reader.surface)
        idle()
        open(film)
        engines.single().onTime(800_000, 3_600_000, false)
        idle()
        drag(0.1f, 0.25f, hold = true)
        snapshot("timeline-preview")
        drag(0.25f, 0.25f)
        controller.compact(false)
        tap("Chapters")
        idle()
        snapshot("chapter-stills")
    }

    private fun snapshot(name: String) {
        idle()
        panel.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        panel.layout(0, 0, 1200, panel.measuredHeight)
        val image = Bitmap.createBitmap(1200, panel.measuredHeight, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.rgb(16, 23, 34))
        panel.draw(Canvas(image))
        if (name == "timeline-preview") {
            // Verify the overlay actually rendered the blue still below the quarter-hour knob.
            val row = IntArray(image.width)
            image.getPixels(row, 0, row.size, 0, image.height - 50, row.size, 1)
            assertTrue("Missing chapter preview", row.count { it == Color.rgb(40, 140, 200) } > 80)
        }
        val file = java.io.File("build/reports/panels/$name.png")
        file.parentFile!!.mkdirs()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }
}
