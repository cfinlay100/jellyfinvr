package dev.jellyfinvr

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.buffer
import okio.source
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Serves a Jellyfin server HLS stream to the player from a loopback URL ending in `.m3u8`: a full
 * conversion (H.264 SDR + AAC, [ServerPath.COMPATIBILITY]), a remux, or a stream that copies the
 * video and converts only the audio (see [ServerPath] and [PlaybackNegotiation]).
 *
 * The constructor does no network I/O, so it is safe on the main thread. The PlaybackInfo call
 * happens on the relay thread when the player first asks for the master playlist. The token is
 * only ever sent as a header to [Account.server]; redirects are refused; playlists are rewritten
 * so the player only sees opaque local names, and only URLs that the server's own playlists listed
 * under `/Videos/{item}/` can be fetched. [close] stops the relay and asks the server to stop the
 * transcode.
 *
 * A copy path never plays encoded video: the PlaybackInfo answer is checked first, and before the
 * first segment reaches the player the server's own report of the running transcode must say the
 * video (and, for Remux, the audio) is copied. Otherwise the transcode is stopped, [refusal] says
 * why, and every request answers 502.
 */
internal class CompatibilityStream(
    account: Account,
    itemId: String,
    private val quality: CompatQuality = CompatQuality.DEFAULT,
    val path: ServerPath = ServerPath.COMPATIBILITY,
) : Closeable {
    private val base: HttpUrl
    private val item: String
    private val auth: String
    private val token = account.token
    private val deviceId = account.deviceId
    private val userId = account.userId
    private val secret = UUID.randomUUID().toString()
    private val listener: ServerSocket
    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = Executors.newFixedThreadPool(MAX_CONNECTIONS) { Thread(it, "compat-stream").apply { isDaemon = true } }
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS)
        // The first segment of a fresh transcode can take a while.
        .readTimeout(60, TimeUnit.SECONDS)
        .build()
    /** For the server's short answers, so a stalled one can't hold a segment for a minute. */
    private val quick = client.newBuilder().callTimeout(5, TimeUnit.SECONDS).build()

    /** Local name to upstream URL, filled only from rewritten server playlists. */
    private val entries = ConcurrentHashMap<String, HttpUrl>()
    private val names = ConcurrentHashMap<HttpUrl, String>()
    private val counter = AtomicInteger()
    private val lock = Any()
    @Volatile private var session: PlaybackNegotiation.Session? = null
    val sourceLabel: String? get() = session?.sourceLabel
    @Volatile private var closed = false
    private val verifyLock = Any()
    /** Compatibility converts by design; a copy path is confirmed at its first segment. */
    @Volatile private var verified = path == ServerPath.COMPATIBILITY

    @Volatile internal var media3Timing = false

    /** Why a copy path was stopped instead of converting what it promised to copy; null otherwise. */
    @Volatile var refusal: PathRefused? = null
        private set

    /** What the server reported doing once a copy path's first segment was confirmed; null before. */
    @Volatile var transcoding: PlaybackNegotiation.Transcoding? = null
        private set

    /** How long to wait for the server's report of a copy path's transcode. */
    internal var confirmWithinMs = 5_000L

    val url: String

    init {
        val server = account.server.toHttpUrl()
        require(server.isHttps || server.host in setOf("127.0.0.1", "localhost", "::1"))
        require(server.username.isEmpty() && server.password.isEmpty() && server.query == null && server.fragment == null)
        base = server
        item = itemId.replace("-", "").lowercase()
        require(item.matches(Regex("[0-9a-f]{32}")))
        require(userId.replace("-", "").matches(Regex("[0-9a-fA-F]{32}")))
        require(token.matches(SAFE) && deviceId.matches(SAFE))
        auth = """MediaBrowser Client="JellyfinVR", Device="Quest", DeviceId="$deviceId", Version="${BuildConfig.VERSION_NAME}", Token="$token""""
        listener = ServerSocket(0, MAX_CONNECTIONS, InetAddress.getByName("127.0.0.1"))
        url = "http://127.0.0.1:${listener.localPort}/$secret/$MASTER"
        kotlin.concurrent.thread(name = "compat-stream-accept", isDaemon = true) { accept() }
    }

    private fun accept() {
        while (!listener.isClosed) {
            val socket = try { listener.accept() } catch (_: IOException) { break }
            connections.add(socket)
            if (closed || connections.size > MAX_CONNECTIONS) {
                connections.remove(socket)
                socket.close()
                continue
            }
            try {
                pool.execute {
                    try {
                        socket.use(::serve)
                    } catch (_: IOException) {
                        // The player dropped the connection, or the upstream call failed mid-body.
                    } finally {
                        connections.remove(socket)
                    }
                }
            } catch (_: RejectedExecutionException) {
                connections.remove(socket)
                socket.close()
                break
            }
        }
    }

    private fun serve(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.source().buffer()
        val output = socket.getOutputStream()
        val parts = input.readUtf8LineStrict(4096).split(' ')
        val name = parts.getOrNull(1)?.removePrefix("/$secret/")
        if (parts.size != 3 || parts[0] != "GET" || name == null || name == parts[1]) {
            return status(output, 404)
        }
        var count = 0
        while (input.readUtf8LineStrict(8192).isNotEmpty()) if (++count > 64) return
        if (refusal != null) return status(output, 502)
        val upstream = try {
            if (name == MASTER) master() else entries[name] ?: return status(output, 404)
        } catch (_: JSONException) {
            return status(output, 502)
        } catch (_: PathRefused) {
            return status(output, 502)
        }
        if (name.endsWith(".m3u8")) playlist(upstream, output) else segment(upstream, output)
    }

    /**
     * Asks the server for the stream now instead of when the player first asks, so a copy path the
     * server can't honour fails before a player starts. Blocking; call off the main thread. Throws
     * [PathRefused] for that, or another [IOException] when the server can't be reached.
     */
    fun prepare() {
        refusal?.let { throw it }
        try {
            master()
        } catch (_: JSONException) {
            throw IOException("Unreadable PlaybackInfo answer")
        }
    }

    private fun master(): HttpUrl = synchronized(lock) {
        session?.let { return it.master }
        refusal?.let { throw it }
        if (closed) throw IOException("Closed")
        val request = Request.Builder()
            .url(base.newBuilder().addPathSegments("Items/$item/PlaybackInfo").addQueryParameter("UserId", userId).build())
            .header("Authorization", auth)
            .post(PlaybackNegotiation.request(userId, quality, path).toString().toRequestBody(JSON))
            .build()
        val answer = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("PlaybackInfo failed")
            JSONObject(response.body!!.string())
        }
        val negotiated = try {
            PlaybackNegotiation.session(answer, base, item, path)
        } catch (refused: PathRefused) {
            // Nothing has started on the server yet; a transcode only starts with the first segment.
            refusal = refused
            throw refused
        }
        session = negotiated
        if (closed) stopTranscode(negotiated)
        negotiated.master
    }

    private fun playlist(upstream: HttpUrl, output: java.io.OutputStream) {
        val text = fetch(upstream).use { response ->
            if (response.code != 200) return status(output, 502)
            val body = response.body!!
            val source = body.source()
            if (source.request(MAX_PLAYLIST + 1)) return status(output, 502)
            source.readUtf8()
        }
        val rewritten = PlaybackNegotiation.rewrite(text, upstream, base, item, ::register)
        if (rewritten.contains(token)) return status(output, 502)
        val bytes = rewritten.toByteArray()
        output.write(("HTTP/1.1 200 OK\r\nConnection: close\r\nContent-Type: application/vnd.apple.mpegurl\r\n" +
            "Content-Length: ${bytes.size}\r\n\r\n").toByteArray())
        output.write(bytes)
    }

    private fun segment(upstream: HttpUrl, output: java.io.OutputStream) {
        fetch(upstream).use { response ->
            if (!response.isSuccessful) return status(output, if (response.code in 300..399) 502 else response.code)
            // The upstream answer means the server's transcode is running and has reported itself.
            if (!verified && !confirm()) return status(output, 502)
            val headers = buildString {
                append("HTTP/1.1 ${response.code} OK\r\nConnection: close\r\n")
                for (key in listOf("Content-Length", "Content-Type")) response.header(key)?.let { append("$key: $it\r\n") }
                append("\r\n")
            }
            output.write(headers.toByteArray())
            if (media3Timing && path != ServerPath.COMPATIBILITY) response.body!!.source().copyForMedia3(output)
            else response.body?.byteStream()?.copyTo(output, 64 * 1024)
        }
    }

    /**
     * Checks the server's report of a copy path's running transcode, once. False, with [refusal]
     * set and the transcode stopped, unless the video (and for Remux the audio) is copied.
     */
    private fun confirm(): Boolean = synchronized(verifyLock) {
        if (verified) return true
        if (refusal != null) return false
        val current = session ?: return false
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(confirmWithinMs)
        var report = reported(current)
        while (report == null && System.nanoTime() < deadline) {
            if (closed) throw IOException("Closed")
            try {
                Thread.sleep(CONFIRM_POLL_MS)
            } catch (_: InterruptedException) {
                throw IOException("Closed")
            }
            report = reported(current)
        }
        val reason = PlaybackNegotiation.verify(path, report)
        if (reason == null) {
            transcoding = report
            verified = true
            return true
        }
        refusal = PathRefused(path, reason)
        stopTranscode(current)
        false
    }

    /** The server's report of this device's copy-path transcode, or null if it has none yet. */
    private fun reported(current: PlaybackNegotiation.Session): PlaybackNegotiation.Transcoding? {
        val url = base.newBuilder().addPathSegment("Sessions").addQueryParameter("deviceId", deviceId).build()
        val request = Request.Builder().url(url).header("Authorization", auth).build()
        return try {
            quick.newCall(request).execute().use { response ->
                if (response.code != 200) return null
                val source = response.body!!.source()
                if (source.request(MAX_PLAYLIST + 1)) return null
                PlaybackNegotiation.transcoding(JSONArray(source.readUtf8()), deviceId, current)
            }
        } catch (_: JSONException) {
            null
        } catch (_: IOException) {
            if (closed) throw IOException("Closed")
            null
        }
    }

    private fun fetch(url: HttpUrl) = client.newCall(
        Request.Builder().url(url).header("Authorization", auth).header("Accept-Encoding", "identity").build()
    ).execute()

    private fun register(upstream: HttpUrl): String = names.computeIfAbsent(upstream) {
        if (entries.size >= MAX_ENTRIES) throw IOException("Playlist too large")
        val extension = upstream.pathSegments.last().substringAfterLast('.')
        "${counter.incrementAndGet()}.$extension".also { entries[it] = upstream }
    }

    private fun status(output: java.io.OutputStream, code: Int) {
        output.write("HTTP/1.1 $code Error\r\nConnection: close\r\nContent-Length: 0\r\n\r\n".toByteArray())
    }

    private fun stopTranscode(session: PlaybackNegotiation.Session) {
        val url = base.newBuilder().addPathSegments("Videos/ActiveEncodings")
            .addQueryParameter("deviceId", deviceId)
            .apply { session.playSessionId?.let { addQueryParameter("playSessionId", it) } }
            .build()
        val request = Request.Builder().url(url).header("Authorization", auth).delete().build()
        // Never block the caller (often the main thread); best effort.
        kotlin.concurrent.thread(name = "compat-stream-stop", isDaemon = true) {
            try {
                client.newBuilder().callTimeout(5, TimeUnit.SECONDS).build().newCall(request).execute().close()
            } catch (_: IOException) {
            }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        listener.close()
        connections.forEach { it.close() }
        client.dispatcher.cancelAll()
        pool.shutdownNow()
        // Taking [lock] here could block on a PlaybackInfo call; [master] stops a late session itself.
        session?.let(::stopTranscode)
    }

    private companion object {
        const val MASTER = "master.m3u8"
        const val MAX_CONNECTIONS = 6
        const val MAX_ENTRIES = 100_000
        const val MAX_PLAYLIST = 8L * 1024 * 1024
        const val CONFIRM_POLL_MS = 100L
        val SAFE = Regex("[A-Za-z0-9._~-]{1,512}")
        val JSON = "application/json".toMediaType()
    }
}
