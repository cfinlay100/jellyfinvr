package dev.jellyfinvr

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress

/** Chapter stills and trickplay tiles from the server. */
class PreviewClientTest {
    private val userId = "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d"
    private val token = "3f6c1a9e2b8d4f7a0c5e1b9d2a6f8c40"
    private val deviceId = "quest-0f1e2d3c"
    private val itemId = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
    private lateinit var server: MockWebServer
    private lateinit var client: JellyfinClient
    private lateinit var account: Account

    @Before fun start() {
        server = MockWebServer()
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        client = JellyfinClient("http://127.0.0.1:${server.port}/jellyfin", deviceId)
        account = Account(client.server, userId, "alice", token, deviceId)
    }

    @After fun stop() = server.shutdown()

    private fun item(fields: String) = MockResponse().setHeader("Content-Type", "application/json")
        .setBody("""{"Items":[{"Id":"$itemId","Name":"x","Type":"Movie",$fields}],"TotalRecordCount":1}""")

    private fun signedOnlyByHeader(path: String) {
        val sent = server.takeRequest()
        assertEquals(path, sent.requestUrl!!.encodedPath)
        assertTrue(sent.getHeader("Authorization")!!.endsWith("""Token="$token""""))
        // The token never travels in the address.
        assertTrue(token !in sent.requestUrl.toString())
        assertNull(sent.requestUrl!!.queryParameter("api_key"))
    }

    @Test fun chaptersKeepTheServersIndexForTheirStills() {
        server.enqueue(item(""""Chapters":[
            {"Name":"Finale","StartPositionTicks":37250000000,"ImageTag":"c0ffee"},
            {"Name":"Opening","StartPositionTicks":0,"ImageTag":"ab12"},
            {"Name":"Middle","StartPositionTicks":7540000000},
            {"Name":"Odd tag","StartPositionTicks":9000000000,"ImageTag":"../x"}]"""))
        assertEquals(
            listOf(
                Chapter("Opening", 0, ChapterImage(1, "ab12")),
                Chapter("Middle", 754_000),
                Chapter("Odd tag", 900_000),
                Chapter("Finale", 3_725_000, ChapterImage(0, "c0ffee")),
            ),
            client.chapters(account, itemId),
        )
    }

    @Test fun chapterStillIsSmallSignedAndMissingIsNull() {
        val jpeg = byteArrayOf(-1, -40, -1, -32, 1, 2, 3)
        server.enqueue(MockResponse().setHeader("Content-Type", "image/jpeg").setBody(Buffer().write(jpeg)))
        assertArrayEquals(jpeg, client.chapterImage(account, itemId, ChapterImage(3, "ab12")))
        val sent = server.takeRequest()
        assertEquals("/jellyfin/Items/$itemId/Images/Chapter/3", sent.requestUrl!!.encodedPath)
        assertEquals("ab12", sent.requestUrl!!.queryParameter("tag"))
        assertEquals("320", sent.requestUrl!!.queryParameter("maxWidth"))
        assertTrue(sent.getHeader("Authorization")!!.endsWith("""Token="$token""""))
        assertTrue(token !in sent.requestUrl.toString())

        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(client.chapterImage(account, itemId, ChapterImage(0, "ab12")))
        server.takeRequest()

        // A redirect is refused, never followed with the token.
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "https://elsewhere.example/x.jpg"))
        assertThrows(IOException::class.java) { client.chapterImage(account, itemId, ChapterImage(0, "ab12")) }
        assertEquals(3, server.requestCount)

        assertThrows(IllegalArgumentException::class.java) { client.chapterImage(account, itemId, ChapterImage(0, "a/b")) }
        assertThrows(IllegalArgumentException::class.java) { client.chapterImage(account, itemId, ChapterImage(-1, "ab")) }
    }

    @Test fun trickplayPicksTheItemsSourceAndTheWidthNearest320() {
        val other = "ffffffffffffffffffffffffffffffff"
        server.enqueue(item(""""Trickplay":{
            "$other":{"320":{"Width":320,"Height":180,"TileWidth":10,"TileHeight":10,"ThumbnailCount":5,"Interval":10000}},
            "${itemId.uppercase()}":{
              "640":{"Width":640,"Height":360,"TileWidth":10,"TileHeight":10,"ThumbnailCount":540,"Interval":10000},
              "320":{"Width":320,"Height":180,"TileWidth":10,"TileHeight":10,"ThumbnailCount":540,"Interval":10000},
              "9999":{"Width":9999,"Height":180,"TileWidth":10,"TileHeight":10,"ThumbnailCount":540,"Interval":10000}}}"""))
        val found = client.trickplay(account, itemId)!!
        assertEquals(Trickplay(itemId.uppercase(), 320, 180, 10, 10, 540, 10_000), found)
        assertEquals(6, found.tiles)
        val sent = server.takeRequest()
        assertEquals("Trickplay", sent.requestUrl!!.queryParameter("fields"))

        server.enqueue(item(""""Name2":"none""""))
        assertNull(client.trickplay(account, itemId))
        server.enqueue(item(""""Trickplay":{"not-an-id":{"320":{"Width":320,"Height":180,"TileWidth":10,"TileHeight":10,"ThumbnailCount":5,"Interval":10000}}}"""))
        assertNull(client.trickplay(account, itemId))
        // Absurd grids are refused rather than decoded.
        server.enqueue(item(""""Trickplay":{"$itemId":{"320":{"Width":320,"Height":180,"TileWidth":100,"TileHeight":100,"ThumbnailCount":5,"Interval":10000}}}"""))
        assertNull(client.trickplay(account, itemId))
    }

    @Test fun trickplayTilesAreSignedAndBounded() {
        val trickplay = Trickplay(itemId, 320, 180, 10, 10, 540, 10_000)
        server.enqueue(MockResponse().setBody(Buffer().write(byteArrayOf(1, 2))))
        assertArrayEquals(byteArrayOf(1, 2), client.trickplayTile(account, itemId, trickplay, 5))
        val sent = server.takeRequest()
        assertEquals(itemId, sent.requestUrl!!.queryParameter("mediaSourceId"))
        server.enqueue(MockResponse().setResponseCode(404))
        assertNull(client.trickplayTile(account, itemId, trickplay, 0))
        assertThrows(IllegalArgumentException::class.java) { client.trickplayTile(account, itemId, trickplay, 6) }
        assertEquals(2, server.requestCount)
        signedOnlyByHeader("/jellyfin/Videos/$itemId/Trickplay/320/0.jpg")
    }

    @Test fun oversizedPreviewIsRefused() {
        server.enqueue(MockResponse().setBody(Buffer().write(ByteArray(4 * 1024 * 1024 + 1))))
        assertThrows(IOException::class.java) { client.chapterImage(account, itemId, ChapterImage(0, "ab")) }
    }
}
