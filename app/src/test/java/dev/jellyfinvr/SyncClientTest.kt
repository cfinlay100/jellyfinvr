package dev.jellyfinvr

import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** SyncClient's requests, credentials and WebSocket against a local stand-in server. */
class SyncClientTest {
    private val server = MockWebServer()
    private val token = "3f6c1a9e2b8d4f7a0c5e1b9d2a6f8c40"
    private val requests = LinkedBlockingQueue<RecordedRequest>()
    private val fromClient = LinkedBlockingQueue<String>()
    private val messages = CopyOnWriteArrayList<SyncMessage>()
    private val lost = LinkedBlockingQueue<String>()
    @Volatile private var serverSocket: WebSocket? = null
    @Volatile private var respond: (RecordedRequest) -> MockResponse = { MockResponse().setResponseCode(204) }
    private lateinit var account: Account
    private lateinit var client: SyncClient

    @Before fun setUp() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                if (request.path == "/jf/socket") return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { serverSocket = webSocket }
                    override fun onMessage(webSocket: WebSocket, text: String) { fromClient += text }
                    override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                })
                return respond(request)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        account = Account("http://127.0.0.1:${server.port}/jf", "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d", "alice", token, "quest-0f1e2d3c")
        client = SyncClient(account, { messages += it }, { lost += it })
    }

    @After fun tearDown() {
        client.close()
        runCatching { serverSocket?.close(1000, null) }
        server.shutdown()
    }

    private fun next() = requireNotNull(requests.poll(5, TimeUnit.SECONDS)) { "No request" }

    private fun assertSigned(request: RecordedRequest) {
        assertEquals("""MediaBrowser Client="JellyfinVR", Device="Quest", DeviceId="quest-0f1e2d3c", Version="${BuildConfig.VERSION_NAME}", Token="$token"""",
            request.getHeader("Authorization"))
        assertFalse("Token in URL", request.requestUrl.toString().contains(token))
    }

    @Test fun requestsAreSignedAndShapedForJellyfin() {
        respond = { request ->
            when (request.path) {
                "/jf/SyncPlay/List" -> MockResponse().setBody("""[{"GroupId":"f4faf129e15c4ef79fddace6c6bb101d","GroupName":"Film night",
                    "State":"Playing","Participants":["bob","carol"],"LastUpdatedAt":"2026-12-17T02:22:47Z"},{"GroupId":"bad"}]""")
                "/jf/SyncPlay/New" -> MockResponse().setBody("""{"GroupId":"f4faf129e15c4ef79fddace6c6bb101d"}""")
                else -> MockResponse().setResponseCode(204)
            }
        }
        assertEquals(listOf(SyncGroup("f4faf129e15c4ef79fddace6c6bb101d", "Film night", listOf("bob", "carol"), "Playing")),
            client.groups())
        assertSigned(next())
        client.create("alice's group")
        next().also {
            assertSigned(it)
            assertEquals("POST", it.method)
            assertEquals("alice's group", JSONObject(it.body.readUtf8()).getString("GroupName"))
        }
        client.join("F4FAF129-E15C-4EF7-9FDD-ACE6C6BB101D")
        assertEquals("f4faf129e15c4ef79fddace6c6bb101d", JSONObject(next().body.readUtf8()).getString("GroupId"))
        client.send(SyncRequest.Seek(60_000))
        assertEquals(600_000_000L, JSONObject(next().body.readUtf8()).getLong("PositionTicks"))
        client.send(SyncRequest.Ready(1_765_938_196_062, 1_500, false, "0ba08e58d06a493abe2acbf3037d6141"))
        next().also {
            assertEquals("/jf/SyncPlay/Ready", it.path)
            val body = JSONObject(it.body.readUtf8())
            assertEquals("2025-12-17T02:23:16.062Z", body.getString("When"))
            assertEquals(15_000_000L, body.getLong("PositionTicks"))
            assertFalse(body.getBoolean("IsPlaying"))
            assertEquals("0ba08e58d06a493abe2acbf3037d6141", body.getString("PlaylistItemId"))
        }
        client.send(SyncRequest.NewQueue("ed68012c357409210cc5d316fb9c93b6", 2_000))
        next().also {
            val body = JSONObject(it.body.readUtf8())
            assertEquals("ed68012c357409210cc5d316fb9c93b6", body.getJSONArray("PlayingQueue").getString(0))
            assertEquals(20_000_000L, body.getLong("StartPositionTicks"))
        }
        client.send(SyncRequest.Pause)
        assertEquals("/jf/SyncPlay/Pause", next().path)
        client.leave()
        assertEquals("/jf/SyncPlay/Leave", next().path)
    }

    @Test fun clockIsMeasuredAndTheRoundTripReported() {
        var t = 0L
        client.close()
        client = SyncClient(account, { }, { }, clock = { t.also { t += 20 } })
        respond = { request ->
            if (request.path == "/jf/GetUtcTime") MockResponse().setBody(
                """{"RequestReceptionTime":"1970-01-01T00:00:05.010Z","ResponseTransmissionTime":"1970-01-01T00:00:05.010Z"}""")
            else MockResponse().setResponseCode(204)
        }
        client.syncClock(1)
        assertEquals("/jf/GetUtcTime", next().path)
        // Sent at 0, answered at 20 locally; the server stamped 5.010 s in the middle.
        assertEquals(5_000L, client.serverOffsetMs())
        next().also {
            assertEquals("/jf/SyncPlay/Ping", it.path)
            assertEquals(20L, JSONObject(it.body.readUtf8()).getLong("Ping"))
        }
    }

    @Test fun webSocketUsesTheHeaderDeliversMessagesAndKeepsAlive() {
        client.connect()
        val upgrade = next()
        assertEquals("/jf/socket", upgrade.path)
        assertSigned(upgrade)
        val socket = requireNotNull(serverSocket)
        socket.send("""{"MessageType":"ForceKeepAlive","Data":20}""")
        assertEquals("""{"MessageType":"KeepAlive"}""", fromClient.poll(5, TimeUnit.SECONDS))
        socket.send("""{"MessageType":"SyncPlayGroupUpdate","Data":{"GroupId":"f4faf129e15c4ef79fddace6c6bb101d","Type":"StateUpdate",
            "Data":{"State":"Paused","Reason":"Pause"}}}""")
        socket.send("""{"MessageType":"Play","Data":{}}""")
        val deadline = System.currentTimeMillis() + 5_000
        while (messages.size < 2 && System.currentTimeMillis() < deadline) Thread.sleep(10)
        assertEquals(listOf(SyncMessage.KeepAlive(20), SyncMessage.State("Paused")), messages.toList())
        socket.close(1001, "going away")
        assertEquals("Lost the SyncPlay connection. Playing on your own.", lost.poll(5, TimeUnit.SECONDS))
    }

    @Test fun closingDoesNotReportALostConnection() {
        client.connect()
        next()
        client.close()
        assertNull(lost.poll(500, TimeUnit.MILLISECONDS))
    }

    @Test fun serverRefusalsBecomeSafeMessages() {
        fun failure(code: Int): SyncException {
            respond = { MockResponse().setResponseCode(code).setHeader("Location", "https://evil.example/").setBody("secret $token") }
            try {
                client.groups()
            } catch (e: SyncException) {
                next()
                assertFalse(e.message!!.contains(token))
                assertFalse(e.message!!.contains("127.0.0.1"))
                return e
            }
            fail("No failure for $code")
            throw AssertionError()
        }
        assertEquals(SyncException.Kind.UNSUPPORTED, failure(404).kind)
        assertEquals(SyncException.Kind.DENIED, failure(403).kind)
        failure(401).also {
            assertEquals(SyncException.Kind.EXPIRED, it.kind)
            assertEquals(JellyfinClient.SESSION_EXPIRED, it.message)
        }
        // Redirects are never followed, so the token can't be carried elsewhere.
        assertEquals("The server redirected the request", failure(302).message)
        assertEquals(4, server.requestCount)
    }

    @Test fun unreachableServerIsANetworkError() {
        server.shutdown()
        try {
            client.groups()
            fail()
        } catch (e: SyncException) {
            assertEquals(SyncException.Kind.NETWORK, e.kind)
            assertEquals("Can't reach the server", e.message)
        }
    }

    @Test fun refusesAccountsItShouldNotSendCredentialsFor() {
        fun refused(changed: Account) = try {
            SyncClient(changed, {}, {}).close()
            false
        } catch (_: IllegalArgumentException) {
            true
        }
        assertTrue(refused(account.copy(server = "http://jellyfin.example")))
        assertTrue(refused(account.copy(server = "http://user:pw@127.0.0.1:${server.port}")))
        assertTrue(refused(account.copy(token = "bad\"token")))
        assertTrue(refused(account.copy(userId = "../x")))
        assertFalse(refused(account.copy(server = "https://jellyfin.example/base")))
    }

    @Test fun groupTitleIsReadForTheUserAndOnlyIfItIsVideo() {
        respond = { MockResponse().setBody("""{"Items":[{"Id":"ed68012c357409210cc5d316fb9c93b6","Name":"Signal","Type":"Movie",
            "RunTimeTicks":3600000000,"ImageTags":{"Primary":"abc123"}}]}""") }
        val title = requireNotNull(client.title("ed68012c357409210cc5d316fb9c93b6"))
        assertEquals(listOf("Signal", "Movie"), listOf(title.name, title.type))
        assertEquals(360_000L, title.durationMs)
        next().also {
            assertSigned(it)
            assertEquals("ed68012c357409210cc5d316fb9c93b6", it.requestUrl!!.queryParameter("ids"))
            assertEquals(account.userId, it.requestUrl!!.queryParameter("userId"))
        }
        respond = { MockResponse().setBody("""{"Items":[{"Id":"ed68012c357409210cc5d316fb9c93b6","Name":"Song","Type":"Audio"}]}""") }
        assertNull(client.title("ed68012c357409210cc5d316fb9c93b6"))
    }
}
