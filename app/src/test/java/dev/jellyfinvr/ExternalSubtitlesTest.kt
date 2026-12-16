package dev.jellyfinvr

import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class ExternalSubtitlesTest {
    @get:Rule val temp = TemporaryFolder()

    private val userId = "4d9a8e7f6b5c4a3b2c1d0e9f8a7b6c5d"
    private val token = "3f6c1a9e2b8d4f7a0c5e1b9d2a6f8c40"
    private val itemId = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
    private lateinit var server: MockWebServer
    private lateinit var client: JellyfinClient
    private lateinit var account: Account
    private lateinit var cache: File
    /** Responses by the last path segment, e.g. "Items" or "Stream.srt" for index 3 as "3/Stream.srt". */
    private val routes = mutableMapOf<String, () -> MockResponse>()

    private val srt = "1\n00:00:01,000 --> 00:00:02,000\nHello\n"
    private val vtt = "WEBVTT\n\n00:01.000 --> 00:02.000\nHi\n"
    private val ass = "[Script Info]\nScriptType: v4.00+\n\n[Events]\nDialogue: 0,0:00:01.00,0:00:02.00,Default,,0,0,0,,Olá\n"

    @Before fun start() {
        server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.requestUrl!!.pathSegments
                val key = if (path.last() == "Items") "Items" else path.takeLast(2).joinToString("/")
                return routes[key]?.invoke() ?: MockResponse().setResponseCode(404)
            }
        }
        server.start(InetAddress.getByName("127.0.0.1"), 0)
        client = JellyfinClient("http://127.0.0.1:${server.port}", "quest-0f1e2d3c")
        account = Account(client.server, userId, "alice", token, "quest-0f1e2d3c")
        cache = temp.newFolder("cache")
    }

    @After fun stop() = server.shutdown()

    private fun stream(index: Int, codec: String, language: String = "eng", title: String = "Track $index") =
        """{"Type":"Subtitle","Index":$index,"Codec":"$codec","IsExternal":true,"IsTextSubtitleStream":true,
           "Language":"$language","DisplayTitle":"$title","Path":"/media/secret/x.$index.$codec"}"""

    private fun list(vararg streams: String) {
        routes["Items"] = {
            MockResponse().setBody("""{"Items":[{"Id":"$itemId","MediaSources":[{"Id":"$itemId","MediaStreams":[${streams.joinToString(",")}]}]}]}""")
        }
    }

    private fun serve(index: Int, ext: String, body: String) {
        routes["$index/Stream.$ext"] = { MockResponse().setBody(body) }
    }

    private fun serve(index: Int, ext: String, body: ByteArray) {
        routes["$index/Stream.$ext"] = { MockResponse().setBody(Buffer().write(body)) }
    }

    private fun root() = File(cache, ExternalSubtitles.ROOT)

    @Test fun downloadsTextSubtitlesToPrivateFilesAndDeletesThemOnClose() {
        list(stream(2, "srt", title = "English"), stream(3, "webvtt", "fre"), stream(4, "ass", "por", "Português"))
        serve(2, "srt", srt)
        serve(3, "vtt", vtt)
        serve(4, "ass", ass)
        val subtitles = ExternalSubtitles(cache)
        val files = subtitles.load(client, account, itemId)

        assertEquals(listOf("external-2", "external-3", "external-4"), files.map { it.id })
        assertEquals(listOf("application/x-subrip", "text/vtt", "text/x-ssa"), files.map { it.mimeType })
        assertEquals(listOf("English", "Track 3", "Português"), files.map { it.label })
        assertEquals(listOf("eng", "fre", "por"), files.map { it.language })
        assertEquals(listOf(srt, vtt, ass), files.map { it.file.readText(Charsets.UTF_8) })
        val dir = files.first().file.parentFile!!
        assertEquals(root(), dir.parentFile)
        assertEquals(listOf("0.srt", "1.vtt", "2.ass"), dir.list()!!.sorted())
        assertTrue(dir.name.matches(Regex("[0-9a-f-]{36}")))
        for (file in files) {
            assertTrue(file.file.canRead())
            assertFalse(file.file.path.contains("secret"))
            assertFalse(file.file.readText().contains(token))
        }
        // Every request carried the token in the header and nowhere else.
        repeat(server.requestCount) {
            val sent = server.takeRequest()
            assertFalse(sent.path!!.contains(token))
            assertTrue(sent.getHeader("Authorization")!!.endsWith("Token=\"$token\""))
        }

        subtitles.close()
        assertFalse(dir.exists())
        files.forEach { assertFalse(it.file.exists()) }
        subtitles.close()
        assertThrows(IllegalStateException::class.java) { subtitles.load(client, account, itemId) }
    }

    @Test fun leavesOutSubtitlesThatFailOrDoNotLookRight() {
        list(
            stream(1, "srt"), stream(2, "srt"), stream(3, "srt"), stream(4, "vtt"), stream(5, "ass"),
            stream(6, "srt"), stream(7, "srt"),
        )
        routes["1/Stream.srt"] = { MockResponse().setResponseCode(500) }
        serve(2, "srt", "<!DOCTYPE html><html>error --> </html>")
        serve(3, "srt", byteArrayOf(0x31, 0x0A, 0x00, 0x2D, 0x2D, 0x3E))
        serve(4, "vtt", "00:01.000 --> 00:02.000\nNo header\n")
        serve(5, "ass", "[Script Info]\nNo events\n")
        serve(6, "srt", "x".repeat(2048) + srt)
        serve(7, "srt", srt)
        val subtitles = ExternalSubtitles(cache, ExternalSubtitles.Limits(maxBytes = 1024))
        val files = subtitles.load(client, account, itemId)
        assertEquals(listOf("external-7"), files.map { it.id })
        assertEquals(listOf("0.srt"), files.single().file.parentFile!!.list()!!.toList())
        subtitles.close()
    }

    @Test fun failedListingOrNoSubtitlesLeaveNothingBehind() {
        routes["Items"] = { MockResponse().setResponseCode(500) }
        assertEquals(emptyList<SubtitleFile>(), ExternalSubtitles(cache).load(client, account, itemId))
        list()
        assertEquals(emptyList<SubtitleFile>(), ExternalSubtitles(cache).load(client, account, itemId))
        list(stream(1, "srt"))
        assertEquals(emptyList<SubtitleFile>(), ExternalSubtitles(cache).load(client, account, itemId))
        assertFalse(root().exists() && root().list()!!.isNotEmpty())
    }

    @Test fun expiredSessionStopsTheLoad() {
        list(stream(1, "srt"), stream(2, "srt"))
        routes["1/Stream.srt"] = { MockResponse().setResponseCode(401) }
        serve(2, "srt", srt)
        assertEquals(emptyList<SubtitleFile>(), ExternalSubtitles(cache).load(client, account, itemId))
        assertEquals(2, server.requestCount)
    }

    @Test fun capsTracksAndTotalSize() {
        list(*Array(6) { stream(it, "srt") })
        repeat(6) { serve(it, "srt", srt + "x".repeat(400)) }
        val byCount = ExternalSubtitles(cache, ExternalSubtitles.Limits(maxTracks = 2)).load(client, account, itemId)
        assertEquals(listOf("external-0", "external-1"), byCount.map { it.id })
        val bySize = ExternalSubtitles(cache, ExternalSubtitles.Limits(maxBytes = 1024, maxTotalBytes = 1000))
            .load(client, account, itemId)
        assertEquals(listOf("external-0", "external-1"), bySize.map { it.id })
    }

    @Test fun overallDeadlineStopsSlowServers() {
        list(*Array(4) { stream(it, "srt") })
        repeat(4) { index ->
            routes["$index/Stream.srt"] = { MockResponse().setBody(srt).setBodyDelay(400, TimeUnit.MILLISECONDS) }
        }
        val started = System.nanoTime()
        val files = ExternalSubtitles(cache, ExternalSubtitles.Limits(requestTimeoutMs = 2_000, deadlineMs = 1_000))
            .load(client, account, itemId)
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("took $tookMs ms", tookMs < 1_800)
        assertTrue(files.size in 1..2)
    }

    @Test fun closingDuringLoadKeepsNothing() {
        lateinit var subtitles: ExternalSubtitles
        list(stream(1, "srt"), stream(2, "srt"), stream(3, "srt"))
        serve(1, "srt", srt)
        routes["2/Stream.srt"] = {
            subtitles.close()
            MockResponse().setBody(srt)
        }
        serve(3, "srt", srt)
        subtitles = ExternalSubtitles(cache)
        assertEquals(emptyList<SubtitleFile>(), subtitles.load(client, account, itemId))
        assertEquals(emptyList<String>(), root().list()?.toList().orEmpty())
        assertEquals(3, server.requestCount)
    }

    @Test fun closedBeforeLoadDoesNoRequests() {
        val subtitles = ExternalSubtitles(cache)
        subtitles.close()
        assertEquals(emptyList<SubtitleFile>(), subtitles.load(client, account, itemId))
        assertEquals(0, server.requestCount)
    }

    @Test fun sweepRemovesLeftoversButKeepsOpenSessions() {
        val stale = File(root(), "0b1c2d3e-dead-beef-0000-000000000000").apply { mkdirs() }
        File(stale, "0.srt").writeText(srt)
        list(stream(1, "srt"))
        serve(1, "srt", srt)
        val open = ExternalSubtitles(cache)
        val file = open.load(client, account, itemId).single().file
        ExternalSubtitles.sweep(cache)
        assertFalse(stale.exists())
        assertTrue(file.exists())
        open.close()
        ExternalSubtitles.sweep(File(cache, "missing"))
    }

    @Test fun normalizesEncodingsToPlainText() {
        val bom = byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + srt.toByteArray()
        assertEquals(srt, SubtitleText.normalize(bom, SubtitleFormat.SRT))
        val utf16 = byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + vtt.toByteArray(Charsets.UTF_16LE)
        assertEquals(vtt, SubtitleText.normalize(utf16, SubtitleFormat.VTT))
        val utf16be = byteArrayOf(0xFE.toByte(), 0xFF.toByte()) + ass.toByteArray(Charsets.UTF_16BE)
        assertEquals(ass, SubtitleText.normalize(utf16be, SubtitleFormat.ASS))
        // Not UTF-8: read as Windows-1252, the usual encoding of older files.
        val legacy = "1\n00:00:01,000 --> 00:00:02,000\nCafé ’\n".toByteArray(charset("windows-1252"))
        assertEquals("1\n00:00:01,000 --> 00:00:02,000\nCafé ’\n", SubtitleText.normalize(legacy, SubtitleFormat.SRT))
        assertEquals("WEBVTT\r\n\r\n00:01.000 --> 00:02.000\r\nA\r\n",
            SubtitleText.normalize("WEBVTT\r\n\r\n00:01.000 --> 00:02.000\r\nA\r\n".toByteArray(), SubtitleFormat.VTT))
        assertNull(SubtitleText.normalize(ByteArray(0), SubtitleFormat.SRT))
        assertNull(SubtitleText.normalize("   \n".toByteArray(), SubtitleFormat.SRT))
        assertNull(SubtitleText.normalize(srt.toByteArray(), SubtitleFormat.ASS))
        assertNull(SubtitleText.normalize("1\n00:00:01,000 --> 00:00:02,000\n\u0001\n".toByteArray(), SubtitleFormat.SRT))
        assertEquals(SubtitleFormat.SRT, SubtitleFormat.of("SubRip"))
        assertNull(SubtitleFormat.of("pgssub"))
        assertNull(SubtitleFormat.of(null))
    }
}
