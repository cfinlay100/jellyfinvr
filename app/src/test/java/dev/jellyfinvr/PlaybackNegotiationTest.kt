package dev.jellyfinvr

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class PlaybackNegotiationTest {
    private val item = "0123456789abcdef0123456789abcdef"
    private val base = "https://media.example/jf/".toHttpUrl()

    @Test fun profileAsksForH264SdrAacHlsWithinLimits() {
        val body = PlaybackNegotiation.request("user")
        assertFalse(body.getBoolean("EnableDirectPlay"))
        assertFalse(body.getBoolean("EnableDirectStream"))
        val profile = body.getJSONObject("DeviceProfile")
        assertEquals(0, profile.getJSONArray("DirectPlayProfiles").length())
        val hls = profile.getJSONArray("TranscodingProfiles").getJSONObject(0)
        assertEquals("hls", hls.getString("Protocol"))
        assertEquals("h264", hls.getString("VideoCodec"))
        assertEquals("aac", hls.getString("AudioCodec"))
        val text = profile.getJSONArray("CodecProfiles").toString()
        for (expected in listOf("\"1920\"", "\"1080\"", "\"SDR\"", "\"8\"")) assertTrue(expected, text.contains(expected))
    }

    @Test fun qualityCeilingLimitsSizeAndBitrate() {
        val body = PlaybackNegotiation.request("user", CompatQuality.MEDIUM)
        assertEquals(4_000_000, body.getInt("MaxStreamingBitrate"))
        val profile = body.getJSONObject("DeviceProfile")
        assertEquals(4_000_000, profile.getInt("MaxStreamingBitrate"))
        val text = profile.getJSONArray("CodecProfiles").toString()
        for (expected in listOf("\"1280\"", "\"720\"", "\"4000000\"")) assertTrue(expected, text.contains(expected))
        assertFalse(text.contains("\"1920\""))
    }

    @Test fun qualityChoicesCycleAndRestore() {
        assertEquals(CompatQuality.STANDARD, CompatQuality.DEFAULT)
        assertEquals(CompatQuality.MEDIUM, CompatQuality.STANDARD.next())
        assertEquals(CompatQuality.HIGH, CompatQuality.LOW.next())
        assertEquals(CompatQuality.LOW, CompatQuality.restore("LOW"))
        assertEquals(CompatQuality.DEFAULT, CompatQuality.restore("ULTRA"))
        assertEquals(CompatQuality.DEFAULT, CompatQuality.restore(null))
    }

    @Test fun sessionDropsKeyAndKeepsBasePath() {
        val answer = JSONObject().put("PlaySessionId", "abc").put("MediaSources", JSONArray().put(
            JSONObject().put("TranscodingUrl", "/videos/$item/master.m3u8?DeviceId=d&api_key=TOKEN&ApiKey=TOKEN")))
        val session = PlaybackNegotiation.session(answer, base, item)
        assertEquals("https://media.example/jf/videos/$item/master.m3u8?DeviceId=d", session.master.toString())
        assertEquals("abc", session.playSessionId)
    }

    @Test fun sessionRejectsMissingOrForeignUrls() {
        for (url in listOf(null, "", "https://evil.example/videos/$item/master.m3u8", "//evil.example/x.m3u8",
                "/videos/$item/stream.mkv", "/Users/$item/master.m3u8")) {
            val source = JSONObject().apply { url?.let { put("TranscodingUrl", it) } }
            val answer = JSONObject().put("MediaSources", JSONArray().put(source))
            assertThrows(url, IOException::class.java) { PlaybackNegotiation.session(answer, base, item) }
        }
    }

    @Test fun rewriteMapsEveryUriAndRejectsEscapes() {
        val source = "https://media.example/jf/videos/$item/main.m3u8".toHttpUrl()
        val seen = mutableListOf<String>()
        val text = "#EXTM3U\n#EXT-X-MAP:URI=\"hls1/main/-1.mp4?api_key=T\"\n#EXTINF:3,\nhls1/main/0.mp4?x=1&api_key=T\n"
        val out = PlaybackNegotiation.rewrite(text, source, base, item) { seen += it.toString(); "n${seen.size}" }
        assertEquals("#EXTM3U\n#EXT-X-MAP:URI=\"n1\"\n#EXTINF:3,\nn2\n", out)
        assertEquals("https://media.example/jf/videos/$item/hls1/main/0.mp4?x=1", seen[1])
        for (bad in listOf("../../Users/a.ts", "http://media.example/jf/videos/$item/a.ts", "a.exe", "%2e%2e/%2e%2e/a.ts")) {
            assertThrows(bad, IOException::class.java) { PlaybackNegotiation.rewrite("#EXTM3U\n$bad\n", source, base, item) { "x" } }
        }
    }
}
