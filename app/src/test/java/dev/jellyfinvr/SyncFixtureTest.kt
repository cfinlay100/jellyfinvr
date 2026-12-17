package dev.jellyfinvr

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.time.Instant
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Opt-in only, against the disposable loopback fixture (scripts/fixture.py). This device joins a
 * group made by a second session that speaks the protocol the way Jellyfin's web client does,
 * then the two play, pause, seek and resync together.
 */
class SyncFixtureTest {
    private val port = System.getenv("JVR_FIXTURE_PORT")?.toIntOrNull()
    private val base = "http://127.0.0.1:$port"
    private val json = "application/json".toMediaType()
    private val http = OkHttpClient.Builder().followRedirects(false).build()

    /** This device's player, simulated in real time: it plays as soon as it opens, like the engines. */
    private class Sim : SyncPlayer {
        override var itemId: String? = null
        private var from = 0L
        private var at = 0L
        var paused = true
            private set
        val position get() = if (paused) from else from + (SyncClient.monotonicMs() - at)
        override fun pause() { from = position; paused = true }
        override fun resume() { if (paused) { at = SyncClient.monotonicMs(); paused = false } }
        var seeks = 0
        override fun seekTo(positionMs: Long) { from = positionMs; at = SyncClient.monotonicMs(); seeks++ }
        override fun open(itemId: String, startMs: Long) {
            this.itemId = itemId
            from = startMs
            at = SyncClient.monotonicMs()
            paused = false
        }
    }

    /** A second Jellyfin client: it readies itself whenever the group loads or seeks. */
    private inner class Other(private val account: Account) {
        val commands = CopyOnWriteArrayList<JSONObject>()
        val updates = CopyOnWriteArrayList<JSONObject>()
        private val worker = Executors.newSingleThreadExecutor()
        @Volatile private var entry: String? = null
        private val auth = """MediaBrowser Client="Jellyfin Web", Device="Browser", DeviceId="${account.deviceId}", Version="10", Token="${account.token}""""
        private val socket: WebSocket

        init {
            val opened = LinkedBlockingQueue<Boolean>()
            socket = http.newWebSocket(Request.Builder().url("$base/socket").header("Authorization", auth).build(),
                object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) { opened += true }
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val message = JSONObject(text)
                        val data = message.optJSONObject("Data") ?: return
                        when (message.optString("MessageType")) {
                            "SyncPlayCommand" -> {
                                commands += data
                                if (data.getString("Command") == "Seek") ready(data.getLong("PositionTicks"))
                            }
                            "SyncPlayGroupUpdate" -> {
                                updates += data
                                if (data.optString("Type") == "PlayQueue") {
                                    val queue = data.getJSONObject("Data")
                                    val list = queue.getJSONArray("Playlist")
                                    if (list.length() > 0) {
                                        entry = list.getJSONObject(queue.getInt("PlayingItemIndex")).getString("PlaylistItemId")
                                        ready(queue.getLong("StartPositionTicks"))
                                    }
                                }
                            }
                        }
                    }
                })
            assertEquals(true, opened.poll(10, TimeUnit.SECONDS))
        }

        private fun ready(ticks: Long) = worker.execute {
            val id = entry ?: return@execute
            post("SyncPlay/Ready", JSONObject().put("When", Instant.now().toString()).put("PositionTicks", ticks)
                .put("IsPlaying", false).put("PlaylistItemId", id))
        }

        fun post(path: String, body: JSONObject? = null): String {
            val request = Request.Builder().url("$base/$path").header("Authorization", auth)
                .post((body?.toString() ?: "").toRequestBody(json)).build()
            return http.newCall(request).execute().use {
                assertTrue("$path: HTTP ${it.code}", it.isSuccessful)
                it.body!!.string()
            }
        }

        fun close() {
            socket.close(1000, null)
            worker.shutdown()
        }
    }

    private fun login(user: String, password: String, device: String) =
        JellyfinClient(base, device).login(user, password)

    @Test fun joinPlayPauseSeekAndResyncWithASecondClient() {
        assumeTrue(port != null)
        val password = requireNotNull(System.getenv("JVR_FIXTURE_PASSWORD"))
        val quest = login("tester", password, "quest-sync-" + UUID.randomUUID())
        val web = login("tester", password, "web-sync-" + UUID.randomUUID())
        val film = JellyfinClient(base, quest.deviceId).list(quest, "movies").single { it.name == "Signal" }
        val other = Other(web)
        val inbox = LinkedBlockingQueue<SyncMessage>()
        val lost = LinkedBlockingQueue<String>()
        val notices = CopyOnWriteArrayList<String>()
        val client = SyncClient(quest, { inbox += it }, { lost += it })
        val sim = Sim()
        val session = SyncSession(sim, client::send, SyncClient::monotonicMs, { notices += it })
        fun serverNow() = SyncClient.monotonicMs() + session.clockOffsetMs

        /** The main loop: messages, player ticks and scheduled starts, until [done] or a timeout. */
        fun pump(what: String, timeoutMs: Long = 10_000, done: () -> Boolean) {
            val deadline = System.currentTimeMillis() + timeoutMs
            while (System.currentTimeMillis() < deadline) {
                inbox.poll(10, TimeUnit.MILLISECONDS)?.let(session::onMessage)
                session.onTime(sim.position, sim.paused)
                session.tick()
                if (done()) return
            }
            fail("Timed out waiting for $what")
        }

        try {
            // The other client starts a group with the film.
            val created = JSONObject(other.post("SyncPlay/New", JSONObject().put("GroupName", "Film night")))
            val groupId = requireNotNull(SyncMessages.id(created.get("GroupId")))
            other.post("SyncPlay/SetNewQueue", JSONObject().put("PlayingQueue", JSONArray().put(film.id))
                .put("PlayingItemPosition", 0).put("StartPositionTicks", 0))

            // This device finds it and joins, and opens the group's title.
            client.connect()
            client.syncClock(3)
            session.clockOffsetMs = client.serverOffsetMs()
            assertTrue("Clocks on one host agree", abs(session.clockOffsetMs - (System.currentTimeMillis() - SyncClient.monotonicMs())) < 1_000)
            val listed = client.groups().single { it.id == groupId }
            assertEquals("Film night", listed.name)
            session.begin(offer = true)
            client.join(groupId)
            pump("the group's title") { sim.itemId == film.id.lowercase() && session.group != null }
            assertEquals(client.title(film.id)?.name, "Signal")
            pump("this device to hold still") { sim.paused }

            // Play: everyone starts at the server's moment.
            other.post("SyncPlay/Unpause")
            pump("the group to start") { !sim.paused && session.state == "Playing" }
            val start = other.commands.last { it.getString("Command") == "Unpause" }
            val expected = start.getLong("PositionTicks") / 10_000 + (serverNow() - SyncMessages.time(start.getString("When"))!!)
            assertTrue("In step: ${sim.position} vs $expected", abs(sim.position - expected) < 250)

            // Pause from the other client.
            Thread.sleep(1_500)
            other.post("SyncPlay/Pause")
            pump("the group to pause") { sim.paused && session.state == "Paused" }
            val pause = other.commands.last { it.getString("Command") == "Pause" }
            assertTrue(abs(pause.getLong("PositionTicks") / 10_000 - sim.position) <= 400)
            assertTrue(sim.position in 1_000L..4_000L)

            // Seek from the other client: both reload there and the group waits for this device.
            other.post("SyncPlay/Seek", JSONObject().put("PositionTicks", 120_000L * 10_000))
            pump("the seek") { sim.position == 120_000L }
            other.post("SyncPlay/Unpause")
            pump("the group to start after seeking") { !sim.paused && session.state == "Playing" }
            assertTrue(sim.position in 120_000L..121_500L)

            // Resync: this player falls 5 s behind (a stall); it skips back into step on its own.
            Thread.sleep(2_500)
            sim.seekTo(sim.position - 5_000)
            sim.seeks = 0
            pump("drift correction") { sim.seeks > 0 }
            val playing = other.commands.last { it.getString("Command") == "Unpause" }
            val now = playing.getLong("PositionTicks") / 10_000 + (serverNow() - SyncMessages.time(playing.getString("When"))!!)
            assertTrue("Back in step: ${sim.position} vs $now", abs(sim.position - now) < 600)

            // This viewer's pause reaches the other client, and the player moves only when the server says so.
            val pausesBefore = other.commands.count { it.getString("Command") == "Pause" }
            session.togglePlay()
            assertFalse(sim.paused)
            pump("this viewer's pause") { sim.paused && other.commands.count { it.getString("Command") == "Pause" } > pausesBefore }

            // Ask the server to resync a member: an Unpause while it plays re-sends the start to that member.
            other.post("SyncPlay/Unpause")
            pump("playing again") { !sim.paused }
            val commandsBefore = other.commands.size
            client.send(SyncRequest.Unpause)
            val settled = System.currentTimeMillis() + 1_500
            pump("the server's resync") { System.currentTimeMillis() > settled }
            assertFalse(sim.paused)
            assertEquals("Playing", session.state)
            assertEquals("Only this device is resynced", commandsBefore, other.commands.size)

            // Leaving tells the other client; this player keeps going solo.
            client.leave()
            pump("leaving") { !session.active }
            assertFalse(sim.paused)
            val gone = System.currentTimeMillis() + 5_000
            while (other.updates.none { it.optString("Type") == "UserLeft" } && System.currentTimeMillis() < gone) Thread.sleep(20)
            assertTrue(other.updates.any { it.optString("Type") == "UserLeft" })

            // Creating a group from this device offers the film already playing.
            session.begin(offer = true)
            client.create("tester's group")
            pump("this device's own group") { session.active && session.group?.name == "tester's group" }
            pump("the new group's queue") { sim.paused }
            assertTrue(client.groups().any { it.name == "tester's group" && it.state != "Idle" })
            client.leave()
            pump("leaving again") { !session.active }
            assertTrue(lost.isEmpty())
        } finally {
            runCatching { client.leave() }
            client.close()
            runCatching { other.post("SyncPlay/Leave") }
            other.close()
        }
    }

    @Test fun accountsWithoutSyncPlayAreToldSoAndNothingElseBreaks() {
        assumeTrue(port != null)
        val password = requireNotNull(System.getenv("JVR_FIXTURE_PASSWORD"))
        val admin = login("tester", password, "admin-" + UUID.randomUUID())
        val auth = """MediaBrowser Client="Fixture", Device="Fixture", DeviceId="${admin.deviceId}", Version="1", Token="${admin.token}""""
        fun call(path: String, body: JSONObject? = null) = http.newCall(Request.Builder().url("$base/$path")
            .header("Authorization", auth).apply { if (body != null) post(body.toString().toRequestBody(json)) }.build())
            .execute().use { assertTrue("$path: HTTP ${it.code}", it.isSuccessful); it.body!!.string() }
        val name = "nosync" + UUID.randomUUID().toString().take(8)
        val secret = UUID.randomUUID().toString()
        val user = JSONObject(call("Users/New", JSONObject().put("Name", name).put("Password", secret)))
        val id = user.getString("Id")
        val policy = user.getJSONObject("Policy").put("SyncPlayAccess", "None")
        call("Users/$id/Policy", policy)
        try {
            val account = login(name, secret, "quest-nosync-" + UUID.randomUUID())
            SyncClient(account, {}, {}).use { client ->
                try {
                    client.groups()
                    fail("Listing should be refused")
                } catch (e: SyncException) {
                    assertEquals(SyncException.Kind.DENIED, e.kind)
                    assertEquals("This account isn't allowed to use SyncPlay", e.message)
                }
            }
            // The library still works for that account.
            assertTrue(JellyfinClient(base, account.deviceId).list(account, "movies").isNotEmpty())
        } finally {
            http.newCall(Request.Builder().url("$base/Users/$id").header("Authorization", auth).delete().build()).execute().close()
        }
    }
}
