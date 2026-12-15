package dev.jellyfinvr

import android.content.Context
import android.media.MediaFormat
import android.media.MediaCodecList
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.common.VideoSize
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DecoderCounters
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class SdrRenderers(context: Context) : DefaultRenderersFactory(context) {
    override fun getCodecAdapterFactory(): MediaCodecAdapter.Factory {
        val factory = super.getCodecAdapterFactory()
        return MediaCodecAdapter.Factory { config ->
            when (config.format.colorInfo?.colorTransfer) {
                C.COLOR_TRANSFER_ST2084, C.COLOR_TRANSFER_HLG ->
                    config.mediaFormat.setInteger(
                        MediaFormat.KEY_COLOR_TRANSFER_REQUEST, MediaFormat.COLOR_TRANSFER_SDR_VIDEO
                    )
            }
            factory.createAdapter(config)
        }
    }
}

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class Media3Engine(
    context: Context,
    private val status: (String) -> Unit,
    private val subtitles: (List<Cue>) -> Unit
) : Engine, Player.Listener, AnalyticsListener {
    @Volatile override var onAspect: (Float) -> Unit = {}
    override var onTime: (Long, Long, Boolean) -> Unit = { _, _, _ -> }
    override var onEnded: () -> Unit = {}
    override var onFailed: (PlaybackFailure) -> Unit = {}
    private val appContext = context.applicationContext
    private val player = ExoPlayer.Builder(context, SdrRenderers(context)).build()
    private val handler = Handler(Looper.getMainLooper())
    private var decoder = "Starting"
    private var stalls = 0
    private var reporter: ProgressReporter? = null
    private var reporting = false
    private var metrics: PlaybackMetrics? = null
    private var seeking = false
    private var closed = false
    private var library = false
    private var failed = false
    private val reportTask = Runnable { report() }
    private val timeTask = object : Runnable {
        override fun run() {
            if (closed) return
            publishTime()
            handler.postDelayed(this, 250)
        }
    }

    override fun play(uri: Uri, surface: Surface) = begin(uri, surface, 0, null)

    override fun playFrom(uri: Uri, surface: Surface, startMs: Long, reporter: ProgressReporter?) =
        begin(uri, surface, startMs.coerceAtLeast(0), reporter)

    private fun begin(uri: Uri, surface: Surface, startMs: Long, reporter: ProgressReporter?) {
        if (closed) return
        finishMetrics(PlaybackMetrics.End.REPLACED)
        finishReport(if (reporting) player.currentPosition else null)
        handler.removeCallbacks(reportTask)
        handler.removeCallbacks(timeTask)
        stalls = 0
        seeking = false
        failed = false
        decoder = "Starting"
        library = reporter != null
        player.playWhenReady = true
        metrics = PlaybackMetrics.create(appContext, PlaybackMetrics.Kind.MEDIA3, library)
        collectVideo(baseline = true)
        this.reporter = reporter
        player.addListener(this)
        player.addAnalyticsListener(this)
        player.setVideoSurface(surface)
        // Compatibility streams are HLS playlists behind a loopback relay; say so explicitly.
        val item = MediaItem.Builder().setUri(uri)
            .apply { if (uri.path?.endsWith(".m3u8") == true) setMimeType(MimeTypes.APPLICATION_M3U8) }
            .build()
        player.setMediaItem(item, startMs)
        player.prepare()
        player.play()
        report()
        handler.post(timeTask)
    }

    private fun duration(): Long = player.duration.takeIf { it != C.TIME_UNSET && it > 0 } ?: 0

    private fun publishTime() {
        if (closed) return
        val paused = !player.playWhenReady || player.playbackState == Player.STATE_ENDED
        onTime(player.currentPosition.coerceAtLeast(0), duration(), paused)
    }

    private fun fail(reason: PlaybackFailure) {
        if (failed || closed) return
        failed = true
        onFailed(reason)
    }

    override fun onTracksChanged(tracks: Tracks) {
        // Without a usable video decoder Media3 quietly plays audio only; say so instead.
        val video = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
        if (video.isNotEmpty() && video.none { it.isSupported(true) }) fail(PlaybackFailure.DECODER)
    }

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime, decoderName: String,
        initializedTimestampMs: Long, initializationDurationMs: Long
    ) {
        decoder = decoderName
        val hardware = runCatching {
            MediaCodecList(MediaCodecList.ALL_CODECS).codecInfos.firstOrNull { it.name == decoderName }
                ?.isHardwareAccelerated
        }.getOrNull()
        metrics?.hardware(when (hardware) {
            true -> PlaybackMetrics.Hardware.HARDWARE
            false -> PlaybackMetrics.Hardware.SOFTWARE
            null -> null
        })
    }

    override fun onVideoSizeChanged(videoSize: VideoSize) {
        PlaybackMetrics.displayAspect(videoSize.width, videoSize.height, videoSize.pixelWidthHeightRatio,
            videoSize.unappliedRotationDegrees)?.let { aspect ->
            metrics?.aspect(aspect)
            if (Looper.myLooper() == Looper.getMainLooper()) {
                if (!closed) onAspect(aspect)
            } else {
                handler.post { if (!closed) onAspect(aspect) }
            }
        }
    }

    override fun onRenderedFirstFrame(eventTime: AnalyticsListener.EventTime, output: Any, renderTimeMs: Long) {
        metrics?.firstFrame()
    }

    override fun onAudioTrackInitialized(eventTime: AnalyticsListener.EventTime, audioTrackConfig: AudioSink.AudioTrackConfig) {
        metrics?.audio(null, Integer.bitCount(audioTrackConfig.channelConfig), audioTrackConfig.sampleRate)
    }

    override fun onVideoEnabled(eventTime: AnalyticsListener.EventTime, decoderCounters: DecoderCounters) {
        decoderCounters.ensureUpdated()
        metrics?.video(0, null, 0, baseline = true)
    }

    override fun onCues(cueGroup: CueGroup) = subtitles(cueGroup.cues)

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_READY) {
            seeking = false
            metrics?.ready()
            // Only a source that actually became ready counts as playing.
            if (!reporting) {
                reporting = true
                reporter?.start(player.currentPosition, !player.playWhenReady)
            }
        }
        updateMetricsState()
        if (playbackState == Player.STATE_ENDED) finishMetrics(PlaybackMetrics.End.ENDED)
        if (playbackState == Player.STATE_ENDED && reporting) finishReport(player.duration.takeIf { it != C.TIME_UNSET })
        publishTime()
        if (playbackState == Player.STATE_ENDED && !closed) onEnded()
    }

    override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
        updateMetricsState()
        tick(force = true)
        publishTime()
    }

    override fun onIsPlayingChanged(isPlaying: Boolean) = updateMetricsState()

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) {
            tick(force = true)
        }
    }

    override fun onPlayerError(error: PlaybackException) {
        finishMetrics(PlaybackMetrics.End.ERROR)
        finishReport(null)
        fail(failureOf(error.errorCode))
    }

    private fun updateMetricsState() {
        metrics?.state(!player.playWhenReady,
            if (player.playbackState == Player.STATE_READY && player.playWhenReady && !player.isPlaying) null
            else player.playbackState == Player.STATE_BUFFERING, seeking)
        metrics?.let { stalls = it.rebufferEvents }
    }

    private fun collectVideo(baseline: Boolean = false) {
        val counters = player.videoDecoderCounters ?: return
        counters.ensureUpdated()
        metrics?.video(counters.droppedBufferCount.toLong(), null,
            counters.renderedOutputBufferCount.toLong(), baseline)
    }

    private fun collectMetrics() {
        collectVideo()
        metrics?.audio(player.audioFormat?.channelCount, null, null)
        updateMetricsState()
        metrics?.sample()
    }

    private fun finishMetrics(reason: PlaybackMetrics.End) {
        if (metrics == null) return
        collectMetrics()
        metrics?.finish(reason)
        metrics = null
    }

    private fun tick(force: Boolean = false) {
        if (reporting) reporter?.progress(player.currentPosition, !player.playWhenReady, force)
    }

    /** Final report: at [position], or the last position seen. Never sent if playback never started. */
    private fun finishReport(position: Long?) {
        reporting = false
        reporter?.stop(position)
        reporter = null
    }

    private fun report() {
        if (closed) return
        collectMetrics()
        val counters = player.videoDecoderCounters
        counters?.ensureUpdated()
        val audio = player.audioFormat
        val state = when (player.playbackState) {
            Player.STATE_BUFFERING -> "Buffering"
            Player.STATE_ENDED -> "Ended"
            else -> if (player.isPlaying) "Playing" else "Paused"
        }
        val sub = player.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_TEXT && it.isSelected }
        status(player.playerError?.errorCodeName ?:
            "$state ${player.currentPosition / 1000}s · $decoder · ${audio?.sampleMimeType ?: "no audio"} " +
            "${audio?.channelCount ?: "?"}ch source · ${sub?.getTrackFormat(0)?.sampleMimeType ?: "subs off"}\n" +
            "Dropped ${counters?.droppedBufferCount ?: 0} · rendered ${counters?.renderedOutputBufferCount ?: 0} · buffering events $stalls")
        tick()
        handler.postDelayed(reportTask, 1000)
    }

    private fun cycle(type: Int) {
        val choices = player.currentTracks.groups.filter { it.type == type }.flatMap { group ->
            (0 until group.length).filter { group.isTrackSupported(it) }.map { group to it }
        }
        val current = choices.indexOfFirst { (group, index) -> group.isTrackSelected(index) }
        val next = choices.getOrNull(current + 1) ?: if (type == C.TRACK_TYPE_AUDIO) choices.firstOrNull() else null
        val builder = player.trackSelectionParameters.buildUpon().clearOverridesOfType(type)
        builder.setTrackTypeDisabled(type, next == null)
        if (next != null) builder.setOverrideForType(TrackSelectionOverride(next.first.mediaTrackGroup, next.second))
        player.trackSelectionParameters = builder.build()
    }

    override fun cycleAudio() = cycle(C.TRACK_TYPE_AUDIO)
    override fun cycleSubtitle() = cycle(C.TRACK_TYPE_TEXT)
    override fun toggle() {
        if (player.playbackState == Player.STATE_ENDED) {
            metrics = PlaybackMetrics.create(appContext, PlaybackMetrics.Kind.MEDIA3, library)
            collectVideo(baseline = true)
            seekTo(0)
            player.play()
        } else {
            player.playWhenReady = !player.playWhenReady
        }
    }
    override fun seekTo(positionMs: Long) {
        if (closed) return
        val length = duration()
        val target = if (length > 0) positionMs.coerceIn(0, length) else positionMs.coerceAtLeast(0)
        metrics?.seek()
        seeking = true
        updateMetricsState()
        player.seekTo(target)
        publishTime()
        // In-buffer seeks may remain READY and emit no state transition.
        handler.post {
            if (!closed && player.playbackState == Player.STATE_READY) {
                seeking = false
                updateMetricsState()
            }
        }
    }
    override fun seekBy(seconds: Int) = seekTo((player.currentPosition + seconds * 1000L).coerceAtLeast(0))
    override fun setSpeed(speed: Float) {
        if (!closed) player.setPlaybackSpeed(speed.coerceIn(Engine.MIN_SPEED, Engine.MAX_SPEED))
    }
    override fun pause() = player.pause()
    override fun close() {
        if (closed) return
        closed = true
        handler.removeCallbacksAndMessages(null)
        finishMetrics(PlaybackMetrics.End.CLOSED)
        finishReport(if (reporting) player.currentPosition else null)
        player.removeListener(this)
        player.removeAnalyticsListener(this)
        player.release()
    }
}

/** Media3 error codes are grouped by range: 2xxx I/O, 3xxx parsing, 4xxx decoding, 5xxx audio output. */
internal fun failureOf(errorCode: Int): PlaybackFailure = when (errorCode) {
    in 2000..2999 -> PlaybackFailure.SOURCE
    in 3000..5999 -> PlaybackFailure.DECODER
    else -> PlaybackFailure.OTHER
}
