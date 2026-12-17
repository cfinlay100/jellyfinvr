package dev.jellyfinvr

import android.app.Activity
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.Surface
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.media3.common.text.Cue
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.Closeable
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.concurrent.thread

class PlaybackController(private val activity: Activity) {
    var onReported: () -> Unit = {}
    var onAspect: (Float) -> Unit = {}
    var onSubtitle: (List<Cue>) -> Unit = {}

    /**
     * Opens a server-converted HLS stream for a library item. Returns the stream to close when
     * playback stops, and its credential-free loopback `.m3u8` URL. Called off the main thread.
     * The stream stays within the given quality ceiling. While it is null the Compatibility
     * controls stay hidden.
     */
    var compatibility: ((Account, String, CompatQuality) -> Pair<Closeable, String>)? =
        { account, itemId, quality -> CompatibilityStream(account, itemId, quality).let { it to it.url } }
        set(value) {
            field = value
            activity.runOnUiThread { if (built) refreshButtons() }
        }

    /** Builds the player for each start; tests substitute a scripted engine. */
    internal var createEngine: (useMpv: Boolean, status: (String) -> Unit, captions: (List<Cue>) -> Unit,
                                released: () -> Unit) -> Engine = { useMpv, status, captions, released ->
        if (useMpv) MpvEngine(activity, status, released, hardwareOnly)
        else Media3Engine(activity, status, captions, hardwareOnly)
    }

    /**
     * Asks the server whether the headset can decode a library title's original in hardware.
     * Called off the main thread, once per title; anything but a clear answer plays the original.
     */
    internal var decide: ((Account, String) -> PlaybackNegotiation.Decision)? = { account, itemId ->
        PlaybackNegotiation.decision(JellyfinClient(account.server, account.deviceId)
            .playbackInfo(account, itemId, PlaybackNegotiation.directRequest(account.userId, HardwareDecoders.device)))
    }

    /** Set for each launch: a library original that must not fall back to CPU decoding. */
    private var hardwareOnly = false
    internal fun strictHardware() = hardwareOnly
    /** The title the server's original-or-convert decision was made for. */
    private var decidedFor: String? = null

    /**
     * Intro and credits markers and the following episode for a library title. Called off the
     * main thread; failures leave playback without the extras.
     */
    internal var extras: (Account, Title) -> Extras = { account, title ->
        val client = JellyfinClient(account.server, account.deviceId)
        Extras(
            runCatching { client.segments(account, title.id) }.getOrDefault(emptyList()),
            runCatching { client.nextEpisode(account, title) }.getOrNull(),
            runCatching { client.chapters(account, title.id) }.getOrDefault(emptyList()),
            runCatching { client.trickplay(account, title.id) }.getOrNull(),
        )
    }

    internal data class Extras(
        val segments: List<Segment>, val next: Title?, val chapters: List<Chapter> = emptyList(),
        val trickplay: Trickplay? = null,
    )

    /**
     * Loads timeline and chapter stills for a library title, or null when the server has none.
     * Nothing is requested until a still is wanted; lab clips never get one.
     */
    internal var previewLoader: (Account, Title, Extras) -> PreviewLoader? = { account, title, found ->
        if (found.trickplay == null && found.chapters.none { it.image != null }) null
        else PreviewLoader(ServerPreviews(account, title.id, found.trickplay))
    }

    private val handler = Handler(Looper.getMainLooper())
    private var extrasFor: String? = null
    /** The title that already switched to Compatibility after a failure, so it never loops. */
    private var fellBackFor: String? = null
    /** Why Compatibility switched on by itself; shown on every start until it's turned off. */
    private var fallbackNotice: String? = null
    private var titleExtras = Extras(emptyList(), null)
    /** Stills for the current library title's timeline and chapter list. */
    private var previews: PreviewLoader? = null
    private var shownSegment: Segment? = null
    /** Seconds left before the next episode starts, or null when no countdown is running. */
    private var countdown: Int? = null
    /** Set by [pause] until the viewer plays again, so a late lookup can't begin a countdown. */
    private var autoplayHeld = false
    private val tick = object : Runnable {
        override fun run() {
            val left = countdown ?: return
            if (left <= 1) playNext() else {
                countdown = left - 1
                showPrompt()
                handler.postDelayed(this, 1000)
            }
        }
    }
    private var reporter: ProgressReporter? = null
    @Volatile private var engine: Engine? = null
    @Volatile internal var trackingHead = false
        private set
    internal val listening by lazy {
        ListeningPanel(activity, changed = {
            trackingHead = engine is Media3Engine && it.usesHeadYaw
            engine?.setListening(it)
        })
    }
    internal val picture by lazy { PicturePanel(activity, changed = { engine?.setPicture(it) }) }

    internal fun headYaw(degrees: Float) {
        if (degrees.isFinite()) engine?.setHeadYaw(degrees)
    }
    private var stream: Closeable? = null
    private var screen: Surface? = null
    private var closed = false
    private var releasing = false
    private var pendingStart: Boolean? = null
    /** A compatibility stream is being opened off the main thread for the current generation. */
    private var opening = false
    private var generation = 0
    private var clip = "demo"
    private data class Selection(val account: Account, val title: Title, val startMs: Long)
    private var selection: Selection? = null
    private var mpvPreferred = false
    var onFrameRate: (Float) -> Unit = {}
    internal var displayHz: () -> Float? = { null }
    private var fps = 0f
    private var path = ServerPath.COMPATIBILITY
    private lateinit var paths: LinearLayout
    private lateinit var remux: Button
    private lateinit var audioOnly: Button
    private lateinit var external: Button
    private var downloads: ExternalSubtitles? = null
    private var sidecars = emptyList<SubtitleFile>()
    private var attached = false
    private var loadingSubs = false
    private val retired = mutableListOf<Closeable>()
    internal var copyStream: (Account, String, ServerPath) -> Pair<Closeable,String> = { account, id, mode ->
        CompatibilityStream(account, id, path = mode).let { it to it.url }
    }
    private var compat = false
        set(value) {
            field = value
            if (!value) path = ServerPath.COMPATIBILITY
        }
    private var speed = 1f
    private var ended = false
    private var failureShown = false
    private var lastPositionMs = 0L
    private var lastDurationMs = 0L
    /** Lab clips start from the beginning, except when scrubbing a finished clip. */
    private var labStartMs = 0L
    private var built = false

    /** Opens SyncPlay's server connection for an account; tests substitute a scripted link. */
    internal var syncLink: (Account, (SyncMessage) -> Unit, (String) -> Unit) -> SyncLink = { account, messages, lost ->
        SyncClient(account, messages, lost)
    }
    /** SyncPlay's network calls, in order, off the main thread. */
    private val syncWorker: ExecutorService = Executors.newSingleThreadExecutor { task ->
        Thread(task, "syncplay").apply { isDaemon = true }
    }
    private var syncNet: SyncLink? = null
    private var sync: SyncSession? = null
    private var syncAccount: Account? = null
    /** Creating, joining or listing is in progress. */
    private var syncBusy = false
    private var syncListOpen = false
    private var syncGroups: List<SyncGroup>? = null
    private var syncProblem: String? = null
    /** Set while the group, not the viewer, opens a title, so the membership carries over. */
    private var groupOpening = false
    /** The engine's last reported pause state, so a group start resumes only a paused player. */
    private var enginePaused = true
    private val syncTick = object : Runnable {
        override fun run() {
            val session = sync ?: return
            session.tick()
            handler.postDelayed(this, if (session.starting) 20L else 100L)
        }
    }
    /** Long films drift between clocks; measure the server's clock again now and then. */
    private val syncClockTick = object : Runnable {
        override fun run() {
            val link = syncNet ?: return
            syncWorker.execute {
                val offset = try {
                    link.syncClock(2)
                    link.serverOffsetMs()
                } catch (_: Exception) {
                    null
                }
                activity.runOnUiThread { if (offset != null && syncNet === link) sync?.clockOffsetMs = offset }
            }
            handler.postDelayed(this, SYNC_CLOCK_MS)
        }
    }
    private val syncPlayer = object : SyncPlayer {
        override val itemId: String? get() = selection?.title?.id?.replace("-", "")?.lowercase()

        override fun pause() {
            engine?.pause()
            enginePaused = true
        }

        override fun resume() {
            val active = engine ?: return
            if (ended) return
            if (enginePaused) active.toggle()
            enginePaused = false
        }

        override fun seekTo(positionMs: Long) {
            val active = engine
            when {
                ended -> restart(positionMs)
                active != null -> active.seekTo(positionMs)
                else -> selection = selection?.copy(startMs = positionMs)
            }
        }

        override fun open(itemId: String, startMs: Long) {
            val link = syncNet ?: return
            val account = syncAccount ?: return
            syncWorker.execute {
                val title = try {
                    link.title(itemId)
                } catch (_: Exception) {
                    null
                }
                activity.runOnUiThread {
                    if (closed || syncNet !== link) return@runOnUiThread
                    if (title == null) {
                        leaveSync("Couldn't open the group's title, so SyncPlay stopped.")
                        return@runOnUiThread
                    }
                    groupOpening = true
                    try {
                        openTitle(account, title.copy(resumeMs = startMs), resume = true)
                    } finally {
                        groupOpening = false
                    }
                }
            }
        }
    }
    private lateinit var syncButton: Button
    private lateinit var syncList: LinearLayout

    internal var onSpeedPicker: (Boolean) -> Unit = {}
    internal var onCinema: () -> Unit = {}
    internal var onSettings: () -> Unit = { onMore() }
    internal var onMore: () -> Unit = {}
    internal var onBack: () -> Unit = {}
    internal var onHide: () -> Unit = {}
    internal var onPlaying: (Boolean) -> Unit = {}
    internal var onAttention: () -> Unit = {}
    internal var running = false
        private set(value) {
            if (field == value) return
            field = value
            onPlaying(value)
        }
    private var compact = false
    private lateinit var speedMenu: Button
    private lateinit var speedPresets: LinearLayout
    private val rates = mutableMapOf<Float, Button>()
    private lateinit var speedRow: ScreenAdjustments.Adjustment
    private var speedOpen = false
    private lateinit var playerGuide: TextView
    private var demoMode = false
    internal val alternatePlayer get() = mpvPreferred
    internal val hasTitle get() = selection != null

    internal fun showAdvanced(open: Boolean) {
        advancedOpen = open && hasTitle
        detailsExpanded = false
        refreshButtons()
        panel.scrollTo(0, 0)
    }

    private fun choosePlayer(alternate: Boolean) {
        if (hasTitle) defaults.alternatePlayer = alternate
        start(alternate)
    }
    private lateinit var serverActions: LinearLayout
    private var advancedOpen = false
    private var detailsExpanded = false
    private lateinit var diagnostics: Button

    private fun updateSettingsVisibility() {
        val available = !compact && chooser.state == null && !chaptersOpen && !syncListOpen
        val library = selection != null
        val lab = !library && !demoMode
        val tuning = available && library && advancedOpen
        fun View.showWhen(show: Boolean) { visibility = if (show) View.VISIBLE else View.GONE }
        sources.showWhen((lab && !compact) || tuning)
        playerGuide.showWhen(tuning)
        val pickingSpeed = speedOpen && available && !tuning
        onSpeedPicker(pickingSpeed)
        heading.showWhen(!tuning && !pickingSpeed)
        timeline.showWhen(!tuning && !pickingSpeed)
        transport.showWhen(!tuning && !pickingSpeed)
        barActions.visibility = if (compact) View.VISIBLE else View.INVISIBLE
        options.showWhen(!compact && !pickingSpeed && !tuning && (lab || chooser.state == null && !chaptersOpen))
        speedPresets.showWhen(pickingSpeed)
        speedRow.showWhen((lab && !compact) || pickingSpeed)
        speedMenu.showWhen(!lab)
        speedMenu.text = "Speed " + PlaybackUi.speedLabel(speed)
        speedMenu.backgroundTintList = theatreTint(if (speedOpen) ACTIVE else IDLE)
        skipRow.showWhen(available && lab || tuning)
        paths.showWhen(tuning)
        chapterActions.showWhen(!compact && chaptersOpen)
        serverActions.showWhen(!compact && library && chooser.state?.kind == TrackKind.SUBTITLE)
        external.showWhen(chooser.state?.kind == TrackKind.SUBTITLE)
        syncButton.showWhen(library)
        diagnostics.showWhen(tuning)
        diagnostics.text = if (detailsExpanded) "Hide diagnostics" else "Show diagnostics"
        status.visibility = if ((available && lab) || (tuning && detailsExpanded)) View.VISIBLE else View.GONE
    }
    private lateinit var sources: LinearLayout
    private lateinit var options: LinearLayout
    private lateinit var more: Button
    private lateinit var inputs: LinearLayout
    private lateinit var heading: TextView
    private lateinit var sourceButton: Button
    private lateinit var clipButton: Button
    private lateinit var media3Button: Button
    private lateinit var mpvButton: Button
    private lateinit var fallbackButton: Button
    private lateinit var compatButton: Button
    private lateinit var playButton: Button
    private lateinit var timeline: Timeline
    private lateinit var transport: LinearLayout
    private lateinit var barActions: LinearLayout
    private lateinit var audioButton: Button
    private lateinit var subtitleButton: Button
    /** One-tap track choosers on the compact bar; settings has its own labelled pair. */
    private lateinit var quickAudio: Button
    private lateinit var quickSubtitles: Button
    /** Skip intro or credits, or the up-next countdown after an episode. */
    private lateinit var prompt: LinearLayout
    private lateinit var promptText: TextView
    private lateinit var promptAction: Button
    private lateinit var promptCancel: Button
    private lateinit var chaptersButton: Button
    /** The chapter list under the settings rows, shown while [chaptersOpen]. */
    private lateinit var chapterActions: LinearLayout
    private lateinit var chapterList: LinearLayout
    private var chaptersOpen = false
    /** The chapter highlighted in the open list. */
    private var shownChapter = -1
    private var remote = false
    /** Tracks the current engine last reported; empty until it has loaded a source. */
    private var tracks = TrackList()
    private var tracksKnown = false
    /** Whether the viewer's earlier choices were sent to the current engine yet. */
    private val restored = mutableSetOf<TrackKind>()
    private val defaults = PlaybackDefaults(activity)
    private var audioDelayMs = 0L
    /** Choices carry over restarts of the same source (another engine, surface or replay). */
    private var audioPick: TrackPick? = null
    private var subtitlePick: TrackPick? = null
    private var subtitleDelayMs = 0L
    private var trackSource: String? = null
    internal var onCaptionStyle: (CaptionStyle) -> Unit = {}
    private val chooser = TrackChooser(activity, ::pickTrack, ::shiftTrack, ::closeChooser) { style ->
        onCaptionStyle(style)
        (engine as? MpvEngine)?.applyCaptions(style)
    }
    private val skips = SkipStore(activity)
    private val qualities = CompatQualityStore(activity)
    private lateinit var qualityButton: Button
    private lateinit var rewindButton: Button
    private lateinit var forwardButton: Button
    private lateinit var skipRow: LinearLayout
    private lateinit var skipBackButton: Button
    private lateinit var skipForwardButton: Button
    private val volumeStore = VolumeStore(activity)
    /** Player-local volume; every engine gets it before its first sound. */
    private var volume = volumeStore.load()
    private val quickVolume = QuickVolume(activity, ::changeVolume, volumeStore::save, ::closeVolume)
    internal val volumePopupHeight get() = if (quickVolume.open) quickVolume.height else 0
    private val notice = TextView(activity).apply {
        textSize = 19f
        typeface = DeckStyle.MEDIUM
        setTextColor(DeckStyle.WARNING)
        setPadding(dp(8), dp(6), dp(8), 0)
        visibility = View.GONE
    }
    private val status = TextView(activity).apply {
        textSize = 18f
        typeface = DeckStyle.REGULAR
        setTextColor(DeckStyle.MUTED)
        setPadding(dp(8), dp(6), dp(8), 0)
        maxLines = 9
        text = "Preparing video surface…"
    }

    private fun dp(value: Int) = (value * activity.resources.displayMetrics.density).toInt()

    private fun LinearLayout.button(label: String, weight: Float = 1f, action: Button.() -> Unit): Button =
        Button(activity).apply {
            setTextColor(DeckStyle.TEXT)
            theatreButton()
            backgroundTintList = theatreTint(IDLE)
            text = label
            textSize = 21f
            typeface = DeckStyle.MEDIUM
            isAllCaps = false
            maxLines = 1
            minWidth = 0
            minimumWidth = 0
            setOnClickListener { action() }
        }.also { addView(it, LinearLayout.LayoutParams(0, dp(80), weight).apply { setMargins(dp(2), 0, dp(2), 0) }) }

    private fun LinearLayout.row(block: LinearLayout.() -> Unit): LinearLayout =
        LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            block()
        }.also { addView(it) }

    /** A round icon on the transport; it lights cyan while aimed at. */
    private fun LinearLayout.icon(glyph: Glyph, sizeDp: Int = ICON_DP, glyphDp: Int = 34, action: () -> Unit): Button =
        glyphButton(activity, glyph, dp(glyphDp), DeckStyle.TEXT, DeckStyle.CYAN, dp(6)).apply {
            backgroundTintList = theatreTint(DeckStyle.SURFACE)
            setOnClickListener { action() }
        }.also { addView(it, LinearLayout.LayoutParams(dp(sizeDp), dp(sizeDp)).apply { setMargins(dp(3), 0, dp(3), 0) }) }

    /** Left and right clusters share the spare width equally, so play sits dead centre. */
    private fun LinearLayout.cluster(side: Int, block: LinearLayout.() -> Unit) =
        LinearLayout(activity).apply {
            gravity = side or Gravity.CENTER_VERTICAL
            block()
        }.also { addView(it, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)) }

    private val panel by lazy {
        ScrollView(activity).apply {
            addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                heading = TextView(activity).apply {
                    setTextColor(DeckStyle.TEXT)
                    textSize = 24f
                    typeface = DeckStyle.MEDIUM
                    letterSpacing = 0.01f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setPadding(dp(8), 0, dp(8), dp(2))
                }
                addView(heading)
                prompt = row {
                    promptText = TextView(activity).apply {
                        setTextColor(DeckStyle.TEXT)
                        textSize = 21f
                        typeface = DeckStyle.MEDIUM
                        maxLines = 2
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(dp(8), 0, dp(8), 0)
                    }
                    addView(promptText, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f))
                    promptAction = button("Skip intro", 1f) { promptActed() }
                    promptAction.backgroundTintList = DeckStyle.accentTint()
                    promptAction.setTextColor(DeckStyle.INK)
                    promptCancel = button("Cancel", 0.8f) { cancelCountdown() }
                    visibility = View.GONE
                    setPadding(0, 0, 0, dp(6))
                }
                playerGuide = TextView(activity).apply {
                    text = "Player for all titles\nMedia3  ·  Recommended for spatial sound and dialogue boost\nmpv  ·  HDR picture controls and audio or subtitle delay"
                    setTextColor(DeckStyle.TEXT)
                    textSize = 19f
                    setLineSpacing(dp(5).toFloat(), 1f)
                    setPadding(dp(10), dp(10), dp(10), dp(14))
                }
                addView(playerGuide)
                sources = row {
                    inputs = LinearLayout(activity).apply {
                        clipButton = button("Demo") {
                            stop()
                            clip = when (clip) {
                                "demo" -> "reference"
                                "reference" -> "remux"
                                else -> "demo"
                            }
                            if (clip == "demo") remote = false
                            sourceButton.text = if (remote) "Jellyfin" else "Local file"
                            text = clip.replaceFirstChar { it.uppercase() }
                        }
                        sourceButton = button("Local file") {
                            if (clip == "demo") {
                                clip = "reference"
                                clipButton.text = "Reference"
                            }
                            stop()
                            remote = !remote
                            text = if (remote) "Jellyfin" else "Local file"
                        }
                    }
                    addView(inputs, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 2f))
                    media3Button = button("Media3") { choosePlayer(false) }
                    mpvButton = button("mpv") { choosePlayer(true) }
                }
                timeline = Timeline(activity, ::scrub).apply { setPadding(dp(4), 0, dp(4), 0) }
                addView(timeline)
                transport = row {
                    barActions = cluster(Gravity.START) {
                        icon(Glyph.BACK) { onBack() }
                        icon(Glyph.HIDE) {
                            closeVolume()
                            onHide()
                        }
                        icon(Glyph.CINEMA) { onCinema() }
                    }
                    rewindButton = icon(Glyph.REWIND, SKIP_DP, 42) { skip(-skips.back) }
                    playButton = glyphButton(activity, Glyph.PLAY, dp(48), DeckStyle.INK, DeckStyle.INK, dp(6)).apply {
                        backgroundTintList = DeckStyle.accentTint()
                        setOnClickListener { togglePlay() }
                    }
                    addView(playButton, LinearLayout.LayoutParams(dp(PLAY_DP), dp(PLAY_DP)).apply {
                        setMargins(dp(14), 0, dp(14), 0)
                    })
                    forwardButton = icon(Glyph.FORWARD, SKIP_DP, 42) { skip(skips.forward) }
                    cluster(Gravity.END) {
                        quickAudio = icon(Glyph.AUDIO) { speaker() }
                        quickSubtitles = icon(Glyph.SUBTITLES) { quickChooser(TrackKind.SUBTITLE) }
                        more = icon(Glyph.SETTINGS) { onSettings() }
                    }
                }
                // Anchor to the speaker, two icons in from the end of the transport.
                val popupWidth = dp(380)
                addView(quickVolume, LinearLayout.LayoutParams(popupWidth, -2).apply {
                    gravity = Gravity.END
                    topMargin = dp(18)
                    marginEnd = (dp(ICON_DP) + 2 * dp(3)) * 5 / 2 - popupWidth / 2
                })
                options = row {
                    speedMenu = button("Speed", 1.2f) {
                        speedOpen = !speedOpen
                        updateSettingsVisibility()
                    }
                    audioButton = button("Audio") { toggleChooser(TrackKind.AUDIO) }
                    subtitleButton = button("Subtitles", 1.2f) { toggleChooser(TrackKind.SUBTITLE) }
                    chaptersButton = button("Chapters", 1.1f) { toggleChapters() }
                    syncButton = button("SyncPlay", 1.2f) { toggleSyncList() }
                    button("Stop") { stop() }
                }
                speedRow = ScreenAdjustments.Adjustment(activity, "Speed", 0, 1, PlaybackUi.SPEEDS.lastIndex,
                    { PlaybackUi.speedLabel(PlaybackUi.SPEEDS[it]) }) { index ->
                    changeSpeed(PlaybackUi.SPEEDS[index])
                    updateRateButtons()
                }
                addView(speedRow)
                speedPresets = row {
                    for (rate in listOf(1f, 1.25f, 1.5f, 2f)) {
                        rates[rate] = button(if (rate == 1f) "Normal" else PlaybackUi.speedLabel(rate)) {
                            changeSpeed(rate)
                        }
                    }
                }
                speedPresets.setPadding(0, dp(8), 0, dp(12))
                options.setPadding(0, dp(6), 0, 0)
                serverActions = row {
                    external = button("Load external subtitles", 1.6f) { externalTracks() }
                }
                addView(notice)
                skipRow = row {
                    skipBackButton = button("") {
                        skips.back = SkipIntervals.next(skips.back)
                        showSkips()
                    }
                    skipForwardButton = button("") {
                        skips.forward = SkipIntervals.next(skips.forward)
                        showSkips()
                    }
                    qualityButton = button("", 1.6f) { changeQuality() }
                    button("Buffer: ${defaults.buffer.label}", 1.2f) {
                        defaults.buffer = defaults.buffer.next()
                        text = "Buffer: ${defaults.buffer.label}"
                        android.widget.Toast.makeText(activity, "Buffer applies on next playback",
                            android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                skipRow.setPadding(0, dp(6), 0, 0)
                showSkips()
                paths = row {
                    compatButton = button("Compatibility", 1.4f) {
                        compat = !compat || path != ServerPath.COMPATIBILITY
                        path = ServerPath.COMPATIBILITY
                        start(mpvPreferred)
                    }
                    remux = button("Remux") { copyPath(ServerPath.REMUX) }
                    audioOnly = button("Convert audio") { copyPath(ServerPath.AUDIO_ONLY) }
                    fallbackButton = button("", 1.3f) {
                        defaults.autoFallback = !defaults.autoFallback
                        refreshButtons()
                    }
                }
                addView(chooser)
                chapterActions = row { button("Done") { closeChapters() } }
                chapterList = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                    setPadding(0, dp(6), 0, 0)
                }
                addView(chapterList)
                syncList = LinearLayout(activity).apply {
                    orientation = LinearLayout.VERTICAL
                    visibility = View.GONE
                    setPadding(0, dp(6), 0, 0)
                }
                addView(syncList)
                diagnostics = Button(activity).apply {
                    theatreButton()
                    backgroundTintList = theatreTint(android.graphics.Color.TRANSPARENT)
                    isAllCaps = false
                    setTextColor(DeckStyle.CYAN)
                    textSize = 18f
                    setOnClickListener {
                        detailsExpanded = !detailsExpanded
                        updateSettingsVisibility()
                        if (detailsExpanded) status.post { status.requestRectangleOnScreen(android.graphics.Rect(0, 0, status.width, status.height)) }
                    }
                }
                addView(diagnostics, LinearLayout.LayoutParams(dp(212), dp(60)))
                addView(status)
            })
            for (quick in listOf(more, quickAudio, quickSubtitles)) quick.visibility = View.GONE
            built = true
            refreshButtons()
        }
    }

    fun controls(): View = panel

    internal fun compact(enabled: Boolean) {
        compact = enabled
        if (enabled) speedOpen = false
        closeVolume()
        if (enabled && chooser.state != null) closeChooser()
        if (enabled && chaptersOpen) closeChapters()
        if (enabled && syncListOpen) closeSyncList()
        for (quick in listOf(more, quickAudio, quickSubtitles)) quick.visibility = if (enabled) View.VISIBLE else View.GONE
        if (built) refreshButtons()
        if (enabled) panel.scrollTo(0, 0)
    }

    fun openTitle(account: Account, title: Title, resume: Boolean) {
        controls()
        // Picking another title is a solo choice; the group's own titles keep the membership.
        if (!groupOpening) leaveSync(null)
        stop()
        clearExternal()
        val key = java.util.UUID.nameUUIDFromBytes(
            listOf(account.server, account.userId, title.id).joinToString("\u0000").toByteArray())
        picture.bind(key.toString())
        detailsExpanded = false
        selection = Selection(account, title, if (resume) title.resumeMs else 0)
        compat = false
        fellBackFor = null
        decidedFor = null
        inputs.visibility = View.GONE
        heading.text = title.name
        loadExtras(account, title)
        start(defaults.alternatePlayer)
    }

    private fun loadExtras(account: Account, title: Title) {
        if (extrasFor == title.id) return
        extrasFor = title.id
        titleExtras = Extras(emptyList(), null)
        dropPreviews()
        if (built) refreshButtons()
        val provider = extras
        thread(name = "title-extras", isDaemon = true) {
            val found = try {
                provider(account, title)
            } catch (_: Exception) {
                null
            }
            activity.runOnUiThread {
                if (found != null && !closed && extrasFor == title.id && selection?.title?.id == title.id) {
                    titleExtras = found
                    previews = runCatching { previewLoader(account, title, found) }.getOrNull()
                    if (previews != null) timeline.previews = scrubPreview
                    if (chaptersOpen) showChapters()
                    refreshButtons()
                    // A title can end before its extras arrive.
                    if (ended) offerNext() else showPrompt()
                }
            }
        }
    }

    /** The next episode starts from its own resume point; a fresh one from the beginning. */
    private fun playNext() {
        val item = selection ?: return
        val next = titleExtras.next ?: return
        cancelCountdown()
        openTitle(item.account, next, resume = true)
    }

    private fun offerNext() {
        // The group decides what plays next.
        if (sync != null) return
        if (autoplayHeld || countdown != null || titleExtras.next == null || selection == null) return
        countdown = UpNext.COUNTDOWN_S
        handler.postDelayed(tick, 1000)
        showPrompt()
    }

    private fun cancelCountdown() {
        handler.removeCallbacks(tick)
        if (countdown == null) return
        countdown = null
        showPrompt()
    }

    private fun promptActed() {
        if (countdown != null) {
            playNext()
            return
        }
        val segment = shownSegment ?: return
        val duration = PlaybackUi.duration(lastDurationMs, selection?.title?.durationMs ?: 0, compat)
        if (UpNext.skipsToEnd(segment, duration) && titleExtras.next != null) playNext()
        else scrub(segment.endMs)
    }

    /** Shows the countdown, the skip for the current segment, or nothing. */
    private fun showPrompt() {
        if (!built) return
        val left = countdown
        val next = titleExtras.next
        if (left != null && next != null) {
            promptText.text = UpNext.countdownLabel(next, left)
            promptText.visibility = View.VISIBLE
            promptAction.text = "Play now"
            promptCancel.visibility = View.VISIBLE
            prompt.visibility = View.VISIBLE
            return
        }
        // The skip keeps the right-hand slot; the text's space stays empty.
        promptCancel.visibility = View.GONE
        promptText.visibility = View.INVISIBLE
        val segment = if (ended || selection == null) null else UpNext.active(titleExtras.segments, lastPositionMs)
        if (segment != null && segment != shownSegment) onAttention()
        shownSegment = segment
        if (segment == null) {
            prompt.visibility = View.GONE
            return
        }
        val duration = PlaybackUi.duration(lastDurationMs, selection?.title?.durationMs ?: 0, compat)
        promptAction.text = UpNext.skipLabel(segment, duration, next != null)
        prompt.visibility = View.VISIBLE
    }

    fun lab(demo: Boolean) {
        controls()
        leaveSync(null)
        stop()
        clearExternal()
        picture.bind(null)
        demoMode = demo
        advancedOpen = false
        selection = null
        extrasFor = null
        titleExtras = Extras(emptyList(), null)
        dropPreviews()
        compat = false
        labStartMs = 0
        inputs.visibility = View.VISIBLE
        heading.text = "Playback lab"
        refreshButtons()
        if (demo) {
            clip = "demo"
            remote = false
            clipButton.text = "Demo"
            sourceButton.text = "Local file"
            start(false)
        }
    }

    fun back() {
        leaveSync(null)
        stop()
        clearExternal()
        selection = null
        extrasFor = null
        dropPreviews()
        titleExtras = Extras(emptyList(), null)
        compat = false
        decidedFor = null
        showNotice(null)
        if (built) closeChooser()
        if (built) refreshButtons()
    }

    fun surface(surface: Surface?) = activity.runOnUiThread {
        if (!closed && screen !== surface) {
            // Carry what was playing (or about to) over to a replacement surface.
            val waiting = pendingStart ?: if (engine != null || opening) mpvPreferred else null
            screen = surface
            stop()
            if (surface?.isValid == true && waiting != null) start(waiting)
        }
    }

    private fun start(useMpv: Boolean) {
        stop()
        if (closed) return
        mpvPreferred = useMpv
        picture.mpv = useMpv
        listening.supported = !useMpv
        autoplayHeld = false
        failureShown = false
        val item = selection
        showNotice(fallbackNotice.takeIf { compat && item != null && fellBackFor == item.title.id })
        lastPositionMs = item?.startMs ?: labStartMs
        lastDurationMs = 0
        if (built) {
            refreshButtons()
            timeline.update(item?.startMs ?: labStartMs, item?.title?.durationMs ?: 0)
            playButton.show(Glyph.PAUSE)
        }
        if (releasing || screen?.isValid != true) {
            pendingStart = useMpv
            return
        }
        val target = screen?.takeIf { it.isValid } ?: return
        val current = generation
        val name = engineName(useMpv)
        status.text = "Starting $name…"
        if (item != null && compat) {
            openCompatibility(item, useMpv, target, current)
            return
        }
        val check = decide.takeIf { defaults.autoFallback }
        if (item != null && check != null && compatibility != null && decidedFor != item.title.id) {
            decideThenStart(check, item, useMpv, current)
            return
        }
        val source = try {
            if (item != null) {
                val a = item.account
                val relay = OriginalStream(a.server, item.title.id, a.token, a.deviceId)
                stream = relay
                Uri.parse(relay.url)
            } else if (clip == "demo") {
                val file = File(activity.cacheDir, "check.mkv")
                activity.assets.open("check.mkv").use { input ->
                    file.outputStream().use { output -> input.copyTo(output) }
                }
                Uri.fromFile(file)
            } else if (remote) {
                val config = File(activity.filesDir, "session").readLines()
                val id = config[if (clip == "reference") 1 else 2]
                val relay = OriginalStream(config[0], id, config[3])
                stream = relay
                Uri.parse(relay.url)
            } else {
                val file = File(activity.filesDir, "$clip.mkv")
                require(file.isFile && file.length() > 0)
                Uri.fromFile(file)
            }
        } catch (_: Exception) {
            status.text = if (remote || item != null) "Check the Jellyfin session setup." else "Load $clip.mkv with the setup script."
            showNotice(status.text.toString())
            if (built) playButton.show(Glyph.PLAY)
            return
        }
        launch(useMpv, source, target, item, current)
    }

    /**
     * Lets the server choose between the original and a conversion before the first start of a
     * title. A conversion is announced like a fallback, and turning Compatibility off afterwards
     * plays the original with any decoder.
     */
    private fun decideThenStart(check: (Account, String) -> PlaybackNegotiation.Decision, item: Selection,
                                useMpv: Boolean, current: Int) {
        opening = true
        status.text = "Checking how to play this…"
        thread(name = "playback-decision", isDaemon = true) {
            val decision = try {
                check(item.account, item.title.id)
            } catch (_: Exception) {
                PlaybackNegotiation.Decision.Unknown
            }
            activity.runOnUiThread {
                if (closed || current != generation || selection?.title?.id != item.title.id) return@runOnUiThread
                opening = false
                decidedFor = item.title.id
                if (defaults.autoFallback && decision is PlaybackNegotiation.Decision.Convert) {
                    fellBackFor = item.title.id
                    compat = true
                    fallbackNotice = PlaybackUi.convertMessage(decision.video)
                }
                if (autoplayHeld) {
                    // Focus went elsewhere (the system menu) while asking: wait for Play.
                    stop()
                    refreshButtons()
                    showNotice(fallbackNotice.takeIf { compat })
                } else {
                    start(useMpv)
                }
            }
        }
    }

    /** The factory may talk to the server, so it runs off the main thread; stale results are closed. */
    private fun openCompatibility(item: Selection, useMpv: Boolean, target: Surface, current: Int) {
        val requested = path
        val factory = compatibility
        if (factory == null) {
            compat = false
            refreshButtons()
            showNotice("Compatibility playback isn't available in this build.")
            playButton.show(Glyph.PLAY)
            return
        }
        opening = true
        status.text = "Asking the server for a compatibility stream…"
        thread(name = "compatibility-open", isDaemon = true) {
            val quality = qualities.quality
            val opened = try {
                if (requested == ServerPath.COMPATIBILITY) factory(item.account, item.title.id, quality)
                else copyStream(item.account, item.title.id, requested)
            } catch (_: Exception) {
                null
            }
            activity.runOnUiThread {
                val stale = closed || current != generation
                val url = opened?.second
                when {
                    stale -> opened?.first?.let(::closeQuietly)
                    opened == null || url == null || !PlaybackUi.loopbackPlaylist(url) -> {
                        opened?.first?.let(::closeQuietly)
                        opening = false
                        playButton.show(Glyph.PLAY)
                        status.text = "Compatibility stream unavailable."
                        showNotice("The server couldn't prepare a compatibility stream. Check the connection, or try Original.")
                    }
                    !target.isValid || screen !== target -> {
                        closeQuietly(opened.first)
                        opening = false
                        pendingStart = useMpv
                    }
                    else -> {
                        opening = false
                        stream = opened.first
                        (stream as? CompatibilityStream)?.media3Timing = !useMpv
                        launch(useMpv, Uri.parse(url), target, item, current)
                    }
                }
            }
        }
    }

    private fun launch(useMpv: Boolean, source: Uri, target: Surface, item: Selection?, current: Int) {
        val name = engineName(useMpv)
        val update: (String) -> Unit = { message ->
            if (current == generation) {
                val hz = runCatching(displayHz).getOrNull()?.takeIf { it.isFinite() && it > 0f }
                val display = hz?.let { " · " + it.toString().removeSuffix(".0") + " Hz" }.orEmpty()
                val original = (stream as? CompatibilityStream)?.sourceLabel?.let { "$it\n" }.orEmpty()
                status.text = "$original$name$display · $message"
            }
        }
        val captions: (List<Cue>) -> Unit = { if (current == generation) onSubtitle(it) }
        hardwareOnly = item != null && compatibility != null && when {
            compat -> path != ServerPath.COMPATIBILITY
            else -> defaults.autoFallback && fellBackFor != item.title.id
        }
        val player = createEngine(useMpv, update, captions, ::released)
        engine = player
        // Engines start playing as they load; a group member is put back in step on its first tick.
        enginePaused = false
        sync?.playerRestarted()
        onAspect(ScreenLayout.BASE_ASPECT)
        player.onAspect = { ratio ->
            if (current == generation && ratio.isFinite() && ratio > 0f) onAspect(ratio)
        }
        player.onFrameRate = { rate ->
            if (current == generation) {
                fps = rate
                onFrameRate(rate * speed)
            }
        }
        if (attached) player.attachSubtitles(sidecars)
        player.onTime = { position, duration, paused -> if (current == generation) showTime(position, duration, paused) }
        player.onEnded = { if (current == generation) finished() }
        player.onFailed = { reason -> if (current == generation) failed(reason, useMpv) }
        player.onTracks = { list -> if (current == generation) tracksChanged(list) }
        // Track choices and subtitle delay belong to one title (or lab clip) and its restarts.
        val trackKey = item?.title?.id?.let { "title:$it" } ?: "lab:$clip:$remote"
        if (trackKey != trackSource) {
            trackSource = trackKey
            audioPick = null
            subtitlePick = null
            subtitleDelayMs = 0
            audioDelayMs = 0
        }
        restored.clear()
        // Before the source loads, so it never starts at the engine's default level.
        trackingHead = !useMpv && listening.settings.usesHeadYaw
        listening.channels = null
        player.setListening(listening.settings)
        player.setPicture(picture.settings)
        player.setVolume(volume)
        if (item == null) {
            val from = labStartMs
            labStartMs = 0
            if (from > 0) player.playFrom(source, target, from, null) else player.play(source, target)
        } else {
            val method = when {
                !compat -> ProgressReporter.PlayMethod.DIRECT_PLAY
                path == ServerPath.REMUX -> ProgressReporter.PlayMethod.DIRECT_STREAM
                else -> ProgressReporter.PlayMethod.TRANSCODE
            }
            val reports = ProgressReporter(item.account, item.title.id, {
                activity.runOnUiThread { if (!closed && engine == null) onReported() }
            }, method)
            reports.speed = speed
            reporter = reports
            player.playFrom(source, target, item.startMs, reports)
        }
        // After load: mpv applies properties to the player that the load creates.
        player.setSpeed(speed)
        if (audioDelayMs != 0L && player.canDelayAudio) player.setAudioDelay(audioDelayMs)
        if (subtitleDelayMs != 0L && player.canDelaySubtitles) player.setSubtitleDelay(subtitleDelayMs)
        refreshChooser()
    }

    private fun engineName(useMpv: Boolean) =
        (if (useMpv) "mpv" else "Media3") + if (!compat) "" else when (path) {
            ServerPath.COMPATIBILITY -> " (compatibility)"
            ServerPath.REMUX -> " (remux)"
            ServerPath.AUDIO_ONLY -> " (copy video / AAC stereo)"
        }

    private fun showTime(positionMs: Long, durationMs: Long, paused: Boolean) {
        enginePaused = paused
        sync?.onTime(positionMs, paused)
        lastPositionMs = positionMs
        lastDurationMs = durationMs
        timeline.update(positionMs, PlaybackUi.duration(durationMs, selection?.title?.durationMs ?: 0, compat))
        if (titleExtras.segments.isNotEmpty() || shownSegment != null) showPrompt()
        if (chaptersOpen) highlightChapter()
        running = !paused && !ended && !failureShown
        if (!ended && !failureShown) playButton.show(if (paused) Glyph.PLAY else Glyph.PAUSE)
    }

    private fun finished() {
        running = false
        onAttention()
        releaseStream()
        ended = true
        playButton.show(Glyph.REPLAY)
        showPrompt()
        offerNext()
    }

    private fun failed(reason: PlaybackFailure, useMpv: Boolean) {
        running = false
        if (failureShown) return
        val item = selection
        if (item != null && defaults.autoFallback && PlaybackUi.fallsBack(reason, compat, compatibility != null, fellBackFor == item.title.id)) {
            // Once per title: the server converts it instead, from where the original stopped.
            failureShown = true
            val failing = generation
            handler.post {
                // Stop, Back or another title since the failure cancels the switch. A cancelled
                // switch doesn't count, so a later failure of this title can still fall back.
                if (closed || generation != failing || selection?.title?.id != item.title.id || compat) return@post
                if (!defaults.autoFallback) {
                    failureShown = false
                    failed(reason, useMpv)
                    return@post
                }
                fellBackFor = item.title.id
                compat = true
                if (reason == PlaybackFailure.AUDIO) path = ServerPath.AUDIO_ONLY
                fallbackNotice = PlaybackUi.fallbackMessage(reason)
                if (autoplayHeld) {
                    // Focus went elsewhere (the system menu): get ready, but wait for Play.
                    stop()
                    refreshButtons()
                    showNotice(fallbackNotice)
                } else {
                    start(mpvPreferred)
                }
            }
            return
        }
        failureShown = true
        playButton.show(Glyph.PLAY)
        val refusal = (stream as? CompatibilityStream)?.refusal
        showNotice(refusal?.let { "${it.message}. Try Compatibility." } ?: PlaybackUi.failureMessage(reason, useMpv, compat,
            library = selection != null, compatibilityAvailable = compatibility != null))
    }

    private fun showNotice(message: String?) {
        if (message != null) onAttention()
        notice.text = message.orEmpty()
        notice.visibility = if (message == null) View.GONE else View.VISIBLE
    }

    private fun togglePlay() {
        // The viewer is back and chose to play, so autoplay may follow this title again.
        autoplayHeld = false
        val group = sync
        if (group != null && (engine != null || ended)) {
            if (ended) group.seek(0) else group.togglePlay()
            return
        }
        when {
            ended -> restart(0)
            engine != null -> engine?.toggle()
            pendingStart == null && !opening && (selection != null || inputs.visibility == View.VISIBLE) ->
                start(mpvPreferred)
        }
    }

    /**
     * Pause or resume from a shortcut outside the deck. Only acts on something already launched,
     * so it never starts playback on its own.
     */
    internal fun quickToggle() {
        if (engine != null) togglePlay()
    }

    private fun skip(seconds: Int) {
        sync?.let { group ->
            group.seek(lastPositionMs + seconds * 1000L)
            return
        }
        if (ended) scrub((lastPositionMs + seconds * 1000L).coerceAtLeast(0)) else engine?.seekBy(seconds)
    }

    /** Timeline seeks; a finished source is restarted from the chosen point with fresh reports. */
    private fun scrub(positionMs: Long) {
        sync?.let { group ->
            group.seek(positionMs)
            return
        }
        val active = engine
        if (ended) restart(positionMs)
        else if (active != null) active.seekTo(positionMs)
    }

    /** A new engine, reporter and metrics session, starting at [positionMs]. */
    private fun restart(positionMs: Long) {
        stop()
        if (selection != null) selection = selection?.copy(startMs = positionMs) else labStartMs = positionMs
        start(mpvPreferred)
    }

    private fun showSkips() {
        val back = skips.back
        val forward = skips.forward
        rewindButton.showSkip(back)
        forwardButton.showSkip(forward)
        skipBackButton.text = "Skip back $back s"
        skipForwardButton.text = "Skip forward $forward s"
    }

    /** Steps the Compatibility ceiling down; a converted stream that's still going restarts in place. */
    private fun changeQuality() {
        qualities.quality = qualities.quality.next()
        refreshButtons()
        if (selection != null && compat && !ended && (engine != null || opening)) start(mpvPreferred)
    }

    private fun changeSpeed(value: Float) {
        if (sync != null && value != 1f) {
            showNotice("SyncPlay groups play at normal speed.")
            return
        }
        speed = value.coerceIn(Engine.MIN_SPEED, Engine.MAX_SPEED)
        updateRateButtons()
        speedMenu.text = "Speed " + PlaybackUi.speedLabel(speed)
        reporter?.speed = speed
        engine?.setSpeed(speed)
        if (fps > 0) onFrameRate(fps * speed)
    }

    private fun updateRateButtons() {
        speedRow.display(PlaybackUi.SPEEDS.indexOfFirst { it == speed }.coerceAtLeast(0))
        for ((rate, button) in rates) {
            button.backgroundTintList = theatreTint(if (rate == speed) ACTIVE else IDLE)
        }
    }

    private fun refreshButtons() {
        fun Button.selected(on: Boolean) { backgroundTintList = theatreTint(if (on) ACTIVE else IDLE) }
        media3Button.selected(!mpvPreferred)
        mpvButton.selected(mpvPreferred)
        compatButton.visibility = if (selection != null && compatibility != null) View.VISIBLE else View.GONE
        val chapters = selection != null && titleExtras.chapters.isNotEmpty()
        chaptersButton.visibility = if (chapters) View.VISIBLE else View.GONE
        if (!chapters && chaptersOpen) closeChapters()
        chaptersButton.selected(chaptersOpen)
        chapterActions.visibility = if (chaptersOpen) View.VISIBLE else View.GONE
        remux.selected(compat && path == ServerPath.REMUX)
        audioOnly.selected(compat && path == ServerPath.AUDIO_ONLY)
        external.isEnabled = !loadingSubs
        external.text = when {
            loadingSubs -> "Loading subtitles…"
            attached -> "Unload subtitles"
            sidecars.isNotEmpty() -> "Add ${sidecars.size} & play"
            else -> "Load external subtitles"
        }
        syncButton.selected(syncListOpen || sync != null)
        syncButton.text = if (sync?.active == true) "SyncPlay ✓" else "SyncPlay"
        val converting = compat && path == ServerPath.COMPATIBILITY
        compatButton.selected(converting)
        compatButton.text = if (converting) "Compatibility ✓" else "Compatibility"
        fallbackButton.visibility = if (compat) View.GONE else compatButton.visibility
        fallbackButton.text = if (defaults.autoFallback) "Auto fallback" else "Original only"
        // Only a converted stream has a quality to change; the original plays as it is.
        qualityButton.visibility = if (converting && compatButton.visibility == View.VISIBLE) View.VISIBLE else View.GONE
        qualityButton.text = "Converted: ${qualities.quality.label}"
        updateRateButtons()
        val open = chooser.state?.kind
        audioButton.selected(open == TrackKind.AUDIO)
        subtitleButton.selected(open == TrackKind.SUBTITLE)
        updateSettingsVisibility()
    }

    private fun tracksChanged(list: TrackList) {
        listening.channels = list.audio.firstOrNull { it.selected }?.channels
        tracks = list
        tracksKnown = true
        val active = engine
        if (active != null) {
            // Audio and subtitles can arrive in separate track reports.
            fun initial(kind: TrackKind, explicit: TrackPick?): TrackPick? {
                val candidates = list.of(kind)
                if (candidates.isEmpty() || !restored.add(kind)) return null
                return explicit ?: defaults.match(kind, candidates)
            }
            val audio = initial(TrackKind.AUDIO, audioPick)
            val subs = initial(TrackKind.SUBTITLE, subtitlePick)
            for ((kind, id) in TrackUi.restore(audio, subs, list)) {
                tracks = TrackUi.withSelection(tracks, kind, id)
                active.selectTrack(kind, id)
            }
        }
        refreshChooser()
    }

    /** A chooser tap: switch the running engine in place and remember the choice for restarts. */
    private fun pickTrack(kind: TrackKind, id: String?) {
        val active = engine ?: return
        if (id == null) {
            if (kind == TrackKind.AUDIO) return
            subtitlePick = TrackPick(null)
        } else {
            val track = tracks.of(kind).firstOrNull { it.id == id && it.supported } ?: return
            if (kind == TrackKind.AUDIO) audioPick = TrackPick(track) else subtitlePick = TrackPick(track)
        }
        // Shown straight away; the engine's next report confirms or corrects it.
        tracks = TrackUi.withSelection(tracks, kind, id)
        active.selectTrack(kind, id)
        refreshChooser()
    }

    private fun shiftTrack(deltaMs: Long) {
        val active = engine ?: return
        when (chooser.state?.kind) {
            TrackKind.AUDIO -> if (active.canDelayAudio) {
                audioDelayMs = TrackUi.stepDelay(audioDelayMs, deltaMs)
                active.setAudioDelay(audioDelayMs)
            }
            TrackKind.SUBTITLE -> if (active.canDelaySubtitles) {
                subtitleDelayMs = TrackUi.stepDelay(subtitleDelayMs, deltaMs)
                active.setSubtitleDelay(subtitleDelayMs)
            }
            null -> return
        }
        refreshChooser()
    }

    /** First tap on the compact speaker shows the volume slider; the next opens the audio tracks. */
    private fun speaker() {
        if (compact && !quickVolume.open) {
            quickVolume.show(volume)
            quickAudio.backgroundTintList = theatreTint(ACTIVE)
            return
        }
        closeVolume()
        quickChooser(TrackKind.AUDIO)
    }

    private fun changeVolume(percent: Int) {
        volume = Volume.clamp(percent)
        engine?.setVolume(volume)
    }

    /** Also used when the bar hides itself, so the slider never reappears on its own. */
    internal fun dismissPopup(): Boolean {
        when {
            quickVolume.open -> closeVolume()
            chooser.state != null && chooser.isShown -> closeChooser()
            chaptersOpen && chapterList.isShown -> closeChapters()
            syncListOpen && syncList.isShown -> closeSyncList()
            speedOpen && speedRow.isShown -> { speedOpen = false; updateSettingsVisibility() }
            else -> return false
        }
        return true
    }

    internal fun closeVolume() {
        quickVolume.hide()
        if (built) quickAudio.backgroundTintList = theatreTint(DeckStyle.SURFACE)
    }

    /** The compact bar opens playback settings with the list already showing. */
    private fun quickChooser(kind: TrackKind) {
        if (compact) onMore()
        toggleChooser(kind)
    }

    private fun toggleChapters() {
        if (syncListOpen) closeSyncList()
        speedOpen = false
        if (chaptersOpen) {
            closeChapters()
            return
        }
        if (chooser.state != null) closeChooser()
        chaptersOpen = true
        showChapters()
        panel.post { panel.smoothScrollTo(0, transport.top) }
    }

    private fun showChapters() {
        previews?.cancel(PreviewLoader.Channel.LIST)
        chapterList.removeAllViews()
        val chapters = titleExtras.chapters
        val current = ChapterUi.current(chapters, lastPositionMs)
        shownChapter = current
        val loader = previews
        // Stills keep every row aligned; a chapter without one keeps an empty frame.
        val stills = loader != null && chapters.any { it.image != null }
        chapters.forEachIndexed { index, chapter ->
            chapterList.addView(Button(activity).apply {
                theatreButton()
                backgroundTintList = theatreTint(if (index == current) ACTIVE else IDLE)
                setTextColor(DeckStyle.TEXT)
                textSize = 20f
                typeface = DeckStyle.MEDIUM
                isAllCaps = false
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(if (stills) 12 else 24), 0, dp(24), 0)
                text = ChapterUi.label(chapter, index)
                setOnClickListener {
                    scrub(chapter.startMs)
                    closeChapters()
                }
                if (stills) {
                    val frame = StillDrawable(dp(8).toFloat()).apply { setBounds(0, 0, dp(STILL_W_DP), dp(STILL_H_DP)) }
                    setCompoundDrawablesRelative(frame, null, null, null)
                    compoundDrawablePadding = dp(16)
                    val image = chapter.image
                    if (image != null && loader != null) {
                        loader.load(PreviewFrame.ChapterStill(image), PreviewLoader.Channel.LIST) { still ->
                            frame.still = still
                            invalidate()
                        }
                    }
                }
            }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(72)))
        }
        chapterList.visibility = View.VISIBLE
        refreshButtons()
    }

    /** Follows playback and seeks while the list is open, keeping its scroll position. */
    private fun highlightChapter() {
        val current = ChapterUi.current(titleExtras.chapters, lastPositionMs)
        if (current == shownChapter) return
        shownChapter = current
        for (index in 0 until chapterList.childCount) {
            chapterList.getChildAt(index).backgroundTintList = theatreTint(if (index == current) ACTIVE else IDLE)
        }
    }

    private fun closeChapters() {
        previews?.cancel(PreviewLoader.Channel.LIST)
        chaptersOpen = false
        chapterList.removeAllViews()
        chapterList.visibility = View.GONE
        updateSettingsVisibility()
        chaptersButton.backgroundTintList = theatreTint(IDLE)
        panel.post { panel.smoothScrollTo(0, 0) }
    }

    /** Stops loading stills for the previous title; answers still on their way are dropped. */
    private fun dropPreviews() {
        previews?.close()
        previews = null
        if (built) timeline.previews = null
    }

    /** The timeline's drag preview, from the current title's stills and chapter names. */
    private val scrubPreview = object : ScrubPreview {
        override fun still(positionMs: Long, show: (android.graphics.Bitmap?) -> Unit) {
            val loader = previews ?: return show(null)
            val frame = PreviewFrames.at(positionMs, titleExtras.chapters, titleExtras.trickplay) ?: return show(null)
            loader.load(frame, PreviewLoader.Channel.SCRUB, show)
        }

        override fun caption(positionMs: Long): String? =
            titleExtras.chapters.getOrNull(ChapterUi.current(titleExtras.chapters, positionMs))?.name

        override fun cancel() {
            previews?.cancel(PreviewLoader.Channel.SCRUB)
        }
    }

    private fun toggleChooser(kind: TrackKind) {
        speedOpen = false
        if (syncListOpen) closeSyncList()
        if (chaptersOpen) closeChapters()
        if (chooser.state?.kind == kind) {
            closeChooser()
            return
        }
        showChooser(kind)
        // Keep the playback controls within reach above the list.
        panel.post { panel.smoothScrollTo(0, transport.top) }
    }

    private fun closeChooser() {
        chooser.hide()
        refreshButtons()
        panel.post { panel.smoothScrollTo(0, 0) }
    }

    private fun refreshChooser() {
        chooser.state?.let { showChooser(it.kind) }
    }

    private fun showChooser(kind: TrackKind) {
        val active = engine
        chooser.show(TrackChooser.State(
            kind = kind,
            playing = active != null,
            known = tracksKnown,
            tracks = tracks.of(kind),
            delayMs = when (kind) {
                TrackKind.AUDIO -> audioDelayMs.takeIf { active?.canDelayAudio == true }
                TrackKind.SUBTITLE -> subtitleDelayMs.takeIf { active?.canDelaySubtitles == true }
            },
        ))
        // Diagnostics give way to the list while it is open; the notice stays.
        refreshButtons()
    }

    /** Shows the groups to join, or the current group, under the settings rows. */
    private fun toggleSyncList() {
        speedOpen = false
        if (syncListOpen) {
            closeSyncList()
            return
        }
        if (chooser.state != null) closeChooser()
        if (chaptersOpen) closeChapters()
        syncListOpen = true
        if (sync == null) loadSyncGroups() else showSyncList()
        panel.post { panel.smoothScrollTo(0, transport.top) }
    }

    private fun closeSyncList() {
        syncListOpen = false
        syncList.removeAllViews()
        syncList.visibility = View.GONE
        refreshButtons()
        panel.post { panel.smoothScrollTo(0, 0) }
    }

    private fun loadSyncGroups() {
        val account = selection?.account ?: return
        syncBusy = true
        syncGroups = null
        syncProblem = null
        showSyncList()
        val factory = syncLink
        syncWorker.execute {
            var link: SyncLink? = null
            val (groups, problem) = try {
                link = factory(account, {}, {})
                link.groups() to null
            } catch (e: SyncException) {
                null to e.message
            } catch (_: Exception) {
                null to "SyncPlay isn't available right now."
            } finally {
                link?.let { runCatching { it.close() } }
            }
            activity.runOnUiThread {
                if (closed || selection?.account != account) return@runOnUiThread
                syncBusy = false
                syncGroups = groups
                syncProblem = problem
                if (syncListOpen && sync == null) showSyncList()
            }
        }
    }

    private fun showSyncList() {
        if (!built) return
        syncList.removeAllViews()
        fun line(text: String) = syncList.addView(TextView(activity).apply {
            setTextColor(DeckStyle.MUTED)
            textSize = 19f
            typeface = DeckStyle.REGULAR
            setPadding(dp(8), dp(4), dp(8), dp(4))
            this.text = text
        })
        fun action(label: String, onTap: () -> Unit) = syncList.addView(Button(activity).apply {
            theatreButton()
            backgroundTintList = theatreTint(IDLE)
            setTextColor(DeckStyle.TEXT)
            textSize = 20f
            typeface = DeckStyle.MEDIUM
            isAllCaps = false
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(dp(24), 0, dp(24), 0)
            text = label
            setOnClickListener { onTap() }
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(72)))
        val session = sync
        val group = session?.group
        when {
            session != null && group == null -> {
                line(if (syncBusy) "Connecting to SyncPlay…" else "Waiting for the group…")
                action("Cancel connection") { leaveSync(null) }
            }
            session != null && group != null -> {
                line(SyncUi.summary(group, session.state))
                action("Leave group") { leaveSync(null) }
            }
            syncBusy -> line("Looking for SyncPlay groups…")
            syncProblem != null -> {
                line(syncProblem.orEmpty())
                action("Try again") { loadSyncGroups() }
            }
            else -> {
                action("New group with this title") { startSync(null) }
                for (each in syncGroups.orEmpty()) action(SyncUi.joinLabel(each)) { startSync(each.id) }
                action("Refresh") { loadSyncGroups() }
            }
        }
        syncList.visibility = View.VISIBLE
        refreshButtons()
    }

    private fun refreshSync() {
        if (!built) return
        if (syncListOpen) showSyncList() else refreshButtons()
    }

    /** Creates a group with the playing title ([groupId] null) or joins one. */
    private fun startSync(groupId: String?) {
        val item = selection ?: return
        leaveSync(null)
        if (speed != 1f) changeSpeed(1f)
        var ref: SyncLink? = null
        val link = try {
            syncLink(item.account, { message ->
                activity.runOnUiThread {
                    if (closed || syncNet !== ref) return@runOnUiThread
                    val session = sync ?: return@runOnUiThread
                    val joined = session.active
                    session.onMessage(message)
                    // Jellyfin can report the previous membership ending before the new join.
                    if (message is SyncMessage.Denied) {
                        // LibraryAccessDenied can leave this device in the group on the server.
                        leaveSync(null)
                    } else if (message is SyncMessage.Left && (joined || message.type == "GroupDoesNotExist")) {
                        leaveSync(null, leave = false)
                    }
                }
            }, { reason ->
                activity.runOnUiThread { if (syncNet === ref) leaveSync(reason, leave = false) }
            })
        } catch (_: Exception) {
            showNotice("SyncPlay isn't available for this server.")
            return
        }
        ref = link
        val session = SyncSession(syncPlayer, ::sendSync, SyncClient::monotonicMs, ::showNotice, ::refreshSync)
        // Where solo playback is now, so a new group starts from here.
        session.onTime(lastPositionMs, enginePaused)
        session.begin(offer = true)
        sync = session
        syncNet = link
        syncAccount = item.account
        syncBusy = true
        handler.post(syncTick)
        handler.postDelayed(syncClockTick, SYNC_CLOCK_MS)
        showSyncList()
        val name = SyncUi.groupName(item.account.name)
        syncWorker.execute {
            val problem = try {
                link.connect()
                link.syncClock(3)
                val offset = link.serverOffsetMs()
                // Posted before any reply to the request below, so commands use the right clock.
                activity.runOnUiThread { if (syncNet === link) session.clockOffsetMs = offset }
                if (groupId == null) link.create(name) else link.join(groupId)
                null
            } catch (e: SyncException) {
                e.message
            } catch (_: Exception) {
                "SyncPlay isn't available right now."
            }
            activity.runOnUiThread {
                if (syncNet !== link) return@runOnUiThread
                syncBusy = false
                if (problem != null) leaveSync(problem) else refreshSync()
            }
        }
    }

    private fun sendSync(request: SyncRequest) {
        val link = syncNet ?: return
        syncWorker.execute {
            val problem = try {
                link.send(request)
                null
            } catch (e: SyncException) {
                e
            } catch (_: Exception) {
                SyncException("SyncPlay request failed", SyncException.Kind.OTHER)
            }
            if (problem != null) activity.runOnUiThread {
                if (syncNet !== link) return@runOnUiThread
                when (problem.kind) {
                    SyncException.Kind.EXPIRED, SyncException.Kind.UNSUPPORTED, SyncException.Kind.DENIED ->
                        leaveSync("${problem.message}. Playing on your own.")
                    else -> showNotice("SyncPlay: ${problem.message}")
                }
            }
        }
    }

    /**
     * Back to solo playback. The player stays exactly where it is; only the membership ends.
     * [leave] is false when the connection is already gone.
     */
    private fun leaveSync(reason: String?, leave: Boolean = true) {
        val link = syncNet
        val session = sync
        syncNet = null
        sync = null
        syncAccount = null
        syncBusy = false
        handler.removeCallbacks(syncTick)
        handler.removeCallbacks(syncClockTick)
        session?.end(null)
        if (reason != null) showNotice(reason)
        if (link != null) {
            try {
                syncWorker.execute {
                    if (leave) runCatching { link.leave() }
                    runCatching { link.close() }
                }
            } catch (_: Exception) {
                runCatching { link.close() }
            }
        }
        if (link != null || session != null) refreshSync()
    }

    private fun copyPath(mode: ServerPath) {
        compat = !compat || path != mode
        if (compat) path = mode else decidedFor = selection?.title?.id
        start(mpvPreferred)
    }

    private fun externalTracks() {
        val item = selection ?: return
        if (sidecars.isNotEmpty()) {
            attached = !attached
            if (engine != null) start(mpvPreferred) else refreshButtons()
            return
        }
        if (loadingSubs) return
        val job = ExternalSubtitles(activity.cacheDir)
        downloads = job
        loadingSubs = true
        refreshButtons()
        thread(name = "subtitle-load", isDaemon = true) {
            val files = runCatching {
                val a = item.account
                job.load(JellyfinClient(a.server, a.deviceId), a, item.title.id)
            }.getOrDefault(emptyList())
            activity.runOnUiThread {
                if (downloads !== job) return@runOnUiThread
                loadingSubs = false
                sidecars = files
                if (files.isEmpty()) {
                    clearExternal()
                    showNotice("No external text subtitles available.")
                }
                refreshButtons()
            }
        }
    }

    private fun clearExternal() {
        downloads?.let { if (releasing) retired.add(it) else closeQuietly(it) }
        downloads = null
        sidecars = emptyList()
        attached = false
        loadingSubs = false
    }

    private fun released() {
        retired.forEach(::closeQuietly)
        retired.clear()
        releasing = false
        pendingStart?.let { start(it) }
    }

    private fun stop() {
        fps = 0f
        onFrameRate(0f)
        running = false
        pendingStart = null
        opening = false
        // The old native player must disconnect from the surface before the next one starts.
        if (engine is MpvEngine) releasing = true
        generation++
        // A finished title starts over; otherwise resume where reporting last saw it.
        val resume = if (ended) 0L else reporter?.currentMs()
        resume?.let { position -> selection = selection?.copy(startMs = position) }
        ended = false
        handler.removeCallbacks(tick)
        countdown = null
        shownSegment = null
        if (built) prompt.visibility = View.GONE
        reporter = null
        engine?.close()
        trackingHead = false
        engine = null
        tracks = TrackList()
        tracksKnown = false
        if (built) refreshChooser()
        releaseStream()
        onSubtitle(emptyList())
        if (built) playButton.show(Glyph.PLAY)
        status.text = if (screen?.isValid == true) "Select a clip, source and player." else "Waiting for screen…"
    }

    private fun releaseStream() {
        stream?.let(::closeQuietly)
        stream = null
    }

    /** Relay shutdown may wait on the network (a transcode is stopped on the server). */
    private fun closeQuietly(closeable: Closeable) {
        thread(name = "stream-close", isDaemon = true) { runCatching { closeable.close() } }
    }

    /**
     * Focus moved away, for example to the system menu. Pauses the film and stops any up-next
     * countdown, so nothing starts playing while the viewer is elsewhere.
     */
    fun pause() = activity.runOnUiThread {
        // A late group command must never resume a film behind the system menu.
        if (sync != null) leaveSync("Left SyncPlay while the headset was inactive.")
        engine?.pause()
        autoplayHeld = true
        cancelCountdown()
    }
    fun close() = activity.runOnUiThread {
        closed = true
        leaveSync(null)
        syncWorker.shutdown()
        stop()
        clearExternal()
        dropPreviews()
    }

    private companion object {
        val IDLE = DeckStyle.SURFACE
        val ACTIVE = DeckStyle.CYAN_DEEP
        const val ICON_DP = 84
        const val SKIP_DP = 92
        const val PLAY_DP = 112
        /** A chapter still in the list, 16:9 within its 72 dp row. */
        const val STILL_W_DP = 96
        const val STILL_H_DP = 54
        const val SYNC_CLOCK_MS = 60_000L
    }
}

/** Chapter list labels and the chapter playing now. */
internal object ChapterUi {
    /** Index of the last chapter starting at or before [positionMs], or -1 before the first. */
    fun current(chapters: List<Chapter>, positionMs: Long): Int = chapters.indexOfLast { it.startMs <= positionMs }

    fun label(chapter: Chapter, index: Int): String =
        formatTime(chapter.startMs) + "   " + chapter.name.ifBlank { "Chapter ${index + 1}" }
}

/** Intro and credits skipping and next-episode autoplay. */
internal object UpNext {
    const val COUNTDOWN_S = 10
    private val EPISODE = Regex("(S\\d+:)?E\\d+$")
    /** The skip is withdrawn this close to a segment's end, where it would barely move. */
    private const val MIN_SKIP_MS = 2_000L
    /** Credits that run to within this of the end lead straight to the next episode. */
    private const val END_SLACK_MS = 5_000L

    fun active(segments: List<Segment>, positionMs: Long): Segment? =
        segments.firstOrNull { positionMs >= it.startMs && positionMs < it.endMs - MIN_SKIP_MS }

    fun skipsToEnd(segment: Segment, durationMs: Long): Boolean =
        segment.kind == Segment.Kind.OUTRO && durationMs > 0 && segment.endMs >= durationMs - END_SLACK_MS

    fun skipLabel(segment: Segment, durationMs: Long, hasNext: Boolean): String = when {
        segment.kind == Segment.Kind.INTRO -> "Skip intro"
        hasNext && skipsToEnd(segment, durationMs) -> "Next episode"
        else -> "Skip credits"
    }

    fun countdownLabel(next: Title, seconds: Int): String {
        val number = EPISODE.find(next.subtitle)?.value
        val name = listOfNotNull(number, next.name.takeIf { it.isNotBlank() }).joinToString(" · ")
        return "Up next: $name\nStarting in $seconds s"
    }
}

/** SyncPlay's labels. */
internal object SyncUi {
    fun groupName(user: String): String = "${user.ifBlank { "Quest" }.take(60)}'s group"

    fun joinLabel(group: SyncGroup): String {
        val people = group.participants.size
        return "Join ${group.name.ifBlank { "group" }} · $people ${if (people == 1) "person" else "people"}"
    }

    fun summary(group: SyncGroup, state: String): String {
        val who = group.participants.joinToString(", ").ifEmpty { "just you" }
        val doing = when (state) {
            "Playing" -> "playing"
            "Paused" -> "paused"
            "Waiting" -> "waiting for everyone"
            else -> "idle"
        }
        return "In ${group.name.ifBlank { "a group" }} ($doing) with $who"
    }
}

/** Pure decisions behind the player controls, kept separate so they can be unit tested. */
internal object PlaybackUi {
    val SPEEDS = floatArrayOf(0.25f, 0.5f, 0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)

    fun faster(speed: Float): Float = SPEEDS.firstOrNull { it > speed + 0.001f } ?: Engine.MAX_SPEED
    fun slower(speed: Float): Float = SPEEDS.lastOrNull { it < speed - 0.001f } ?: Engine.MIN_SPEED

    fun speedLabel(speed: Float): String =
        String.format(Locale.ROOT, "%.2f", speed).trimEnd('0').trimEnd('.') + "×"

    /**
     * The length to show. The engine's own duration wins for the original file; a compatibility
     * stream may still be growing on the server, so it never shows less than the title's length.
     */
    fun duration(engineMs: Long, titleMs: Long, compatibility: Boolean): Long {
        val engine = engineMs.coerceAtLeast(0)
        val title = titleMs.coerceAtLeast(0)
        return when {
            compatibility -> maxOf(engine, title)
            engine > 0 -> engine
            else -> title
        }
    }

    /** Players only ever get a credential-free loopback playlist, never a server URL or token. */
    fun loopbackPlaylist(url: String): Boolean {
        val parsed = url.toHttpUrlOrNull() ?: return false
        return parsed.scheme == "http" && parsed.host == "127.0.0.1" &&
            parsed.username.isEmpty() && parsed.password.isEmpty() &&
            parsed.query == null && parsed.fragment == null && parsed.encodedPath.endsWith(".m3u8")
    }

    /**
     * Whether a failed original should switch to the server's compatibility stream by itself.
     * Network failures don't: conversion needs the same server. Each title falls back once.
     */
    fun fallsBack(reason: PlaybackFailure, compatibility: Boolean, available: Boolean, alreadyFellBack: Boolean): Boolean =
        reason != PlaybackFailure.SOURCE && !compatibility && available && !alreadyFellBack

    fun convertMessage(video: String?): String =
        "The headset can't decode ${video?.let { "this $it video" } ?: "this video"} in hardware, so the server is " +
            "converting it. Turn Compatibility off to try the original."

    fun fallbackMessage(reason: PlaybackFailure): String =
        if (reason == PlaybackFailure.AUDIO) "Jellyfin is converting the soundtrack and keeping the original video."
        else "Jellyfin is converting this video for your headset."

    fun failureMessage(
        reason: PlaybackFailure, mpv: Boolean, compatibility: Boolean,
        library: Boolean, compatibilityAvailable: Boolean,
    ): String {
        val player = if (mpv) "mpv" else "Media3"
        val other = if (mpv) "Media3" else "mpv"
        if (library) {
            val next = if (compatibilityAvailable && !compatibility)
                "Try Compatibility in Advanced settings." else "Try the other player in Advanced settings."
            return when (reason) {
                PlaybackFailure.SOURCE -> "Couldn't load the video. Check your connection and Jellyfin server."
                PlaybackFailure.AUDIO -> "Couldn't play the soundtrack. $next"
                PlaybackFailure.DECODER -> "Couldn't play this video. $next"
                PlaybackFailure.OTHER -> "Playback stopped unexpectedly. $next"
            }
        }
        val next = "Try $other."
        return when (reason) {
            PlaybackFailure.DECODER ->
                if (compatibility) "The headset couldn't play the server's compatibility stream with $player. Try $other."
                else "$player can't decode this video on the headset. $next"
            PlaybackFailure.AUDIO -> "$player can't decode any soundtrack. $next"
            PlaybackFailure.SOURCE ->
                "Couldn't load the video. Check the network and the Jellyfin server, then start a player again."
            PlaybackFailure.OTHER -> "Playback stopped with an error in $player. $next"
        }
    }
}
