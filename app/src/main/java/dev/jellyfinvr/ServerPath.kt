package dev.jellyfinvr

import java.io.IOException

/**
 * How the server prepares a library title for the headset when the original isn't played as it is.
 * Every path is served as HLS through [CompatibilityStream].
 */
internal enum class ServerPath {
    /** Full conversion to H.264 SDR + AAC stereo within a [CompatQuality] ceiling. */
    COMPATIBILITY,
    /** Video and audio copied as they are into HLS; nothing is encoded. */
    REMUX,
    /** Video copied as it is; only the audio is converted, to AAC stereo. */
    AUDIO_ONLY,
}

/** Why the server can't serve a title on a copy path ([ServerPath.REMUX], [ServerPath.AUDIO_ONLY]). */
internal enum class Refusal {
    /** The server would have to encode the video. */
    VIDEO,
    /** Remux only: the server would have to convert the audio. */
    AUDIO,
    /** The server never said whether it copied the video, so the stream was stopped to be safe. */
    UNCONFIRMED,
}

/**
 * A copy path the server can't honour without converting what the path promises to copy. The
 * stream is stopped instead of silently encoding; [Refusal.VIDEO] means only Compatibility can
 * play this title through the server, [Refusal.AUDIO] that audio conversion may still work.
 */
internal class PathRefused(val path: ServerPath, val reason: Refusal) : IOException(
    when (reason) {
        Refusal.VIDEO -> "The server would have to convert this title's video"
        Refusal.AUDIO -> "The server would have to convert this title's audio"
        Refusal.UNCONFIRMED -> "The server didn't confirm it was copying the video"
    }
)
