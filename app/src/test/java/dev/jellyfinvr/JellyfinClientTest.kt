package dev.jellyfinvr

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

class JellyfinClientTest {
    private val userId = "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d"
    private val token = "3f6c1a9e2b8d4f7a0c5e1b9d2a6f8c40"
    private val deviceId = "quest-0f1e2d3c"
    private val episodeId = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
    private val seriesId = "0a1b2c3d4e5f60718293a4b5c6d7e8f9"
    private lateinit var server: MockWebServer
    private lateinit var base: String
    private lateinit var client: JellyfinClient
    private lateinit var account: Account

    @Before fun start() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        base = "http://127.0.0.1:${server.port}/jellyfin"
        client = JellyfinClient(base, deviceId)
        account = Account(client.server, userId, "alice", token, deviceId)
    }

    @After fun stop() = server.shutdown()

    private fun json(body: String, code: Int = 200) =
        MockResponse().setResponseCode(code).setHeader("Content-Type", "application/json; charset=utf-8").setBody(body)

    private fun authResult(accessToken: String = token) = json(
        """
        {"User":{"Name":"alice","ServerId":"f00dbabef00dbabef00dbabef00dbabe","Id":"$userId",
          "HasPassword":true,"Policy":{"IsAdministrator":false}},
         "SessionInfo":{"Id":"9e8d7c6b5a4f3e2d1c0b9a8f7e6d5c4b","UserId":"$userId","Client":"JellyfinVR",
          "DeviceId":"$deviceId","DeviceName":"Quest","ApplicationVersion":"0.1"},
         "AccessToken":"$accessToken","ServerId":"f00dbabef00dbabef00dbabef00dbabe"}
        """.trimIndent(),
    )

    private val episode = """
        {"Name":"The Long Night","ServerId":"f00dbabef00dbabef00dbabef00dbabe","Id":"$episodeId",
         "Overview":"Snow falls.","RunTimeTicks":36000000000,"ProductionYear":2019,"IndexNumber":3,
         "ParentIndexNumber":8,"IsFolder":false,"Type":"Episode","SeriesName":"Kingdoms","SeriesId":"$seriesId",
         "SeasonId":"1a1b2c3d4e5f60718293a4b5c6d7e8f9",
         "UserData":{"PlaybackPositionTicks":12345670000,"PlayCount":0,"IsFavorite":true,"Played":false,
           "Key":"x","ItemId":"$episodeId"},
         "ImageTags":{"Primary":"8a2b7c9d1e3f"},"BackdropImageTags":[],"MediaType":"Video"}
    """.trimIndent()

    private fun page(vararg items: String) = json("""{"Items":[${items.joinToString(",")}],"TotalRecordCount":${items.size},"StartIndex":0}""")

    private fun RecordedRequest.query(name: String) = requestUrl!!.queryParameter(name)

    private fun RecordedRequest.authorization() = getHeader("Authorization")!!

    private fun failure(block: () -> Unit): String =
        assertThrows(IOException::class.java) { block() }.message!!

    @Test fun normalizesAndRestrictsServerAddresses() {
        assertEquals("https://media.example.com/jellyfin",
            JellyfinClient("  HTTPS://Media.Example.COM:443/jellyfin/ ", deviceId).server)
        assertEquals("https://media.example.com", JellyfinClient("https://media.example.com/", deviceId).server)
        assertEquals("https://media.example.com:8920/jf",
            JellyfinClient("https://media.example.com:8920/jf/web/#/home.html", deviceId).server)
        assertEquals("http://127.0.0.1:8096", JellyfinClient("http://127.0.0.1:8096/web/index.html", deviceId).server)
        // Restoring a stored account keeps the same address.
        assertEquals(client.server, JellyfinClient(client.server, deviceId).server)
        for (bad in listOf(
            "http://media.example.com", "http://localhost:8096", "http://192.168.1.5:8096", "http://[::1]:8096",
            "https://user:pass@media.example.com", "https://media.example.com/?api_key=x", "ftp://media.example.com",
            "media.example.com", "",
        )) {
            assertThrows(bad, IllegalArgumentException::class.java) { JellyfinClient(bad, deviceId) }
        }
        assertThrows(IllegalArgumentException::class.java) { JellyfinClient(base, "bad\"device") }
    }

    @Test fun loginSendsCredentialsOnceAndReturnsAccount() {
        server.enqueue(authResult())
        val signedIn = client.login("alice", "p\"ss wörd")
        assertEquals(Account(base, userId, "alice", token, deviceId), signedIn)

        val sent = server.takeRequest()
        assertEquals("POST", sent.method)
        assertEquals("/jellyfin/Users/AuthenticateByName", sent.path)
        assertTrue(sent.getHeader("Content-Type")!!.startsWith("application/json"))
        val body = JSONObject(sent.body.readUtf8())
        assertEquals("alice", body.getString("Username"))
        assertEquals("p\"ss wörd", body.getString("Pw"))
        assertEquals(
            """MediaBrowser Client="JellyfinVR", Device="Quest", DeviceId="$deviceId", Version="${BuildConfig.VERSION_NAME}"""",
            sent.authorization(),
        )
    }

    @Test fun loginReportsWrongPasswordWithoutLeakingIt() {
        server.enqueue(json(""""Error processing request."""", 401))
        val message = failure { client.login("alice", "hunter2") }
        assertEquals("Incorrect username or password", message)
        assertFalse(message.contains("hunter2"))
    }

    @Test fun rejectsNonJellyfinOrUnsafeAuthResponses() {
        server.enqueue(MockResponse().setHeader("Content-Type", "text/html").setBody("<html>Router login</html>"))
        assertTrue(failure { client.login("alice", "pw") }.startsWith("The server sent an unexpected response"))
        server.enqueue(authResult("bad\"token"))
        assertTrue(failure { client.login("alice", "pw") }.startsWith("The server sent an unexpected response"))
    }

    @Test fun refusesRedirectsSoCredentialsStayOnTheServer() {
        MockWebServer().use { other ->
            other.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setResponseCode(307).setHeader("Location", other.url("/Users/AuthenticateByName")))
            assertTrue(failure { client.login("alice", "pw") }.startsWith("The server redirected"))
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/UserItems/Resume")))
            assertTrue(failure { client.list(account, "resume") }.startsWith("The server redirected"))
            assertEquals(0, other.requestCount)
            assertEquals(2, server.requestCount)
        }
    }

    @Test fun quickConnectPollsUntilApprovedThenSignsIn() {
        server.enqueue(json("""{"Authenticated":false,"Secret":"5f1c2e3d4b5a69788796a5b4c3d2e1f05f1c2e3d4b5a69788796a5b4c3d2e1f0","Code":"493817","DeviceId":"$deviceId","DeviceName":"Quest","AppName":"JellyfinVR","AppVersion":"0.1","DateAdded":"2026-12-16T00:00:00Z"}"""))
        val link = client.beginQuickConnect()
        assertEquals("493817", link.code)
        val initiate = server.takeRequest()
        assertEquals("POST", initiate.method)
        assertEquals("/jellyfin/QuickConnect/Initiate", initiate.path)
        assertFalse(initiate.authorization().contains("Token="))

        server.enqueue(json("""{"Authenticated":false,"Secret":"${link.secret}","Code":"493817"}"""))
        assertNull(client.pollQuickConnect(link))
        val pending = server.takeRequest()
        assertEquals("GET", pending.method)
        assertEquals("/jellyfin/QuickConnect/Connect", pending.requestUrl!!.encodedPath)
        assertEquals(link.secret, pending.query("secret"))

        server.enqueue(json("""{"Authenticated":true,"Secret":"${link.secret}","Code":"493817"}"""))
        server.enqueue(authResult())
        assertEquals(Account(base, userId, "alice", token, deviceId), client.pollQuickConnect(link))
        server.takeRequest()
        val auth = server.takeRequest()
        assertEquals("/jellyfin/Users/AuthenticateWithQuickConnect", auth.path)
        assertEquals(link.secret, JSONObject(auth.body.readUtf8()).getString("Secret"))
    }

    @Test fun quickConnectExplainsDisabledAndExpiredCodes() {
        server.enqueue(json(""""Quick connect is disabled"""", 401))
        assertEquals("Quick Connect isn't enabled on this server", failure { client.beginQuickConnect() })
        server.enqueue(json(""""Unknown secret"""", 404))
        assertEquals("This Quick Connect code has expired. Start again.",
            failure { client.pollQuickConnect(LinkCode("493817", "abc123")) })
    }

    @Test fun signedInRequestsCarryTokenInHeaderOnly() {
        server.enqueue(page(episode))
        val titles = client.list(account, "resume", start = 24, limit = 12)
        val sent = server.takeRequest()
        assertEquals("GET", sent.method)
        assertEquals("/jellyfin/UserItems/Resume", sent.requestUrl!!.encodedPath)
        assertEquals(userId, sent.query("userId"))
        assertEquals("24", sent.query("startIndex"))
        assertEquals("12", sent.query("limit"))
        assertEquals("Video", sent.query("mediaTypes"))
        assertEquals("Overview", sent.query("fields"))
        assertFalse(sent.path!!.contains(token))
        assertEquals(
            """MediaBrowser Client="JellyfinVR", Device="Quest", DeviceId="$deviceId", Version="${BuildConfig.VERSION_NAME}", Token="$token"""",
            sent.authorization(),
        )

        assertEquals(
            listOf(Title(episodeId, "The Long Night", "Episode", "Snow falls.", "8a2b7c9d1e3f",
                1_234_567, 3_600_000, false, true, "Kingdoms · S8:E3", seriesId = seriesId)),
            titles,
        )
    }

    @Test fun mapsSparseAndNullFieldsSafely() {
        server.enqueue(page(
            """{"Name":"Arrival","Id":"$seriesId","Type":"Movie","ProductionYear":2016,"Overview":null,
               "ImageTags":{},"UserData":{"Played":true,"IsFavorite":false,"PlaybackPositionTicks":0}}""",
            """{"Name":"Season 1","Id":"$episodeId","Type":"Season","SeriesName":"Kingdoms","IndexNumber":1}""",
            """{"Name":"Pilot","Id":"$episodeId","Type":"Episode","IndexNumber":1,"SeriesName":null}""",
        ))
        val (movie, season, pilot) = client.list(account, "movies")
        assertEquals(Title(seriesId, "Arrival", "Movie", "", null, 0, 0, true, false, "2016"), movie)
        assertEquals("Kingdoms", season.subtitle)
        assertEquals("E1", pilot.subtitle)
        assertFalse(pilot.played || pilot.favorite)
    }

    @Test fun sectionsUseTheMatchingEndpoints() {
        val library = "f137a2dd21bbc1b99aa5c0f6bf02a805"
        data class Case(val section: String, val path: String, val params: Map<String, String?>, val parent: String? = null)
        val cases = listOf(
            Case("next", "/jellyfin/Shows/NextUp", mapOf("userId" to userId, "startIndex" to "0")),
            Case("movies", "/jellyfin/Items", mapOf("includeItemTypes" to "Movie", "recursive" to "true",
                "sortBy" to "SortName", "parentId" to library), library),
            Case("series", "/jellyfin/Items", mapOf("includeItemTypes" to "Series", "recursive" to "true")),
            Case("favorites", "/jellyfin/Items", mapOf("filters" to "IsFavorite", "recursive" to "true")),
            Case("children", "/jellyfin/Items", mapOf("parentId" to seriesId, "recursive" to null,
                "sortBy" to "ParentIndexNumber,IndexNumber,SortName"), seriesId),
        )
        for (case in cases) {
            server.enqueue(page(episode))
            assertEquals(1, client.list(account, case.section, case.parent).size)
            val sent = server.takeRequest()
            assertEquals(case.section, case.path, sent.requestUrl!!.encodedPath)
            assertEquals(userId, sent.query("userId"))
            for ((key, value) in case.params) assertEquals("${case.section} $key", value, sent.query(key))
        }
    }

    @Test fun searchTrimsTermsAndSkipsBlankQueries() {
        assertEquals(emptyList<Title>(), client.list(account, "search", query = "   "))
        assertEquals(0, server.requestCount)
        server.enqueue(page(episode))
        client.list(account, "search", query = "  long night & more ")
        val sent = server.takeRequest()
        assertEquals("/jellyfin/Items", sent.requestUrl!!.encodedPath)
        assertEquals("long night & more", sent.query("searchTerm"))
        assertEquals("Movie,Series,Episode", sent.query("includeItemTypes"))
    }

    @Test fun latestReadsBareArrayAndEmulatesPaging() {
        val items = (0 until 6).joinToString(",") {
            """{"Name":"Item $it","Id":"${it.toString().repeat(32)}","Type":"Movie"}"""
        }
        server.enqueue(json("[$items]"))
        val titles = client.list(account, "latest", start = 4, limit = 2)
        assertEquals(listOf("Item 4", "Item 5"), titles.map { it.name })
        val sent = server.takeRequest()
        assertEquals("/jellyfin/Items/Latest", sent.requestUrl!!.encodedPath)
        assertEquals("6", sent.query("limit"))
        assertNull(sent.query("startIndex"))
    }

    @Test fun rejectsInvalidListArguments() {
        assertThrows(IllegalArgumentException::class.java) { client.list(account, "children") }
        assertThrows(IllegalArgumentException::class.java) { client.list(account, "unknown") }
        assertThrows(IllegalArgumentException::class.java) { client.list(account, "children", parentId = "../Users") }
        assertThrows(IllegalArgumentException::class.java) { client.list(account, "movies", limit = 0) }
        assertEquals(0, server.requestCount)
    }

    @Test fun neverSendsTokenToAnotherServer() {
        val other = account.copy(server = "https://evil.example.com")
        assertThrows(IllegalArgumentException::class.java) { client.list(other, "resume") }
        assertThrows(IllegalArgumentException::class.java) { client.logout(other) }
        assertThrows(IllegalArgumentException::class.java) { client.list(account.copy(token = "a\r\nX: y"), "resume") }
        assertEquals(0, server.requestCount)
    }

    @Test fun rejectedTokenIsSessionExpired() {
        val calls = listOf<() -> Unit>(
            { client.list(account, "next") },
            { client.favorite(account, episodeId, true) },
            { client.watched(account, episodeId, false) },
            { client.image(account, Title(episodeId, "", "Episode", "", "tag", 0, 0, false, false, "")) },
        )
        for (call in calls) {
            server.enqueue(MockResponse().setResponseCode(401))
            assertEquals(JellyfinClient.SESSION_EXPIRED, failure(call))
        }
    }

    @Test fun otherFailuresHaveDisplayableMessages() {
        server.enqueue(MockResponse().setResponseCode(503).setBody("upstream $token"))
        val message = failure { client.list(account, "movies") }
        assertEquals("The server had a problem (HTTP 503). Try again later.", message)
        server.enqueue(MockResponse().setResponseCode(403))
        assertEquals("The server refused the request (HTTP 403)", failure { client.favorite(account, episodeId, true) })
        server.enqueue(json("""{"Items":"nope"}"""))
        assertTrue(failure { client.list(account, "movies") }.startsWith("The server sent an unexpected response"))
    }

    @Test fun unreachableServerIsDisplayable() {
        val port = server.port
        server.shutdown()
        val message = failure { JellyfinClient("http://127.0.0.1:$port", deviceId).login("alice", "pw") }
        assertEquals("Can't reach the server. Check that it's running.", message)
    }

    @Test fun favoriteAndWatchedUseUserItemEndpoints() {
        repeat(4) { server.enqueue(json("""{"IsFavorite":true,"Played":false,"Key":"k","ItemId":"$episodeId"}""")) }
        client.favorite(account, episodeId, true)
        client.favorite(account, episodeId, false)
        client.watched(account, episodeId, true)
        client.watched(account, episodeId, false)
        val sent = List(4) { server.takeRequest() }
        assertEquals(listOf("POST", "DELETE", "POST", "DELETE"), sent.map { it.method })
        assertEquals(
            listOf("UserFavoriteItems", "UserFavoriteItems", "UserPlayedItems", "UserPlayedItems")
                .map { "/jellyfin/$it/$episodeId" },
            sent.map { it.requestUrl!!.encodedPath },
        )
        assertTrue(sent.all { it.query("userId") == userId && it.authorization().endsWith("Token=\"$token\"") })
        assertThrows(IllegalArgumentException::class.java) { client.watched(account, "..", true) }
    }

    @Test fun imageFetchesPrimaryAndTreatsMissingAsNull() {
        val title = Title(episodeId, "", "Episode", "", "8a2b7c9d1e3f", 0, 0, false, false, "")
        assertNull(client.image(account, title.copy(imageTag = null)))
        assertEquals(0, server.requestCount)

        val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        server.enqueue(MockResponse().setHeader("Content-Type", "image/png").setBody(Buffer().write(png)))
        assertArrayEquals(png, client.image(account, title))
        val sent = server.takeRequest()
        assertEquals("/jellyfin/Items/$episodeId/Images/Primary", sent.requestUrl!!.encodedPath)
        assertEquals("8a2b7c9d1e3f", sent.query("tag"))

        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(client.image(account, title))
    }

    @Test fun logoutRevokesSessionAndToleratesExpiredOne() {
        server.enqueue(MockResponse().setResponseCode(204))
        client.logout(account)
        val sent = server.takeRequest()
        assertEquals("POST", sent.method)
        assertEquals("/jellyfin/Sessions/Logout", sent.path)
        assertTrue(sent.authorization().endsWith("Token=\"$token\""))

        server.enqueue(MockResponse().setResponseCode(401))
        client.logout(account)
        server.enqueue(MockResponse().setResponseCode(500))
        assertTrue(failure { client.logout(account) }.contains("HTTP 500"))
    }

    @Test fun segmentsKeepIntroAndCreditsInOrderAndTolerateOldServers() {
        server.enqueue(json("""
            {"Items":[
              {"Id":"s3","ItemId":"$episodeId","Type":"Outro","StartTicks":33000000000,"EndTicks":36000000000},
              {"Id":"s1","ItemId":"$episodeId","Type":"Intro","StartTicks":50000000,"EndTicks":900000000},
              {"Id":"s2","ItemId":"$episodeId","Type":"Commercial","StartTicks":1000000000,"EndTicks":1100000000},
              {"Id":"s4","ItemId":"$episodeId","Type":"Intro","StartTicks":900000000,"EndTicks":900000000}
            ],"TotalRecordCount":4,"StartIndex":0}
        """.trimIndent()))
        assertEquals(
            listOf(Segment(Segment.Kind.INTRO, 5_000, 90_000), Segment(Segment.Kind.OUTRO, 3_300_000, 3_600_000)),
            client.segments(account, episodeId),
        )
        val sent = server.takeRequest()
        assertEquals("/jellyfin/MediaSegments/$episodeId", sent.requestUrl!!.encodedPath)
        assertEquals(listOf("Intro", "Outro"), sent.requestUrl!!.queryParameterValues("includeSegmentTypes"))
        assertTrue(sent.authorization().endsWith("Token=\"$token\""))

        // Before Jellyfin 10.10 there is no segments endpoint.
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(emptyList<Segment>(), client.segments(account, episodeId))
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(JellyfinClient.SESSION_EXPIRED, failure { client.segments(account, episodeId) })
    }

    @Test fun nextEpisodeFollowsTheSeriesOrder() {
        val following = episode.replace(episodeId, "b1b2c3d4e5f60718293a4b5c6d7e8f90")
            .replace("The Long Night", "The Bells").replace("\"IndexNumber\":3", "\"IndexNumber\":4")
        // The episode as the library listed it.
        server.enqueue(page(episode))
        val listed = client.list(account, "resume").single()
        server.takeRequest()
        assertEquals(seriesId, listed.seriesId)

        server.enqueue(page(episode, following))
        val next = client.nextEpisode(account, listed)!!
        assertEquals("The Bells", next.name)
        assertEquals("Kingdoms · S8:E4", next.subtitle)
        val sent = server.takeRequest()
        assertEquals("/jellyfin/Shows/$seriesId/Episodes", sent.requestUrl!!.encodedPath)
        assertEquals(episodeId, sent.query("startItemId"))
        assertEquals(userId, sent.query("userId"))

        // The last episode, or a server that ignored the start, has no next.
        server.enqueue(page(episode))
        assertNull(client.nextEpisode(account, listed))
        server.enqueue(page(following, episode))
        assertNull(client.nextEpisode(account, listed))
        // Films never ask.
        assertNull(client.nextEpisode(account, listed.copy(type = "Movie")))
        assertNull(client.nextEpisode(account, listed.copy(seriesId = null)))
        assertEquals(4, server.requestCount)
    }

    @Test fun chaptersComeFromTheItemInTimeOrder() {
        server.enqueue(page("""{"Id":"$episodeId","Name":"x","Type":"Episode","Chapters":[
            {"Name":"Finale","StartPositionTicks":37250000000},
            {"Name":" Opening ","StartPositionTicks":0},
            {"Name":null,"StartPositionTicks":7540000000},
            {"Name":"Duplicate","StartPositionTicks":7540000000},
            {"Name":"Broken"}]}"""))
        assertEquals(
            listOf(Chapter("Opening", 0), Chapter("", 754_000), Chapter("Finale", 3_725_000)),
            client.chapters(account, episodeId),
        )
        val sent = server.takeRequest()
        assertEquals("/jellyfin/Items", sent.requestUrl!!.encodedPath)
        assertEquals(episodeId, sent.query("ids"))
        assertEquals("Chapters", sent.query("fields"))
        assertEquals(userId, sent.query("userId"))

        server.enqueue(page("""{"Id":"$episodeId","Name":"x","Type":"Episode"}"""))
        assertEquals(emptyList<Chapter>(), client.chapters(account, episodeId))
        server.enqueue(page())
        assertEquals(emptyList<Chapter>(), client.chapters(account, episodeId))
    }

    @Test fun detailsReadTaglineGenresCastAndVersions() {
        val genre = "9a000000000000000000000000000001"
        val actor = "9b000000000000000000000000000001"
        val director = "9b000000000000000000000000000002"
        server.enqueue(page("""{"Id":"$episodeId","Name":"x","Type":"Movie","Taglines":[" One last job. "],
            "GenreItems":[{"Name":"Drama","Id":"$genre"},{"Name":"Bad","Id":"../x"}],
            "People":[{"Name":"Ada Vale","Id":"$actor","Role":"Pilot","Type":"Actor"},
                      {"Name":"Rex Moon","Id":"$director","Type":"Director"},
                      {"Name":"Ada Vale","Id":"$actor","Role":"Pilot (voice)","Type":"Actor"}],
            "MediaSources":[{"Id":"a"},{"Id":"b"}],
            "RemoteTrailers":[{"Url":"javascript:alert(1)"},{"Name":"No link"},"https://youtu.be/dQw4w9WgXcQ",{"Url":42},
                {"Url":"https://www.youtube.com/watch?v=dQw4w9WgXcQ&api_key=leak","Name":"Trailer"},
                {"Url":"https://youtu.be/dQw4w9WgXcQ"},{"Url":"https://vimeo.com/76979871"}]}"""))
        assertEquals(
            TitleDetails("One last job.", listOf(Facet(genre, "Drama")),
                listOf(CastMember(Facet(actor, "Ada Vale"), "Pilot")), versions = 2,
                remoteTrailers = listOf(ExternalTrailer("YouTube", "https://www.youtube.com/watch?v=dQw4w9WgXcQ"),
                    ExternalTrailer("Vimeo", "https://vimeo.com/76979871"))),
            client.details(account, episodeId),
        )
        val sent = server.takeRequest()
        assertEquals(episodeId, sent.query("ids"))
        assertEquals("Taglines,Genres,People,MediaSources,RemoteTrailers", sent.query("fields"))
        server.enqueue(page())
        assertEquals(TitleDetails(), client.details(account, episodeId))
    }

    @Test fun trailersAndSuggestionsTolerateOlderServers() {
        server.enqueue(json("[$episode]"))
        assertEquals(listOf("The Long Night"), client.trailers(account, episodeId).map { it.name })
        assertEquals("/jellyfin/Items/$episodeId/LocalTrailers", server.takeRequest().requestUrl!!.encodedPath)
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(emptyList<Title>(), client.trailers(account, episodeId))
        server.takeRequest()

        val other = episode.replace(episodeId, "b1b2c3d4e5f60718293a4b5c6d7e8f90")
        server.enqueue(json("""[{"Items":[$episode,$other]},{"Items":[$other]},{"RecommendationType":"x"}]"""))
        val page = client.page(account, "suggested", limit = 12)
        assertEquals(listOf(episodeId, "b1b2c3d4e5f60718293a4b5c6d7e8f90"), page.items.map { it.id })
        assertFalse(page.more)
        val sent = server.takeRequest()
        assertEquals("/jellyfin/Movies/Recommendations", sent.requestUrl!!.encodedPath)
        assertEquals("12", sent.query("itemLimit"))
        // No second page, and no request for it.
        assertEquals(emptyList<Title>(), client.list(account, "suggested", start = 12))
        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals(emptyList<Title>(), client.list(account, "suggested"))
    }

    @Test fun genreAndPersonListFilmsAndSeries() {
        val genre = "9a000000000000000000000000000001"
        repeat(2) { server.enqueue(page(episode)) }
        client.list(account, "genre", parentId = genre)
        client.list(account, "person", parentId = genre)
        val (byGenre, byPerson) = List(2) { server.takeRequest() }
        assertEquals(genre, byGenre.query("genreIds"))
        assertEquals(genre, byPerson.query("personIds"))
        for (sent in listOf(byGenre, byPerson)) {
            assertEquals("Movie,Series", sent.query("includeItemTypes"))
            assertNull(sent.query("parentId"))
        }
        assertThrows(IllegalArgumentException::class.java) { client.list(account, "genre") }
    }

    private val otherSourceId = "b1b2c3d4e5f60718293a4b5c6d7e8f90"

    private fun withSources() = page("""
        {"Id":"$episodeId","Name":"x","Type":"Episode","MediaSources":[
          {"Id":"$otherSourceId","Path":"/media/other.mkv","MediaStreams":[
            {"Type":"Subtitle","Index":2,"Codec":"srt","IsExternal":true,"IsTextSubtitleStream":true,"Language":"fre","DisplayTitle":"French"}]},
          {"Id":"$episodeId","Path":"/media/secret/show.mkv","MediaStreams":[
            {"Type":"Video","Index":0,"Codec":"hevc"},
            {"Type":"Subtitle","Index":1,"Codec":"subrip","IsExternal":false,"IsTextSubtitleStream":true,"Language":"eng"},
            {"Type":"Subtitle","Index":3,"Codec":"srt","IsExternal":true,"IsTextSubtitleStream":true,"Language":"eng",
              "DisplayTitle":"English - SRT - External","IsDefault":true,"Path":"/media/secret/show.en.srt",
              "DeliveryUrl":"/Videos/x/Subtitles/3/0/Stream.srt?api_key=leak"},
            {"Type":"Subtitle","Index":4,"Codec":"ass","IsExternal":true,"IsTextSubtitleStream":true,"Language":"pt-BR",
              "Title":"/media/secret/show.pt.ass","IsForced":true},
            {"Type":"Subtitle","Index":5,"Codec":"webvtt","IsExternal":true,"Language":null,"DisplayTitle":null,"Title":"Commentary\u0007  track"},
            {"Type":"Subtitle","Index":6,"Codec":"PGSSUB","IsExternal":true,"IsTextSubtitleStream":false},
            {"Type":"Subtitle","Index":7,"Codec":"sub","IsExternal":true,"IsTextSubtitleStream":true},
            {"Type":"Subtitle","Index":-1,"Codec":"srt","IsExternal":true},
            {"Type":"Subtitle","Index":3,"Codec":"ssa","IsExternal":true},
            {"Type":"Subtitle","Index":8,"Codec":"ssa","IsExternal":true,"Language":"not a code!"}]}]}
    """.trimIndent())

    @Test fun externalSubtitlesComeFromTheOriginalSourceWithoutPaths() {
        server.enqueue(withSources())
        val subs = client.externalSubtitles(account, episodeId)
        val sent = server.takeRequest()
        assertEquals("/jellyfin/Items", sent.requestUrl!!.encodedPath)
        assertEquals(episodeId, sent.query("ids"))
        assertEquals("MediaSources", sent.query("fields"))
        assertFalse(sent.path!!.contains(token))
        assertEquals(listOf(3, 4, 5, 8), subs.map { it.index })
        assertTrue(subs.all { it.mediaSourceId == episodeId })
        assertEquals(
            ExternalSubtitle(episodeId, 3, SubtitleFormat.SRT, "eng", "English - SRT - External", isDefault = true, isForced = false),
            subs[0],
        )
        // A label that could be a server path falls back to the language.
        assertEquals(ExternalSubtitle(episodeId, 4, SubtitleFormat.ASS, "pt-BR", "pt-BR", isDefault = false, isForced = true), subs[1])
        assertEquals(SubtitleFormat.VTT, subs[2].format)
        assertEquals("Commentary track", subs[2].label)
        assertNull(subs[2].language)
        assertEquals("External subtitles", subs[3].label)
        assertNull(subs[3].language)
        assertTrue(subs.none { "secret" in it.toString() || "api_key" in it.toString() })
    }

    @Test fun externalSubtitlesOfAChosenOrUnknownSource() {
        server.enqueue(withSources())
        val other = client.externalSubtitles(account, episodeId, otherSourceId)
        assertEquals(listOf(ExternalSubtitle(otherSourceId, 2, SubtitleFormat.SRT, "fre", "French", false, false)), other)
        server.enqueue(withSources())
        assertEquals(emptyList<ExternalSubtitle>(), client.externalSubtitles(account, episodeId, "c0000000000000000000000000000000"))
        server.enqueue(page())
        assertEquals(emptyList<ExternalSubtitle>(), client.externalSubtitles(account, episodeId))
        server.enqueue(page("""{"Id":"$episodeId","Name":"x","Type":"Movie"}"""))
        assertEquals(emptyList<ExternalSubtitle>(), client.externalSubtitles(account, episodeId))
        assertThrows(IllegalArgumentException::class.java) { client.externalSubtitles(account, episodeId, "../x") }
        server.enqueue(MockResponse().setResponseCode(401))
        assertEquals(JellyfinClient.SESSION_EXPIRED, failure { client.externalSubtitles(account, episodeId) })
    }

    @Test fun subtitleFetchesItsOwnFormatWithTheTokenInTheHeaderOnly() {
        val sub = ExternalSubtitle(episodeId, 4, SubtitleFormat.ASS, "eng", "English", false, false)
        server.enqueue(MockResponse().setBody("[Script Info]\n[Events]\n"))
        assertEquals("[Script Info]\n[Events]\n", client.subtitle(account, episodeId, sub, 1024, 5_000).toString(Charsets.UTF_8))
        val sent = server.takeRequest()
        assertEquals("/jellyfin/Videos/$episodeId/$episodeId/Subtitles/4/Stream.ass", sent.path)
        assertTrue(sent.authorization().endsWith("Token=\"$token\""))

        server.enqueue(MockResponse().setResponseCode(404))
        assertEquals("These subtitles are no longer available", failure { client.subtitle(account, episodeId, sub, 1024, 5_000) })
        server.enqueue(MockResponse().setBody("x".repeat(2048)))
        assertEquals("The server sent too much data", failure { client.subtitle(account, episodeId, sub, 1024, 5_000) })
        server.enqueue(MockResponse().setBody("1\n").setBodyDelay(2, java.util.concurrent.TimeUnit.SECONDS))
        assertEquals("The server took too long to respond", failure { client.subtitle(account, episodeId, sub, 1024, 300) })
        assertThrows(IllegalArgumentException::class.java) { client.subtitle(account, episodeId, sub.copy(index = -1), 1024, 5_000) }
        assertThrows(IllegalArgumentException::class.java) {
            client.subtitle(account, episodeId, sub.copy(mediaSourceId = "../../Users"), 1024, 5_000)
        }
        assertThrows(IllegalArgumentException::class.java) { client.subtitle(account, episodeId, sub, 0, 5_000) }
    }

    @Test fun subtitleRefusesRedirects() {
        val sub = ExternalSubtitle(episodeId, 3, SubtitleFormat.SRT, "eng", "English", false, false)
        MockWebServer().use { other ->
            other.start(InetAddress.getByName("127.0.0.1"), 0)
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", other.url("/stolen.srt")))
            assertTrue(failure { client.subtitle(account, episodeId, sub, 1024, 5_000) }.startsWith("The server redirected"))
            assertEquals(0, other.requestCount)
        }
    }
}
