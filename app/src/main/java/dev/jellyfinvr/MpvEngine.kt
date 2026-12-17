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
    /** Library originals must decode in hardware; a CPU fallback fails so the server converts. */
    private val hardwareOnly: Boolean = false,
) : Engine {
    @Volatile private var sidecars = emptyList<SubtitleFile>()
    override fun attachSubtitles(files: List<SubtitleFile>) { sidecars = files }
    @Volatile override var onAspect: (Float) -> Unit = {}
    @Volatile override var onTime: (Long, Long, Boolean) -> Unit = { _, _, _ -> }
    @Volatile override var onEnded: () -> Unit = {}
    @Volatile override var onFailed: (PlaybackFailure) -> Unit = {}
    @Volatile override var onTracks: (TrackList) -> Unit = {}
    @Volatile override var onFrameRate: (Float) -> Unit = {}
    /** libmpv applies `sub-delay` inside its own renderer, so PGS and ASS stay native. */
    override val canDelaySubtitles = true
    override val canDelayAudio = true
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
    private var reporter: ProgressReporter? = null
    private var reporting = false
    private var resumed = false
    private var metrics: PlaybackMetrics? = null
    private var loaded = false
    private var seeking = false
    private var lastAspect: Float? = null
    /** Worker thread: the software fallback was already reported for this load. */
    private var softwareRejected = false
    /** Worker thread: the rate last sent to [onFrameRate] for this load. */
    private var frameRate: Float? = null
    /** Worker thread: a measured rate seen once; it is sent if the next sample agrees. */
    private var pendingRate: Float? = null
    /** Worker thread: the selected video track's Dolby Vision profile, if any. */
    private var dolbyVision: Int? = null
    /** Worker thread: an unsafe Dolby Vision stream was already refused for this load. */
    private var visionRejected = false
    /** Worker thread: the list last sent to [onTracks] for this load, to skip repeats. */
    private var lastTracks: TrackList? = null
    @Volatile private var loadGeneration = 0L
    /** Applied when the player is created and before every load, so audio never starts louder. */
    @Volatile private var volume = Volume.DEFAULT
    /** Applied when the player is created and on every change; mpv keeps these across files. */
    @Volatile private var picture = PictureSettings()
    /** Worker thread: the settings last sent to mpv, to skip repeats. */
    private var appliedPicture: PictureSettings? = null

    private val observer = object : MPV.EventObserver {
        override fun event(eventId: Int, data: MPVNode) {
            // JNI calls observers under its own lock. Never call back into mpv here:
            // destroy joins that event thread, so all work belongs on our queue.
            worker.post {
                if (!closed.get()) {
                    when (eventId) {
                        MPV.mpvEvent.MPV_EVENT_FILE_LOADED -> {
                            loaded = true
                            metrics?.ready()
                            playbackState = "Playing"
                            beginReport()
                            player?.let { checkDolbyVision(it) }
                            player?.let { collectMetrics(it) }
                            player?.let { mpv ->
                                sidecars.forEach { file ->
                                    runCatching { mpv.command("sub-add", file.file.absolutePath, "auto",
                                        file.label, file.language ?: "") }
                                }
                                publishTracks(mpv)
                            }
                        }
                        MPV.mpvEvent.MPV_EVENT_PLAYBACK_RESTART -> {
                            seeking = false
                            player?.let { collectMetrics(it) }
                        }
                        MPV.mpvEvent.MPV_EVENT_SEEK -> {
                            seeking = true
                        }
                        MPV.mpvEvent.MPV_EVENT_VIDEO_RECONFIG -> {
                            if (loaded) player?.let { publishAspect(it) }
                        }
                        MPV.mpvEvent.MPV_EVENT_END_FILE -> {
                            val reason = data["reason"]?.asString()
                            // A replace emits "stop" for the old file after the next load was queued.
                            if (reason == "eof" || reason == "error") {
                                finishMetrics(if (reason == "eof") PlaybackMetrics.End.ENDED else PlaybackMetrics.End.ERROR)
                                loaded = false
                            }
                            // Ignore the end of a file we replaced; only a loaded file was playing.
                            if (reporting) finishReport(if (reason == "eof") duration() else position())
                            playbackState = when (reason) {
                                "eof" -> "Finished"
                                "error" -> "Playback failed"
                                else -> "Stopped"
                            }
                            if (reason == "error") {
                                val error = data["file_error"]?.asString()
                                lastError = error ?: "libmpv could not play this file"
                                notify { onFailed(mpvFailure(error)) }
                            }
                            if (reason == "eof") {
                                publishTime()
                                notify { onEnded() }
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

    private val time = object : Runnable {
        override fun run() {
            if (closed.get()) return
            runCatching { publishTime() }
            worker.postDelayed(this, 250)
        }
    }

    private val report = object : Runnable {
        override fun run() {
            if (closed.get()) return
            runCatching { tickReport() }
            runCatching { player?.let { collectMetrics(it) } }
            // Also catches selections libmpv makes itself, e.g. once a stream's tracks appear.
            runCatching { player?.let { publishTracks(it) } }
            runCatching { player?.let { publishStats(it) } }
                .onFailure { publish("libmpv statistics unavailable: ${it.javaClass.simpleName}") }
            worker.postDelayed(this, 1000)
        }
    }

    override fun play(uri: Uri, surface: Surface) = load(uri, surface, null, null)

    override fun playFrom(uri: Uri, surface: Surface, startMs: Long, reporter: ProgressReporter?) =
        load(uri, surface, startMs.coerceAtLeast(0), reporter)

    private fun load(uri: Uri, surface: Surface, startMs: Long?, newReporter: ProgressReporter?) = enqueue {
        try {
            loadNow(uri, surface, startMs, newReporter)
        } catch (error: Throwable) {
            finishMetrics(PlaybackMetrics.End.ERROR)
            // A source that never loaded sends nothing, so it is never marked watched.
            newReporter?.stop()
            if (newReporter != null && reporter === newReporter) {
                reporting = false
                reporter = null
            }
            notify { onFailed(PlaybackFailure.SOURCE) }
            throw error
        }
    }

    private fun loadNow(uri: Uri, surface: Surface, startMs: Long?, newReporter: ProgressReporter?) {
        finishMetrics(PlaybackMetrics.End.REPLACED)
        metrics = PlaybackMetrics.create(context, PlaybackMetrics.Kind.MPV, newReporter != null)
        loaded = false
        seeking = false
        lastAspect = null
        lastTracks = null
        softwareRejected = false
        frameRate = null
        pendingRate = null
        dolbyVision = null
        visionRejected = false
        loadGeneration++
        require(surface.isValid) { "Playback surface is no longer valid" }
        val source = localSource(uri)
        finishReport(position())
        reporter = newReporter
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
        runCatching { mpv.setPropertyDouble("volume", volume.toDouble()) }
        // `start` applies to the next file loaded; put it back after a resumed play.
        if (startMs != null && startMs > 0) {
            mpv.setPropertyString("start", String.format(Locale.US, "%.3f", startMs / 1000.0))
            resumed = true
        } else if (resumed) {
            mpv.setPropertyString("start", "0")
            resumed = false
        }
        mpv.command("loadfile", source, "replace")
        worker.removeCallbacks(report)
        worker.post(report)
        worker.removeCallbacks(time)
        worker.post(time)
    }

    override fun toggle() = enqueue {
        player?.let {
            it.setPropertyBoolean("pause", !(it.getPropertyBoolean("pause") ?: false))
            collectMetrics(it)
        }
    }

    override fun seekBy(seconds: Int) = enqueue {
        player?.let {
            metrics?.seek()
            seeking = true
            metrics?.state(paused(), false, true)
            it.command("seek", seconds.toString(), "relative")
        }
    }

    override fun seekTo(positionMs: Long) = enqueue {
        player?.let {
            if (!loaded) return@let
            val length = duration()
            val target = if (length != null && length > 0) positionMs.coerceIn(0, length) else positionMs.coerceAtLeast(0)
            metrics?.seek()
            seeking = true
            metrics?.state(paused(), false, true)
            it.command("seek", String.format(Locale.US, "%.3f", target / 1000.0), "absolute")
            publishTime()
        }
    }

    override fun setSpeed(speed: Float) = enqueue {
        // `speed` is a player property, so it carries over to the next file loaded.
        player?.setPropertyDouble("speed", speed.coerceIn(Engine.MIN_SPEED, Engine.MAX_SPEED).toDouble())
    }

    override fun setVolume(percent: Int) {
        volume = Volume.clamp(percent)
        enqueue {
            // An option-backed property: it also applies to files loaded later by this player.
            runCatching { player?.setPropertyDouble("volume", volume.toDouble()) }
                .onFailure { publish("libmpv: volume unavailable") }
        }
    }

    override fun selectTrack(kind: TrackKind, id: String?) = enqueue {
        val mpv = player
        if (mpv != null && loaded && (id != null || kind == TrackKind.SUBTITLE)) {
            // Track ids are only valid for the current file; never pass anything else to mpv.
            val known = id == null || runCatching {
                mpvTracks(mpvEntries(mpv.getPropertyNode("track-list"))).of(kind).any { it.id == id }
            }.getOrDefault(false)
            if (known) {
                runCatching { mpv.setPropertyString(if (kind == TrackKind.AUDIO) "aid" else "sid", id ?: "no") }
                    .onFailure { publish("libmpv: couldn't switch ${if (kind == TrackKind.AUDIO) "audio" else "subtitles"}") }
            }
            // Always republish, so a refused switch doesn't leave the chooser showing it.
            runCatching { publishTracks(mpv, force = true) }
            runCatching { publishStats(mpv) }
        }
    }

    override fun setPicture(settings: PictureSettings) {
        picture = settings.safe()
        enqueue { player?.let { applyPicture(it) } }
    }

    /**
     * Worker thread. Tone mapping and peak are live mpv properties; the other adjustments are a
     * generated OUTPUT shader, written once per distinct setting because mpv caches by path.
     */
    private fun applyPicture(mpv: MPV) {
        val settings = picture
        if (settings == appliedPicture) return
        val path = if (settings.needsShader) runCatching { pictureShader(settings) }
            .onFailure { publish("libmpv: picture adjustments unavailable") }.getOrNull() else null
        var failed = false
        for ((name, value) in PictureShader.properties(settings, path)) {
            runCatching { mpv.setPropertyString(name, value) }.onFailure { failed = true }
        }
        if (failed) publish("libmpv: some picture settings were refused") else appliedPicture = settings
    }

    private fun pictureShader(settings: PictureSettings): String {
        val folder = File(context.cacheDir, "mpv/picture").apply { mkdirs() }
        val name = PictureShader.fileName(settings)
        // Keep only this file: mpv has already read any earlier shader it is still using.
        folder.listFiles()?.filter { it.name != name }?.forEach { it.delete() }
        val file = File(folder, name)
        if (!file.isFile) file.writeText(PictureShader.source(settings))
        return file.absolutePath
    }

    internal fun applyCaptions(style: CaptionStyle) = enqueue {
        runCatching {
            player?.setPropertyDouble("sub-scale", style.scale.toDouble())
            player?.setPropertyDouble("sub-pos", 100.0 - style.lift)
        }.onFailure { publish("libmpv: caption adjustments unavailable") }
    }

    override fun setAudioDelay(delayMs: Long) = enqueue {
        runCatching { player?.setPropertyDouble("audio-delay", delayMs / 1000.0) }
            .onFailure { publish("libmpv: audio delay unavailable") }
    }

    override fun setSubtitleDelay(delayMs: Long) = enqueue {
        // An option-backed property: it also applies to files loaded later by this player.
        runCatching { player?.setPropertyDouble("sub-delay", delayMs / 1000.0) }
            .onFailure { publish("libmpv: subtitle delay unavailable") }
    }

    override fun pause() = enqueue {
        player?.let {
            it.setPropertyBoolean("pause", true)
            collectMetrics(it)
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        worker.removeCallbacksAndMessages(null)
        worker.post {
            try {
                finishMetrics(PlaybackMetrics.End.CLOSED)
                finishReport(position())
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

    private fun position(): Long? =
        runCatching { player?.getPropertyDouble("time-pos")?.let { (it * 1000).toLong() } }.getOrNull()

    private fun duration(): Long? =
        runCatching { player?.getPropertyDouble("duration")?.let { (it * 1000).toLong() } }.getOrNull()

    private fun paused(): Boolean = runCatching { player?.getPropertyBoolean("pause") }.getOrNull() ?: false

    /** Worker thread. Positions are only meaningful once the file has loaded. */
    private fun publishTime() {
        if (!loaded && playbackState != "Finished") return
        val position = position() ?: return
        val length = duration() ?: 0
        val paused = paused() || playbackState == "Finished"
        val generation = loadGeneration
        main.post { if (!closed.get() && generation == loadGeneration) onTime(position.coerceAtLeast(0), length, paused) }
    }

    /** Runs [action] on the main thread unless this engine closed or loaded another file meanwhile. */
    private fun notify(action: () -> Unit) {
        val generation = loadGeneration
        main.post { if (!closed.get() && generation == loadGeneration) action() }
    }

    private fun beginReport() {
        val active = reporter ?: return
        if (reporting) return
        reporting = true
        active.start(position() ?: 0, paused())
    }

    private fun tickReport() {
        if (!reporting) return
        position()?.let { reporter?.progress(it, paused()) }
    }

    /** Final report at [at], or the last position seen. Nothing is sent if the file never loaded. */
    private fun finishReport(at: Long?) {
        reporting = false
        reporter?.stop(at)
        reporter = null
    }

    private fun publishAspect(mpv: MPV) {
        // Display dimensions include pixel aspect correction; raw width/height do not.
        val width = runCatching { mpv.getPropertyDouble("video-out-params/dw") }.getOrNull()
        val height = runCatching { mpv.getPropertyDouble("video-out-params/dh") }.getOrNull()
        if (width == null || height == null || !width.isFinite() || !height.isFinite() || width <= 0 || height <= 0) return
        val rotation = runCatching { mpv.getPropertyDouble("video-out-params/rotate") }.getOrNull()?.toInt() ?: 0
        val ratio = (if (rotation % 180 == 0) width / height else height / width).toFloat()
        if (!ratio.isFinite() || ratio <= 0 || lastAspect == ratio) return
        lastAspect = ratio
        metrics?.aspect(ratio)
        val generation = loadGeneration
        main.post { if (!closed.get() && generation == loadGeneration) onAspect(ratio) }
    }

    private fun collectMetrics(mpv: MPV) {
        val active = metrics ?: return
        if (loaded) {
            fun number(name: String) = runCatching { mpv.getPropertyDouble(name) }.getOrNull()
            fun boolean(name: String) = runCatching { mpv.getPropertyBoolean(name) }.getOrNull()
            fun count(name: String) = number(name)?.takeIf { it.isFinite() && it >= 0 }?.toLong()
            val nativeSeeking = boolean("seeking")
            if (nativeSeeking == false) seeking = false
            active.state(boolean("pause"), boolean("paused-for-cache"), if (seeking) true else nativeSeeking)
            active.video(count("frame-drop-count"), count("decoder-frame-drop-count"), null)
            active.audio(number("audio-params/channel-count")?.toInt(),
                number("audio-out-params/channel-count")?.toInt(), number("audio-out-params/samplerate")?.toInt())
            val hwdec = runCatching { mpv.getPropertyString("hwdec-current") }.getOrNull()
            // Video frames exist (so the decoder is settled) but no hardware decoder took them.
            if (hardwareOnly && hwdec == "no" && !softwareRejected && number("video-params/w") != null) {
                softwareRejected = true
                lastError = "No hardware decoder for this video"
                runCatching { mpv.setPropertyBoolean("pause", true) }
                notify { onFailed(PlaybackFailure.DECODER) }
            }
            active.hardware(when (hwdec) {
                null -> null
                "no" -> PlaybackMetrics.Hardware.SOFTWARE
                "mediacodec" -> PlaybackMetrics.Hardware.MEDIACODEC
                "mediacodec-copy" -> PlaybackMetrics.Hardware.MEDIACODEC_COPY
                else -> PlaybackMetrics.Hardware.OTHER
            })
            active.presentation(count("vo-delayed-frame-count"), count("mistimed-frame-count"))
            fun text(name: String) = runCatching { mpv.getPropertyString(name) }.getOrNull()
            active.videoFormat(MediaNames.codec(text("video-format")),
                number("video-params/w")?.toInt(), number("video-params/h")?.toInt())
            val source = VideoColor.mpvTransfer(text("video-params/gamma"))
            active.colour(source, VideoColor.mpvPrimaries(text("video-params/primaries")), dolbyVision,
                VideoColor.mpvTransfer(text("video-target-params/gamma")),
                VideoColor.mpvPrimaries(text("video-target-params/primaries")))
            active.audioFormat(MediaNames.codec(text("audio-codec-name")), MediaNames.mpvEncoding(text("audio-out-params/format")))
            // Profile 10 is only known safe once the decoded picture shows a regular transfer.
            dolbyVision?.let { if (number("video-params/w") != null) rejectUnsafeVision(it, source) }
            publishFrameRate(number("container-fps"), number("estimated-vf-fps"))
            active.sample(number("avsync")?.times(1000))
            publishAspect(mpv)
        } else {
            active.sample()
        }
    }

    /** Worker thread, once the file has loaded: notes the selected video track's Dolby Vision profile. */
    private fun checkDolbyVision(mpv: MPV) {
        dolbyVision = runCatching { mpvDolbyVisionProfile(mpvEntries(mpv.getPropertyNode("track-list"))) }.getOrNull()
        // Profiles 1, 3 and 5 are wrong whatever the picture says, so stop before it shows.
        dolbyVision?.takeIf { it != 10 }?.let { rejectUnsafeVision(it, null) }
    }

    /**
     * vo=gpu does not apply Dolby Vision reshaping, and MediaCodec frames carry no reshaping
     * data, so a stream without a compatible base layer would play green and purple. Fail it
     * as a decoder problem instead, so the server can convert it.
     */
    private fun rejectUnsafeVision(profile: Int, transfer: VideoColor.Transfer?) {
        if (visionRejected || DolbyVision.hasCompatibleBaseLayer(profile, transfer)) return
        visionRejected = true
        lastError = "Dolby Vision profile $profile has no compatible base layer; use Compatibility"
        runCatching { player?.setPropertyBoolean("pause", true) }
        notify { onFailed(PlaybackFailure.DECODER) }
    }

    /**
     * Worker thread. The container's rate is used when it has one; otherwise mpv's estimate
     * from decoded frames, once two samples a second apart agree on a standard rate.
     */
    private fun publishFrameRate(container: Double?, estimated: Double?) {
        val stream = FrameRates.normalize(container?.toFloat())
        val fps: Float
        val measured: Boolean
        if (stream != null) {
            fps = stream
            measured = false
        } else {
            val estimate = FrameRates.normalize(estimated?.toFloat())?.takeIf { FrameRates.isStandard(it) } ?: return
            if (pendingRate != estimate) {
                pendingRate = estimate
                return
            }
            fps = estimate
            measured = true
        }
        if (fps == frameRate) return
        frameRate = fps
        metrics?.frameRate(fps, measured)
        notify { onFrameRate(fps) }
    }

    private fun finishMetrics(reason: PlaybackMetrics.End) {
        if (metrics == null) return
        runCatching { player?.let { collectMetrics(it) } }
        metrics?.finish(reason)
        metrics = null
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
        // and tone mapping. Software decoding remains mpv's fallback unless hardwareOnly is set.
        option("hwdec", "mediacodec,mediacodec-copy")
        // Don't drop to the CPU when the hardware decoder stops mid-file; it fails instead.
        if (hardwareOnly) option("hwdec-software-fallback", "no")
        option("ao", "audiotrack,opensles")
        option("audio-channels", "stereo")
        // Player-local software volume, capped at the source level (mpv allows 130 by default).
        option("volume-max", "100")
        option("volume", volume.toString())
        option("video-sync", "audio")
        option("cache", "yes")
        option("demuxer-max-bytes", "64MiB")
        val seconds = PlaybackDefaults(context).buffer.seconds
        option("demuxer-readahead-secs", (seconds ?: 20).toString())
        if (seconds != null) option("cache-secs", seconds.toString())
        val captions = PlaybackDefaults(context).captions
        option("sub-scale", captions.scale.toString())
        option("sub-pos", (100 - captions.lift).toString())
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
        val peak = option("target-peak", PictureSettings.DEFAULT_PEAK.toString())
        val mapping = option("tone-mapping", ToneCurve.BT2390.mpv)
        toneMapping = primaries && transfer && peak && mapping
        mpv.addObserver(observer)
        mpv.addLogObserver(logObserver)
        mpv.init()
        appliedPicture = PictureSettings()
        applyPicture(mpv)
        return mpv
    }

    /** Worker thread. Sends the track list when it changed, or always when [force]d. */
    private fun publishTracks(mpv: MPV, force: Boolean = false) {
        if (!loaded) return
        val list = mpvTracks(mpvEntries(mpv.getPropertyNode("track-list")))
        if (!force && list == lastTracks) return
        lastTracks = list
        notify { onTracks(list) }
    }

    private fun publishStats(mpv: MPV) {
        fun text(name: String) = mpv.getPropertyString(name) ?: "—"
        fun number(name: String) = runCatching { mpv.getPropertyDouble(name) }.getOrNull()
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
            val stream = streamStats(number("width")?.toInt(), number("height")?.toInt(),
                number("video-bitrate"), number("demuxer-cache-duration"))
            append("${text("video-format")} · $stream · ${fpsLabel(frameRate)} · hwdec ${text("hwdec-current")}\n")
            append("decoded ${decimal(number("estimated-vf-fps"))} fps · dropped ${text("frame-drop-count")}")
            append(" · decoder dropped ${text("decoder-frame-drop-count")} · late ${text("vo-delayed-frame-count")}")
            append(" · A/V ${decimal(number("avsync")?.times(1000))} ms\n")
            fun optional(name: String) = runCatching { mpv.getPropertyString(name) }.getOrNull()
            append(HdrMapping.describe(VideoColor.mpvTransfer(optional("video-params/gamma")),
                VideoColor.mpvPrimaries(optional("video-params/primaries")), dolbyVision,
                VideoColor.mpvTransfer(optional("video-target-params/gamma")),
                VideoColor.mpvPrimaries(optional("video-target-params/primaries")),
                if (toneMapping) "mpv ${optional("tone-mapping") ?: "?"} ${number("target-peak")?.toInt() ?: "?"} nits"
                else "mpv (target options unavailable)"))
            // Read back from mpv, so this shows what the renderer actually took.
            if (!optional("glsl-shaders").isNullOrEmpty()) append(" · picture adjusted")
            append("\n")
            val output = MediaNames.encodingLabel(MediaNames.mpvEncoding(optional("audio-out-params/format")))
            append("audio ${text("aid")} ${text("audio-codec-name")} ${optional("audio-params/hr-channels") ?: "?"}")
            append(" → $output ${optional("audio-out-params/hr-channels") ?: "?"}")
            append(" ${decimal(number("audio-out-params/samplerate")?.div(1000))} kHz · subtitles ${text("sid")} (native)")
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
                    finishMetrics(PlaybackMetrics.End.ERROR)
                    playbackState = "Playback failed"
                    publish("libmpv: ${it.message ?: it.javaClass.simpleName}")
                    notify { onFailed(PlaybackFailure.OTHER) }
                }
            }
        }
    }
}

/** libmpv's `track-list` as plain values: strings, longs, booleans and doubles. */
internal fun mpvEntries(node: MPVNode?): List<Map<String, Any?>> =
    node?.asArray().orEmpty().mapNotNull { entry ->
        entry.asMap()?.mapValues { (_, value) -> value.asString() ?: value.asInt() ?: value.asBoolean() ?: value.asDouble() }
    }

/** Audio and subtitle entries of libmpv's `track-list`; ids are mpv's per-type track numbers. */
internal fun mpvTracks(entries: List<Map<String, Any?>>): TrackList {
    fun Map<String, Any?>.text(key: String) = (this[key] as? String)?.takeIf { it.isNotBlank() }
    fun Map<String, Any?>.flag(key: String) = this[key] as? Boolean == true
    fun Map<String, Any?>.number(key: String) = (this[key] as? Number)?.toLong()
    val tracks = entries.mapNotNull { entry ->
        val kind = when (entry.text("type")) {
            "audio" -> TrackKind.AUDIO
            "sub" -> TrackKind.SUBTITLE
            else -> return@mapNotNull null
        }
        val id = entry.number("id")?.takeIf { it > 0 } ?: return@mapNotNull null
        val codec = entry.text("codec")
        // FFmpeg calls every DTS flavour "dts"; the profile says which (e.g. "DTS-HD MA").
        val profile = entry.text("codec-profile")?.takeIf { (codec == "dts" || codec == "dca") && it.startsWith("DTS") }
        MediaTrack(
            kind = kind,
            id = id.toString(),
            language = entry.text("lang"),
            title = entry.text("title"),
            codec = profile ?: codec,
            channels = entry.number("demux-channel-count")?.toInt()?.takeIf { kind == TrackKind.AUDIO && it > 0 },
            isDefault = entry.flag("default"),
            isForced = entry.flag("forced"),
            hearingImpaired = entry.flag("hearing-impaired"),
            external = entry.flag("external"),
            selected = entry.flag("selected"),
        )
    }
    return TrackList(tracks.filter { it.kind == TrackKind.AUDIO }, tracks.filter { it.kind == TrackKind.SUBTITLE })
}

/** The Dolby Vision profile libmpv reports for the selected video track, if any. */
internal fun mpvDolbyVisionProfile(entries: List<Map<String, Any?>>): Int? =
    entries.firstOrNull { it["type"] == "video" && it["selected"] == true }
        ?.let { (it["dolby-vision-profile"] as? Number)?.toInt() }
        ?.takeIf { it in 1..20 }

/** Classifies libmpv's `file_error` text; unknown errors are treated as a source problem. */
internal fun mpvFailure(fileError: String?): PlaybackFailure {
    val error = fileError?.lowercase(Locale.ROOT) ?: return PlaybackFailure.OTHER
    return when {
        "unrecognized" in error || "not supported" in error || "no audio or video" in error ||
            "decod" in error || "format" in error -> PlaybackFailure.DECODER
        "loading failed" in error || "network" in error || "open" in error -> PlaybackFailure.SOURCE
        else -> PlaybackFailure.OTHER
    }
}
