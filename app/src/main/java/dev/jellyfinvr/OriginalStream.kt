package dev.jellyfinvr

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okio.buffer
import okio.source
import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** Expose one original Jellyfin file to both decoders without putting a token in their URLs. */
class OriginalStream(server: String, item: String, token: String, deviceId: String = "quest-spike") : Closeable {
    private val request: Request
    private val client = OkHttpClient.Builder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    private val path = "/${UUID.randomUUID()}/stream"
    private val listener: ServerSocket
    private val connections = ConcurrentHashMap.newKeySet<Socket>()
    private val pool = Executors.newFixedThreadPool(4)
    val url: String

    init {
        val base = server.toHttpUrl()
        require(base.isHttps || base.host in setOf("127.0.0.1", "localhost", "::1"))
        require(base.username.isEmpty() && base.password.isEmpty() && base.query == null && base.fragment == null)
        val id = item.replace("-", "")
        require(id.matches(Regex("[0-9a-fA-F]{32}")))
        require(deviceId.matches(Regex("[a-zA-Z0-9._~-]{1,512}")))
        require(token.matches(Regex("[a-zA-Z0-9._~-]{1,512}")))
        val upstream = base.newBuilder().addPathSegments("Videos/$id/stream")
            .addQueryParameter("Static", "true").build()
        request = Request.Builder().url(upstream)
            .header("Authorization", """MediaBrowser Client="JellyfinVR", Device="Quest", DeviceId="$deviceId", Version="${BuildConfig.VERSION_NAME}", Token="$token"""".trim())
            .header("Accept-Encoding", "identity").build()
        listener = ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))
        url = "http://127.0.0.1:${listener.localPort}$path"
        kotlin.concurrent.thread(name = "original-stream", isDaemon = true) {
            while (!listener.isClosed) {
                val socket = try { listener.accept() } catch (_: IOException) { break }
                connections.add(socket)
                if (listener.isClosed || connections.size > 4) {
                    connections.remove(socket)
                    socket.close()
                    continue
                }
                try {
                    pool.execute {
                        try {
                            socket.use(::relay)
                        } catch (_: IOException) {
                            // Seeking closes the previous range request.
                        } finally {
                            connections.remove(socket)
                        }
                    }
                } catch (_: java.util.concurrent.RejectedExecutionException) {
                    socket.close()
                    break
                }
            }
        }
    }

    private fun relay(socket: Socket) {
        socket.soTimeout = 5000
        val input = socket.source().buffer()
        val output = socket.getOutputStream()
        val method = when (input.readUtf8LineStrict(4096).substringBeforeLast(' ')) {
            "GET $path" -> "GET"
            "HEAD $path" -> "HEAD"
            else -> {
                output.write("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\n".toByteArray())
                return
            }
        }
        val upstream = request.newBuilder().method(method, null)
        var count = 0
        while (true) {
            val header = input.readUtf8LineStrict(8192)
            if (header.isEmpty()) break
            if (++count > 64) return
            if (header.startsWith("Range:", ignoreCase = true)) {
                val range = header.substringAfter(':').trim()
                if (!range.matches(Regex("bytes=([0-9]+-[0-9]*|-[0-9]+)"))) return
                upstream.header("Range", range)
            }
        }
        client.newCall(upstream.build()).execute().use { response ->
            val code = response.code
            val headers = buildString {
                append("HTTP/1.1 $code ${response.message}\r\nConnection: close\r\n")
                for (key in listOf("Accept-Ranges", "Content-Range", "Content-Length", "Content-Type")) {
                    response.header(key)?.let { append("$key: $it\r\n") }
                }
                append("\r\n")
            }
            output.write(headers.toByteArray())
            if (method == "GET" && response.isSuccessful) {
                response.body?.byteStream()?.copyTo(output, 128 * 1024)
            }
        }
    }

    override fun close() {
        listener.close()
        connections.forEach { it.close() }
        client.dispatcher.cancelAll()
        pool.shutdownNow()
    }
}
