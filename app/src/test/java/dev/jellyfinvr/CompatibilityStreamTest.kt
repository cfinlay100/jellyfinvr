package dev.jellyfinvr

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

class CompatibilityStreamTest {
    private val item = "0123456789abcdef0123456789abcdef"
    private val user = "fedcba9876543210fedcba9876543210"
    private val token = "secret-session-token"
    private val http = OkHttpClient.Builder().followRedirects(false).build()
    private val requests = CopyOnWriteArrayList<RecordedRequest>()
    private lateinit var server: MockWebServer
    private var playbackInfo: String? = null
    private var master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1000\nmain.m3u8?DeviceId=d&api_key=$token\n"
    private var media = "#EXTM3U\n#EXT-X-PLAYLIST-TYPE:VOD\n#EXTINF:3,\nhls1/main/0.ts?runtimeTicks=0&ApiKey=$token\n#EXT-X-ENDLIST\n"
    private var transcodingUrl = "/videos/$item/master.m3u8?DeviceId=d&MediaSourceId=$item&api_key=$token"
    private var segment = MockResponse().setBody("G-segment")

    @Before fun setUp() {
        server = MockWebServer().apply {
            dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    requests.add(request)
                    val path = request.requestUrl!!.encodedPath
                    return when {
                        path == "/jf/Items/$item/PlaybackInfo" -> MockResponse().setBody(playbackInfo ?: JSONObject()
                            .put("PlaySessionId", "play1")
                            .put("MediaSources", JSONArray().put(JSONObject().put("TranscodingUrl", transcodingUrl)))
                            .toString())
                        path == "/jf/videos/$item/master.m3u8" -> MockResponse().setBody(master)
                        path == "/jf/videos/$item/main.m3u8" -> MockResponse().setBody(media)
                        path == "/jf/videos/$item/hls1/main/0.ts" -> segment
                        path == "/jf/Videos/ActiveEncodings" -> MockResponse().setResponseCode(204)
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
    }

    @After fun tearDown() = server.shutdown()

    private fun stream() = CompatibilityStream(
        Account("http://127.0.0.1:${server.port}/jf/", user, "Name", token, "quest-device"), item)

    private fun get(url: String) = http.newCall(Request.Builder().url(url).build()).execute()

    private fun entry(playlist: String) = playlist.lines().first { it.isNotBlank() && !it.startsWith("#") }

    @Test fun constructorDoesNoNetworkAndUrlIsOpaque() {
        stream().use {
            assertTrue(it.url.matches(Regex("http://127\\.0\\.0\\.1:\\d+/[0-9a-f-]{36}/master\\.m3u8")))
            assertFalse(it.url.contains(token))
            assertEquals(0, requests.size)
        }
    }

    @Test fun relaysMasterMediaAndSegmentWithTokenOnlyInHeader() {
        stream().use { stream ->
            val masterText = get(stream.url).use {
                assertEquals(200, it.code)
                assertEquals("application/vnd.apple.mpegurl", it.header("Content-Type"))
                it.body!!.string()
            }
            assertFalse(masterText.contains(token))
            val mediaUrl = stream.url.toHttpUrl().resolve(entry(masterText))!!
            assertTrue(mediaUrl.encodedPath.endsWith(".m3u8"))
            val mediaText = get(mediaUrl.toString()).use { it.body!!.string() }
            assertFalse(mediaText.contains(token))
            assertTrue(mediaText.contains("#EXT-X-ENDLIST"))
            get(mediaUrl.resolve(entry(mediaText))!!.toString()).use {
                assertEquals(200, it.code)
                assertEquals("G-segment", it.body!!.string())
            }
        }
        val info = requests.first()
        assertEquals("POST", info.method)
        val body = JSONObject(info.body.readUtf8())
        assertFalse(body.getBoolean("EnableDirectPlay"))
        assertEquals(PlaybackNegotiation.MAX_BITRATE, body.getJSONObject("DeviceProfile").getInt("MaxStreamingBitrate"))
        for (request in requests) {
            assertTrue(request.getHeader("Authorization")!!.contains("Token=\"$token\""))
            assertFalse(request.requestUrl.toString().contains(token))
        }
        val stop = waitFor { requests.firstOrNull { it.method == "DELETE" } }
        assertEquals("quest-device", stop.requestUrl!!.queryParameter("deviceId"))
        assertEquals("play1", stop.requestUrl!!.queryParameter("playSessionId"))
    }

    @Test fun malformedNegotiationReturnsBadGatewayAndAllowsRetry() {
        playbackInfo = "<html>Sign in</html>"
        stream().use { stream ->
            get(stream.url).use { assertEquals(502, it.code) }
            playbackInfo = null
            get(stream.url).use { assertEquals(200, it.code) }
        }
    }

    @Test fun refusesTokenLeftInPlaylistMetadata() {
        master = "#EXTM3U\n#unrecognized metadata $token\nmain.m3u8\n"
        stream().use { stream ->
            get(stream.url).use {
                assertEquals(502, it.code)
                assertFalse(it.body!!.string().contains(token))
            }
        }
    }

    @Test fun refusesUnknownPathsAndOtherMethods() {
        stream().use { stream ->
            val root = stream.url.removeSuffix("master.m3u8")
            get(root + "1.ts").use { assertEquals(404, it.code) }
            get(stream.url.replace(Regex("/[0-9a-f-]{36}/"), "/${java.util.UUID.randomUUID()}/")).use { assertEquals(404, it.code) }
            get("$root../master.m3u8").use { assertEquals(404, it.code) }
            http.newCall(Request.Builder().url(stream.url).head().build()).execute().use { assertEquals(404, it.code) }
        }
        assertTrue(requests.none { it.method == "POST" })
    }

    @Test fun refusesPlaylistEntriesOutsideTheItem() {
        for (bad in listOf("http://example.invalid/videos/$item/x.ts", "../../Users/x.m3u8",
                "/jf/videos/ffffffffffffffffffffffffffffffff/main.m3u8", "hls1/main/0.exe", "//127.0.0.1:1/x.ts")) {
            master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=1\n$bad\n"
            stream().use { stream -> assertThrows(IOException::class.java) { get(stream.url).use { it.body!!.string() } } }
        }
        master = "#EXTM3U\n#EXT-X-MEDIA:TYPE=AUDIO,URI=\"http://example.invalid/a.m3u8\"\n"
        stream().use { stream -> assertThrows(IOException::class.java) { get(stream.url).use { it.body!!.string() } } }
    }

    @Test fun refusesForeignTranscodingUrl() {
        transcodingUrl = "//example.invalid/videos/$item/master.m3u8"
        stream().use { stream -> assertThrows(IOException::class.java) { get(stream.url).use { it.body!!.string() } } }
        assertTrue(requests.none { it.requestUrl!!.encodedPath.endsWith("master.m3u8") })
    }

    @Test fun doesNotFollowRedirects() {
        segment = MockResponse().setResponseCode(302).setHeader("Location", "http://127.0.0.1:${server.port}/elsewhere")
        stream().use { stream ->
            val masterText = get(stream.url).use { it.body!!.string() }
            val mediaUrl = stream.url.toHttpUrl().resolve(entry(masterText))!!
            val mediaText = get(mediaUrl.toString()).use { it.body!!.string() }
            get(mediaUrl.resolve(entry(mediaText))!!.toString()).use { assertEquals(502, it.code) }
        }
        assertTrue(requests.none { it.requestUrl!!.encodedPath == "/elsewhere" })
    }

    @Test fun rejectsUnsafeAccounts() {
        val port = server.port
        assertThrows(IllegalArgumentException::class.java) {
            CompatibilityStream(Account("http://192.168.1.5:$port/", user, "N", token, "d"), item) }
        assertThrows(IllegalArgumentException::class.java) {
            CompatibilityStream(Account("http://127.0.0.1:$port/", user, "N", "bad\"token", "d"), item) }
        assertThrows(IllegalArgumentException::class.java) {
            CompatibilityStream(Account("http://127.0.0.1:$port/", user, "N", token, "d"), "../x") }
    }

    @Test fun closeRefusesNewConnections() {
        val stream = stream()
        stream.close()
        assertThrows(IOException::class.java) { get(stream.url).close() }
        assertEquals(0, requests.size)
    }

    private fun <T : Any> waitFor(find: () -> T?): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (true) {
            find()?.let { return it }
            assertTrue(System.nanoTime() < deadline)
            Thread.sleep(20)
        }
    }
}
