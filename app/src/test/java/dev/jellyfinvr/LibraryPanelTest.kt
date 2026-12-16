package dev.jellyfinvr

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.os.SystemClock
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ScrollView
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
import org.junit.Assert.assertSame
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
                    path == "/Items" && request.requestUrl!!.queryParameter("ids") != null -> "/Items?ids"
                    path == "/Items" && request.requestUrl!!.queryParameter("genreIds") != null -> "/Items?genre"
                    path == "/Items" && request.requestUrl!!.queryParameter("personIds") != null -> "/Items?person"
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
        click("See all  ›")
        waitFor("continue watching grid") { find("Page 1") != null && find("Signal") != null }
        click("Signal")
        waitFor("details") { find("Mark watched") != null }
        routes["/UserItems/Resume"] = { items() }
        click("Mark watched")
        waitFor("saved") { find("✓  Watched") != null }
        assertEquals("POST", sent.last { it.requestUrl!!.encodedPath.startsWith("/UserPlayedItems") }.method)
        panel!!.goBack()
        panel!!.goBack()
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

    private fun press(vararg keys: Int) = keys.forEach {
        assertTrue("key $it handled", panel!!.navigate(it))
        shadowOf(Looper.getMainLooper()).idle()
    }

    private fun focusTag() = panel!!.focusedView?.tag?.toString()

    private fun pressUntil(key: Int, what: String, tries: Int = 12, condition: () -> Boolean) {
        repeat(tries) {
            if (condition()) return
            press(key)
        }
        assertTrue("$what; focus is ${focusTag()}", condition())
    }

    private fun laidOut(text: String) = (find(text)?.width ?: 0) > 0

    private fun visibleIn(view: View, area: View): Boolean {
        val a = IntArray(2).also(view::getLocationInWindow)
        val b = IntArray(2).also(area::getLocationInWindow)
        return a[1] >= b[1] && a[1] + view.height <= b[1] + area.height
    }

    @Test fun stickBrowsesHomeDetailsAndReturnsToTheCard() {
        homeRoutes()
        val plays = mutableListOf<String>()
        open(onPlay = { title, _ -> plays += title.name })
        waitFor("home laid out") { laidOut("Signal") && laidOut("Fresh Arrival") && laidOut("Harbour Lights") }
        assertNotNull(find("Hold grip to move · Stick to browse · A or X to select"))
        assertNull("no highlight before the stick is used", panel!!.focusedView)

        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("first press shows the first card", "title:${id(1)}", focusTag())
        assertNotNull("highlight is drawn", panel!!.focusedView!!.foreground)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("Signal"), plays)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("next shelf", "title:${id(2)}", focusTag())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("Signal", "Harbour Lights"), plays)
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertTrue("left reaches the menu", focusTag()!!.startsWith("nav:"))
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertFalse(focusTag()!!.startsWith("nav:"))
        pressUntil(KeyEvent.KEYCODE_DPAD_DOWN, "reach Fresh Arrival") { focusTag() == "title:${id(3)}" }

        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("details focus") { focusTag() == "detail:primary" }
        assertNotNull(find("Play now"))
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("detail:favorite", focusTag())
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("detail:watched", focusTag())
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("saved") { find("✓  Watched") != null }
        waitFor("focus kept on the rebuilt button") { focusTag() == "detail:watched" && panel!!.focusedView!!.isEnabled }
        repeat(4) {
            press(KeyEvent.KEYCODE_DPAD_LEFT)
            assertFalse("cards under the details are never focused", focusTag()!!.startsWith("title:"))
        }
        pressUntil(KeyEvent.KEYCODE_DPAD_RIGHT, "back to the details") { focusTag()!!.startsWith("detail:") }
        pressUntil(KeyEvent.KEYCODE_DPAD_UP, "reach Library") { focusTag() == "detail:back" }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("focus returns to the card") { find("Play now") == null && focusTag() == "title:${id(3)}" }
        pressUntil(KeyEvent.KEYCODE_DPAD_UP, "reach Signal") { focusTag() == "title:${id(1)}" }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertEquals(listOf("Signal", "Harbour Lights", "Signal"), plays)
    }

    @Test fun stickScrollsTheGridReachesPagingAndYieldsToThePointer() {
        homeRoutes()
        routes["/Items?Movie"] = {
            val last = sent.last { it.requestUrl!!.queryParameter("includeItemTypes") == "Movie" }
            val start = last.requestUrl!!.queryParameter("startIndex")!!.toInt()
            val count = if (start == 0) 24 else 3
            items(*Array(count) { item(100 + start + it, "Movie ${start + it + 1}") }, total = 27)
        }
        open()
        waitFor("home") { laidOut("Signal") }
        click("Movies")
        waitFor("movies laid out") { laidOut("Movie 1") }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("title:${id(100)}", focusTag())
        val scroll = generateSequence(panel!!.focusedView!!.parent as View?) { it.parent as? View }
            .filterIsInstance<ScrollView>().first()
        repeat(3) {
            press(KeyEvent.KEYCODE_DPAD_DOWN)
            assertTrue("focused row scrolls into view", visibleIn(panel!!.focusedView!!, scroll))
        }
        assertEquals("straight down the first column", "title:${id(112)}", focusTag())
        assertTrue(scroll.scrollY > 0)
        press(KeyEvent.KEYCODE_DPAD_RIGHT)
        assertEquals("title:${id(113)}", focusTag())
        pressUntil(KeyEvent.KEYCODE_DPAD_DOWN, "reach Next") { find("Next  ›") === panel!!.focusedView }
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        waitFor("second page") { find("Movie 25") != null && find("Page 2") != null }

        val loads = requests("/Items").size
        val now = SystemClock.uptimeMillis()
        val touch = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 600f, 300f, 0)
        panel!!.view.dispatchTouchEvent(touch)
        touch.recycle()
        assertNull("the pointer hides the highlight", panel!!.focusedView)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertNotNull("centre only shows the highlight again", panel!!.focusedView)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("nothing hidden was activated", loads, requests("/Items").size)
        pressUntil(KeyEvent.KEYCODE_DPAD_LEFT, "reach the menu") {
            focusTag()?.let { it.startsWith("nav:") || it.startsWith("rail:") } == true
        }
    }

    @Test fun stickLeavesTypingToTheSearchField() {
        homeRoutes()
        open()
        waitFor("home") { laidOut("Signal") }
        click("Search library")
        val field = panel!!.view.descendants().filterIsInstance<EditText>().first()
        waitFor("search laid out") { field.width > 0 }
        field.requestFocus()
        field.setText("Arr")
        for (key in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_CENTER)) {
            assertFalse("key $key stays with the field", panel!!.navigate(key))
        }
        assertTrue(field.isFocused)
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertFalse("down leaves the field", field.isFocused)
        assertEquals("Arr", field.text.toString())
        assertNotNull(panel!!.focusedView)
        pressUntil(KeyEvent.KEYCODE_DPAD_UP, "reach Refresh") { focusTag() == "header:refresh" }
        press(KeyEvent.KEYCODE_DPAD_DOWN)
        assertEquals("search:go", focusTag())
        press(KeyEvent.KEYCODE_DPAD_LEFT)
        assertSame(field, panel!!.focusedView)
        press(KeyEvent.KEYCODE_DPAD_CENTER)
        assertTrue("centre starts typing", field.isFocused)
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

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun detailsShowGenresCastAndTrailerAndBrowseByThem() {
        homeRoutes()
        val genre = "9a000000000000000000000000000001"
        val actor = "9b000000000000000000000000000001"
        routes["/Movies/Recommendations"] = { """[{"Items":[${item(6, "Quiet Orbit")}]}]""" }
        routes["/Items?ids"] = { items("""{"Id":"${id(3)}","Name":"Fresh Arrival","Type":"Movie","Taglines":["Nothing stays new."],
            "GenreItems":[{"Name":"Drama","Id":"$genre"}],
            "People":[{"Name":"Ada Vale","Id":"$actor","Role":"Pilot","Type":"Actor"}],
            "MediaSources":[{"Id":"a"},{"Id":"b"}]}""") }
        routes["/Items/${id(3)}/LocalTrailers"] = { "[${item(9, "Fresh Arrival trailer", "Trailer")}]" }
        routes["/Items?genre"] = { items(item(7, "Rain Hall")) }
        routes["/Items?person"] = { items(item(8, "Ada's Other Film")) }
        val plays = mutableListOf<String>()
        open(onPlay = { title, _ -> plays += title.name })
        waitFor("suggestions") { find("Suggested for you") != null && find("Quiet Orbit") != null }

        click("Fresh Arrival")
        waitFor("details facts") { find("Nothing stays new.") != null && find("Drama") != null && find("▶  Trailer") != null }
        assertNotNull(find("Ada Vale\nPilot"))
        assertNotNull(find("2 versions available. Playback uses the server's default."))
        snapshot("library-details-facts")
        click("▶  Trailer")
        assertEquals(listOf("Fresh Arrival trailer"), plays)

        click("Drama")
        waitFor("genre grid") { find("Rain Hall") != null }
        assertTrue(texts().any { it.text == "Drama" && it.textSize > 28f })
        click("‹  Back")
        waitFor("back to home") { find("Quiet Orbit") != null }

        click("Fresh Arrival")
        waitFor("cached details") { find("Ada Vale\nPilot") != null }
        assertEquals("details are fetched once", 1, requests("/Items").count { it.requestUrl!!.queryParameter("ids") != null })
        click("Ada Vale\nPilot")
        waitFor("person grid") { find("Ada's Other Film") != null }
    }

    @Test fun missingSuggestionsStayHidden() {
        homeRoutes()
        open()
        waitFor("home") { find("Fresh Arrival") != null && texts().none { it.text.startsWith("Loading") } }
        assertNull(find("Suggested for you"))
        assertNull(find("Couldn’t load suggested for you."))
    }

    private fun details(trailers: String) = items("""{"Id":"${id(3)}","Name":"Fresh Arrival","Type":"Movie",
        "Taglines":["Nothing stays new."],"RemoteTrailers":$trailers}""")

    @Test fun aTrailerOnTheServerIsPreferredOverALink() {
        homeRoutes()
        routes["/Items?ids"] = { details("""[{"Url":"https://www.youtube.com/watch?v=dQw4w9WgXcQ"}]""") }
        routes["/Items/${id(3)}/LocalTrailers"] = { "[${item(9, "Fresh Arrival trailer", "Trailer")}]" }
        val plays = mutableListOf<String>()
        open(onPlay = { title, _ -> plays += title.name })
        waitFor("home") { find("Fresh Arrival") != null }
        click("Fresh Arrival")
        waitFor("local trailer") { find("▶  Trailer") != null }
        assertNull(find("Trailer on YouTube  ↗"))
        click("▶  Trailer")
        assertEquals(listOf("Fresh Arrival trailer"), plays)
        assertNull(shadowOf(activity).nextStartedActivity)
    }

    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    @Test fun withoutALocalTrailerALinkOpensTheBrowser() {
        homeRoutes()
        routes["/Items?ids"] = { details("""[{"Url":"intent://x#Intent;end"},{"Url":"http://youtu.be/dQw4w9WgXcQ?api_key=leak"}]""") }
        routes["/Items/${id(3)}/LocalTrailers"] = { "[]" }
        val plays = mutableListOf<String>()
        open(onPlay = { title, _ -> plays += title.name })
        waitFor("home") { find("Fresh Arrival") != null }
        click("Fresh Arrival")
        waitFor("trailer link") { find("Trailer on YouTube  ↗") != null }
        assertNull(find("▶  Trailer"))
        assertEquals("Opens the YouTube trailer in the browser", find("Trailer on YouTube  ↗")!!.contentDescription)
        snapshot("library-details-trailer-link")
        click("Trailer on YouTube  ↗")
        val started = shadowOf(activity).nextStartedActivity
        assertEquals(android.content.Intent.ACTION_VIEW, started.action)
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", started.dataString)
        assertTrue(started.hasCategory(android.content.Intent.CATEGORY_BROWSABLE))
        assertEquals(emptyList<String>(), plays)
        assertFalse(sent.any { it.requestUrl.toString().contains("youtube") })
    }

    @Test fun aFailedLocalLookupStillOffersTheLink() {
        homeRoutes()
        routes["/Items?ids"] = { details("""[{"Url":"https://vimeo.com/76979871"}]""") }
        routes["/Items/${id(3)}/LocalTrailers"] = { "500" }
        open()
        waitFor("home") { find("Fresh Arrival") != null }
        click("Fresh Arrival")
        waitFor("trailer link") { find("Trailer on Vimeo  ↗") != null }
    }

    @Test fun unsafeOrMissingLinksShowNoTrailer() {
        homeRoutes()
        routes["/Items?ids"] = { details("""[{"Url":"javascript:alert(1)"},{"Url":"https://evil.example/watch?v=dQw4w9WgXcQ"},
            {"Url":"https://user:pw@www.youtube.com/watch?v=dQw4w9WgXcQ"},{"Name":"x"},"https://youtu.be/dQw4w9WgXcQ",7]""") }
        routes["/Items/${id(3)}/LocalTrailers"] = { "[]" }
        routes["/Items/Latest"] = { "[${item(3, "Fresh Arrival")},${item(5, "Late Arrival")}]" }
        open()
        waitFor("home") { find("Fresh Arrival") != null }
        click("Fresh Arrival")
        waitFor("tagline") { find("Nothing stays new.") != null }
        assertTrue(texts().none { it.text.contains("Trailer") })

        click("‹  Library")
        routes["/Items?ids"] = { details("\"not a list\"") }
        click("Late Arrival")
        waitFor("other details") { find("Nothing stays new.") != null }
        assertTrue(texts().none { it.text.contains("Trailer") })
    }

    @Test fun aLinkNoAppCanOpenIsReportedAndWithdrawn() {
        homeRoutes()
        routes["/Items?ids"] = { details("""[{"Url":"https://www.youtube.com/watch?v=dQw4w9WgXcQ"}]""") }
        routes["/Items/${id(3)}/LocalTrailers"] = { "[]" }
        shadowOf(activity.application).checkActivities(true)
        open()
        waitFor("home") { find("Fresh Arrival") != null }
        click("Fresh Arrival")
        waitFor("trailer link") { find("Trailer on YouTube  ↗") != null }
        click("Trailer on YouTube  ↗")
        waitFor("failure message") { find("Couldn’t open the YouTube trailer. No browser is available.") != null }
        waitFor("details again") { find("Nothing stays new.") != null }
        assertNull(find("Trailer on YouTube  ↗"))
        assertNull(shadowOf(activity).nextStartedActivity)

        // It stays withdrawn when the details open again.
        click("‹  Library")
        click("Fresh Arrival")
        waitFor("reopened details") { find("Nothing stays new.") != null }
        assertNull(find("Trailer on YouTube  ↗"))
    }

    @Test fun detailsRetryAFailedTrailerLookupAndReportExpiry() {
        homeRoutes()
        routes["/Items?ids"] = { items("""{"Id":"${id(3)}","Name":"Fresh Arrival","Type":"Movie","Taglines":["Nothing stays new."]}""") }
        routes["/Items/${id(3)}/LocalTrailers"] = { "500" }
        routes["/Items/Latest"] = { "[${item(3, "Fresh Arrival")},${item(5, "Late Arrival")}]" }
        var expired = 0
        open(onExpired = { expired++ })
        waitFor("home") { find("Fresh Arrival") != null }
        click("Fresh Arrival")
        waitFor("tagline") { find("Nothing stays new.") != null }
        assertNull(find("▶  Trailer"))

        // Reopening tries the trailer again.
        routes["/Items/${id(3)}/LocalTrailers"] = { "[${item(9, "Fresh Arrival trailer", "Trailer")}]" }
        click("‹  Library")
        click("Fresh Arrival")
        waitFor("trailer after retry") { find("▶  Trailer") != null }

        // A revoked session while details load sends the viewer to sign in.
        click("‹  Library")
        routes["/Items?ids"] = { "401" }
        click("Late Arrival")
        waitFor("expiry from details") { expired == 1 }
    }
}
