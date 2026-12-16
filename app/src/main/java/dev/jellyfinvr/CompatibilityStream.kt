package dev.jellyfinvr

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.buffer
import okio.source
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
 * Serves a Jellyfin server transcode (H.264 SDR + AAC HLS, see [PlaybackNegotiation]) to Media3
 * from a loopback URL ending in `.m3u8`.
 *
 * The constructor does no network I/O, so it is safe on the main thread. The PlaybackInfo call
 * happens on the relay thread when the player first asks for the master playlist. The token is
 * only ever sent as a header to [Account.server]; redirects are refused; playlists are rewritten
 * so the player only sees opaque local names, and only URLs that the server's own playlists listed
 * under `/Videos/{item}/` can be fetched. [close] stops the relay and asks the server to stop the
 * transcode.
 */
class CompatibilityStream(
    account: Account,
    itemId: String,
    private val quality: CompatQuality = CompatQuality.DEFAULT,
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

    /** Local name to upstream URL, filled only from rewritten server playlists. */
    private val entries = ConcurrentHashMap<String, HttpUrl>()
    private val names = ConcurrentHashMap<HttpUrl, String>()
    private val counter = AtomicInteger()
    private val lock = Any()
    @Volatile private var session: PlaybackNegotiation.Session? = null
    @Volatile private var closed = false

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
        auth = """MediaBrowser Client="JellyfinVR", Device="Quest", DeviceId="$deviceId", Version="0.1", Token="$token""""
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
        val upstream = try {
            if (name == MASTER) master() else entries[name] ?: return status(output, 404)
        } catch (_: JSONException) {
            return status(output, 502)
        }
        if (name.endsWith(".m3u8")) playlist(upstream, output) else segment(upstream, output)
    }

    private fun master(): HttpUrl = synchronized(lock) {
        session?.let { return it.master }
        if (closed) throw IOException("Closed")
        val request = Request.Builder()
            .url(base.newBuilder().addPathSegments("Items/$item/PlaybackInfo").addQueryParameter("UserId", userId).build())
            .header("Authorization", auth)
            .post(PlaybackNegotiation.request(userId, quality).toString().toRequestBody(JSON))
            .build()
        val answer = client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) throw IOException("PlaybackInfo failed")
            JSONObject(response.body!!.string())
        }
        val negotiated = PlaybackNegotiation.session(answer, base, item)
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
            val headers = buildString {
                append("HTTP/1.1 ${response.code} OK\r\nConnection: close\r\n")
                for (key in listOf("Content-Length", "Content-Type")) response.header(key)?.let { append("$key: $it\r\n") }
                append("\r\n")
            }
            output.write(headers.toByteArray())
            response.body?.byteStream()?.copyTo(output, 64 * 1024)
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
        val SAFE = Regex("[A-Za-z0-9._~-]{1,512}")
        val JSON = "application/json".toMediaType()
    }
}
