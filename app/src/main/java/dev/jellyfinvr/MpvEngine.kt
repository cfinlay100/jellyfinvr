package dev.jellyfinvr

import android.app.Activity
import android.net.Uri
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.Surface
import `is`.xyz.mpv.MPV
import `is`.xyz.mpv.MPVNode
import java.io.File
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** libmpv composites PGS and styled ASS into its own video surface. */
class MpvEngine(
    activity: Activity,
    private val status: (String) -> Unit,
    private val released: () -> Unit,
) : Engine {
    private val context = activity.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("mpv-playback").apply { start() }
    private val worker = Handler(thread.looper)
    private val closed = AtomicBoolean(false)
    private var player: MPV? = null
    private var attachedSurface: Surface? = null
    private var playbackState = "Loading"
    private var toneMapping = false
    private var lastError: String? = null

    private val observer = object : MPV.EventObserver {
        override fun event(eventId: Int, data: MPVNode) {
            // JNI calls observers under its own lock. Never call back into mpv here:
            // destroy joins that event thread, so all work belongs on our queue.
            worker.post {
                if (!closed.get()) {
                    when (eventId) {
                        MPV.mpvEvent.MPV_EVENT_FILE_LOADED -> playbackState = "Playing"
                        MPV.mpvEvent.MPV_EVENT_END_FILE -> {
                            val reason = data["reason"]?.asString()
                            playbackState = when (reason) {
                                "eof" -> "Finished"
                                "error" -> "Playback failed"
                                else -> "Stopped"
                            }
                            if (reason == "error") {
                                lastError = data["file_error"]?.asString() ?: "libmpv could not play this file"
                            }
                        }
                    }
                }
            }
        }
        override fun eventProperty(property: String) = Unit
        override fun eventProperty(property: String, value: Long) = Unit
        override fun eventProperty(property: String, value: Boolean) = Unit
        override fun eventProperty(property: String, value: String) = Unit
        override fun eventProperty(property: String, value: Double) = Unit
        override fun eventProperty(property: String, value: MPVNode) = Unit
    }

    private val logObserver = object : MPV.LogObserver {
        override fun logMessage(prefix: String, level: Int, text: String) {
            if (level <= MPV.mpvLogLevel.MPV_LOG_LEVEL_ERROR) {
                worker.post {
                    if (!closed.get()) lastError = "$prefix: ${text.trim().take(200)}"
                }
            }
        }
    }

    private val report = object : Runnable {
        override fun run() {
            if (closed.get()) return
            runCatching { player?.let { publishStats(it) } }
                .onFailure { publish("libmpv statistics unavailable: ${it.javaClass.simpleName}") }
            worker.postDelayed(this, 1000)
        }
    }

    override fun play(uri: Uri, surface: Surface) = enqueue {
        require(surface.isValid) { "Playback surface is no longer valid" }
        val source = localSource(uri)
        lastError = null
        playbackState = "Loading"
        val mpv = player ?: createPlayer().also { player = it }
        mpv.command("stop")
        if (attachedSurface !== surface) {
            if (attachedSurface != null) {
                mpv.setPropertyString("vo", "null")
                mpv.setPropertyString("force-window", "no")
                mpv.detachSurface()
            }
            mpv.attachSurface(surface)
            attachedSurface = surface
        }
        mpv.setPropertyString("vo", "gpu")
        mpv.setPropertyString("force-window", "yes")
        mpv.setPropertyBoolean("pause", false)
        mpv.command("loadfile", source, "replace")
        worker.removeCallbacks(report)
        worker.post(report)
    }

    override fun toggle() = enqueue {
        player?.let { it.setPropertyBoolean("pause", !(it.getPropertyBoolean("pause") ?: false)) }
    }

    override fun seekBy(seconds: Int) = enqueue {
        player?.command("seek", seconds.toString(), "relative")
    }

    override fun cycleAudio() = enqueue { cycleTrack("audio", "aid", allowOff = false) }

    override fun cycleSubtitle() = enqueue { cycleTrack("sub", "sid", allowOff = true) }

    override fun pause() = enqueue { player?.setPropertyBoolean("pause", true) }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        worker.removeCallbacksAndMessages(null)
        worker.post {
            try {
                player?.let { mpv ->
                    mpv.removeObserver(observer)
                    mpv.removeLogObserver(logObserver)
                    try {
                        mpv.command("stop")
                        // Match upstream's surface lifecycle: release the VO before
                        // releasing its JNI reference to the Java Surface.
                        mpv.setPropertyString("vo", "null")
                        mpv.setPropertyString("force-window", "no")
                        if (attachedSurface != null) mpv.detachSurface()
                    } finally {
                        mpv.destroy()
                    }
                }
            } finally {
                player = null
                attachedSurface = null
                thread.quitSafely()
                main.post(released)
            }
        }
    }

    private fun createPlayer(): MPV {
        val fonts = File(context.filesDir, "mpv/fonts").apply { mkdirs() }
        val fallback = File(fonts, "subfont.ttf")
        if (!fallback.exists()) {
            context.assets.open("subfont.ttf").use { input ->
                fallback.outputStream().use { input.copyTo(it) }
            }
        }
        val mpv = MPV()
        mpv.create(context)
        fun option(name: String, value: String): Boolean = mpv.setOptionString(name, value) >= 0
        option("config", "no")
        option("load-scripts", "no")
        option("terminal", "no")
        option("msg-level", "all=warn")
        option("idle", "yes")
        option("force-window", "no")
        option("vo", "gpu")
        option("gpu-api", "opengl")
        option("gpu-context", "android")
        // Prefer MediaCodec with GPU composition, which retains native subtitles
        // and tone mapping. Software decoding remains mpv's fallback.
        option("hwdec", "mediacodec,mediacodec-copy")
        option("ao", "audiotrack,opensles")
        option("audio-channels", "stereo")
        option("video-sync", "audio")
        option("cache", "yes")
        option("demuxer-max-bytes", "64MiB")
        option("demuxer-readahead-secs", "20")
        option("sub-auto", "no")
        option("sub-visibility", "yes")
        option("sub-ass", "yes")
        option("embeddedfonts", "yes")
        option("sub-fonts-dir", fonts.absolutePath)
        option("osd-fonts-dir", fonts.absolutePath)
        option("osd-level", "0")
        option("osc", "no")
        // Render to an SDR surface; report accepted configuration separately from
        // hardware results. This does not claim the headset's HDR path is tested.
        val primaries = option("target-prim", "bt.709")
        val transfer = option("target-trc", "bt.1886")
        val peak = option("target-peak", "100")
        val mapping = option("tone-mapping", "bt.2390")
        toneMapping = primaries && transfer && peak && mapping
        mpv.addObserver(observer)
        mpv.addLogObserver(logObserver)
        mpv.init()
        return mpv
    }

    private fun cycleTrack(type: String, property: String, allowOff: Boolean) {
        val mpv = player ?: return
        val ids = mpv.getPropertyNode("track-list")?.asArray().orEmpty()
            .filter { it["type"]?.asString() == type }
            .mapNotNull { it["id"]?.asInt() }
        if (ids.isEmpty()) {
            publish("libmpv: no $type tracks")
            return
        }
        val current = mpv.getPropertyString(property)?.toLongOrNull()
        val index = ids.indexOf(current)
        val next = when {
            index < 0 -> ids.first()
            index < ids.lastIndex -> ids[index + 1]
            allowOff -> null
            else -> ids.first()
        }
        mpv.setPropertyString(property, next?.toString() ?: "no")
        publishStats(mpv)
    }

    private fun publishStats(mpv: MPV) {
        fun text(name: String) = mpv.getPropertyString(name) ?: "—"
        fun number(name: String) = mpv.getPropertyDouble(name)
        fun decimal(value: Double?) = value?.let { String.format(Locale.US, "%.2f", it) } ?: "—"
        val state = when {
            playbackState in listOf("Finished", "Playback failed", "Stopped") -> playbackState
            mpv.getPropertyBoolean("paused-for-cache") == true -> "Buffering"
            mpv.getPropertyBoolean("pause") == true -> "Paused"
            else -> playbackState
        }
        val time = number("time-pos")?.toInt() ?: 0
        val duration = number("duration")?.toInt() ?: 0
        publish(buildString {
            append("libmpv · $state · ${time}s / ${duration}s\n")
            append("${text("video-format")} ${text("width")}×${text("height")} · hwdec ${text("hwdec-current")}\n")
            append("fps ${decimal(number("estimated-vf-fps"))} · dropped ${text("frame-drop-count")}")
            append(" · decoder dropped ${text("decoder-frame-drop-count")} · A/V ${decimal(number("avsync")?.times(1000))} ms\n")
            append("audio ${text("aid")} (${text("audio-codec-name")}) · subtitles ${text("sid")} (native)\n")
            append("source ${text("video-params/primaries")}/${text("video-params/gamma")} · ")
            append(if (toneMapping) "SDR BT.709 tone mapping configured" else "SDR tone mapping options unavailable")
            lastError?.let { append("\n$it") }
        })
    }

    private fun localSource(uri: Uri): String = when (uri.scheme) {
        "file" -> {
            require(uri.authority.isNullOrEmpty()) { "Only local cached files are supported" }
            val path = requireNotNull(uri.path) { "Missing file path" }
            require(File(path).isFile) { "Cached media file is missing" }
            path
        }
        "http" -> {
            require(uri.host == "127.0.0.1" && uri.userInfo == null && uri.port in 1..65535) {
                "Use the credential-free loopback range proxy"
            }
            uri.toString()
        }
        else -> throw IllegalArgumentException("Use a cached file or loopback range proxy")
    }

    private fun publish(message: String) {
        main.post { if (!closed.get()) status(message) }
    }

    private fun enqueue(action: () -> Unit) {
        if (closed.get()) return
        worker.post {
            if (!closed.get()) {
                runCatching(action).onFailure {
                    playbackState = "Playback failed"
                    publish("libmpv: ${it.message ?: it.javaClass.simpleName}")
                }
            }
        }
    }
}
