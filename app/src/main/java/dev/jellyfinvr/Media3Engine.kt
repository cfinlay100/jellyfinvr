package dev.jellyfinvr

import android.content.Context
import android.media.MediaFormat
import android.media.MediaCodecList
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.Format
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
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink

@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
private class SdrRenderers(context: Context, hardwareOnly: Boolean) : DefaultRenderersFactory(context) {
    init {
        // For library originals, a video the hardware can't take fails instead of decoding on
        // the CPU, so the server converts it rather than the battery paying for it.
        if (hardwareOnly) setMediaCodecSelector { mime, secure, tunneling ->
            MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
                .filter { !MimeTypes.isVideo(mime) || it.hardwareAccelerated }
        }
    }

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
    private val subtitles: (List<Cue>) -> Unit,
    hardwareOnly: Boolean = false,
) : Engine, Player.Listener, AnalyticsListener {
    @Volatile override var onAspect: (Float) -> Unit = {}
    override var onTime: (Long, Long, Boolean) -> Unit = { _, _, _ -> }
    override var onEnded: () -> Unit = {}
    override var onFailed: (PlaybackFailure) -> Unit = {}
    override var onTracks: (TrackList) -> Unit = {}
    /** Media3 hands cues over as they become current, so there is no lookahead to shift them earlier. */
    override val canDelaySubtitles = false
    private val appContext = context.applicationContext
    private val player = ExoPlayer.Builder(context, SdrRenderers(context, hardwareOnly)).apply {
        PlaybackDefaults(context).buffer.seconds?.let { seconds ->
            val target = seconds * 1000
            setLoadControl(androidx.media3.exoplayer.DefaultLoadControl.Builder()
                .setBufferDurationsMs(target, target, 2500, 5000).build())
        }
    }.build()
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
        // An empty list means nothing has loaded yet (or the source went away), not "no tracks".
        if (!closed && !tracks.isEmpty) onTracks(media3Tracks(tracks))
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
        val video = player.videoFormat
        val stream = streamStats(video?.width, video?.height, video?.bitrate?.toDouble(),
            player.totalBufferedDuration / 1000.0)
        val state = when (player.playbackState) {
            Player.STATE_BUFFERING -> "Buffering"
            Player.STATE_ENDED -> "Ended"
            else -> if (player.isPlaying) "Playing" else "Paused"
        }
        val sub = player.currentTracks.groups.firstOrNull { it.type == C.TRACK_TYPE_TEXT && it.isSelected }
        status(player.playerError?.errorCodeName ?:
            "$state ${player.currentPosition / 1000}s · $decoder · ${audio?.sampleMimeType ?: "no audio"} " +
            "${audio?.channelCount ?: "?"}ch source · ${sub?.getTrackFormat(0)?.sampleMimeType ?: "subs off"}\n" +
            "${video?.sampleMimeType ?: "—"} · $stream\n" +
            "Dropped ${counters?.droppedBufferCount ?: "—"} · rendered ${counters?.renderedOutputBufferCount ?: "—"} · buffering events $stalls")
        tick()
        handler.postDelayed(reportTask, 1000)
    }

    override fun selectTrack(kind: TrackKind, id: String?) {
        if (closed) return
        val type = if (kind == TrackKind.AUDIO) C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT
        val builder = player.trackSelectionParameters.buildUpon()
        if (id == null) {
            if (kind == TrackKind.AUDIO) return
            builder.clearOverridesOfType(type).setTrackTypeDisabled(type, true)
        } else {
            val (group, index) = findMedia3Track(player.currentTracks, type, id) ?: run {
                // Tell the controls what is really playing rather than leave the tap showing.
                handler.post { if (!closed && !player.currentTracks.isEmpty) onTracks(media3Tracks(player.currentTracks)) }
                return
            }
            // Replaces any earlier override of this type; the player switches in place.
            builder.setTrackTypeDisabled(type, false)
                .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, index))
        }
        player.trackSelectionParameters = builder.build()
    }

    override fun setSubtitleDelay(delayMs: Long) = Unit

    override fun setVolume(percent: Int) {
        // A player property, so it holds across sources; set before prepare it avoids a loud start.
        if (!closed) player.volume = Volume.gain(percent)
    }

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

/** Ids are "group:track:formatId", so a stale id can't select a different track after a change. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun media3Tracks(tracks: Tracks): TrackList {
    val audio = mutableListOf<MediaTrack>()
    val subtitles = mutableListOf<MediaTrack>()
    tracks.groups.forEachIndexed { groupIndex, group ->
        val kind = when (group.type) {
            C.TRACK_TYPE_AUDIO -> TrackKind.AUDIO
            C.TRACK_TYPE_TEXT -> TrackKind.SUBTITLE
            else -> return@forEachIndexed
        }
        for (index in 0 until group.length) {
            val format = group.getTrackFormat(index)
            val track = MediaTrack(
                kind = kind,
                id = "$groupIndex:$index:${format.id.orEmpty()}",
                language = format.language,
                title = format.label,
                codec = media3Codec(format),
                channels = format.channelCount.takeIf { kind == TrackKind.AUDIO && it != Format.NO_VALUE && it > 0 },
                isDefault = format.selectionFlags and C.SELECTION_FLAG_DEFAULT != 0,
                isForced = format.selectionFlags and C.SELECTION_FLAG_FORCED != 0,
                hearingImpaired = format.roleFlags and C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND != 0,
                supported = group.isTrackSupported(index),
                selected = group.isTrackSelected(index),
            )
            if (kind == TrackKind.AUDIO) audio += track else subtitles += track
        }
    }
    return TrackList(audio, subtitles)
}

/** Subtitles parsed during extraction are relabelled as cues; the original MIME type moves to codecs. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal fun media3Codec(format: Format): String? =
    if (format.sampleMimeType == MimeTypes.APPLICATION_MEDIA3_CUES) format.codecs ?: format.sampleMimeType
    else format.sampleMimeType ?: format.codecs

/** The playable track an id from [media3Tracks] names, if it is still there. */
internal fun findMedia3Track(tracks: Tracks, type: Int, id: String): Pair<Tracks.Group, Int>? {
    val parts = id.split(':', limit = 3)
    val groupIndex = parts.getOrNull(0)?.toIntOrNull() ?: return null
    val index = parts.getOrNull(1)?.toIntOrNull() ?: return null
    val formatId = parts.getOrNull(2) ?: return null
    fun usable(group: Tracks.Group, i: Int) =
        group.type == type && i in 0 until group.length && group.isTrackSupported(i) &&
            group.getTrackFormat(i).id.orEmpty() == formatId
    tracks.groups.getOrNull(groupIndex)?.let { if (usable(it, index)) return it to index }
    // Groups can be renumbered when tracks change; a container track id still identifies it.
    if (formatId.isEmpty()) return null
    tracks.groups.forEach { group ->
        for (i in 0 until group.length) if (usable(group, i)) return group to i
    }
    return null
}

/** Media3 error codes are grouped by range: 2xxx I/O, 3xxx parsing, 4xxx decoding, 5xxx audio output. */
internal fun failureOf(errorCode: Int): PlaybackFailure = when (errorCode) {
    in 2000..2999 -> PlaybackFailure.SOURCE
    in 3000..5999 -> PlaybackFailure.DECODER
    else -> PlaybackFailure.OTHER
}
