package dev.jellyfinvr

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

/**
 * Pure helpers for the compatibility (server transcode) route: the PlaybackInfo request that asks
 * Jellyfin for H.264 SDR + AAC HLS within a [CompatQuality] ceiling, the parsing of its answer, and the
 * playlist checks that keep every relayed request inside `/Videos/{item}/` on the same server.
 */
internal object PlaybackNegotiation {
    private val ENTRY = Regex("[A-Za-z0-9._-]{1,128}\\.(m3u8|ts|mp4|m4s|aac|vtt)")
    private val URI_ATTRIBUTE = Regex("URI=\"([^\"]*)\"")
    private val KEYS = setOf("api_key", "apikey")

    class Session(val master: HttpUrl, val playSessionId: String?)

    /** Body for `POST /Items/{id}/PlaybackInfo`. Direct play and remux are off: always HLS. */
    fun request(userId: String, quality: CompatQuality = CompatQuality.DEFAULT): JSONObject {
        val bitrate = quality.bitrate
        fun condition(kind: String, property: String, value: String) = JSONObject()
            .put("Condition", kind).put("Property", property).put("Value", value).put("IsRequired", true)
        val video = JSONObject().put("Type", "Video").put("Codec", "h264").put("Conditions", JSONArray()
            .put(condition("LessThanEqual", "Width", quality.width.toString()))
            .put(condition("LessThanEqual", "Height", quality.height.toString()))
            .put(condition("LessThanEqual", "VideoBitDepth", "8"))
            .put(condition("EqualsAny", "VideoRangeType", "SDR"))
            .put(condition("EqualsAny", "VideoProfile", "high|main|baseline|constrained baseline"))
            .put(condition("LessThanEqual", "VideoLevel", "51"))
            .put(condition("LessThanEqual", "VideoBitrate", bitrate.toString())))
        val audio = JSONObject().put("Type", "VideoAudio").put("Codec", "aac").put("Conditions", JSONArray()
            .put(condition("LessThanEqual", "AudioChannels", "2")))
        val hls = JSONObject().put("Container", "ts").put("Type", "Video").put("Protocol", "hls")
            .put("Context", "Streaming").put("VideoCodec", "h264").put("AudioCodec", "aac")
            .put("MaxAudioChannels", "2").put("MinSegments", 1).put("BreakOnNonKeyFrames", false)
        val profile = JSONObject()
            .put("Name", "JellyfinVR compatibility")
            .put("MaxStreamingBitrate", bitrate)
            .put("MaxStaticBitrate", bitrate)
            .put("DirectPlayProfiles", JSONArray())
            .put("TranscodingProfiles", JSONArray().put(hls))
            .put("ContainerProfiles", JSONArray())
            .put("CodecProfiles", JSONArray().put(video).put(audio))
            // Burned-in subtitles would force a video encode; leave subtitle choice to a later change.
            .put("SubtitleProfiles", JSONArray())
        return JSONObject()
            .put("UserId", userId)
            .put("MaxStreamingBitrate", bitrate)
            .put("StartTimeTicks", 0)
            .put("EnableDirectPlay", false)
            .put("EnableDirectStream", false)
            .put("EnableTranscoding", true)
            .put("AllowVideoStreamCopy", true)
            .put("AllowAudioStreamCopy", true)
            .put("AutoOpenLiveStream", false)
            .put("DeviceProfile", profile)
    }

    /** Reads the HLS master URL from a PlaybackInfo answer. The URL's own key is dropped. */
    fun session(response: JSONObject, base: HttpUrl, item: String): Session {
        val source = response.optJSONArray("MediaSources")?.optJSONObject(0)
            ?: throw IOException("Server offered no media source")
        val path = source.optString("TranscodingUrl", "")
        if (!path.startsWith("/") || path.startsWith("//")) throw IOException("Server can't transcode this title")
        val master = (base.toString().trimEnd('/') + path).toHttpUrlOrNull()?.let(::withoutKey)
        if (master == null || !allowed(master, base, item) || !master.encodedPath.endsWith(".m3u8")) {
            throw IOException("Unexpected transcoding URL")
        }
        val session = response.optString("PlaySessionId", "").takeIf { it.matches(Regex("[A-Za-z0-9._-]{1,128}")) }
        return Session(master, session)
    }

    /** True only for `{base}/Videos/{item}/.../{file}.{hls extension}` on the base's origin. */
    fun allowed(url: HttpUrl, base: HttpUrl, item: String): Boolean {
        if (url.scheme != base.scheme || url.host != base.host || url.port != base.port) return false
        if (url.username.isNotEmpty() || url.password.isNotEmpty() || url.fragment != null) return false
        val prefix = base.pathSegments.filter { it.isNotEmpty() }
        val path = url.pathSegments
        if (path.size < prefix.size + 3 || path.subList(0, prefix.size) != prefix) return false
        val rest = path.subList(prefix.size, path.size)
        if (!rest[0].equals("videos", ignoreCase = true)) return false
        if (!rest[1].replace("-", "").equals(item, ignoreCase = true)) return false
        if (rest.any { it.isEmpty() || it == "." || it == ".." || it.contains('/') || it.contains('\\') }) return false
        return ENTRY.matches(rest.last())
    }

    fun withoutKey(url: HttpUrl): HttpUrl {
        val builder = url.newBuilder()
        url.queryParameterNames.filter { it.lowercase() in KEYS }.forEach { builder.removeAllQueryParameters(it) }
        return builder.build()
    }

    /**
     * Rewrites every URI in an HLS playlist through [local], which maps an allowed upstream URL to
     * a local relative name. Throws on any entry that leaves the allowed paths.
     */
    fun rewrite(text: String, source: HttpUrl, base: HttpUrl, item: String, local: (HttpUrl) -> String): String {
        fun map(uri: String): String {
            val upstream = source.resolve(uri.trim())?.let(::withoutKey)
            if (upstream == null || !allowed(upstream, base, item)) throw IOException("Unexpected playlist entry")
            return local(upstream)
        }
        return text.lineSequence().joinToString("\n") { line ->
            when {
                line.isBlank() -> line
                line.startsWith("#") -> URI_ATTRIBUTE.replace(line) { "URI=\"${map(it.groupValues[1])}\"" }
                else -> map(line)
            }
        }
    }
}
