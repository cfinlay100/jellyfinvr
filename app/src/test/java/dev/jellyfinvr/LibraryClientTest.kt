package dev.jellyfinvr

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress

/** Library browsing additions to [JellyfinClient]: sorting, filtering, collections, playlists, art. */
class LibraryClientTest {
    private val userId = "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d"
    private val seriesId = "0a1b2c3d4e5f60718293a4b5c6d7e8f9"
    private val playlistId = "b1b2c3d4e5f60718293a4b5c6d7e8f90"
    private lateinit var server: MockWebServer
    private lateinit var client: JellyfinClient
    private lateinit var account: Account

    @Before fun start() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        client = JellyfinClient("http://127.0.0.1:${server.port}", "quest-1")
        account = Account(client.server, userId, "alice", "token-1", "quest-1")
    }

    @After fun stop() = server.shutdown()

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun item(n: Int, type: String = "Movie", extra: String = "") =
        """{"Name":"Item $n","Id":"${n.toString(16).padStart(32, '0')}","Type":"$type"$extra}"""

    private fun RecordedRequest.query(name: String) = requestUrl!!.queryParameter(name)

    @Test fun sortAndFilterMapToJellyfinParameters() {
        data class Case(val section: String, val sort: String, val filter: String, val sortBy: String,
                        val order: String, val filters: String?, val types: String)
        val cases = listOf(
            Case("movies", LibrarySort.NAME, LibraryFilter.ALL, "SortName", "Ascending", null, "Movie"),
            Case("movies", LibrarySort.ADDED, LibraryFilter.UNWATCHED, "DateCreated,SortName",
                "Descending,Ascending", "IsUnplayed", "Movie"),
            Case("series", LibrarySort.RELEASED, LibraryFilter.WATCHED, "PremiereDate,ProductionYear,SortName",
                "Descending,Descending,Ascending", "IsPlayed", "Series"),
            Case("series", LibrarySort.RATING, LibraryFilter.FAVORITES, "CommunityRating,SortName",
                "Descending,Ascending", "IsFavorite", "Series"),
            Case("favorites", LibrarySort.NAME, LibraryFilter.UNWATCHED, "SortName", "Ascending",
                "IsFavorite,IsUnplayed", "Movie,Series,Season,Episode"),
            Case("collections", LibrarySort.NAME, LibraryFilter.ALL, "SortName", "Ascending", null, "BoxSet"),
            Case("playlists", LibrarySort.ADDED, LibraryFilter.ALL, "DateCreated,SortName",
                "Descending,Ascending", null, "Playlist"),
        )
        for (case in cases) {
            server.enqueue(json("""{"Items":[${item(1)}],"TotalRecordCount":1}"""))
            client.page(account, case.section, sort = case.sort, filter = case.filter)
            val sent = server.takeRequest()
            val name = "${case.section}/${case.sort}/${case.filter}"
            assertEquals(name, "/Items", sent.requestUrl!!.encodedPath)
            assertEquals(name, case.sortBy, sent.query("sortBy"))
            assertEquals(name, case.order, sent.query("sortOrder"))
            assertEquals(name, case.filters, sent.query("filters"))
            assertEquals(name, case.types, sent.query("includeItemTypes"))
            assertEquals(name, "true", sent.query("recursive"))
        }
        assertThrows(IllegalArgumentException::class.java) { client.page(account, "movies", sort = "random") }
        assertThrows(IllegalArgumentException::class.java) { client.page(account, "movies", filter = "x") }
        assertEquals(cases.size, server.requestCount)
    }

    @Test fun playlistEntriesUseThePlaylistRouteAndDropNonVideo() {
        server.enqueue(json("""{"Items":[${item(1, "Episode")},${item(2, "Audio", ",\"MediaType\":\"Audio\"")},
            ${item(3, "Movie")},${item(4, "Photo")}],"TotalRecordCount":4}"""))
        val page = client.page(account, "playlist", playlistId, start = 0, limit = 4)
        assertEquals(listOf("Item 1", "Item 3"), page.items.map { it.name })
        assertFalse(page.more)
        val sent = server.takeRequest()
        assertEquals("/Playlists/$playlistId/Items", sent.requestUrl!!.encodedPath)
        assertNull(sent.query("parentId"))
        assertEquals(userId, sent.query("userId"))
        assertThrows(IllegalArgumentException::class.java) { client.page(account, "playlist") }
        assertThrows(IllegalArgumentException::class.java) { client.page(account, "playlist", "../Users") }
    }

    @Test fun playlistsListSkipsMusicPlaylistsAndLabelsContainers() {
        server.enqueue(json("""{"Items":[${item(1, "Playlist", ",\"MediaType\":\"Video\"")},
            ${item(2, "Playlist", ",\"MediaType\":\"Audio\"")},${item(3, "BoxSet")},${item(4, "MusicAlbum")}]}"""))
        val titles = client.list(account, "playlists")
        assertEquals(listOf("Item 1" to "Playlist", "Item 3" to "Collection"), titles.map { it.name to it.subtitle })
    }

    @Test fun moreFollowsTotalCountEvenWhenItemsAreFiltered() {
        val items = (1..24).joinToString(",") { item(it, if (it == 5) "Audio" else "Movie") }
        server.enqueue(json("""{"Items":[$items],"TotalRecordCount":30}"""))
        val first = client.page(account, "movies", start = 0, limit = 24)
        assertEquals(23, first.items.size)
        assertTrue("a filtered page still has a next page", first.more)
        server.enqueue(json("""{"Items":[${(25..30).joinToString(",") { item(it) }}],"TotalRecordCount":30}"""))
        assertFalse(client.page(account, "movies", start = 24, limit = 24).more)
        // Without a total, a full page means there may be more.
        server.enqueue(json("""{"Items":[${item(1)},${item(2)}]}"""))
        assertTrue(client.page(account, "next", limit = 2).more)
        server.enqueue(json("[${item(1)},${item(2)},${item(3)}]"))
        assertTrue(client.page(account, "latest", start = 1, limit = 2).more)
        server.enqueue(json("[${item(1)}]"))
        assertFalse(client.page(account, "latest", start = 0, limit = 2).more)
    }

    @Test fun episodesAndSeasonsCarryTheSeriesPoster() {
        server.enqueue(json("""{"Items":[
            ${item(1, "Episode", ",\"SeriesId\":\"$seriesId\",\"SeriesPrimaryImageTag\":\"seriestag\",\"ImageTags\":{\"Primary\":\"still\"}")},
            ${item(2, "Season", ",\"ParentPrimaryImageItemId\":\"$seriesId\",\"ParentPrimaryImageTag\":\"parenttag\"")},
            ${item(3, "Episode", ",\"SeriesId\":\"../x\",\"SeriesPrimaryImageTag\":\"bad\"")}]}"""))
        val (episode, season, unsafe) = client.list(account, "next")
        assertEquals("still", episode.imageTag)
        assertEquals(seriesId to "seriestag", episode.posterId to episode.posterTag)
        assertEquals(seriesId to "parenttag", season.posterId to season.posterTag)
        assertNull("invalid parent IDs are ignored", unsafe.posterId)
    }

    @Test fun imageFallsBackToThePosterThenNothing() {
        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
        val episodeId = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
        val bare = Title(episodeId, "", "Episode", "", null, 0, 0, false, false, "")
        assertNull(client.image(account, bare))
        assertEquals(0, server.requestCount)
        server.enqueue(MockResponse().setBody(Buffer().write(png)))
        assertArrayEquals(png, client.image(account, bare.copy(posterId = seriesId, posterTag = "poster")))
        val sent = server.takeRequest()
        assertEquals("/Items/$seriesId/Images/Primary", sent.requestUrl!!.encodedPath)
        assertEquals("poster", sent.query("tag"))
        assertThrows(IllegalArgumentException::class.java) { client.image(account, "../x", "tag") }
    }

    @Test fun membershipRulesDropChangedTitles() {
        val title = Title(seriesId, "A", "Movie", "", null, 5_000, 10_000, false, true, "")
        assertTrue(LibrarySections.keeps("favorites", LibraryFilter.ALL, title))
        assertFalse(LibrarySections.keeps("favorites", LibraryFilter.ALL, title.copy(favorite = false)))
        assertFalse(LibrarySections.keeps("resume", LibraryFilter.ALL, title.copy(played = true, resumeMs = 0)))
        assertFalse(LibrarySections.keeps("next", LibraryFilter.ALL, title.copy(played = true)))
        assertFalse(LibrarySections.keeps("movies", LibraryFilter.UNWATCHED, title.copy(played = true)))
        assertTrue(LibrarySections.keeps("movies", LibraryFilter.ALL, title.copy(played = true)))
        assertFalse(LibrarySections.keeps("series", LibraryFilter.FAVORITES, title.copy(favorite = false)))
        assertTrue(LibrarySections.sortable("collections"))
        assertFalse(LibrarySections.sortable("children"))
        assertTrue(LibrarySections.filters("favorites").none { it.first == LibraryFilter.FAVORITES })
    }
}
