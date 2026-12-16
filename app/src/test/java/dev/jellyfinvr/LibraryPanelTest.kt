package dev.jellyfinvr

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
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
import org.junit.Assert.assertNotNull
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
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList

/** Drives [LibraryPanel] against a scripted Jellyfin server. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w1200dp-h720dp-mdpi")
class LibraryPanelTest {
    private val activity = Robolectric.buildActivity(Activity::class.java).setup().get()
    private val userId = "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d"
    private val seriesId = "5e000000000000000000000000000001"
    private lateinit var server: MockWebServer
    private lateinit var account: Account
    private val sent = CopyOnWriteArrayList<RecordedRequest>()
    /** Response bodies by path; a value of a status code string ("500") answers with that status. */
    private val routes = ConcurrentHashMap<String, () -> String>()
    private var panel: LibraryPanel? = null

    private fun id(n: Int) = n.toString(16).padStart(32, '0')

    private fun item(n: Int, name: String, type: String = "Movie", extra: String = "") =
        """{"Name":"$name","Id":"${id(n)}","Type":"$type","ProductionYear":2020$extra}"""

    private fun items(vararg list: String, total: Int = list.size) =
        """{"Items":[${list.joinToString(",")}],"TotalRecordCount":$total}"""

    @Before fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                sent += request
                val path = request.requestUrl!!.encodedPath
                if (path.endsWith("/Images/Primary")) return MockResponse().setResponseCode(404)
                if (request.method != "GET") return MockResponse().setResponseCode(204)
                val key = when {
                    path == "/Items" -> "/Items?" + (request.requestUrl!!.queryParameter("includeItemTypes") ?: "parent")
                    else -> path
                }
                val body = routes[key]?.invoke() ?: return MockResponse().setResponseCode(404)
                return if (body.all { it.isDigit() }) MockResponse().setResponseCode(body.toInt())
                else MockResponse().setHeader("Content-Type", "application/json").setBody(body)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        account = Account("http://127.0.0.1:${server.port}", userId, "tester", "token", "device")
    }

    @After fun stop() {
        panel?.close()
        server.shutdown()
    }

    private fun open(onPlay: (Title, Boolean) -> Unit = { _, _ -> }, onExpired: () -> Unit = {}): LibraryPanel =
        LibraryPanel(activity, account, onPlay, {}, {}, onExpired).also {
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

    private fun requests(path: String) = sent.filter { it.requestUrl!!.encodedPath == path }

    private fun snapshot(name: String) {
        val view = panel!!.view
        view.measure(View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(720, View.MeasureSpec.EXACTLY))
        view.layout(0, 0, 1200, 720)
        val image = Bitmap.createBitmap(1200, 720, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        val output = File("build/reports/panels/$name.png")
        requireNotNull(output.parentFile).mkdirs()
        output.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }

    private fun homeRoutes() {
        routes["/UserItems/Resume"] = { items(item(1, "Signal", extra = ""","RunTimeTicks":60000000000,"UserData":{"PlaybackPositionTicks":12000000000}""")) }
        routes["/Shows/NextUp"] = { items(item(2, "Harbour Lights", "Episode",
            ""","SeriesName":"Harbour","SeriesId":"$seriesId","SeriesPrimaryImageTag":"poster","ParentIndexNumber":1,"IndexNumber":2""")) }
        routes["/Items/Latest"] = { "[${item(3, "Fresh Arrival")},${item(4, "Album", "MusicAlbum")}]" }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun homeShowsThreeShelvesWithPosterFallback() {
        homeRoutes()
        open()
        waitFor("home shelves") { find("Signal") != null && find("Harbour Lights") != null && find("Fresh Arrival") != null }
        snapshot("library-home")
        for (shelf in listOf("Continue watching", "Next up", "Recently added", "Movies", "Collections", "Playlists")) {
            assertTrue("$shelf is listed", texts().any { it.text == shelf })
        }
        assertNull("music never reaches the shelves", find("Album"))
        // The episode on a poster shelf asks for its series poster, not a giant placeholder glyph.
        waitFor("series poster request") { requests("/Items/$seriesId/Images/Primary").isNotEmpty() }
        assertNull(find("J"))
        assertTrue(texts().any { it.text == "Harbour · S1:E2" })
        // See all opens the full section with paging.
        click("See all  ›")
        waitFor("continue watching grid") { find("Page 1") != null && find("Signal") != null }
        assertTrue("heading", texts().any { it.text == "Continue watching" && it.textSize > 28f })
    }

    @Test fun homeActionsResumeTheFilmOrStartTheNextEpisodeDirectly() {
        homeRoutes()
        val plays = mutableListOf<Pair<String, Boolean>>()
        open(onPlay = { title, resume -> plays.add(title.name to resume) })
        waitFor("home actions") { find("Resume") != null && find("Play") != null }
        assertNotNull(find("1h 20m left"))
        click("Resume")
        click("Play")
        assertEquals(listOf("Signal" to true, "Harbour Lights" to false), plays)
    }

    @Test fun homeHandlesEmptyAndFailingShelves() {
        routes["/UserItems/Resume"] = { "500" }
        routes["/Shows/NextUp"] = { items() }
        routes["/Items/Latest"] = { "[${item(3, "Fresh Arrival")}]" }
        open()
        waitFor("partial home") { find("Fresh Arrival") != null && find("Couldn’t load continue watching.") != null &&
            texts().none { it.text.startsWith("Loading") } }
        assertNull("an empty shelf is hidden", find("Next up"))
        routes["/UserItems/Resume"] = { items(item(1, "Signal")) }
        click("Try again")
        waitFor("shelf retry") { find("Signal") != null }
        assertNull(find("Couldn’t load continue watching."))

        routes["/UserItems/Resume"] = { items() }
        routes["/Items/Latest"] = { "[]" }
        click("Refresh")
        waitFor("welcome state") { find("Your library is ready") != null }
        routes["/Items?Movie"] = { items(item(5, "Arrival")) }
        click("Browse movies")
        waitFor("movies") { find("Arrival") != null }

        routes["/UserItems/Resume"] = { "500" }
        routes["/Shows/NextUp"] = { "503" }
        routes["/Items/Latest"] = { "502" }
        click("Home")
        waitFor("all shelves failed") { find("Couldn’t load your library") != null }
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun moviesSortFilterAndPage() {
        homeRoutes()
        routes["/Items?Movie"] = {
            val last = sent.last { it.requestUrl!!.queryParameter("includeItemTypes") == "Movie" }
            val start = last.requestUrl!!.queryParameter("startIndex")!!.toInt()
            val count = if (start == 0) 24 else 3
            items(*Array(count) { item(100 + start + it, "Movie ${start + it + 1}") }, total = 27)
        }
        open()
        waitFor("home") { find("Signal") != null }
        click("Movies")
        waitFor("movies page") { find("Movie 1") != null }
        snapshot("library-movies")
        click("Unwatched")
        waitFor("filtered request") { sent.any { it.requestUrl!!.queryParameter("filters") == "IsUnplayed" } }
        click("Date added")
        waitFor("sorted request") {
            sent.any { it.requestUrl!!.queryParameter("sortBy") == "DateCreated,SortName" &&
                it.requestUrl!!.queryParameter("filters") == "IsUnplayed" }
        }
        waitFor("grid") { find("Movie 1") != null }
        click("Next  ›")
        waitFor("second page") { find("Movie 25") != null && find("Page 2") != null }
        assertEquals("24", sent.last { it.requestUrl!!.queryParameter("includeItemTypes") == "Movie" }
            .requestUrl!!.queryParameter("startIndex"))
        assertFalse(texts().first { it.text == "Next  ›" }.isEnabled)
        // Sort and filter are remembered per section.
        routes["/Items?Series"] = { items() }
        click("Series")
        waitFor("series empty") { find("Nothing here yet") != null }
        click("Movies")
        waitFor("movies again") { find("Movie 25") != null }
        assertTrue(texts().first { it.text == "Unwatched" }.isSelected)
    }

    @Test fun unfavoritingRemovesTheTitleAndRefreshesFavorites() {
        homeRoutes()
        var favorite = true
        routes["/Items?Movie,Series,Season,Episode"] = {
            if (favorite) items(item(7, "Kept", extra = ""","UserData":{"IsFavorite":true}"""),
                item(8, "Dropped", extra = ""","UserData":{"IsFavorite":true}"""))
            else items(item(7, "Kept", extra = ""","UserData":{"IsFavorite":true}"""))
        }
        open()
        waitFor("home") { find("Signal") != null }
        click("Favorites")
        waitFor("favorites") { find("Dropped") != null }
        click("Dropped")
        waitFor("details") { find("♥  Favorited") != null }
        favorite = false
        click("♥  Favorited")
        waitFor("saved") { find("♡  Favorite") != null }
        assertEquals("DELETE", sent.last { it.requestUrl!!.encodedPath.startsWith("/UserFavoriteItems") }.method)
        val loads = requests("/Items").size
        click("‹  Library")
        waitFor("fresh favorites") { requests("/Items").size > loads && find("Kept") != null }
        assertNull("stale title is gone", find("Dropped"))
    }

    @Test fun watchingFromHomeDropsContinueWatchingTile() {
        homeRoutes()
        open()
        waitFor("home") { find("Signal") != null }
        click("Signal")
        waitFor("details") { find("Mark watched") != null }
        routes["/UserItems/Resume"] = { items() }
        click("Mark watched")
        waitFor("saved") { find("✓  Watched") != null }
        assertEquals("POST", sent.last { it.requestUrl!!.encodedPath.startsWith("/UserPlayedItems") }.method)
        click("‹  Library")
        waitFor("home without Signal") { find("Fresh Arrival") != null && find("Signal") == null }
        assertTrue("empty shelf hidden", texts().none { it.text == "Continue watching" && it.textSize == 21f })
    }

    @Test fun collectionsAndPlaylistsNavigate() {
        homeRoutes()
        val playlist = 40
        routes["/Items?BoxSet"] = { items(item(30, "Space Saga", "BoxSet")) }
        routes["/Items?Playlist"] = { items(item(playlist, "Road Trip", "Playlist", ""","MediaType":"Video""""),
            item(41, "Gym Mix", "Playlist", ""","MediaType":"Audio"""")) }
        routes["/Items?parent"] = { items(item(31, "Saga Part I"), item(32, "Saga Soundtrack", "MusicAlbum")) }
        routes["/Playlists/${id(playlist)}/Items"] = { items(item(42, "Pilot", "Episode"), item(43, "Track", "Audio")) }
        var played: Title? = null
        open(onPlay = { title, _ -> played = title })
        waitFor("home") { find("Signal") != null }

        click("Collections")
        waitFor("collections") { find("Space Saga") != null }
        click("Space Saga")
        click("Browse titles")
        waitFor("collection titles") { find("Saga Part I") != null }
        assertNull(find("Saga Soundtrack"))
        assertEquals(id(30), sent.last { it.requestUrl!!.queryParameter("parentId") != null }
            .requestUrl!!.queryParameter("parentId"))
        click("‹  Back")
        waitFor("back to collections") { find("Space Saga") != null }

        click("Playlists")
        waitFor("playlists") { find("Road Trip") != null }
        assertNull("audio playlists are hidden", find("Gym Mix"))
        click("Road Trip")
        click("Browse titles")
        waitFor("playlist entries") { find("Pilot") != null }
        assertNull(find("Track"))
        click("Pilot")
        click("Play now")
        assertEquals(id(42), played?.id)
    }

    @Test fun expiredSessionReportsOnce() {
        routes["/UserItems/Resume"] = { "401" }
        routes["/Shows/NextUp"] = { "401" }
        routes["/Items/Latest"] = { "401" }
        var expired = 0
        open(onExpired = { expired++ })
        waitFor("expiry") { expired > 0 && sent.size >= 1 }
        Thread.sleep(200)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(1, expired)
        assertNotNull(panel)
    }
}
