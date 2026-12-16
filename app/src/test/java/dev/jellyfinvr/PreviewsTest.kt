package dev.jellyfinvr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.Executor

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PreviewsTest {
    private val trickplay = Trickplay("a1b2c3d4e5f60718293a4b5c6d7e8f90", 320, 180, 10, 10, 250, 10_000)
    private val chapters = listOf(
        Chapter("Opening", 0, ChapterImage(0, "aa")),
        Chapter("Middle", 600_000),
        Chapter("End", 1_200_000, ChapterImage(2, "cc")),
    )

    @Test fun trickplayCellsFollowTheGrid() {
        assertEquals(PreviewFrame.Tile(0, Rect(0, 0, 320, 180)), PreviewFrames.tile(trickplay, 0))
        assertEquals(PreviewFrame.Tile(0, Rect(0, 0, 320, 180)), PreviewFrames.tile(trickplay, 9_999))
        // Still 13: second row, fourth column.
        assertEquals(PreviewFrame.Tile(0, Rect(960, 180, 1280, 360)), PreviewFrames.tile(trickplay, 130_000))
        // Still 123 is in the second tile, row 3, column 4.
        assertEquals(PreviewFrame.Tile(1, Rect(960, 360, 1280, 540)), PreviewFrames.tile(trickplay, 1_230_000))
        // Past the end, and before the start, clamp to real stills.
        assertEquals(PreviewFrame.Tile(2, Rect(2880, 720, 3200, 900)), PreviewFrames.tile(trickplay, 99_000_000))
        assertEquals(PreviewFrames.tile(trickplay, 0), PreviewFrames.tile(trickplay, -5))
    }

    @Test fun chapterStillsWhenThereIsNoTrickplay() {
        assertEquals(PreviewFrame.ChapterStill(ChapterImage(0, "aa")), PreviewFrames.at(5_000, chapters, null))
        assertNull(PreviewFrames.at(700_000, chapters, null))
        assertEquals(PreviewFrame.ChapterStill(ChapterImage(2, "cc")), PreviewFrames.at(9_000_000, chapters, null))
        assertNull(PreviewFrames.at(0, listOf(Chapter("Late", 5_000, ChapterImage(0, "aa"))), null))
        assertNull(PreviewFrames.at(0, emptyList(), null))
        assertEquals(PreviewFrames.tile(trickplay, 5_000), PreviewFrames.at(5_000, chapters, trickplay))
    }

    /** Runs work only when asked, so a test can act while a request is "in flight". */
    private class Manual : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks += command }
        fun runAll() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }

    private class Source : PreviewSource {
        val asked = mutableListOf<String>()
        var tile: (Int) -> ByteArray? = { byteArrayOf(it.toByte()) }
        var chapter: (ChapterImage) -> ByteArray? = { byteArrayOf(9) }
        override fun chapter(image: ChapterImage): ByteArray? { asked += "chapter ${image.index}"; return chapter.invoke(image) }
        override fun tile(index: Int): ByteArray? { asked += "tile $index"; return tile.invoke(index) }
    }

    private val delivered = ArrayDeque<Runnable>()
    private fun deliverAll() { while (delivered.isNotEmpty()) delivered.removeFirst().run() }
    private val decoded = mutableListOf<Rect?>()
    private fun loader(source: Source, worker: Executor) = PreviewLoader(source, worker, { delivered += it }) { _, region ->
        decoded += region
        Bitmap.createBitmap(16, 9, Bitmap.Config.ARGB_8888)
    }

    @Test fun scrubbingKeepsOnlyTheNewestRequestAndDropsStaleAnswers() {
        val source = Source()
        val worker = Manual()
        val previews = loader(source, worker)
        val shown = mutableListOf<String>()
        // The viewer drags across three tiles before the worker gets a turn.
        for (tile in 0..2) {
            previews.load(PreviewFrames.tile(trickplay, tile * 1_000_000L), PreviewLoader.Channel.SCRUB) { shown += "t$tile:${it != null}" }
        }
        worker.runAll()
        deliverAll()
        assertEquals(listOf("tile 2"), source.asked)
        assertEquals(listOf("t2:true"), shown)
    }

    @Test fun anAnswerInFlightIsDroppedWhenTheViewerMovesOn() {
        val source = Source()
        val worker = Manual()
        val previews = loader(source, worker)
        val shown = mutableListOf<String>()
        previews.load(PreviewFrames.tile(trickplay, 0), PreviewLoader.Channel.SCRUB) { shown += "first" }
        worker.runAll()
        // Answer for the first is posted, but a newer position arrives first.
        previews.load(PreviewFrames.tile(trickplay, 10_000), PreviewLoader.Channel.SCRUB) { shown += "second" }
        deliverAll()
        worker.runAll()
        deliverAll()
        assertEquals(listOf("second"), shown)
        // Both cells came from one fetched tile.
        assertEquals(listOf("tile 0"), source.asked)
        assertEquals(listOf(Rect(0, 0, 320, 180), Rect(320, 0, 640, 180)), decoded)

        // A cached still shows at once, with no request.
        var again: Bitmap? = null
        previews.load(PreviewFrames.tile(trickplay, 10_000), PreviewLoader.Channel.SCRUB) { again = it }
        assertNotNull(again)
        assertEquals(1, previews.requestCount)
    }

    @Test fun missingStillsShowNothingAndAreNotAskedForAgain() {
        val source = Source().apply { chapter = { null } }
        val direct = Executor { it.run() }
        val previews = loader(source, direct)
        val shown = mutableListOf<Bitmap?>()
        repeat(3) {
            previews.load(PreviewFrame.ChapterStill(ChapterImage(1, "x")), PreviewLoader.Channel.LIST) { shown += it }
            deliverAll()
        }
        assertEquals(listOf<Bitmap?>(null, null, null), shown)
        assertEquals(listOf("chapter 1"), source.asked)
    }

    @Test fun repeatedFailuresStopAskingTheServer() {
        val source = Source().apply { tile = { throw IOException("down") } }
        val previews = loader(source, Executor { it.run() })
        var nulls = 0
        for (tile in 0..9) {
            previews.load(PreviewFrames.tile(trickplay, tile * 1_000_000L), PreviewLoader.Channel.LIST) { if (it == null) nulls++ }
            deliverAll()
        }
        assertEquals(10, nulls)
        assertEquals(PreviewLoader.MAX_FAILURES, source.asked.size)
    }

    @Test fun theRequestBudgetIsBounded() {
        val source = Source()
        val previews = loader(source, Executor { it.run() })
        val many = Trickplay(trickplay.mediaSourceId, 16, 9, 1, 1, 1_000, 1_000)
        for (still in 0 until 600) {
            previews.load(PreviewFrames.tile(many, still * 1_000L), PreviewLoader.Channel.LIST) {}
            deliverAll()
        }
        assertEquals(PreviewLoader.MAX_REQUESTS, source.asked.size)
    }

    @Test fun cancellingTheListAndClosingDropEverything() {
        val source = Source()
        val worker = Manual()
        val previews = loader(source, worker)
        val shown = mutableListOf<Int>()
        for (index in 0..3) previews.load(PreviewFrame.ChapterStill(ChapterImage(index, "x")), PreviewLoader.Channel.LIST) { shown += index }
        // The list closes before anything loads.
        previews.cancel(PreviewLoader.Channel.LIST)
        worker.runAll()
        deliverAll()
        assertEquals(emptyList<Int>(), shown)
        assertEquals(emptyList<String>(), source.asked)

        previews.load(PreviewFrame.ChapterStill(ChapterImage(0, "x")), PreviewLoader.Channel.LIST) { shown += 0 }
        worker.runAll()
        previews.close()
        deliverAll()
        assertEquals(emptyList<Int>(), shown)
        var after: Bitmap? = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        previews.load(PreviewFrame.ChapterStill(ChapterImage(5, "x")), PreviewLoader.Channel.LIST) { after = it }
        assertNull(after)
        assertEquals(listOf("chapter 0"), source.asked)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun decoderCutsOneCellAndShrinksLargeStills() {
        val colors = intArrayOf(Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW, Color.MAGENTA, Color.CYAN)
        val tile = Bitmap.createBitmap(960, 360, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(tile)
        colors.forEachIndexed { index, color ->
            val left = index % 3 * 320f
            val top = index / 3 * 180f
            canvas.drawRect(left, top, left + 320, top + 180, Paint().apply { this.color = color })
        }
        val jpeg = ByteArrayOutputStream().also { tile.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val grid = Trickplay(trickplay.mediaSourceId, 320, 180, 3, 2, 6, 10_000)
        val cell = PreviewDecoder.decode(jpeg, PreviewFrames.tile(grid, 40_000).cell)!!
        assertEquals(320, cell.width)
        assertEquals(180, cell.height)
        val middle = cell.getPixel(160, 90)
        assertTrue(Color.red(middle) > 200 && Color.green(middle) < 60 && Color.blue(middle) > 200)

        val large = Bitmap.createBitmap(1920, 1080, Bitmap.Config.ARGB_8888)
        val big = ByteArrayOutputStream().also { large.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        val still = PreviewDecoder.decode(big, null)!!
        assertTrue(still.width in 320..639)
        assertNull(PreviewDecoder.decode(byteArrayOf(1, 2, 3), null))
        assertSame(null, PreviewDecoder.decode(jpeg, Rect(5000, 5000, 5100, 5100)))
    }
}
