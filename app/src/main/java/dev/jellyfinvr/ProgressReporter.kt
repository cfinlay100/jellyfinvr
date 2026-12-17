package dev.jellyfinvr

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Reports one library playback to Jellyfin: start at the resume position, throttled progress,
 * pause/seek updates and a single final stop.
 *
 * Engines call [start] once playback really begins, [progress] from their tick, and [stop] when
 * playback ends or the engine closes. Nothing is sent unless [start] happened, so a source that
 * never plays can never be marked watched. Every method is safe from any thread and never throws;
 * network failures are swallowed.
 */
class ProgressReporter(
    account: Account,
    itemId: String,
    private val onStopped: () -> Unit = {},
    private val method: PlayMethod = PlayMethod.DIRECT_PLAY,
) {
    /** How the server delivers the media: the original file, or a server-converted stream. */
    enum class PlayMethod(internal val wire: String) { DIRECT_PLAY("DirectPlay"), DIRECT_STREAM("DirectStream"), TRANSCODE("Transcode") }

    /** Current playback rate, so faster or slower playback is not mistaken for a seek. */
    @Volatile var speed: Float = 1f

    /** Test hooks: minimum gap between plain position updates, and the clock they use. */
    internal var intervalMs = 10_000L
    internal var clock: () -> Long = { System.nanoTime() / 1_000_000 }

    private class Target(val base: HttpUrl, val auth: String, val item: String)

    private val target: Target? = build(account, itemId)

    // Separate from the media relay's client: its own pool, no redirects, short bounded calls.
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .connectTimeout(3, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .callTimeout(8, TimeUnit.SECONDS)
        .build()
    private val worker: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "jellyfin-progress").apply { isDaemon = true }
    }

    private val lock = Any()
    private var started = false
    private var finished = false
    private var disabled = target == null
    private var failures = 0
    private var progressQueued = false
    private var pending: Payload? = null

    private var lastPosition = 0L
    private var seenAt = 0L
    private var seenPaused = false
    private var sentAt = 0L
    private var sentPaused = false

    private class Payload(val path: String, val position: Long, val paused: Boolean, val event: String?)

    /** Playback has begun at [positionMs] (the resume point). Sent once. */
    fun start(positionMs: Long, paused: Boolean = false) {
        synchronized(lock) {
            if (started || finished || disabled) return
            started = true
            observe(positionMs, paused)
            sentAt = seenAt
            sentPaused = paused
            submit(Payload("Sessions/Playing", positionMs, paused, null))
        }
    }

    /**
     * Report the current position. Plain ticks are throttled to [intervalMs]; a pause change,
     * a jump in position (a seek) or [force] goes out immediately.
     */
    fun progress(positionMs: Long, paused: Boolean, force: Boolean = false) {
        synchronized(lock) {
            if (!started || finished || disabled) return
            val now = clock()
            val rate = speed.takeIf { it.isFinite() && it > 0 } ?: 1f
            val expected = if (seenPaused) lastPosition else lastPosition + ((now - seenAt) * rate).toLong()
            val jumped = abs(positionMs - expected) > if (paused) 1_000 else 3_000
            observe(positionMs, paused)
            val pauseChanged = paused != sentPaused
            if (!(force || pauseChanged || jumped || now - sentAt >= intervalMs)) return
            sentAt = now
            sentPaused = paused
            val event = if (pauseChanged) (if (paused) "Pause" else "Unpause") else "TimeUpdate"
            pending = Payload("Sessions/Playing/Progress", positionMs, paused, event)
            if (!progressQueued) {
                progressQueued = true
                worker.execute(::sendPending)
            }
        }
    }

    /**
     * Final report; idempotent. [positionMs] defaults to the last position seen. Sends nothing if
     * playback never started, which is how a failed source avoids being marked watched.
     */
    fun stop(positionMs: Long? = null) {
        synchronized(lock) {
            if (finished) return
            finished = true
            pending = null
            val send = started && !disabled
            val position = positionMs ?: lastPosition
            try {
                worker.execute {
                    if (send) send(Payload("Sessions/Playing/Stopped", position, false, null), retry = true)
                    client.connectionPool.evictAll()
                    if (send) onStopped()
                }
            } catch (_: Exception) {
                // Executor already gone; nothing more can be sent.
            }
            worker.shutdown()
        }
    }

    fun currentMs(): Long? = synchronized(lock) { if (started) lastPosition else null }

    internal fun awaitFinished(timeoutMs: Long): Boolean = worker.awaitTermination(timeoutMs, TimeUnit.MILLISECONDS)

    private fun observe(positionMs: Long, paused: Boolean) {
        lastPosition = positionMs.coerceAtLeast(0)
        seenAt = clock()
        seenPaused = paused
    }

    private fun submit(payload: Payload) {
        try {
            worker.execute { send(payload, retry = false) }
        } catch (_: Exception) {
        }
    }

    private fun sendPending() {
        val payload = synchronized(lock) {
            progressQueued = false
            pending.also { pending = null }
        } ?: return
        send(payload, retry = false)
    }

    private fun send(payload: Payload, retry: Boolean) {
        val t = target ?: return
        synchronized(lock) { if (disabled) return }
        val body = try {
            JSONObject()
                .put("ItemId", t.item)
                .put("PositionTicks", payload.position.coerceAtLeast(0) * 10_000)
                .put("IsPaused", payload.paused)
                .put("CanSeek", true)
                .put("PlayMethod", method.wire)
                .apply { payload.event?.let { put("EventName", it) } }
                .toString()
        } catch (_: Exception) {
            return
        }
        val url = t.base.newBuilder().addPathSegments(payload.path).build()
        val request = Request.Builder().url(url)
            .header("Authorization", t.auth)
            .post(body.toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()
        repeat(if (retry) 2 else 1) {
            val code = try {
                client.newCall(request).execute().use { it.code }
            } catch (_: Exception) {
                -1
            }
            synchronized(lock) {
                when {
                    code in 200..299 -> failures = 0
                    // Bad or revoked credentials: stop talking to the server for this playback.
                    code == 401 || code == 403 -> disabled = true
                    ++failures >= 5 && !payload.path.endsWith("Stopped") -> disabled = true
                }
            }
            if (code in 200..299 || code == 401 || code == 403) return
        }
    }

    private companion object {
        val hex = Regex("[0-9a-fA-F]{32}")
        val safe = Regex("[a-zA-Z0-9._~-]{1,512}")

        /** Returns null (reporting disabled) for anything we would not send credentials to. */
        fun build(account: Account, itemId: String): Target? {
            val base = account.server.toHttpUrlOrNull() ?: return null
            if (!(base.isHttps || base.host == "127.0.0.1")) return null
            if (base.username.isNotEmpty() || base.password.isNotEmpty() || base.query != null || base.fragment != null) return null
            val item = itemId.replace("-", "")
            if (!hex.matches(item)) return null
            if (!safe.matches(account.token) || !safe.matches(account.deviceId)) return null
            val auth = """MediaBrowser Client="JellyfinVR", Device="Quest", DeviceId="${account.deviceId}", Version="${BuildConfig.VERSION_NAME}", Token="${account.token}""""
            return Target(base, auth, item)
        }
    }
}
