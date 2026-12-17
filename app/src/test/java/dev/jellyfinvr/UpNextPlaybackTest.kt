package dev.jellyfinvr

import android.app.Activity
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Looper
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.TextView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.Duration

/** Intro and credits skipping and next-episode autoplay against a scripted engine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h720dp-mdpi")
class UpNextPlaybackTest {
    private class FakeEngine : Engine {
        override var onAspect: (Float) -> Unit = {}
        override var onTime: (Long, Long, Boolean) -> Unit = { _, _, _ -> }
        override var onEnded: () -> Unit = {}
        override var onFailed: (PlaybackFailure) -> Unit = {}
        override var onTracks: (TrackList) -> Unit = {}
        override val canDelaySubtitles = false
        val seeks = mutableListOf<Long>()
        var startMs = -1L
        var closed = false
        override fun play(uri: Uri, surface: Surface) = Unit
        override fun playFrom(uri: Uri, surface: Surface, startMs: Long, reporter: ProgressReporter?) { this.startMs = startMs }
        override fun toggle() = Unit
        override fun seekBy(seconds: Int) = Unit
        override fun seekTo(positionMs: Long) { seeks += positionMs }
        override fun setSpeed(speed: Float) = Unit
        override fun selectTrack(kind: TrackKind, id: String?) = Unit
        override fun setSubtitleDelay(delayMs: Long) = Unit
        override fun pause() = Unit
        override fun close() { closed = true }
    }

    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val controller = PlaybackController(activity).apply { decide = null }
    private val engines = mutableListOf<FakeEngine>()
    private val texture = SurfaceTexture(0)
    private val account = Account("http://127.0.0.1:9", "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d", "alice",
        "3f6c1a9e2b8d4f7a0c5e1b9d2a6f8c40", "quest-0f1e2d3c")
    private val first = episode("a1b2c3d4e5f60718293a4b5c6d7e8f90", "Pilot", "S1:E1")
    private val second = episode("b1b2c3d4e5f60718293a4b5c6d7e8f90", "Second", "S1:E2").copy(resumeMs = 42_000)
    private val lookups = mutableListOf<String>()
    private val extras = mutableMapOf<String, PlaybackController.Extras>()
    private lateinit var panel: View

    private fun episode(id: String, name: String, number: String) =
        Title(id, name, "Episode", "", null, 0, 3_600_000, false, false, "Orbit · $number",
            seriesId = "0a1b2c3d4e5f60718293a4b5c6d7e8f9")

    @Before fun setUp() {
        controller.createEngine = { _, _, _, _ -> FakeEngine().also { engines += it } }
        controller.extras = { _, title ->
            lookups += title.id
            extras[title.id] ?: PlaybackController.Extras(emptyList(), null)
        }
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

    /** Extras load on a worker thread and land on the main thread. */
    private fun settle(done: () -> Boolean) {
        repeat(200) {
            idle()
            if (done()) return
            Thread.sleep(5)
        }
        idle()
    }

    private fun views(root: View = panel): List<View> =
        if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } + root else listOf(root)

    private fun buttons() = views().filterIsInstance<Button>().filter { it.isShown }.map { it.text.toString() }
    private fun shown() = views().filter { it.isShown }.filterIsInstance<TextView>().map { it.text.toString() }
    private fun tap(label: String) {
        views().filterIsInstance<Button>().single { it.isShown && it.text.toString() == label }.performClick()
        idle()
    }

    private fun open(title: Title) {
        controller.openTitle(account, title, resume = true)
        settle { lookups.lastOrNull() == title.id }
        // Let the result post back.
        Thread.sleep(20)
        idle()
    }

    @Test fun libraryDiagnosticsAreOptionalAndStayOffTheCompactBar() {
        open(first)
        assertFalse(buttons().any { it in listOf("mpv", "Media3", "Compatibility") })
        assertFalse("Show diagnostics" in buttons())
        assertFalse("Remux" in buttons())
        assertTrue("SyncPlay" in buttons())
        controller.showAdvanced(true)
        assertTrue("Remux" in buttons())
        assertTrue("Show diagnostics" in buttons())
        tap("Show diagnostics")
        assertTrue("Hide diagnostics" in buttons())
        controller.compact(true)
        assertFalse(buttons().any { it.endsWith("diagnostics") })
        controller.compact(false)
        tap("Hide diagnostics")
        assertTrue("Show diagnostics" in buttons())
    }

    @Test fun skipsIntroAndCreditsFromServerMarkers() {
        extras[first.id] = PlaybackController.Extras(
            listOf(Segment(Segment.Kind.INTRO, 5_000, 90_000), Segment(Segment.Kind.OUTRO, 3_300_000, 3_400_000)), null)
        open(first)
        val engine = engines.single()
        engine.onTime(1_000, 3_600_000, false)
        assertFalse("Skip intro" in buttons())
        engine.onTime(6_000, 3_600_000, false)
        tap("Skip intro")
        assertEquals(listOf(90_000L), engine.seeks)
        engine.onTime(90_000, 3_600_000, false)
        assertFalse("Skip intro" in buttons())

        // Credits followed by more of the film: a plain skip, even with no next episode.
        engine.onTime(3_310_000, 3_600_000, false)
        tap("Skip credits")
        assertEquals(3_400_000L, engine.seeks.last())
    }

    @Test fun endOfEpisodeCountsDownToTheNextOneAndCanBeCancelled() {
        extras[first.id] = PlaybackController.Extras(emptyList(), second)
        open(first)
        engines.single().onEnded()
        assertTrue(shown().any { it == "Up next: S1:E2 · Second\nStarting in 10 s" })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(3))
        assertTrue(shown().any { it.endsWith("Starting in 7 s") })
        tap("Cancel")
        assertFalse(shown().any { it.startsWith("Up next") })
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        assertEquals(1, engines.size)
    }

    @Test fun countdownStartsTheNextEpisodeFromItsResumePoint() {
        extras[first.id] = PlaybackController.Extras(emptyList(), second)
        open(first)
        engines.single().onEnded()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(10))
        settle { lookups.lastOrNull() == second.id }
        assertEquals(2, engines.size)
        assertTrue(engines.first().closed)
        assertEquals(42_000L, engines.last().startMs)
        assertTrue("Second" in shown())
        assertEquals(listOf(first.id, second.id), lookups)
    }

    @Test fun creditsAtTheEndOfferTheNextEpisodeAtOnce() {
        extras[first.id] = PlaybackController.Extras(listOf(Segment(Segment.Kind.OUTRO, 3_500_000, 3_598_000)), second)
        open(first)
        engines.single().onTime(3_510_000, 3_600_000, false)
        tap("Next episode")
        assertEquals(2, engines.size)
        assertEquals(42_000L, engines.last().startMs)
    }

    @Test fun leavingPlaybackStopsTheCountdown() {
        extras[first.id] = PlaybackController.Extras(emptyList(), second)
        open(first)
        engines.single().onEnded()
        controller.back()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        assertEquals(1, engines.size)
        assertFalse(shown().any { it.startsWith("Up next") })
    }

    @Test fun replayingCancelsTheCountdown() {
        extras[first.id] = PlaybackController.Extras(emptyList(), second)
        open(first)
        engines.single().onEnded()
        views().filterIsInstance<Button>().single { it.contentDescription == "Replay" }.performClick()
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        assertEquals(2, engines.size)
        assertEquals(0L, engines.last().startMs)
        assertFalse(shown().any { it.startsWith("Up next") })
    }

    @Test fun chaptersListSeeksAndClosesWithBack() {
        extras[first.id] = PlaybackController.Extras(emptyList(), null,
            listOf(Chapter("Opening", 0), Chapter("Heist", 754_000), Chapter("", 2_000_000)))
        open(first)
        val engine = engines.single()
        engine.onTime(800_000, 3_600_000, false)
        tap("Chapters")
        assertTrue(buttons().containsAll(listOf("00:00   Opening", "12:34   Heist", "33:20   Chapter 3")))
        fun lit() = views().filterIsInstance<Button>().filter { it.isShown && it.text.contains("   ") }
            .single { it.backgroundTintList!!.defaultColor == DeckStyle.CYAN_DEEP }.text.toString()
        assertEquals("12:34   Heist", lit())
        engine.onTime(2_100_000, 3_600_000, false)
        assertEquals("33:20   Chapter 3", lit())
        tap("33:20   Chapter 3")
        assertEquals(listOf(2_000_000L), engine.seeks)
        assertFalse("12:34   Heist" in buttons())

        tap("Chapters")
        assertTrue(controller.dismissPopup())
        assertFalse("12:34   Heist" in buttons())

        // A title without chapters hides the button.
        controller.lab(demo = false)
        assertFalse("Chapters" in buttons())
    }

    @Test fun copyPathsKeepTheQualityCeilingOutOfTheWay() {
        val modes = mutableListOf<ServerPath>()
        controller.copyStream = { _, _, mode ->
            modes.add(mode)
            java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8"
        }
        controller.compatibility = { _, _, _ -> java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8" }
        open(first)
        controller.showAdvanced(true)
        tap("Remux")
        settle { engines.size == 2 }
        assertFalse(buttons().any { it.startsWith("Converted:") })
        tap("Convert audio")
        settle { engines.size == 3 }
        assertTrue(controller.strictHardware())
        assertEquals(listOf(ServerPath.REMUX, ServerPath.AUDIO_ONLY), modes)
        tap("Compatibility")
        settle { engines.size == 4 }
        assertFalse(controller.strictHardware())
        assertTrue(buttons().any { it.startsWith("Converted:") })
        open(second)
        assertFalse(buttons().contains("Compatibility ✓"))
    }

    @Test fun originalOnlySkipsAutomaticNegotiationOnNewTitles() {
        controller.compatibility = { _, _, _ -> java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8" }
        PlaybackDefaults(activity).autoFallback = false
        val requests = mutableListOf<String>()
        controller.decide = { _, id ->
            requests += id
            PlaybackNegotiation.Decision.Convert("HDR10")
        }
        open(first)
        settle { engines.isNotEmpty() }
        assertTrue(requests.isEmpty())
        assertFalse(controller.strictHardware())
        controller.showAdvanced(true)
        assertTrue("Original only" in buttons())
        assertFalse(buttons().any { it.startsWith("Converted:") })
        tap("Original only")
        open(second)
        controller.showAdvanced(true)
        settle { "Compatibility ✓" in buttons() }
        assertEquals(listOf(second.id), requests)
        assertTrue("Compatibility ✓" in buttons())
    }

    @Test fun originalOnlyPersistsAndStillAllowsManualConversion() {
        controller.compatibility = { _, _, _ -> java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8" }
        open(first)
        controller.showAdvanced(true)
        tap("Auto fallback")
        assertFalse(PlaybackDefaults(activity).autoFallback)
        engines.single().onFailed(PlaybackFailure.DECODER)
        idle()
        assertTrue("Original only" in buttons())
        assertEquals(1, engines.size)
        tap("Compatibility")
        settle { engines.size == 2 }
        assertEquals(2, engines.size)
        assertTrue("Compatibility ✓" in buttons())
        assertFalse(PlaybackDefaults(activity).autoFallback)
    }

    @Test fun unsupportedSoundtrackTriesAudioConversionOnlyOnce() {
        val modes = mutableListOf<ServerPath>()
        controller.copyStream = { _, _, mode ->
            modes.add(mode)
            java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8"
        }
        controller.compatibility = { _, _, _ -> error("unexpected video conversion") }
        open(first)
        engines.single().onFailed(PlaybackFailure.AUDIO)
        settle { engines.size == 2 }
        assertEquals(listOf(ServerPath.AUDIO_ONLY), modes)
        assertTrue(controller.strictHardware())
        engines.last().onFailed(PlaybackFailure.AUDIO)
        idle()
        assertEquals(2, engines.size)
    }

    @Test fun aFailedOriginalFallsBackToCompatibilityOnce() {
        val opened = mutableListOf<String>()
        controller.compatibility = { _, id, _ ->
            opened += id
            java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8"
        }
        open(first)
        engines.single().onTime(120_000, 3_600_000, false)
        engines.single().onFailed(PlaybackFailure.DECODER)
        settle { engines.size == 2 }
        controller.showAdvanced(true)
        assertEquals(listOf(first.id), opened)
        assertTrue(shown().any { it.startsWith("Jellyfin is converting this video") })
        assertTrue(buttons().contains("Compatibility ✓"))

        // The converted stream failing too ends with the usual message, not another retry.
        engines.last().onFailed(PlaybackFailure.DECODER)
        idle()
        Thread.sleep(50)
        idle()
        assertEquals(2, engines.size)
        assertTrue(shown().any { it.startsWith("Couldn't play this video.") })
    }

    @Test fun stoppingBeforeTheFallbackCancelsIt() {
        controller.compatibility = { _, _, _ -> java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8" }
        open(first)
        // The failure and Stop land in the same main-thread turn, before the switch runs.
        engines.single().onFailed(PlaybackFailure.DECODER)
        controller.back()
        idle()
        Thread.sleep(50)
        idle()
        assertEquals(1, engines.size)
    }

    @Test fun aCancelledFallbackCanStillHappenLater() {
        controller.compatibility = { _, _, _ -> java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8" }
        open(first)
        controller.showAdvanced(true)
        // Switching player before the fallback runs cancels it...
        engines.single().onFailed(PlaybackFailure.DECODER)
        tap("mpv")
        settle { engines.size == 2 }
        Thread.sleep(50)
        idle()
        assertFalse(buttons().contains("Compatibility ✓"))
        // ...and the next failure of the same title still falls back.
        engines.last().onFailed(PlaybackFailure.DECODER)
        settle { buttons().contains("Compatibility ✓") }
        assertTrue(buttons().contains("Compatibility ✓"))
    }

    @Test fun theFallbackExplanationSurvivesARestart() {
        controller.compatibility = { _, _, _ -> java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8" }
        open(first)
        controller.showAdvanced(true)
        tap("mpv")
        engines.last().onFailed(PlaybackFailure.DECODER)
        settle { engines.size == 3 }
        // mpv's own replacement start (after it releases the surface) takes this same path.
        tap("mpv")
        settle { engines.size == 4 }
        assertTrue(shown().any { it.startsWith("Jellyfin is converting this video") })
        // Turning Compatibility off clears it.
        tap("Compatibility ✓")
        settle { engines.size == 5 }
        assertFalse(shown().any { it.contains("Jellyfin is converting this video") })
    }

    @Test fun aFallbackWhileFocusIsAwayWaitsForPlay() {
        controller.compatibility = { _, _, _ -> java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8" }
        open(first)
        engines.single().onFailed(PlaybackFailure.DECODER)
        controller.pause()
        idle()
        Thread.sleep(50)
        idle()
        assertEquals(1, engines.size)
        assertTrue(shown().any { it.startsWith("Jellyfin is converting this video") })
        controller.showAdvanced(true)
        assertTrue(buttons().contains("Compatibility ✓"))
        controller.showAdvanced(false)
        controller.quickToggle()
        // quickToggle only acts on a launched engine; the Play button starts the converted stream.
        views().filterIsInstance<Button>().single { it.contentDescription == "Play" }.performClick()
        settle { engines.size == 2 }
        assertEquals(2, engines.size)
    }

    @Test fun changingTheConvertedQualityRestartsOnlyAConvertedStream() {
        val asked = mutableListOf<CompatQuality>()
        controller.compatibility = { _, _, quality ->
            asked += quality
            java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8"
        }
        open(first)
        controller.showAdvanced(true)
        // The original plays as it is, so there's no quality to pick.
        assertFalse(buttons().any { it.startsWith("Converted:") })
        tap("Compatibility")
        settle { engines.size == 2 }
        tap("Converted: 1080p · 10 Mbps")
        settle { engines.size == 3 }
        assertEquals(listOf(CompatQuality.STANDARD, CompatQuality.MEDIUM), asked)
        // Once the converted title has ended, the choice is only saved; nothing replays.
        engines.last().onEnded()
        idle()
        tap("Converted: 720p · 4 Mbps")
        idle()
        assertEquals(3, engines.size)
        assertEquals(CompatQuality.LOW, CompatQualityStore(activity).quality)
        // Back on the original, the button goes away again.
        tap("Compatibility ✓")
        settle { engines.size == 4 }
        assertFalse(buttons().any { it.startsWith("Converted:") })
        CompatQualityStore(activity).quality = CompatQuality.DEFAULT
    }

    @Test fun theServerChoosesConversionBeforeTheFirstStart() {
        val opened = mutableListOf<String>()
        val asked = mutableListOf<String>()
        controller.compatibility = { _, id, _ ->
            opened += id
            java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8"
        }
        controller.decide = { _, id ->
            asked += id
            PlaybackNegotiation.Decision.Convert("HEVC 10-bit HDR10")
        }
        open(first)
        settle { engines.size == 1 }
        assertEquals(listOf(first.id), asked)
        controller.showAdvanced(true)
        assertEquals(listOf(first.id), opened)
        assertTrue(buttons().contains("Compatibility ✓"))
        assertTrue(shown().any { it.startsWith("The headset can't decode this HEVC 10-bit HDR10 video in hardware") })
        // Turning it off plays the original without asking again, and a failure there doesn't loop.
        tap("Compatibility ✓")
        settle { engines.size == 2 }
        assertEquals(listOf(first.id), asked)
        assertEquals(listOf(first.id), opened)
        engines.last().onFailed(PlaybackFailure.DECODER)
        idle()
        Thread.sleep(50)
        idle()
        assertEquals(2, engines.size)
    }

    @Test fun originalsTheHeadsetCanDecodeMustStayInHardware() {
        controller.compatibility = { _, _, _ -> java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8" }
        var answer: PlaybackNegotiation.Decision = PlaybackNegotiation.Decision.Original
        controller.decide = { _, _ -> answer }
        open(first)
        settle { engines.size == 1 }
        assertFalse(buttons().contains("Compatibility ✓"))
        assertTrue(controller.strictHardware())
        // A failed decision plays the original too.
        answer = PlaybackNegotiation.Decision.Unknown
        open(second)
        settle { engines.size == 2 }
        assertFalse(buttons().contains("Compatibility ✓"))
        controller.showAdvanced(true)
        // Once the server converts, or the viewer insists on the original, the limit is off.
        tap("Compatibility")
        settle { engines.size == 3 }
        assertFalse(controller.strictHardware())
        tap("Compatibility ✓")
        settle { engines.size == 4 }
        assertTrue(controller.strictHardware())
        engines.last().onFailed(PlaybackFailure.DECODER)
        settle { engines.size == 5 }
        tap("Compatibility ✓")
        settle { engines.size == 6 }
        assertFalse(controller.strictHardware())
    }

    @Test fun aSlowDecisionForAnOldTitleIsIgnored() {
        controller.compatibility = { _, _, _ -> java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8" }
        val gate = java.util.concurrent.CountDownLatch(1)
        controller.decide = { _, id ->
            if (id == first.id) gate.await()
            if (id == first.id) PlaybackNegotiation.Decision.Convert(null) else PlaybackNegotiation.Decision.Original
        }
        controller.openTitle(account, first, resume = true)
        idle()
        controller.openTitle(account, second, resume = true)
        settle { engines.size == 1 }
        gate.countDown()
        Thread.sleep(50)
        idle()
        assertEquals(1, engines.size)
        assertFalse(buttons().contains("Compatibility ✓"))
    }

    @Test fun networkFailuresDoNotFallBack() {
        controller.compatibility = { _, _, _ -> java.io.Closeable {} to "http://127.0.0.1:9/stream/master.m3u8" }
        open(first)
        engines.single().onFailed(PlaybackFailure.SOURCE)
        idle()
        assertEquals(1, engines.size)
        assertTrue(shown().any { it.startsWith("Couldn't load the video.") })
    }

    @Test fun losingFocusStopsTheCountdown() {
        extras[first.id] = PlaybackController.Extras(emptyList(), second)
        open(first)
        engines.single().onEnded()
        controller.pause()
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        assertEquals(1, engines.size)
        assertFalse(shown().any { it.startsWith("Up next") })
    }

    @Test fun resumingAfterLosingFocusRestoresAutoplay() {
        extras[first.id] = PlaybackController.Extras(emptyList(), second)
        open(first)
        controller.pause()
        idle()
        controller.quickToggle()
        engines.single().onEnded()
        assertTrue(shown().any { it.startsWith("Up next") })
    }

    @Test fun aLateLookupAfterLosingFocusDoesNotCountDown() {
        val gate = java.util.concurrent.CountDownLatch(1)
        controller.extras = { _, title ->
            gate.await()
            lookups += title.id
            PlaybackController.Extras(emptyList(), second)
        }
        controller.openTitle(account, first, resume = true)
        idle()
        engines.single().onEnded()
        controller.pause()
        idle()
        gate.countDown()
        settle { lookups.isNotEmpty() }
        Thread.sleep(20)
        idle()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(15))
        assertEquals(1, engines.size)
        assertFalse(shown().any { it.startsWith("Up next") })
    }

    private fun snapshot(name: String) {
        panel.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        panel.layout(0, 0, 1200, panel.measuredHeight)
        val image = android.graphics.Bitmap.createBitmap(1200, panel.measuredHeight, android.graphics.Bitmap.Config.ARGB_8888)
        image.eraseColor(android.graphics.Color.rgb(16, 23, 34))
        panel.draw(android.graphics.Canvas(image))
        val file = java.io.File("build/reports/panels/$name.png")
        file.parentFile!!.mkdirs()
        file.outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun promptsFitTheCompactBar() {
        extras[first.id] = PlaybackController.Extras(listOf(Segment(Segment.Kind.INTRO, 5_000, 90_000)), second,
            listOf(Chapter("Cold open", 0), Chapter("Titles", 95_000), Chapter("The long night", 1_204_000), Chapter("", 3_100_000)))
        controller.compact(true)
        // Native graphics doesn't treat the shared test surface as valid.
        val reader = android.media.ImageReader.newInstance(64, 64, android.graphics.PixelFormat.RGBA_8888, 2)
        controller.surface(reader.surface)
        idle()
        open(first)
        engines.single().onTime(6_000, 3_600_000, false)
        snapshot("skip-intro")
        controller.compact(false)
        snapshot("playback-basic")
        controller.showAdvanced(true)
        snapshot("playback-advanced")
        controller.showAdvanced(false)
        controller.compact(true)
        engines.single().onEnded()
        snapshot("up-next")
        controller.compact(false)
        tap("Chapters")
        snapshot("chapters")
        val text = views().filterIsInstance<TextView>().single { it.isShown && it.text.startsWith("Up next") }
        assertEquals(2, text.lineCount)
        assertTrue(text.layout.getLineEnd(1) == text.text.length)
    }
}
