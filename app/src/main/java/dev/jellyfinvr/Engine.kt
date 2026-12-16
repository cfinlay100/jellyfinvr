package dev.jellyfinvr

import android.net.Uri
import android.view.Surface

/** Why a source stopped playing, so the controls can suggest the right next step. */
enum class PlaybackFailure { DECODER, SOURCE, OTHER }

interface Engine {
    var onAspect: (Float) -> Unit
    /** Main thread, a few times a second while a source is loaded. An unknown duration is 0. */
    var onTime: (positionMs: Long, durationMs: Long, paused: Boolean) -> Unit
    /** Main thread, once when the loaded source plays to its end. */
    var onEnded: () -> Unit
    /** Main thread, when the source cannot be played (or its video cannot be decoded). */
    var onFailed: (PlaybackFailure) -> Unit
    fun play(uri: Uri, surface: Surface)
    /**
     * Start at [startMs]. With a [reporter] (library playback), report start, progress and stop
     * through it; without one, play like [play] from the given position.
     */
    fun playFrom(uri: Uri, surface: Surface, startMs: Long, reporter: ProgressReporter?)
    fun toggle()
    fun seekBy(seconds: Int)
    fun seekTo(positionMs: Long)
    /** Playback rate, clamped to [MIN_SPEED]..[MAX_SPEED]; pitch is preserved. */
    fun setSpeed(speed: Float)
    /**
     * Main thread, when the loaded source's audio and subtitle tracks, or which are selected,
     * change. Nothing is published before the source has loaded.
     */
    var onTracks: (TrackList) -> Unit
    /** Whether [setSubtitleDelay] does anything for this engine. */
    val canDelaySubtitles: Boolean
    /**
     * Switch to the track with [id] from the latest [onTracks] list without restarting playback.
     * A null subtitle [id] turns subtitles off; audio can't be turned off. Unknown ids are ignored.
     */
    fun selectTrack(kind: TrackKind, id: String?)
    /** Show subtitles [delayMs] later (negative: earlier). Carries over to the next source loaded. */
    fun setSubtitleDelay(delayMs: Long)
    val canDelayAudio: Boolean get() = false
    fun setAudioDelay(delayMs: Long) = Unit
    /**
     * The player's own volume, 0–100% of the system level; never louder than the source.
     * Call before [play] so a new source starts at the right level. Carries over to later sources.
     */
    fun setVolume(percent: Int) = Unit
    fun pause()
    fun close()

    companion object {
        const val MIN_SPEED = 0.25f
        const val MAX_SPEED = 3f
    }
}
