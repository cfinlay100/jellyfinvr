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
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

/** SyncPlay in the player: group commands drive the engine, the viewer's controls ask the group. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h720dp-mdpi")
class SyncPlaybackTest {
    private class FakeEngine : Engine {
        override var onAspect: (Float) -> Unit = {}
        override var onTime: (Long, Long, Boolean) -> Unit = { _, _, _ -> }
        override var onEnded: () -> Unit = {}
        override var onFailed: (PlaybackFailure) -> Unit = {}
        override var onTracks: (TrackList) -> Unit = {}
        override val canDelaySubtitles = false
        val actions = mutableListOf<String>()
        var startMs = -1L
        var closed = false
        override fun play(uri: Uri, surface: Surface) = Unit
        override fun playFrom(uri: Uri, surface: Surface, startMs: Long, reporter: ProgressReporter?) { this.startMs = startMs }
        override fun toggle() { actions += "toggle" }
        override fun seekBy(seconds: Int) { actions += "seekBy $seconds" }
        override fun seekTo(positionMs: Long) { actions += "seek $positionMs" }
        override fun setSpeed(speed: Float) = Unit
        override fun selectTrack(kind: TrackKind, id: String?) = Unit
        override fun setSubtitleDelay(delayMs: Long) = Unit
        override fun pause() { actions += "pause" }
        override fun close() { closed = true }
    }

    /** A scripted server: records calls and lets the test push messages or drop the connection. */
    private class Link(val messages: (SyncMessage) -> Unit, val lost: (String) -> Unit) : SyncLink {
        val calls = CopyOnWriteArrayList<String>()
        var groups: () -> List<SyncGroup> = { emptyList() }
        var connect: () -> Unit = {}
        var title: Title? = null
        override fun groups() = groups.invoke().also { calls += "groups" }
        override fun connect() { calls += "connect"; connect.invoke() }
        override fun syncClock(samples: Int) { calls += "clock" }
        // Server time is wall-clock time, so the test can write commands with real timestamps.
        override fun serverOffsetMs() = System.currentTimeMillis() - SyncClient.monotonicMs()
        override fun create(name: String) { calls += "create $name" }
        override fun join(groupId: String) { calls += "join $groupId" }
        override fun leave() { calls += "leave" }
        override fun send(request: SyncRequest) { calls += request.toString() }
        override fun title(itemId: String) = title.also { calls += "title $itemId" }
        override fun close() { calls += "close" }
    }

    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val controller = PlaybackController(activity).apply { decide = null }
    private val engines = mutableListOf<FakeEngine>()
    private val links = mutableListOf<Link>()
    private val texture = SurfaceTexture(0)
    private val account = Account("http://127.0.0.1:9", "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d", "alice",
        "3f6c1a9e2b8d4f7a0c5e1b9d2a6f8c40", "quest-0f1e2d3c")
    private val group = "f4faf129e15c4ef79fddace6c6bb101d"
    private val entry = "0ba08e58d06a493abe2acbf3037d6141"
    private val film = Title("ed68012c357409210cc5d316fb9c93b6", "Signal", "Movie", "", null, 0, 3_600_000, false, false, "2025")
    private val other = film.copy(id = "a1b2c3d4e5f60718293a4b5c6d7e8f90", name = "Prism")
    private lateinit var panel: View

    @Before fun setUp() {
        controller.createEngine = { _, _, _, _ -> FakeEngine().also { engines += it } }
        controller.extras = { _, _ -> PlaybackController.Extras(emptyList(), null) }
        controller.syncLink = { _, messages, lost -> Link(messages, lost).also { synchronized(links) { links += it } } }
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

    private fun settle(done: () -> Boolean) {
        repeat(400) {
            idle()
            if (done()) return
            Thread.sleep(5)
        }
        idle()
        assertTrue("Timed out", done())
    }

    private fun views(root: View = panel): List<View> =
        if (root is ViewGroup) (0 until root.childCount).flatMap { views(root.getChildAt(it)) } + root else listOf(root)

    private fun buttons() = views().filterIsInstance<Button>().filter { it.isShown }.map { it.text.toString() }
    private fun shown() = views().filter { it.isShown }.filterIsInstance<TextView>().map { it.text.toString() }
    private fun tap(label: String) {
        views().filterIsInstance<Button>().single { it.isShown && it.text.toString() == label }.performClick()
        idle()
    }
    private fun tapPlay() {
        views().filterIsInstance<Button>().single { it.contentDescription in setOf("Play", "Pause") }.performClick()
        idle()
    }
    private fun link() = synchronized(links) { links.last() }

    private fun push(text: String) {
        link().messages(requireNotNull(SyncMessages.parse(text)))
        idle()
    }
    private fun joined(state: String) = push("""{"MessageType":"SyncPlayGroupUpdate","Data":{"GroupId":"$group","Type":"GroupJoined",
        "Data":{"GroupId":"$group","GroupName":"Film night","State":"$state","Participants":["bob","alice"]}}}""")
    private fun queue(item: Title, startMs: Long) = push("""{"MessageType":"SyncPlayGroupUpdate","Data":{"GroupId":"$group",
        "Type":"PlayQueue","Data":{"Reason":"NewPlaylist","Playlist":[{"ItemId":"${item.id}","PlaylistItemId":"$entry"}],
        "PlayingItemIndex":0,"StartPositionTicks":${startMs * 10_000},"IsPlaying":false}}}""")
    private fun command(kind: String, whenMs: Long, positionMs: Long) = push("""{"MessageType":"SyncPlayCommand","Data":{
        "GroupId":"$group","PlaylistItemId":"$entry","When":"${Instant.ofEpochMilli(whenMs)}",
        "PositionTicks":${positionMs * 10_000},"Command":"$kind"}}""")

    private fun playing(title: Title = film): FakeEngine {
        controller.openTitle(account, title, resume = false)
        idle()
        return engines.last().also { it.onTime(10_000, 3_600_000, false) }
    }

    private fun createGroup(): Link {
        tap("SyncPlay")
        settle { "New group with this title" in buttons() }
        tap("New group with this title")
        val joining = link()
        settle { "create alice's group" in joining.calls }
        assertEquals(listOf("connect", "clock", "create alice's group"), joining.calls)
        return joining
    }

    @Test fun creatingAGroupSharesTheTitleAndTheGroupDrivesThePlayer() {
        val engine = playing()
        val group = createGroup()
        joined("Idle")
        settle { group.calls.any { it.startsWith("NewQueue") } }
        // From where solo playback was, give or take the moments since its last tick.
        val offered = Regex("NewQueue\\(itemId=${film.id}, startMs=(\\d+)\\)").matchEntire(group.calls.last())
        assertTrue(group.calls.last(), offered!!.groupValues[1].toLong() in 10_000L..10_500L)
        assertTrue(shown().any { it.startsWith("In Film night (idle) with bob, alice") })
        assertEquals("SyncPlay ✓", views().filterIsInstance<Button>().single { it.text.startsWith("SyncPlay") }.text)

        // The queue comes back: hold at the start, then tell the group this player is ready.
        queue(film, 10_000)
        assertEquals(listOf("pause"), engine.actions)
        engine.onTime(10_050, 3_600_000, false)
        settle { group.calls.any { it.startsWith("Ready") } }
        assertTrue(group.calls.last().startsWith("Ready(") && group.calls.last().contains("positionMs=10050, playing=false, playlistItemId=$entry"))

        // The server started the group a second ago: catch up and play.
        engine.actions.clear()
        engine.onTime(10_050, 3_600_000, true)
        command("Unpause", System.currentTimeMillis() - 1_000, 10_000)
        assertEquals("toggle", engine.actions.last())
        assertTrue(engine.actions.first().startsWith("seek 110"))

        // The viewer's controls ask the group; nothing moves until the server answers.
        engine.actions.clear()
        engine.onTime(11_100, 3_600_000, false)
        tapPlay()
        settle { "Pause" in group.calls }
        tap("SyncPlay ✓")
        tap("Speed 1×")
        tap("+")
        assertTrue(shown().contains("SyncPlay groups play at normal speed."))
        assertTrue(controller.dismissPopup())
        views().filterIsInstance<Button>().single { it.isShown && it.contentDescription?.startsWith("−") == true }.performClick()
        idle()
        settle { group.calls.any { it.startsWith("Seek") } }
        assertEquals("Seek(positionMs=1100)", group.calls.last())
        assertEquals(emptyList<String>(), engine.actions)

        command("Pause", System.currentTimeMillis(), 5_000)
        assertEquals(listOf("pause", "seek 5000"), engine.actions)
        assertFalse(engine.closed)
    }

    @Test fun serverEndingTheGroupRestoresLocalControls() {
        val engine = playing()
        val group = createGroup()
        joined("Idle")
        engine.actions.clear()
        push("""{"MessageType":"SyncPlayGroupUpdate","Data":{"Type":"GroupLeft"}}""")
        settle { "close" in group.calls }
        tapPlay()
        assertEquals(listOf("toggle"), engine.actions)
        assertFalse("leave" in group.calls)
    }

    @Test fun previousMembershipEndingDoesNotCancelNewJoin() {
        playing()
        val group = createGroup()
        push("""{"MessageType":"SyncPlayGroupUpdate","Data":{"Type":"GroupLeft"}}""")
        joined("Idle")
        settle { group.calls.any { it.startsWith("NewQueue") } }
        assertFalse("close" in group.calls)
    }

    @Test fun deniedTitleLeavesGroupOnServer() {
        val engine = playing()
        val group = createGroup()
        joined("Idle")
        push("""{"MessageType":"SyncPlayGroupUpdate","Data":{"Type":"LibraryAccessDenied"}}""")
        settle { "close" in group.calls }
        assertTrue("leave" in group.calls)
        tapPlay()
        assertEquals(listOf("toggle"), engine.actions)
    }

    @Test fun refusalBeforeJoiningRestoresLocalControls() {
        val engine = playing()
        val group = createGroup()
        push("""{"MessageType":"SyncPlayGroupUpdate","Data":{"Type":"CreateGroupDenied"}}""")
        settle { "close" in group.calls }
        tapPlay()
        assertEquals(listOf("toggle"), engine.actions)
    }

    @Test fun focusLossLeavesAndIgnoresLateGroupCommands() {
        val engine = playing()
        val group = createGroup()
        joined("Idle")
        engine.actions.clear()
        controller.pause()
        settle { "close" in group.calls }
        assertTrue("leave" in group.calls)
        command("Unpause", System.currentTimeMillis(), 30_000)
        idle()
        assertEquals(listOf("pause"), engine.actions)
    }

    @Test fun losingTheConnectionLeavesSoloPlaybackRunning() {
        val engine = playing()
        val group = createGroup()
        joined("Idle")
        engine.actions.clear()
        group.lost("Lost the SyncPlay connection. Playing on your own.")
        idle()
        assertTrue(shown().contains("Lost the SyncPlay connection. Playing on your own."))
        assertFalse(engine.closed)
        assertEquals(emptyList<String>(), engine.actions)
        // Without a group the controls move the player directly again, and nothing is left to leave.
        tapPlay()
        assertEquals(listOf("toggle"), engine.actions)
        settle { "close" in group.calls }
        assertFalse("leave" in group.calls)
        assertEquals("SyncPlay", views().filterIsInstance<Button>().single { it.text.startsWith("SyncPlay") }.text)
    }

    @Test fun aServerWithoutSyncPlayIsReportedAndPlaybackContinues() {
        val engine = playing()
        controller.syncLink = { _, messages, lost ->
            Link(messages, lost).apply {
                groups = { throw SyncException("This server doesn't support SyncPlay", SyncException.Kind.UNSUPPORTED) }
            }.also { synchronized(links) { links += it } }
        }
        tap("SyncPlay")
        settle { "This server doesn't support SyncPlay" in shown() }
        assertTrue("Try again" in buttons())
        assertEquals(emptyList<String>(), engine.actions)
        assertFalse(engine.closed)
        settle { "close" in link().calls }
    }

    @Test fun aFailedJoinFallsBackToSolo() {
        val engine = playing()
        controller.syncLink = { _, messages, lost ->
            Link(messages, lost).apply {
                groups = { listOf(SyncGroup(group, "Film night", listOf("bob"), "Playing")) }
                connect = { throw SyncException("Can't reach the server", SyncException.Kind.NETWORK) }
            }.also { synchronized(links) { links += it } }
        }
        tap("SyncPlay")
        settle { "Join Film night · 1 person" in buttons() }
        tap("Join Film night · 1 person")
        settle { "Can't reach the server" in shown() }
        settle { "close" in link().calls }
        assertEquals(emptyList<String>(), engine.actions)
        tapPlay()
        assertEquals(listOf("toggle"), engine.actions)
    }

    @Test fun joiningOpensTheGroupsTitleAndPickingAnotherTitleLeaves() {
        playing(other)
        controller.syncLink = { _, messages, lost ->
            Link(messages, lost).apply {
                groups = { listOf(SyncGroup(group, "Film night", listOf("bob"), "Playing")) }
                title = film
            }.also { synchronized(links) { links += it } }
        }
        tap("SyncPlay")
        settle { "Join Film night · 1 person" in buttons() }
        tap("Join Film night · 1 person")
        val joining = link()
        settle { "join $group" in joining.calls }
        joined("Waiting")
        queue(film, 754_000)
        settle { engines.size == 2 }
        assertTrue(engines.first().closed)
        assertEquals(754_000L, engines.last().startMs)
        assertTrue("Signal" in shown())
        assertFalse("leave" in joining.calls)
        engines.last().onTime(754_000, 3_600_000, false)
        settle { joining.calls.any { it.startsWith("Ready") } }

        // Opening something else from the library is a solo choice.
        controller.openTitle(account, other, resume = false)
        settle { "close" in joining.calls }
        assertEquals("leave", joining.calls[joining.calls.size - 2])
    }
}
