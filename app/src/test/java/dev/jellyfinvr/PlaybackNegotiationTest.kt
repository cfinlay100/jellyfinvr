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

    @Test fun copyPathsAskForUnlimitedVideoInFmp4WithoutSubtitles() {
        for (path in listOf(ServerPath.REMUX, ServerPath.AUDIO_ONLY)) {
            val body = PlaybackNegotiation.request("user", CompatQuality.LOW, path)
            assertFalse(body.getBoolean("EnableDirectPlay"))
            assertFalse(body.getBoolean("EnableDirectStream"))
            assertTrue(body.getBoolean("AllowVideoStreamCopy"))
            assertEquals(-1, body.getInt("SubtitleStreamIndex"))
            assertEquals(1_000_000_000, body.getInt("MaxStreamingBitrate"))
            val profile = body.getJSONObject("DeviceProfile")
            assertEquals(0, profile.getJSONArray("DirectPlayProfiles").length())
            assertEquals("External", profile.getJSONArray("SubtitleProfiles").getJSONObject(0).getString("Method"))
            val hls = profile.getJSONArray("TranscodingProfiles").getJSONObject(0)
            assertEquals("hls", hls.getString("Protocol"))
            assertEquals("mp4", hls.getString("Container"))
            assertEquals("h264,hevc,av1,vp9", hls.getString("VideoCodec"))
            // Jellyfin answers 400 to codec lists over 40 characters.
            assertTrue(hls.getString("AudioCodec").length <= 40)
            // The quality ceiling only applies to a conversion; nothing may limit the copied video.
            val codecs = profile.getJSONArray("CodecProfiles")
            assertTrue((0 until codecs.length()).none { codecs.getJSONObject(it).getString("Type") == "Video" })
            assertFalse(body.toString().contains("\"854\""))
        }
        val remux = PlaybackNegotiation.request("user", path = ServerPath.REMUX).getJSONObject("DeviceProfile")
        assertEquals("aac,mp3,ac3,eac3,flac,opus,alac", remux.getJSONArray("TranscodingProfiles").getJSONObject(0).getString("AudioCodec"))
        assertEquals(0, remux.getJSONArray("CodecProfiles").length())
        val audio = PlaybackNegotiation.request("user", path = ServerPath.AUDIO_ONLY).getJSONObject("DeviceProfile")
        val hls = audio.getJSONArray("TranscodingProfiles").getJSONObject(0)
        assertEquals("aac", hls.getString("AudioCodec"))
        assertEquals("2", hls.getString("MaxAudioChannels"))
        assertTrue(audio.getJSONArray("CodecProfiles").toString().contains("AudioChannels"))
        // Compatibility is unchanged by default.
        assertEquals(PlaybackNegotiation.request("user").toString(),
            PlaybackNegotiation.request("user", CompatQuality.DEFAULT, ServerPath.COMPATIBILITY).toString())
    }

    private fun copyAnswer(video: String?, audio: String?, reasons: String = "AudioCodecNotSupported,DirectPlayError"): JSONObject {
        val streams = JSONArray()
        video?.let { streams.put(JSONObject().put("Type", "Video").put("Codec", it).put("Index", 0)) }
        audio?.let { streams.put(JSONObject().put("Type", "Audio").put("Codec", "aac").put("Index", 1))
            .put(JSONObject().put("Type", "Audio").put("Codec", it).put("Index", 2)) }
        val url = "/videos/$item/master.m3u8?DeviceId=d&VideoCodec=h264,hevc&AudioStreamIndex=2&VideoBitrate=999808000" +
            "&MaxFramerate=10&maxwidth=1&AudioBitrate=192000&hevc-level=150&ApiKey=TOKEN&TranscodeReasons=$reasons"
        return JSONObject().put("PlaySessionId", "p").put("MediaSources", JSONArray().put(
            JSONObject().put("TranscodingUrl", url).put("MediaStreams", streams)))
    }

    @Test fun sourceLabelUsesSelectedAudioAndOnlyKnownNamesAndNumbers() {
        val answer = copyAnswer("HEVC", "truehd")
        answer.getJSONArray("MediaSources").getJSONObject(0).getJSONArray("MediaStreams")
            .getJSONObject(0).put("Width", 3840).put("Height", 2160).put("BitRate", 70000000)
        for (path in listOf(ServerPath.COMPATIBILITY, ServerPath.AUDIO_ONLY)) {
            val label = PlaybackNegotiation.session(answer, base, item, path).sourceLabel
            assertEquals("Original hevc · 3840×2160 · video 70.00 Mbps · audio truehd", label)
        }
        val unknown = PlaybackNegotiation.session(copyAnswer("https://example", "TOKEN"), base, item)
        assertEquals("Original other · — · video — · audio other", unknown.sourceLabel)
        assertNull(PlaybackNegotiation.session(copyAnswer(null, null), base, item).sourceLabel)
    }

    @Test fun copySessionDropsEncodeLimitsAndRemembersCodecs() {
        val session = PlaybackNegotiation.session(copyAnswer("HEVC", "ac3"), base, item, ServerPath.REMUX)
        assertEquals("https://media.example/jf/videos/$item/master.m3u8?DeviceId=d&VideoCodec=h264,hevc&AudioStreamIndex=2" +
            "&AudioBitrate=192000&hevc-level=150&TranscodeReasons=AudioCodecNotSupported,DirectPlayError", session.master.toString())
        assertEquals(ServerPath.REMUX, session.path)
        assertEquals("hevc", session.video)
        assertEquals("ac3", session.audio)
        // Compatibility keeps every limit: it is meant to convert.
        val converted = PlaybackNegotiation.session(copyAnswer("hevc", "ac3"), base, item)
        assertEquals("999808000", converted.master.queryParameter("VideoBitrate"))
        assertEquals(ServerPath.COMPATIBILITY, converted.path)
        // Audio-only titles have no video to encode.
        assertNull(PlaybackNegotiation.session(copyAnswer(null, "mp3"), base, item, ServerPath.REMUX).video)
    }

    @Test fun copySessionRefusesWhatTheServerWouldConvert() {
        fun refusal(answer: JSONObject, path: ServerPath) =
            assertThrows(PathRefused::class.java) { PlaybackNegotiation.session(answer, base, item, path) }.reason
        for (path in listOf(ServerPath.REMUX, ServerPath.AUDIO_ONLY)) {
            assertEquals(Refusal.VIDEO, refusal(copyAnswer("mpeg4", "aac"), path))
            assertEquals(Refusal.VIDEO, refusal(copyAnswer("vc1", "aac"), path))
            assertEquals(Refusal.VIDEO, refusal(copyAnswer("", "aac"), path))
            for (reason in listOf("VideoCodecNotSupported", "VideoRangeTypeNotSupported", "InterlacedVideoNotSupported",
                    "SubtitleCodecNotSupported", "RefFramesNotSupported")) {
                assertEquals(reason, Refusal.VIDEO, refusal(copyAnswer("h264", "aac", "ContainerNotSupported,$reason"), path))
            }
        }
        // The chosen track (index 2), not the first, decides whether Remux can copy the audio.
        assertEquals(Refusal.AUDIO, refusal(copyAnswer("h264", "dts"), ServerPath.REMUX))
        assertEquals(Refusal.AUDIO, refusal(copyAnswer("hevc", "truehd"), ServerPath.REMUX))
        PlaybackNegotiation.session(copyAnswer("hevc", "dts"), base, item, ServerPath.AUDIO_ONLY)
        // A video encode is never refused for the path that exists to convert.
        PlaybackNegotiation.session(copyAnswer("mpeg4", "dts", "VideoCodecNotSupported"), base, item)
    }

    @Test fun transcodingReportIsReadForThisDeviceAndCopyContainerOnly() {
        fun session(device: String, info: JSONObject?) = JSONObject().put("DeviceId", device).apply { info?.let { put("TranscodingInfo", it) } }
        fun info(container: String, video: Boolean, audio: Boolean) = JSONObject().put("Container", container)
            .put("IsVideoDirect", video).put("IsAudioDirect", audio).put("VideoCodec", "hevc").put("AudioCodec", "aac")
        val sessions = JSONArray()
            .put(session("other", info("mp4", true, true)))
            .put(session("quest", null))
            .put(session("quest", info("ts", false, false)))
            .put(session("quest", info("mp4", true, false)))
        assertEquals(PlaybackNegotiation.Transcoding(true, false, "mp4", "hevc", "aac"),
            PlaybackNegotiation.transcoding(sessions, "quest"))
        assertNull(PlaybackNegotiation.transcoding(sessions, "missing"))
        assertNull(PlaybackNegotiation.transcoding(JSONArray().put(session("quest", info("ts", true, true))), "quest"))
        assertNull(PlaybackNegotiation.transcoding(JSONArray().put(session("quest", JSONObject().put("Container", "mp4"))), "quest"))
    }

    @Test fun verifyRefusesAnyVideoEncodeAndRemuxAudioConversion() {
        val copied = PlaybackNegotiation.Transcoding(true, true, "mp4", "hevc", "ac3")
        val audioConverted = copied.copy(audioDirect = false, audioCodec = "aac")
        val encoded = copied.copy(videoDirect = false, videoCodec = "h264")
        assertNull(PlaybackNegotiation.verify(ServerPath.REMUX, copied))
        assertEquals(Refusal.AUDIO, PlaybackNegotiation.verify(ServerPath.REMUX, audioConverted))
        assertNull(PlaybackNegotiation.verify(ServerPath.AUDIO_ONLY, audioConverted))
        assertNull(PlaybackNegotiation.verify(ServerPath.AUDIO_ONLY, copied))
        for (path in listOf(ServerPath.REMUX, ServerPath.AUDIO_ONLY)) {
            assertEquals(Refusal.VIDEO, PlaybackNegotiation.verify(path, encoded))
            assertEquals(Refusal.UNCONFIRMED, PlaybackNegotiation.verify(path, null))
        }
        assertNull(PlaybackNegotiation.verify(ServerPath.COMPATIBILITY, encoded))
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

    private val quest = HardwareDecoders.of(listOf(
        HardwareDecoders.Decoder("video/avc", 4096, 4096, listOf(8)),
        HardwareDecoders.Decoder("video/hevc", 8192, 4320, listOf(1, 2)),
        HardwareDecoders.Decoder("video/hevc", 4096, 2304, listOf(1)),
        HardwareDecoders.Decoder("video/x-vnd.on2.vp9", 4096, 2304, listOf(1)),
        HardwareDecoders.Decoder("audio/mp4a-latm", 0, 0, emptyList()),
    ))

    @Test fun hardwareDecodersMergeByCodec() {
        assertEquals(listOf(
            HardwareDecoders.Codec("h264", 4096, 4096, tenBit = false),
            HardwareDecoders.Codec("hevc", 8192, 4320, tenBit = true),
            HardwareDecoders.Codec("vp9", 4096, 2304, tenBit = false),
        ), quest.codecs)
    }

    @Test fun directRequestOnlyAllowsHardwareSdrVideo() {
        val body = PlaybackNegotiation.directRequest("user", quest)
        assertTrue(body.getBoolean("EnableDirectPlay"))
        assertFalse(body.getBoolean("EnableTranscoding"))
        assertEquals(-1, body.getInt("SubtitleStreamIndex"))
        val profile = body.getJSONObject("DeviceProfile")
        val direct = profile.getJSONArray("DirectPlayProfiles").getJSONObject(0)
        assertEquals("h264,hevc,vp9", direct.getString("VideoCodec"))
        assertEquals("", direct.getString("Container"))
        assertEquals("", direct.getString("AudioCodec"))
        val codecs = profile.getJSONArray("CodecProfiles")
        assertEquals(3, codecs.length())
        val hevc = codecs.getJSONObject(1).getJSONArray("Conditions").toString()
        for (expected in listOf("\"8192\"", "\"4320\"", "\"10\"", "\"SDR\"")) assertTrue(expected, hevc.contains(expected))
        val h264 = codecs.getJSONObject(0).getJSONArray("Conditions")
        val depth = (0 until h264.length()).map(h264::getJSONObject).single { it.getString("Property") == "VideoBitDepth" }
        assertEquals("8", depth.getString("Value"))
        assertFalse(depth.getBoolean("IsRequired"))
        val range = (0 until h264.length()).map(h264::getJSONObject).single { it.getString("Property") == "VideoRangeType" }
        assertTrue(range.getBoolean("IsRequired"))
        // No hardware video decoders at all means nothing plays as it is.
        val none = PlaybackNegotiation.directRequest("user", HardwareDecoders(emptyList()))
        assertEquals(0, none.getJSONObject("DeviceProfile").getJSONArray("DirectPlayProfiles").length())
    }

    @Test fun decisionReadsDirectPlayAndDescribesTheVideo() {
        fun answer(direct: Boolean?, error: String? = null, stream: JSONObject? = null): JSONObject {
            val source = JSONObject()
            direct?.let { source.put("SupportsDirectPlay", it) }
            stream?.let { source.put("MediaStreams", JSONArray().put(JSONObject().put("Type", "Audio").put("Codec", "ac3")).put(it)) }
            return JSONObject().put("MediaSources", JSONArray().put(source)).apply { error?.let { put("ErrorCode", it) } }
        }
        val hdr = JSONObject().put("Type", "Video").put("Codec", "hevc").put("BitDepth", 10).put("VideoRangeType", "HDR10")
        assertEquals(PlaybackNegotiation.Decision.Original, PlaybackNegotiation.decision(answer(true)))
        assertEquals(PlaybackNegotiation.Decision.Convert("HEVC 10-bit HDR10"),
            PlaybackNegotiation.decision(answer(false, "NoCompatibleStream", hdr)))
        assertEquals(PlaybackNegotiation.Decision.Convert(null), PlaybackNegotiation.decision(answer(false)))
        assertEquals(PlaybackNegotiation.Decision.Convert("HEVC 10-bit Dolby Vision"), PlaybackNegotiation.decision(
            answer(false, stream = JSONObject(hdr.toString()).put("VideoRangeType", "DOVIWithHDR10"))))
        assertEquals(PlaybackNegotiation.Decision.Convert("H.264"), PlaybackNegotiation.decision(
            answer(false, stream = JSONObject().put("Type", "Video").put("Codec", "h264").put("VideoRangeType", "SDR"))))
        assertEquals(PlaybackNegotiation.Decision.Unknown, PlaybackNegotiation.decision(answer(null)))
        assertEquals(PlaybackNegotiation.Decision.Unknown, PlaybackNegotiation.decision(JSONObject().put("ErrorCode", "NotAllowed")))
    }
}
