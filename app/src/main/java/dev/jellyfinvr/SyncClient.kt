package dev.jellyfinvr

import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** A SyncPlay call failed. [message] is safe to show: it never holds a URL or credential. */
internal class SyncException(message: String, val kind: Kind) : IOException(message) {
    enum class Kind { UNSUPPORTED, DENIED, EXPIRED, NETWORK, OTHER }
}

/**
 * The network side of SyncPlay for one signed-in account: REST calls and the session
 * WebSocket that carries the group's commands.
 *
 * Credentials only go to the account's own server, over HTTPS (or plain HTTP to 127.0.0.1 for
 * adb reverse and tests), in the Authorization header: never in a URL, so they can't leak into
 * logs. Redirects are refused. Blocking calls run on the caller's thread; call them off the
 * main thread. [onMessage] and [onLost] run on OkHttp's WebSocket thread.
 */
internal class SyncClient(
    account: Account,
    private val onMessage: (SyncMessage) -> Unit,
    private val onLost: (String) -> Unit,
    private val clock: () -> Long = SyncClient::monotonicMs,
) : SyncLink {
    private val base: HttpUrl
    private val auth: String
    private val userId: String

    init {
        val normalized = JellyfinClient.normalize(account.server)
        require(normalized.toString().trimEnd('/') == account.server) { "Invalid server" }
        require(account.token.matches(SAFE) && account.deviceId.matches(SAFE)) { "Invalid session" }
        require(account.userId.matches(ID)) { "Invalid user" }
        base = normalized
        userId = account.userId
        auth = """MediaBrowser Client="JellyfinVR", Device="Quest", DeviceId="${account.deviceId}", Version="${BuildConfig.VERSION_NAME}", Token="${account.token}""""
    }

    private val http = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val keepAlive: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "syncplay-keepalive").apply { isDaemon = true }
    }
    private val lock = Any()
    private var socket: WebSocket? = null
    private var keepAliveTask: ScheduledFuture<*>? = null
    @Volatile private var closed = false
    /** Set once the server accepted the WebSocket; a failure before that is [connect]'s to report. */
    @Volatile private var opened = false

    /** This device's clock against the server's, kept current by [syncClock]. */
    private val serverClock = SyncClock()

    /** The groups this account can join. */
    override fun groups(): List<SyncGroup> {
        val array = parse(call(get("SyncPlay", "List"))) { JSONArray(it) }
        return (0 until array.length()).mapNotNull { array.optJSONObject(it)?.let(SyncMessages::group) }
    }

    /**
     * Opens the session WebSocket and waits until the server accepts it, so group updates sent
     * in reply to the next request are not missed.
     */
    override fun connect() {
        synchronized(lock) {
            check(!closed) { "Closed" }
            if (socket != null) return
        }
        val accepted = CountDownLatch(1)
        val failure = AtomicReference<Pair<Int?, Throwable?>?>(null)
        val request = Request.Builder().url(url("socket")).header("Authorization", auth).build()
        val ws = http.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                this@SyncClient.opened = true
                accepted.countDown()
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (closed || text.length > MAX_MESSAGE) return
                val message = SyncMessages.parse(text) ?: return
                if (message is SyncMessage.KeepAlive) keepAlive(webSocket, message.seconds)
                onMessage(message)
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                lost()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = lost()

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                failure.compareAndSet(null, response?.code to t)
                accepted.countDown()
                lost()
            }
        })
        synchronized(lock) { socket = ws }
        if (!accepted.await(CONNECT_TIMEOUT_S, TimeUnit.SECONDS)) {
            ws.cancel()
            throw SyncException("The server took too long to respond", SyncException.Kind.NETWORK)
        }
        failure.get()?.let { (code, error) ->
            synchronized(lock) { socket = null }
            throw when (code) {
                401 -> SyncException(JellyfinClient.SESSION_EXPIRED, SyncException.Kind.EXPIRED)
                403 -> SyncException("The server refused the connection", SyncException.Kind.DENIED)
                null -> network(error)
                else -> SyncException("The server refused the connection (HTTP $code)", SyncException.Kind.OTHER)
            }
        }
    }

    private fun lost() {
        val was = synchronized(lock) {
            val had = socket != null
            socket = null
            keepAliveTask?.cancel(false)
            keepAliveTask = null
            had
        }
        if (was && opened && !closed) onLost("Lost the SyncPlay connection. Playing on your own.")
    }

    private fun keepAlive(webSocket: WebSocket, seconds: Int) {
        val period = (seconds.coerceIn(10, 600) / 2).toLong()
        synchronized(lock) {
            keepAliveTask?.cancel(false)
            keepAliveTask = try {
                keepAlive.scheduleWithFixedDelay({
                    webSocket.send("""{"MessageType":"KeepAlive"}""")
                }, 0, period, TimeUnit.SECONDS)
            } catch (_: Exception) {
                null
            }
        }
    }

    /** Measures the server's clock a few times and reports the best round trip to the group. */
    override fun syncClock(samples: Int) {
        repeat(samples) {
            val sent = clock()
            val json = parse(call(get("GetUtcTime"))) { JSONObject(it) }
            val received = clock()
            val serverIn = SyncMessages.time(json.opt("RequestReceptionTime"))
            val serverOut = SyncMessages.time(json.opt("ResponseTransmissionTime"))
            if (serverIn == null || serverOut == null) throw unexpected()
            serverClock.add(sent, serverIn, serverOut, received)
        }
        serverClock.delayMs?.let { ping -> post("SyncPlay/Ping", JSONObject().put("Ping", ping)) }
    }

    /** Add to [clock] for the server's time. */
    override fun serverOffsetMs() = serverClock.offsetMs

    override fun create(name: String) {
        post("SyncPlay/New", JSONObject().put("GroupName", name.take(MAX_NAME)))
    }

    override fun join(groupId: String) {
        val id = requireNotNull(SyncMessages.id(groupId)) { "Invalid group" }
        post("SyncPlay/Join", JSONObject().put("GroupId", id))
    }

    override fun leave() = post("SyncPlay/Leave", null)

    override fun send(request: SyncRequest) = when (request) {
        SyncRequest.Pause -> post("SyncPlay/Pause", null)
        SyncRequest.Unpause -> post("SyncPlay/Unpause", null)
        is SyncRequest.Seek -> post("SyncPlay/Seek", JSONObject().put("PositionTicks", request.positionMs * TICKS_PER_MS))
        is SyncRequest.Ready -> post("SyncPlay/Ready", JSONObject()
            .put("When", Instant.ofEpochMilli(request.whenMs).toString())
            .put("PositionTicks", request.positionMs.coerceAtLeast(0) * TICKS_PER_MS)
            .put("IsPlaying", request.playing)
            .put("PlaylistItemId", requireNotNull(SyncMessages.id(request.playlistItemId)) { "Invalid queue entry" }))
        is SyncRequest.NewQueue -> post("SyncPlay/SetNewQueue", JSONObject()
            .put("PlayingQueue", JSONArray().put(requireNotNull(SyncMessages.id(request.itemId)) { "Invalid item" }))
            .put("PlayingItemPosition", 0)
            .put("StartPositionTicks", request.startMs.coerceAtLeast(0) * TICKS_PER_MS))
    }

    /** The group's title, so a member that isn't playing it can open it. Null if it isn't a video. */
    override fun title(itemId: String): Title? {
        val id = requireNotNull(SyncMessages.id(itemId)) { "Invalid item" }
        val url = url("Items").newBuilder()
            .addQueryParameter("ids", id)
            .addQueryParameter("userId", userId)
            .addQueryParameter("fields", "Overview")
            .build()
        val json = parse(call(Request.Builder().url(url).get().build())) { JSONObject(it) }
        val item = json.optJSONArray("Items")?.optJSONObject(0) ?: return null
        if (SyncMessages.id(item.opt("Id")) != id) return null
        val type = item.opt("Type") as? String ?: return null
        if (type !in VIDEO) return null
        val image = item.optJSONObject("ImageTags")?.opt("Primary") as? String
        return Title(
            id = id,
            name = (item.opt("Name") as? String).orEmpty().take(MAX_NAME),
            type = type,
            overview = "",
            imageTag = image?.takeIf { it.matches(SAFE) },
            resumeMs = 0,
            durationMs = ((item.opt("RunTimeTicks") as? Number)?.toLong() ?: 0L) / TICKS_PER_MS,
            played = false,
            favorite = false,
            subtitle = "",
            seriesId = SyncMessages.id(item.opt("SeriesId")),
        )
    }

    private fun url(vararg path: String): HttpUrl =
        base.newBuilder().apply { path.forEach { addPathSegments(it) } }.build()

    private fun get(vararg path: String) = Request.Builder().url(url(*path)).get().build()

    private fun post(path: String, body: JSONObject?) {
        val content: RequestBody = (body?.toString() ?: "").toRequestBody(JSON)
        call(Request.Builder().url(url(path)).post(content).build())
    }

    private fun call(request: Request): String {
        if (closed) throw SyncException("SyncPlay was closed", SyncException.Kind.OTHER)
        val signed = request.newBuilder().header("Authorization", auth).build()
        val (code, text) = try {
            http.newCall(signed).execute().use { response ->
                val body = response.body
                val text = if (response.isSuccessful && body != null) {
                    if (body.contentLength() > MAX_BODY) null else body.source().let { source ->
                        source.request(MAX_BODY + 1)
                        if (source.buffer.size > MAX_BODY) null else source.buffer.readUtf8()
                    }
                } else ""
                response.code to text
            }
        } catch (e: IOException) {
            throw network(e)
        }
        if (code in 200..299) return text ?: throw SyncException("The server sent too much data", SyncException.Kind.OTHER)
        throw when (code) {
            401 -> SyncException(JellyfinClient.SESSION_EXPIRED, SyncException.Kind.EXPIRED)
            403 -> SyncException("This account isn't allowed to use SyncPlay", SyncException.Kind.DENIED)
            404, 405, 501 -> SyncException("This server doesn't support SyncPlay", SyncException.Kind.UNSUPPORTED)
            in 300..399 -> SyncException("The server redirected the request", SyncException.Kind.OTHER)
            in 500..599 -> SyncException("The server had a problem (HTTP $code)", SyncException.Kind.OTHER)
            else -> SyncException("The server rejected the request (HTTP $code)", SyncException.Kind.OTHER)
        }
    }

    private fun <T> parse(text: String, read: (String) -> T): T = try {
        read(text.trim())
    } catch (_: JSONException) {
        throw unexpected()
    }

    private fun unexpected() = SyncException("The server sent an unexpected SyncPlay response", SyncException.Kind.OTHER)

    private fun network(error: Throwable?) =
        SyncException(if (error is java.net.SocketTimeoutException || error is java.io.InterruptedIOException)
            "The server took too long to respond" else "Can't reach the server", SyncException.Kind.NETWORK)

    /** Drops the WebSocket without reporting it as lost. Doesn't leave the group: call [leave] first. */
    override fun close() {
        closed = true
        val ws = synchronized(lock) {
            keepAliveTask?.cancel(false)
            keepAliveTask = null
            socket.also { socket = null }
        }
        ws?.close(1000, null)
        keepAlive.shutdownNow()
        http.dispatcher.executorService.shutdown()
        http.connectionPool.evictAll()
    }

    companion object {
        private const val TICKS_PER_MS = 10_000L
        private const val CONNECT_TIMEOUT_S = 10L
        private const val MAX_BODY = 1L * 1024 * 1024
        private const val MAX_MESSAGE = 1024 * 1024
        private const val MAX_NAME = 200
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val SAFE = Regex("[A-Za-z0-9._~-]{1,512}")
        private val ID = Regex("[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")
        private val VIDEO = setOf("Movie", "Episode", "Video", "MusicVideo", "Trailer")
        private val origin = System.nanoTime()

        /** Milliseconds on a clock that never jumps. */
        fun monotonicMs(): Long = (System.nanoTime() - origin) / 1_000_000
    }
}
