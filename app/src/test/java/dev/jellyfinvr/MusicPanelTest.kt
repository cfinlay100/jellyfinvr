package dev.jellyfinvr

import android.app.Activity
import android.content.Context
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap

/** Drives the library's Music section against a scripted server and a fake player. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h720dp-mdpi")
class MusicPanelTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val userId = "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d"
    private lateinit var server: MockWebServer
    private lateinit var account: Account
    private val routes = ConcurrentHashMap<String, String>()
    private var panel: LibraryPanel? = null
    private val fake = FakePlayer()

    private fun id(n: Int) = n.toString(16).padStart(32, '0')

    /** Records what the panel asks of the player and plays along. */
    private class FakePlayer : MusicPlayback {
        override var state = MusicState()
        override var onChange: (() -> Unit)? = null
        val calls = mutableListOf<String>()
        var released = false

        private fun update(next: MusicState) {
            state = next
            onChange?.invoke()
        }

        override fun play(tracks: List<MusicTrack>, index: Int) {
            calls += "play:${tracks[index].name}:${tracks.size}"
            update(state.copy(tracks = tracks, index = index, playing = true, ended = false))
        }
        override fun toggle() { calls += "toggle"; update(state.copy(playing = !state.playing)) }
        override fun pause() { calls += "pause"; update(state.copy(playing = false)) }
        override fun previous() { calls += "previous"; update(state.copy(index = (state.index - 1).coerceAtLeast(0))) }
        override fun next() { calls += "next"; update(state.copy(index = state.index + 1)) }
        override fun setVolume(percent: Int) { calls += "volume:$percent"; update(state.copy(volume = percent.coerceIn(0, 100))) }
        override fun release() { released = true; update(MusicState(volume = state.volume)) }
        fun finish() = update(state.copy(playing = false, ended = true))
    }

    @Before fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl!!
                val key = if (url.encodedPath == "/Items") "/Items?" + url.queryParameter("includeItemTypes") else url.encodedPath
                val body = routes[key] ?: return MockResponse().setResponseCode(404)
                return MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        account = Account("http://127.0.0.1:${server.port}", userId, "tester", "token", "device")
        routes["/UserItems/Resume"] = """{"Items":[],"TotalRecordCount":0}"""
        routes["/Shows/NextUp"] = """{"Items":[],"TotalRecordCount":0}"""
        routes["/Items/Latest"] = "[]"
    }

    @After fun stop() {
        panel?.close()
        server.shutdown()
    }

    private fun musicLibrary() {
        routes["/UserViews"] = """{"Items":[{"Name":"Music","CollectionType":"music"}]}"""
        routes["/Items?MusicAlbum"] = """{"Items":[
            {"Id":"${id(1)}","Name":"Blue Hour","Type":"MusicAlbum","AlbumArtist":"Nova","ProductionYear":2019},
            {"Id":"${id(2)}","Name":"Red Shift","Type":"MusicAlbum","AlbumArtist":"Orbit"}
        ],"TotalRecordCount":2}"""
        routes["/Items?Audio"] = """{"Items":[
            {"Id":"${id(11)}","Name":"Opening","Artists":["Nova"],"Album":"Blue Hour","RunTimeTicks":1800000000,"IndexNumber":1},
            {"Id":"${id(12)}","Name":"Middle","Artists":["Nova"],"Album":"Blue Hour","RunTimeTicks":2400000000,"IndexNumber":2},
            {"Id":"${id(13)}","Name":"Closing","Artists":["Nova"],"Album":"Blue Hour","RunTimeTicks":1200000000,"IndexNumber":3}
        ]}"""
    }

    private fun open(): LibraryPanel =
        LibraryPanel(activity, account, { _, _ -> }, {}, {}, {}, { _: Context, _: MusicClient -> fake }).also {
            panel = it
            activity.setContentView(it.view)
        }

    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).descendants())
    }

    private fun shown(view: View): Boolean {
        var v: View? = view
        while (v != null) {
            if (v.visibility != View.VISIBLE) return false
            v = v.parent as? View
        }
        return true
    }

    private fun texts() = panel!!.view.descendants().filterIsInstance<TextView>().filter(::shown)
    private fun find(text: String) = texts().firstOrNull { it.text.toString() == text }
    private fun tagged(tag: String) = panel!!.view.findViewWithTag<View>(tag)

    private fun click(text: String) {
        var target: View = find(text) ?: throw AssertionError("No visible \"$text\" in ${texts().map { it.text }.toList()}")
        while (!target.isClickable) target = target.parent as View
        target.performClick()
    }

    private fun waitFor(what: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 6_000_000_000L
        do {
            shadowOf(Looper.getMainLooper()).idle()
            if (condition()) return
            Thread.sleep(15)
        } while (System.nanoTime() < deadline)
        fail("Timed out waiting for $what; visible: ${texts().map { it.text }.toList()}")
    }

    @Test fun musicIsHiddenWithoutAMusicLibrary() {
        routes["/UserViews"] = """{"Items":[{"Name":"Movies","CollectionType":"movies"}]}"""
        open()
        waitFor("home") { find("Your library is ready") != null && server.requestCount >= 4 }
        Thread.sleep(100)
        shadowOf(Looper.getMainLooper()).idle()
        assertNull(find("Music"))
    }

    @Test fun browsesAlbumsPlaysInOrderAndControlsPlayback() {
        musicLibrary()
        val library = open()
        waitFor("music in the rail") { find("Music") != null }
        click("Music")
        waitFor("albums") { find("Blue Hour") != null && find("Red Shift") != null }
        assertTrue(texts().any { it.text == "Nova · 2019" })
        click("Blue Hour")
        waitFor("tracks") { find("Opening") != null && find("Closing") != null }
        assertTrue("album total", texts().any { it.text.startsWith("3 songs  ·  9m") })
        assertNull("no bar before playing", find("Pause"))

        click("Middle")
        assertEquals(listOf("play:Middle:3"), fake.calls)
        waitFor("bar") { find("Pause") != null }
        assertTrue(texts().any { it.text == "Nova  ·  Blue Hour" })
        assertTrue("playing row marked", texts().any { it.text == "▶" })
        assertTrue(tagged("music:next").isEnabled)

        tagged("music:next").performClick()
        assertEquals("Closing", fake.state.current?.name)
        assertFalse("no next after the last song", tagged("music:next").isEnabled)
        tagged("music:previous").performClick()
        tagged("music:toggle").performClick()
        assertTrue(find("Play") != null)
        tagged("music:quieter").performClick()
        assertTrue(find("90%") != null)
        fake.finish()
        assertTrue(find("End of album") != null)

        // Back returns to the albums with the music bar still there.
        library.goBack()
        waitFor("albums again") { find("Red Shift") != null }
        assertTrue(find("End of album") != null)

        library.pauseMusic()
        assertEquals("pause", fake.calls.last())
        tagged("music:stop").performClick()
        assertTrue(fake.released)
        assertNull(find("End of album"))
        assertEquals(View.GONE, (tagged("music:toggle").parent as View).visibility)
    }

    @Test fun closingTheLibraryStopsTheMusic() {
        musicLibrary()
        val library = open()
        waitFor("music in the rail") { find("Music") != null }
        click("Music")
        waitFor("albums") { find("Blue Hour") != null }
        click("Blue Hour")
        waitFor("tracks") { find("Opening") != null }
        click("Opening")
        library.close()
        assertTrue(fake.released)
    }
}
