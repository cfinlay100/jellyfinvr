package dev.jellyfinvr

import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.QueueDispatcher
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class ProgressReporterTest {
    private val item = "0123456789abcdef0123456789abcdef"
    private val token = "temporary-session"
    private lateinit var server: MockWebServer
    private var now = 0L

    @Before fun setUp() {
        server = MockWebServer().apply {
            // An empty queue answers 404 instead of hanging the client.
            dispatcher = QueueDispatcher().apply { setFailFast(true) }
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
    }

    @After fun tearDown() = server.shutdown()

    private fun account(base: String = "http://127.0.0.1:${server.port}/jellyfin/") =
        Account(base, "user", "Name", token, "quest-device")

    private fun reporter(base: String = "http://127.0.0.1:${server.port}/jellyfin/", id: String = item) =
        ProgressReporter(account(base), id).apply {
            intervalMs = 10_000
            clock = { now }
        }

    private fun ok(count: Int = 1) = repeat(count) { server.enqueue(MockResponse().setResponseCode(204)) }

    private fun next(): RecordedRequest = requireNotNull(server.takeRequest(5, TimeUnit.SECONDS)) { "no request" }

    private fun RecordedRequest.json() = JSONObject(body.readUtf8())

    private fun assertQuiet() = assertNull(server.takeRequest(300, TimeUnit.MILLISECONDS))

    @Test fun startsAtResumePositionWithTokenOnlyInHeader() {
        ok()
        val reporter = reporter()
        reporter.start(90_000)
        val sent = next()
        assertEquals("POST", sent.method)
        assertEquals("/jellyfin/Sessions/Playing", sent.path)
        assertFalse(sent.requestUrl.toString().contains(token))
        assertTrue(sent.getHeader("Authorization")!!.contains("Token=\"$token\""))
        assertTrue(sent.getHeader("Authorization")!!.contains("DeviceId=\"quest-device\""))
        val body = sent.json()
        assertEquals(item, body.getString("ItemId"))
        assertEquals(900_000_000L, body.getLong("PositionTicks"))
        assertFalse(body.getBoolean("IsPaused"))
        assertFalse(sent.body.toString().contains(token))
        reporter.stop()
    }

    @Test fun dashedItemIdIsNormalised() {
        ok()
        val reporter = reporter(id = "01234567-89ab-cdef-0123-456789abcdef")
        reporter.start(0)
        assertEquals(item, next().json().getString("ItemId"))
        reporter.stop()
    }

    @Test fun progressIsThrottledButStillSent() {
        ok(3)
        val reporter = reporter()
        reporter.start(0)
        next()
        for (second in 1..9) {
            now = second * 1_000L
            reporter.progress(second * 1_000L, paused = false)
        }
        assertQuiet()
        now = 10_000
        reporter.progress(10_000, paused = false)
        val sent = next()
        assertEquals("/jellyfin/Sessions/Playing/Progress", sent.path)
        val body = sent.json()
        assertEquals(100_000_000L, body.getLong("PositionTicks"))
        assertEquals("TimeUpdate", body.getString("EventName"))
        now = 11_000
        reporter.progress(11_000, paused = false)
        assertQuiet()
        reporter.stop()
        next()
    }

    @Test fun pauseAndResumeAreSentImmediately() {
        ok(3)
        val reporter = reporter()
        reporter.start(5_000)
        next()
        now = 1_000
        reporter.progress(6_000, paused = true)
        val paused = next().json()
        assertTrue(paused.getBoolean("IsPaused"))
        assertEquals("Pause", paused.getString("EventName"))
        assertEquals(60_000_000L, paused.getLong("PositionTicks"))
        now = 4_000
        reporter.progress(6_000, paused = true)
        assertQuiet()
        now = 5_000
        reporter.progress(6_000, paused = false)
        val resumed = next().json()
        assertFalse(resumed.getBoolean("IsPaused"))
        assertEquals("Unpause", resumed.getString("EventName"))
        reporter.stop()
        next()
    }

    @Test fun seeksAreSentImmediatelyForwardAndBack() {
        ok(4)
        val reporter = reporter()
        reporter.start(60_000)
        next()
        now = 1_000
        reporter.progress(61_000, paused = false)
        assertQuiet()
        now = 2_000
        reporter.progress(72_000, paused = false) // +10 s seek
        assertEquals(720_000_000L, next().json().getLong("PositionTicks"))
        now = 3_000
        reporter.progress(63_000, paused = false) // -10 s seek
        assertEquals(630_000_000L, next().json().getLong("PositionTicks"))
        now = 4_000
        reporter.progress(64_000, paused = false)
        assertQuiet()
        reporter.stop()
        next()
    }

    @Test fun fasterPlaybackIsNotMistakenForASeek() {
        ok(3)
        val reporter = reporter().apply { speed = 3f }
        reporter.start(0)
        next()
        now = 2_000
        reporter.progress(6_000, paused = false)
        assertQuiet()
        now = 4_000
        reporter.progress(30_000, paused = false) // a real seek still goes out
        assertEquals(300_000_000L, next().json().getLong("PositionTicks"))
        reporter.stop()
        next()
    }

    @Test fun reportsDirectPlayByDefaultAndTranscodeForCompatibility() {
        ok(4)
        ProgressReporter(account(), item).apply { start(0); stop() }
        assertEquals("DirectPlay", next().json().getString("PlayMethod"))
        assertEquals("DirectPlay", next().json().getString("PlayMethod"))
        ProgressReporter(account(), item, method = ProgressReporter.PlayMethod.TRANSCODE).apply { start(0); stop() }
        assertEquals("Transcode", next().json().getString("PlayMethod"))
        assertEquals("Transcode", next().json().getString("PlayMethod"))
    }

    @Test fun forceSendsRegardlessOfThrottle() {
        ok(3)
        val reporter = reporter()
        reporter.start(0)
        next()
        now = 500
        reporter.progress(500, paused = false, force = true)
        assertEquals("/jellyfin/Sessions/Playing/Progress", next().path)
        reporter.stop()
        next()
    }

    @Test fun stopSendsFinalPositionOnceAndSilencesLaterCalls() {
        ok(3)
        val reporter = reporter()
        reporter.start(0)
        next()
        reporter.stop(123_000)
        reporter.stop(999_000)
        reporter.progress(5_000, paused = false, force = true)
        reporter.start(1_000)
        assertTrue(reporter.awaitFinished(5_000))
        val sent = next()
        assertEquals("/jellyfin/Sessions/Playing/Stopped", sent.path)
        assertEquals(1_230_000_000L, sent.json().getLong("PositionTicks"))
        assertQuiet()
    }

    @Test fun stopWithoutPositionUsesLastSeen() {
        ok(3)
        val reporter = reporter()
        reporter.start(0)
        next()
        now = 1_000
        reporter.progress(1_000, paused = false)
        reporter.stop()
        assertEquals(10_000_000L, next().json().getLong("PositionTicks"))
    }

    @Test fun closeAfterSeekReportsTheNewPosition() {
        ok(3)
        val reporter = reporter()
        reporter.start(0)
        next()
        now = 1_000
        reporter.progress(30_000, paused = false)
        assertEquals(300_000_000L, next().json().getLong("PositionTicks"))
        reporter.stop(30_500)
        val stopped = next()
        assertEquals("/jellyfin/Sessions/Playing/Stopped", stopped.path)
        assertEquals(305_000_000L, stopped.json().getLong("PositionTicks"))
    }

    @Test fun stopSupersedesProgressStillQueued() {
        // Hold the worker on the start call so the progress update is still queued at stop.
        server.enqueue(MockResponse().setResponseCode(204).setBodyDelay(500, TimeUnit.MILLISECONDS))
        ok(2)
        val reporter = reporter()
        reporter.start(0)
        now = 1_000
        reporter.progress(1_000, paused = true)
        reporter.stop(1_000)
        assertTrue(reporter.awaitFinished(5_000))
        assertEquals(listOf("Sessions/Playing", "Sessions/Playing/Stopped"),
            List(server.requestCount) { next().path!!.removePrefix("/jellyfin/") })
    }

    @Test fun requestsStayOrdered() {
        ok(5)
        val reporter = reporter()
        val seen = mutableListOf<String>()
        fun take() = seen.add(next().path!!.removePrefix("/jellyfin/"))
        reporter.start(0)
        take()
        now = 1_000
        reporter.progress(1_000, paused = true)
        take()
        now = 2_000
        reporter.progress(1_000, paused = false)
        take()
        reporter.stop(2_000)
        take()
        assertEquals(
            listOf("Sessions/Playing", "Sessions/Playing/Progress", "Sessions/Playing/Progress", "Sessions/Playing/Stopped"),
            seen
        )
        assertQuiet()
    }

    @Test fun failedSourceNeverStartedSendsNothing() {
        val reporter = reporter()
        reporter.progress(1_000, paused = false, force = true)
        reporter.stop()
        assertTrue(reporter.awaitFinished(5_000))
        assertQuiet()
        assertEquals(0, server.requestCount)
    }

    @Test fun networkAndServerFailuresAreSwallowed() {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setBody("not json"))
        val reporter = reporter()
        reporter.start(0)
        next()
        now = 20_000
        reporter.progress(20_000, paused = false)
        next()
        reporter.stop()
        assertTrue(reporter.awaitFinished(10_000))
        assertTrue(server.requestCount >= 3) // start, progress and a stop attempt
        server.shutdown()
        val dead = reporter()
        dead.start(0)
        dead.progress(1_000, paused = true)
        dead.stop()
        assertTrue(dead.awaitFinished(20_000))
    }

    @Test fun rejectedCredentialsStopFurtherCalls() {
        server.enqueue(MockResponse().setResponseCode(401))
        val reporter = reporter()
        reporter.start(0)
        next()
        Thread.sleep(200)
        reporter.progress(1_000, paused = true)
        reporter.stop()
        assertTrue(reporter.awaitFinished(5_000))
        assertQuiet()
        assertEquals(1, server.requestCount)
    }

    @Test fun redirectsAreNotFollowed() {
        server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/elsewhere")))
        val reporter = reporter()
        reporter.start(0)
        next()
        reporter.stop()
        assertTrue(reporter.awaitFinished(10_000))
        assertTrue(server.requestCount <= 3)
        while (true) {
            val seen = server.takeRequest(100, TimeUnit.MILLISECONDS) ?: break
            assertTrue(seen.path!!.startsWith("/jellyfin/Sessions/Playing"))
        }
    }

    @Test fun refusesInsecureOrMalformedTargets() {
        for ((base, id) in listOf(
            "http://example.com/" to item,
            "http://localhost:${server.port}/" to item,
            "https://user:pw@example.com/" to item,
            "http://127.0.0.1:${server.port}/?x=1" to item,
            "not a url" to item,
            "http://127.0.0.1:${server.port}/" to "../etc",
        )) {
            val reporter = reporter(base, id)
            reporter.start(0)
            reporter.progress(1_000, paused = true, force = true)
            reporter.stop()
            assertTrue(base, reporter.awaitFinished(5_000))
        }
        assertEquals(0, server.requestCount)
    }

    @Test fun refusesCredentialsThatCouldBreakTheHeader() {
        val bad = Account("http://127.0.0.1:${server.port}/", "u", "n", "tok\"en\r\nX: y", "dev")
        val reporter = ProgressReporter(bad, item)
        reporter.start(0)
        reporter.stop()
        assertTrue(reporter.awaitFinished(5_000))
        assertEquals(0, server.requestCount)
    }
}
