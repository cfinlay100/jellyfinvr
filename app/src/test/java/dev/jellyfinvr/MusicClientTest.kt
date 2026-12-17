package dev.jellyfinvr

import androidx.media3.common.C
import androidx.media3.datasource.DataSpec
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MusicClientTest {
    private val userId = "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d"
    private val albumId = "a0000000000000000000000000000001"
    private val trackId = "b0000000000000000000000000000002"
    private lateinit var server: MockWebServer
    private lateinit var other: MockWebServer
    private lateinit var account: Account

    @Before fun start() {
        server = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        other = MockWebServer().apply { start(InetAddress.getByName("127.0.0.1"), 0) }
        account = Account("http://127.0.0.1:${server.port}", userId, "tester", "secret-token", "device")
    }

    @After fun stop() {
        server.shutdown()
        other.shutdown()
    }

    private fun json(body: String) = MockResponse().setHeader("Content-Type", "application/json").setBody(body)

    private fun MockWebServer.next() = takeRequest(2, TimeUnit.SECONDS)!!

    @Test fun findsAMusicLibraryWithTheTokenOnlyInTheHeader() {
        server.enqueue(json("""{"Items":[{"Name":"Movies","CollectionType":"movies"},{"Name":"Music","CollectionType":"music"}]}"""))
        server.enqueue(json("""{"Items":[{"Name":"Movies","CollectionType":"movies"},{"Name":"Shows","CollectionType":null}]}"""))
        val client = MusicClient(account)
        assertTrue(client.hasMusic())
        assertFalse(client.hasMusic())
        val request = server.next()
        assertEquals("/UserViews", request.requestUrl!!.encodedPath)
        assertEquals(userId, request.requestUrl!!.queryParameter("userId"))
        assertTrue(request.getHeader("Authorization")!!.contains("""Token="secret-token""""))
        assertFalse("token never in the URL", request.requestUrl.toString().contains("secret-token"))
    }

    @Test fun listsAlbumsAsTitlesWithArtistAndPaging() {
        server.enqueue(json("""{"Items":[
            {"Id":"$albumId","Name":"Blue Hour","Type":"MusicAlbum","AlbumArtist":"Nova","ProductionYear":2019,"ImageTags":{"Primary":"abc123"}},
            {"Id":"not-an-id","Name":"Broken"}
        ],"TotalRecordCount":30}"""))
        val page = MusicClient(account).albums(0, 24)
        assertEquals(1, page.items.size)
        val album = page.items.single()
        assertEquals("Blue Hour", album.name)
        assertEquals("MusicAlbum", album.type)
        assertEquals("Nova · 2019", album.subtitle)
        assertEquals("abc123", album.imageTag)
        assertTrue(page.more)
        val url = server.next().requestUrl!!
        assertEquals("/Items", url.encodedPath)
        assertEquals("MusicAlbum", url.queryParameter("includeItemTypes"))
        assertEquals("true", url.queryParameter("recursive"))
        assertEquals("SortName", url.queryParameter("sortBy"))
    }

    @Test fun listsTracksInAlbumOrder() {
        server.enqueue(json("""{"Items":[
            {"Id":"$trackId","Name":"Opening","Artists":["Nova","Guest"],"Album":"Blue Hour","RunTimeTicks":1800000000,"IndexNumber":1,"ParentIndexNumber":1},
            {"Id":"c0000000000000000000000000000003","Name":"Closing","AlbumArtist":"Nova","Album":"Blue Hour","IndexNumber":2}
        ]}"""))
        val tracks = MusicClient(account).tracks(albumId)
        assertEquals(listOf("Opening", "Closing"), tracks.map { it.name })
        assertEquals("Nova, Guest", tracks[0].artist)
        assertEquals("Nova", tracks[1].artist)
        assertEquals(180_000L, tracks[0].durationMs)
        assertEquals(1, tracks[0].number)
        val url = server.next().requestUrl!!
        assertEquals(albumId, url.queryParameter("parentId"))
        assertEquals("Audio", url.queryParameter("includeItemTypes"))
        assertEquals("ParentIndexNumber,IndexNumber,SortName", url.queryParameter("sortBy"))
    }

    @Test fun rejectsBadIdsAndForeignAccounts() {
        try {
            MusicClient(account).tracks("../../Users")
            fail("bad id accepted")
        } catch (_: IllegalArgumentException) {
        }
        try {
            MusicClient(account.copy(server = "https://example.com/other/../"))
            fail("unnormalized server accepted")
        } catch (_: IllegalArgumentException) {
        }
        try {
            MusicClient(account.copy(server = "http://192.168.1.4:8096"))
            fail("plain http accepted")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun expiredSessionsAndRedirectsFailWithoutFollowing() {
        server.enqueue(MockResponse().setResponseCode(401))
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://127.0.0.1:${other.port}/Items"))
        val client = MusicClient(account)
        try {
            client.hasMusic()
            fail("401 accepted")
        } catch (e: IOException) {
            assertEquals(JellyfinClient.SESSION_EXPIRED, e.message)
        }
        try {
            client.albums(0, 10)
            fail("redirect accepted")
        } catch (e: IOException) {
            assertFalse(e.message!!.contains("127.0.0.1"))
        }
        assertEquals(0, other.requestCount)
    }

    @Test fun streamsWithTheTokenInAHeaderAndRanges() {
        val audio = ByteArray(1000) { it.toByte() }
        server.enqueue(MockResponse().setResponseCode(206).setBody(okio.Buffer().write(audio, 100, 900))
            .setHeader("Content-Range", "bytes 100-999/1000"))
        val source = MusicDataSource(MusicClient(account))
        val uri = MusicDataSource.uri(trackId)
        assertFalse(uri.toString().contains("secret-token"))
        val length = source.open(DataSpec.Builder().setUri(uri).setPosition(100).build())
        assertEquals(900L, length)
        val buffer = ByteArray(2000)
        var total = 0
        while (true) {
            val read = source.read(buffer, total, buffer.size - total)
            if (read == C.RESULT_END_OF_INPUT) break
            total += read
        }
        source.close()
        assertEquals(900, total)
        assertEquals(100.toByte(), buffer[0])
        val request = server.next()
        assertEquals("/Audio/$trackId/universal", request.requestUrl!!.encodedPath)
        assertEquals("bytes=100-", request.getHeader("Range"))
        assertTrue(request.getHeader("Authorization")!!.contains("""Token="secret-token""""))
        assertFalse(request.requestUrl.toString().contains("secret-token"))
        assertNull(request.requestUrl!!.queryParameter("api_key"))
    }

    @Test fun streamRefusesRedirectsAndForeignUris() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "http://127.0.0.1:${other.port}/song.mp3"))
        val source = MusicDataSource(MusicClient(account))
        try {
            source.open(DataSpec(MusicDataSource.uri(trackId)))
            fail("redirect followed")
        } catch (e: IOException) {
            assertTrue(e.message!!.contains("302"))
        }
        source.close()
        assertEquals(0, other.requestCount)
        try {
            source.open(DataSpec(android.net.Uri.parse("http://127.0.0.1:${other.port}/b0000000000000000000000000000002")))
            fail("foreign uri opened")
        } catch (_: IOException) {
        }
        assertNull(MusicDataSource.trackId(android.net.Uri.parse("jellyfin-music://track/..%2F..")))
        assertEquals(0, other.requestCount)
    }
}
