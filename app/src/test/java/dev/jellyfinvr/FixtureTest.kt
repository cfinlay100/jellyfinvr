package dev.jellyfinvr

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.util.UUID

/** Opt-in only. Use a disposable loopback fixture (scripts/fixture.py) with synthetic films and two episodes. */
class FixtureTest {
    @Test fun accountLibraryOriginalStreamAndResume() {
        val port = System.getenv("JVR_FIXTURE_PORT")?.toIntOrNull()
        assumeTrue(port != null)
        val base = "http://127.0.0.1:$port"
        val api = JellyfinClient(base, UUID.randomUUID().toString())
        val a = api.login("tester", requireNotNull(System.getenv("JVR_FIXTURE_PASSWORD")))
        val http = OkHttpClient.Builder().followRedirects(false).build()
        try {
            val music = MusicClient(a)
            assertTrue(music.hasMusic())
            val album = music.albums(0, 10).items.single { it.name == "Transit" }
            val tracks = music.tracks(album.id)
            assertEquals(listOf("Note 1", "Note 2"), tracks.map { it.name })
            for (track in tracks) {
                val stream = music.stream(track.id)
                assertFalse(stream.url.toString().contains(a.token))
                http.newCall(stream).execute().use { response ->
                    assertEquals(200, response.code)
                    assertTrue(response.header("Content-Type").orEmpty().startsWith("audio/"))
                    assertTrue(response.body!!.source().request(4096))
                }
            }
            val movie = api.list(a, "movies").single { it.name == "Signal" }
            val cache = java.nio.file.Files.createTempDirectory("subtitle-test").toFile()
            try {
                ExternalSubtitles(cache).use { sidecars ->
                    val files = sidecars.load(api, a, movie.id)
                    assertEquals("SRT, WebVTT, ASS and SSA sidecars", 4, files.size)
                    assertEquals(4, files.map { it.language }.distinct().size)
                    assertTrue(files.all { it.file.readText().contains("test subtitle") })
                }
                assertFalse(cache.walk().any { it.isFile })
            } finally {
                cache.deleteRecursively()
            }
            val chapters = api.chapters(a, movie.id)
            assertEquals(listOf("Opening" to 0L, "Heist" to 120_000L), chapters.map { it.name to it.startMs })
            val image = requireNotNull(chapters.first().image) { "No chapter still" }
            assertTrue(requireNotNull(api.chapterImage(a, movie.id, image)).size > 100)
            val grid = requireNotNull(api.trickplay(a, movie.id)) { "No trickplay metadata" }
            assertTrue(requireNotNull(api.trickplayTile(a, movie.id, grid, 0)).size > 100)
            val details = api.details(a, movie.id)
            assertEquals("Nothing stays new.", details.tagline)
            assertEquals(listOf("Drama"), details.genres.map { it.name })
            assertEquals(listOf("Ada Vale" to "Pilot"), details.cast.map { it.person.name to it.role })
            assertEquals(1, details.versions)
            assertEquals(1, api.trailers(a, movie.id).size)
            assertTrue(api.list(a, "genre", details.genres.single().id).any { it.id == movie.id })
            assertTrue(api.list(a, "person", details.cast.single().person.id).any { it.id == movie.id })
            api.list(a, "suggested")
            val series = api.list(a, "series").first()
            val season = api.list(a, "children", series.id).first()
            val episodes = api.list(a, "children", season.id)
            assertEquals(listOf("Episode", "Episode"), episodes.map { it.type })
            assertEquals(episodes[1].id, api.nextEpisode(a, episodes[0])?.id)
            assertNull(api.nextEpisode(a, episodes[1]))
            // The fixture has no intro or credits markers; the endpoint still has to answer.
            assertEquals(emptyList<Segment>(), api.segments(a, episodes[0].id))
            assertTrue(api.list(a, "latest").isNotEmpty())
            api.list(a, "next")
            assertTrue(api.list(a, "search", query = "Signal").any { it.id == movie.id })
            api.favorite(a, movie.id, true)
            assertTrue(api.list(a, "favorites").any { it.id == movie.id })
            api.favorite(a, movie.id, false)
            api.watched(a, movie.id, true)
            assertTrue(api.list(a, "movies").first { it.id == movie.id }.played)
            api.watched(a, movie.id, false)
            OriginalStream(a.server, movie.id, a.token).use { source ->
                for (start in listOf(0, 123456)) {
                    val request = Request.Builder().url(source.url)
                        .header("Range", "bytes=$start-${start+4095}").build()
                    http.newCall(request).execute().use {
                        assertEquals(206, it.code)
                        assertEquals(4096, it.body!!.bytes().size)
                    }
                }
            }
            // The server decides from the headset's hardware decoders whether the original plays as it is.
            fun decide(vararg decoders: HardwareDecoders.Decoder) = PlaybackNegotiation.decision(
                api.playbackInfo(a, movie.id, PlaybackNegotiation.directRequest(a.userId, HardwareDecoders.of(decoders.toList()))))
            assertEquals(PlaybackNegotiation.Decision.Original, decide(HardwareDecoders.Decoder("video/avc", 1920, 1080, listOf(8))))
            assertEquals(PlaybackNegotiation.Decision.Convert("H.264"), decide(HardwareDecoders.Decoder("video/hevc", 1920, 1080, listOf(1))))
            assertEquals(PlaybackNegotiation.Decision.Convert("H.264"), decide(HardwareDecoders.Decoder("video/avc", 64, 64, listOf(8))))
            // Each Converted choice reaches the server as its size and bitrate ceiling.
            for (q in CompatQuality.entries) {
                val url = api.playbackInfo(a, movie.id, PlaybackNegotiation.request(a.userId, q))
                    .getJSONArray("MediaSources").getJSONObject(0).getString("TranscodingUrl").let { "http://x$it".toHttpUrl() }
                assertEquals(q.width.toString(), url.queryParameter("MaxWidth"))
                assertEquals(q.height.toString(), url.queryParameter("MaxHeight"))
                assertTrue(url.queryParameter("VideoBitrate")!!.toInt() <= q.bitrate)
            }
            CompatibilityStream(a, movie.id).use { source ->
                assertTrue(source.url.endsWith(".m3u8"))
                fun entry(text: String) = text.lines().first { it.isNotBlank() && !it.startsWith("#") }
                fun text(url: okhttp3.HttpUrl) = http.newCall(Request.Builder().url(url).build()).execute().use {
                    assertEquals(200, it.code)
                    it.body!!.string().also { body -> assertFalse(body.contains(a.token)) }
                }
                val master = source.url.toHttpUrl()
                val media = master.resolve(entry(text(master)))!!
                val playlist = text(media)
                assertTrue(playlist.contains("#EXT-X-ENDLIST"))
                http.newCall(Request.Builder().url(media.resolve(entry(playlist))!!).build()).execute().use {
                    assertEquals(200, it.code)
                    val bytes = it.body!!.bytes()
                    assertTrue(bytes.size > 188)
                    assertEquals(0x47, bytes[0].toInt())  // MPEG-TS sync byte
                }
            }
            // Remux and audio conversion copy the video; the server's own report has to say so.
            val films = api.list(a, "movies").associateBy { it.name }
            val main10 = HardwareDecoders(listOf(HardwareDecoders.Codec("hevc", 3840, 2160, true)))
            fun negotiate(title: String) = PlaybackNegotiation.decision(api.playbackInfo(a,
                films.getValue(title).id, PlaybackNegotiation.directRequest(a.userId, main10)))
            assertEquals(PlaybackNegotiation.Decision.Original, negotiate("Prism"))
            assertTrue("PQ should go to the server", negotiate("Range") is PlaybackNegotiation.Decision.Convert)
            assertTrue("HLG should go to the server", negotiate("Broadcast") is PlaybackNegotiation.Decision.Convert)
            fun copied(title: String, path: ServerPath): PlaybackNegotiation.Transcoding =
                CompatibilityStream(a, films.getValue(title).id, path = path).use { source ->
                    source.media3Timing = true
                    source.prepare()
                    assertTrue(source.sourceLabel?.startsWith("Original ") == true)
                    val master = source.url.toHttpUrl()
                    val text = { url: okhttp3.HttpUrl -> http.newCall(Request.Builder().url(url).build()).execute().use {
                        assertEquals("$title $path $url", 200, it.code)
                        it.body!!.string().also { body -> assertFalse(body.contains(a.token)) }
                    } }
                    fun entry(text: String) = text.lines().first { it.isNotBlank() && !it.startsWith("#") }
                    val media = master.resolve(entry(text(master)))!!
                    val playlist = text(media)
                    val init = Regex("URI=\"([^\"]+)\"").find(playlist)!!.groupValues[1]
                    for (segment in listOf(init, entry(playlist))) {
                        http.newCall(Request.Builder().url(media.resolve(segment)!!).build()).execute().use {
                            assertEquals("$title $path ${source.refusal}", 200, it.code)
                            val box = String(it.body!!.bytes().copyOfRange(4, 8))
                            assertTrue(box, box in setOf("ftyp", "styp", "moof"))  // fMP4
                        }
                    }
                    assertNull(source.refusal)
                    requireNotNull(source.transcoding)
                }
            // No stream bitrate in the file: without dropping the server's limits this one was re-encoded.
            assertEquals(true to true, copied("Signal", ServerPath.REMUX).let { it.videoDirect to it.audioDirect })
            assertEquals(true to true, copied("Prism", ServerPath.REMUX).let { it.videoDirect to it.audioDirect })
            copied("Prism", ServerPath.AUDIO_ONLY).let {
                assertTrue(it.videoDirect)
                assertFalse(it.audioDirect)
                assertEquals("hevc", it.videoCodec)
                assertEquals("aac", it.audioCodec)
            }
            for (title in listOf("Audio", "Core", "Plus", "Lossless", "Voice", "Stereo")) {
                val info = copied(title, ServerPath.AUDIO_ONLY)
                assertTrue(title, info.videoDirect)
                assertFalse(title, info.audioDirect)
                assertEquals(title, "h264", info.videoCodec)
                assertEquals(title, "aac", info.audioCodec)
            }
            // MPEG-4 video can only be encoded: both copy paths refuse before anything starts.
            for (path in listOf(ServerPath.REMUX, ServerPath.AUDIO_ONLY)) {
                CompatibilityStream(a, films.getValue("Relic").id, path = path).use { source ->
                    assertEquals(Refusal.VIDEO, assertThrows(PathRefused::class.java) { source.prepare() }.reason)
                    http.newCall(Request.Builder().url(source.url).build()).execute().use { assertEquals(502, it.code) }
                }
            }
            val reporter = ProgressReporter(a, movie.id)
            reporter.start(0)
            reporter.progress(80000, true)
            reporter.stop(80000)
            val deadline = System.nanoTime() + 10_000_000_000L
            while (api.list(a, "resume").none { it.id == movie.id && it.resumeMs == 80000L }) {
                assertTrue("Resume did not reach server", System.nanoTime() < deadline)
                Thread.sleep(200)
            }
            val quick = JellyfinClient(base, UUID.randomUUID().toString())
            val link = quick.beginQuickConnect()
            assertNull(quick.pollQuickConnect(link))
            val request = Request.Builder().url("$base/QuickConnect/Authorize?code=${link.code}")
                .header("Authorization", "MediaBrowser Token=\"${a.token}\"")
                .post(ByteArray(0).toRequestBody()).build()
            http.newCall(request).execute().use { assertEquals(200, it.code) }
            val second = requireNotNull(quick.pollQuickConnect(link))
            assertEquals(a.userId, second.userId)
            quick.logout(second)
        } finally {
            api.logout(a)
        }
        assertThrows(java.io.IOException::class.java) { api.list(a, "movies") }
    }
}
