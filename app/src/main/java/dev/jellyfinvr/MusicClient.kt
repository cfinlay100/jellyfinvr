package dev.jellyfinvr

import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.Buffer
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException

/** One song of an album, in album order. */
data class MusicTrack(
    val id: String,
    val name: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val number: Int? = null,
    val disc: Int? = null,
)

/**
 * Blocking client for the music part of a Jellyfin library. Call it from a worker thread.
 *
 * Like [JellyfinClient], it only talks to [Account.server]: the token travels as a header, never
 * in a URL, and redirects are refused so it can't reach another host. Failures throw
 * [IOException] with a message that is safe to show; a rejected session is exactly
 * [JellyfinClient.SESSION_EXPIRED].
 */
class MusicClient(private val account: Account) {
    private val base: HttpUrl = JellyfinClient.normalize(account.server)

    init {
        // Never send a token to a server other than the one that issued it.
        require(base.toString().trimEnd('/') == account.server) { "Account belongs to another server" }
        require(account.token.matches(SAFE_VALUE)) { "Invalid session" }
        require(account.deviceId.matches(SAFE_VALUE)) { "Invalid device ID" }
        require(account.userId.matches(ID)) { "Invalid user ID" }
    }

    /** The Authorization header for this account. Keep it out of logs and URLs. */
    internal val authorization: String =
        """MediaBrowser Client="JellyfinVR", Device="Quest", DeviceId="${account.deviceId}", Version="${BuildConfig.VERSION_NAME}", Token="${account.token}""""

    /** True when one of the user's libraries is a music library. */
    fun hasMusic(): Boolean {
        val url = url("UserViews").newBuilder().addQueryParameter("userId", account.userId).build()
        val views = json(url).optJSONArray("Items") ?: throw unexpected()
        return (0 until views.length()).any {
            views.optJSONObject(it)?.string("CollectionType").equals("music", ignoreCase = true)
        }
    }

    /** One page of albums by name, as [Title]s of type MusicAlbum with the album artist as subtitle. */
    fun albums(start: Int, limit: Int): LibraryPage {
        require(start >= 0) { "start must not be negative" }
        require(limit in 1..MAX_PAGE) { "limit must be 1..$MAX_PAGE" }
        val url = url("Items").newBuilder()
            .addQueryParameter("userId", account.userId)
            .addQueryParameter("includeItemTypes", "MusicAlbum")
            .addQueryParameter("recursive", "true")
            .addQueryParameter("sortBy", "SortName")
            .addQueryParameter("sortOrder", "Ascending")
            .addQueryParameter("enableImageTypes", "Primary")
            .addQueryParameter("imageTypeLimit", "1")
            .addQueryParameter("startIndex", start.toString())
            .addQueryParameter("limit", limit.toString())
            .build()
        val json = json(url)
        val items = json.optJSONArray("Items") ?: throw unexpected()
        val total = (json.opt("TotalRecordCount") as? Number)?.toInt()
        val albums = parse(items) { album(it) }
        return LibraryPage(albums, if (total != null) start + items.length() < total else items.length() >= limit)
    }

    /** The songs of album [albumId], by disc and track number. */
    fun tracks(albumId: String): List<MusicTrack> {
        val url = url("Items").newBuilder()
            .addQueryParameter("userId", account.userId)
            .addQueryParameter("parentId", itemId(albumId))
            .addQueryParameter("includeItemTypes", "Audio")
            .addQueryParameter("recursive", "true")
            .addQueryParameter("sortBy", "ParentIndexNumber,IndexNumber,SortName")
            .addQueryParameter("sortOrder", "Ascending")
            .addQueryParameter("limit", MAX_TRACKS.toString())
            .build()
        val items = json(url).optJSONArray("Items") ?: throw unexpected()
        return parse(items) { track(it) }
    }

    /**
     * The request for one song's audio. The server sends the file as-is when it is a format the
     * headset plays, and otherwise converts it to MP3. Only for [MusicDataSource], which adds the
     * Range header and refuses redirects.
     */
    internal fun stream(trackId: String): Request {
        val url = url("Audio", itemId(trackId), "universal").newBuilder()
            .addQueryParameter("userId", account.userId)
            .addQueryParameter("deviceId", account.deviceId)
            .addQueryParameter("container", "mp3,aac,m4a|aac,m4b|aac,flac,ogg,opus,webma,webm|webma,wav")
            .addQueryParameter("transcodingContainer", "mp3")
            .addQueryParameter("transcodingProtocol", "http")
            .addQueryParameter("audioCodec", "mp3")
            .addQueryParameter("maxStreamingBitrate", "320000")
            .build()
        return Request.Builder().url(url).header("Authorization", authorization)
            .header("Accept-Encoding", "identity").build()
    }

    /** True when [url] is on this account's server, the only place the token may go. */
    internal fun owns(url: HttpUrl): Boolean =
        url.scheme == base.scheme && url.host == base.host && url.port == base.port &&
            url.encodedPath.startsWith(base.encodedPath)

    private fun json(url: HttpUrl): JSONObject {
        val request = Request.Builder().url(url).header("Authorization", authorization).get().build()
        val body = try {
            http.newCall(request).execute().use { response ->
                if (!response.isSuccessful) throw failure(response.code)
                read(response.body?.source())
            }
        } catch (e: IOException) {
            throw if (e is MusicFailure) IOException(e.message) else network(e)
        }
        return try {
            JSONObject(body.toString(Charsets.UTF_8).trim())
        } catch (e: JSONException) {
            throw unexpected(e)
        }
    }

    private fun read(source: okio.BufferedSource?): ByteArray {
        source ?: return ByteArray(0)
        val buffer = Buffer()
        while (buffer.size <= MAX_JSON_BYTES) {
            if (source.read(buffer, 64 * 1024L) == -1L) return buffer.readByteArray()
        }
        throw MusicFailure("The server sent too much data")
    }

    private fun url(vararg segments: String): HttpUrl =
        base.newBuilder().apply { segments.forEach { addPathSegment(it) } }.build()

    private fun <T> parse(items: JSONArray, map: (JSONObject) -> T?): List<T> = try {
        (0 until items.length()).mapNotNull { map(items.getJSONObject(it)) }
    } catch (e: JSONException) {
        throw unexpected(e)
    }

    /** Thrown inside [json] so a status failure isn't rewritten as a network failure. */
    private class MusicFailure(message: String) : IOException(message)

    companion object {
        private const val MAX_PAGE = 200
        private const val MAX_TRACKS = 500
        private const val MAX_JSON_BYTES = 8L * 1024 * 1024
        private const val TICKS_PER_MS = 10_000L
        private val SAFE_VALUE = Regex("[A-Za-z0-9._~-]{1,512}")
        private val ID = Regex("[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
        private val TAG = Regex("[A-Za-z0-9]{1,128}")

        internal val http: OkHttpClient = OkHttpClient.Builder()
            .followRedirects(false)
            .followSslRedirects(false)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()

        private fun itemId(id: String): String {
            require(id.matches(ID)) { "Invalid item ID" }
            return id
        }

        private fun album(json: JSONObject): Title? {
            val id = json.string("Id")?.takeIf { it.matches(ID) } ?: return null
            val artist = json.string("AlbumArtist")
                ?: json.optJSONArray("Artists")?.let { (it.opt(0) as? String)?.takeIf(String::isNotEmpty) }
            val year = json.long("ProductionYear")?.toString()
            return Title(
                id = id,
                name = json.string("Name") ?: "",
                type = "MusicAlbum",
                overview = "",
                imageTag = json.optJSONObject("ImageTags")?.string("Primary")?.takeIf { it.matches(TAG) },
                resumeMs = 0,
                durationMs = (json.long("RunTimeTicks") ?: 0L) / TICKS_PER_MS,
                played = false,
                favorite = false,
                subtitle = listOfNotNull(artist, year).joinToString(" · "),
            )
        }

        private fun track(json: JSONObject): MusicTrack? {
            val id = json.string("Id")?.takeIf { it.matches(ID) } ?: return null
            val artists = json.optJSONArray("Artists")?.let { list ->
                (0 until list.length()).mapNotNull { (list.opt(it) as? String)?.takeIf(String::isNotEmpty) }
            }.orEmpty()
            return MusicTrack(
                id = id,
                name = json.string("Name") ?: "",
                artist = artists.joinToString(", ").ifEmpty { json.string("AlbumArtist") ?: "" },
                album = json.string("Album") ?: "",
                durationMs = (json.long("RunTimeTicks") ?: 0L) / TICKS_PER_MS,
                number = json.long("IndexNumber")?.toInt(),
                disc = json.long("ParentIndexNumber")?.toInt(),
            )
        }

        private fun failure(code: Int) = MusicFailure(when {
            code == 401 -> JellyfinClient.SESSION_EXPIRED
            code in 300..399 -> "The server redirected the request. Enter the server's final address."
            code == 403 -> "The server refused the request (HTTP $code)"
            code == 404 -> "This item is no longer available"
            code >= 500 -> "The server had a problem (HTTP $code). Try again later."
            else -> "The server rejected the request (HTTP $code)"
        })

        // Android's org.json turns JSON null into the string "null"; read types explicitly.
        private fun JSONObject.string(key: String) = (opt(key) as? String)?.takeIf { it.isNotEmpty() }

        private fun JSONObject.long(key: String) = (opt(key) as? Number)?.toLong()

        private fun unexpected(cause: Throwable? = null) =
            IOException("The server sent an unexpected response. Check that this is a Jellyfin server.", cause)

        /** Transport errors without their raw messages, which can contain URLs. */
        internal fun network(e: IOException): IOException = IOException(
            when (e) {
                is UnknownHostException -> "Can't find that server. Check the address."
                is SSLException -> "A secure connection to the server failed"
                is SocketTimeoutException, is InterruptedIOException -> "The server took too long to respond"
                is ConnectException, is NoRouteToHostException -> "Can't reach the server. Check that it's running."
                else -> "The connection to the server failed"
            },
            e,
        )
    }
}
