package dev.jellyfinvr

import android.content.Context
import android.media.MediaFormat
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.text.Cue
import androidx.media3.common.text.CueGroup
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecAdapter
import androidx.media3.exoplayer.analytics.AnalyticsListener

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
    private val player = ExoPlayer.Builder(context, SdrRenderers(context)).build()
    private val handler = Handler(Looper.getMainLooper())
    private var decoder = "Starting"
    private var started = false
    private var stalls = 0

    override fun play(uri: Uri, surface: Surface) {
        player.addListener(this)
        player.addAnalyticsListener(this)
        player.setVideoSurface(surface)
        player.setMediaItem(MediaItem.fromUri(uri))
        player.prepare()
        player.play()
        report()
    }

    override fun onVideoDecoderInitialized(
        eventTime: AnalyticsListener.EventTime, decoderName: String,
        initializedTimestampMs: Long, initializationDurationMs: Long
    ) {
        decoder = decoderName
    }

    override fun onCues(cueGroup: CueGroup) = subtitles(cueGroup.cues)

    override fun onPlaybackStateChanged(playbackState: Int) {
        if (playbackState == Player.STATE_BUFFERING && started) stalls++
        if (playbackState == Player.STATE_READY) started = true
    }

    private fun report() {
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
        handler.postDelayed(::report, 1000)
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
            player.seekTo(0)
            player.play()
        } else {
            player.playWhenReady = !player.playWhenReady
        }
    }
    override fun seekBy(seconds: Int) = player.seekTo((player.currentPosition + seconds * 1000L).coerceAtLeast(0))
    override fun pause() = player.pause()
    override fun close() {
        handler.removeCallbacksAndMessages(null)
        player.removeListener(this)
        player.removeAnalyticsListener(this)
        player.release()
    }
}
