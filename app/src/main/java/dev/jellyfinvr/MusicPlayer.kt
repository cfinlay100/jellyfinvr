package dev.jellyfinvr

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import okhttp3.Call
import okhttp3.Response
import java.io.IOException
import java.io.InputStream

/** What the music bar shows. [index] is the current song in [tracks], or -1 when nothing is queued. */
data class MusicState(
    val tracks: List<MusicTrack> = emptyList(),
    val index: Int = -1,
    val playing: Boolean = false,
    val ended: Boolean = false,
    val error: String? = null,
    val volume: Int = Volume.DEFAULT,
) {
    val current: MusicTrack? get() = tracks.getOrNull(index)
    val hasPrevious: Boolean get() = index >= 0
    val hasNext: Boolean get() = index in 0 until tracks.size - 1
}

/** The library's music player. Call on the main thread; [onChange] runs there too. */
interface MusicPlayback {
    val state: MusicState
    var onChange: (() -> Unit)?
    /** Plays [tracks] from [index], continuing in order and stopping after the last. */
    fun play(tracks: List<MusicTrack>, index: Int)
    fun toggle()
    fun pause()
    /** Restarts the song when it has played a few seconds, otherwise goes to the one before. */
    fun previous()
    fun next()
    fun setVolume(percent: Int)
    /** Stops and frees the player. It can play again afterwards. */
    fun release()
}

/** [MusicPlayback] on Media3, streaming each song from the account's server through [MusicDataSource]. */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class Media3MusicPlayer(private val context: Context, private val client: MusicClient) : MusicPlayback {
    private var player: ExoPlayer? = null
    private var tracks = emptyList<MusicTrack>()
    private var volume = Volume.DEFAULT
    private var error: String? = null
    override var onChange: (() -> Unit)? = null

    override val state: MusicState
        get() {
            val p = player ?: return MusicState(tracks, -1, volume = volume, error = error)
            return MusicState(
                tracks = tracks,
                index = if (tracks.isEmpty()) -1 else p.currentMediaItemIndex.coerceIn(0, tracks.size - 1),
                playing = p.playWhenReady && p.playbackState != Player.STATE_ENDED && error == null,
                ended = p.playbackState == Player.STATE_ENDED,
                error = error,
                volume = volume,
            )
        }

    private fun create(): ExoPlayer = player ?: ExoPlayer.Builder(context)
        .setMediaSourceFactory(DefaultMediaSourceFactory(MusicDataSource.Factory(client)))
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .build().also { created ->
            created.volume = Volume.gain(volume)
            created.addListener(object : Player.Listener {
                override fun onPlayerError(failure: PlaybackException) {
                    error = "Couldn’t play this song. Choose Next or another song."
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    error = null
                }

                override fun onEvents(player: Player, events: Player.Events) {
                    onChange?.invoke()
                }
            })
            player = created
        }

    override fun play(tracks: List<MusicTrack>, index: Int) {
        require(index in tracks.indices) { "index out of range" }
        this.tracks = tracks
        error = null
        val p = create()
        p.setMediaItems(tracks.map { track ->
            MediaItem.Builder().setUri(MusicDataSource.uri(track.id)).setMediaId(track.id).build()
        }, index, 0)
        p.prepare()
        p.play()
        onChange?.invoke()
    }

    /** After an error the player is idle; prepare it again before playing. */
    private fun resume(p: ExoPlayer) {
        error = null
        if (p.playbackState == Player.STATE_IDLE) p.prepare()
        p.play()
    }

    override fun toggle() {
        val p = player ?: return
        when {
            p.playbackState == Player.STATE_ENDED -> { p.seekTo(0, 0); resume(p) }
            p.playWhenReady && error == null -> p.pause()
            else -> resume(p)
        }
        onChange?.invoke()
    }

    override fun pause() {
        player?.pause()
    }

    override fun previous() {
        val p = player ?: return
        if (p.currentPosition > RESTART_MS || !p.hasPreviousMediaItem()) p.seekTo(0) else p.seekToPreviousMediaItem()
        resume(p)
        onChange?.invoke()
    }

    override fun next() {
        val p = player ?: return
        if (!p.hasNextMediaItem()) return
        p.seekToNextMediaItem()
        resume(p)
        onChange?.invoke()
    }

    override fun setVolume(percent: Int) {
        volume = Volume.clamp(percent)
        player?.volume = Volume.gain(volume)
        onChange?.invoke()
    }

    override fun release() {
        player?.release()
        player = null
        tracks = emptyList()
        error = null
        onChange?.invoke()
    }

    private companion object {
        const val RESTART_MS = 3_000L
    }
}

/**
 * Reads one song from the account's server. The player only sees `jellyfin-music://track/{id}`;
 * this source turns that into the authenticated request, so the token stays in a header and never
 * reaches a URL, a log or another host. Redirects are refused.
 */
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
internal class MusicDataSource(private val client: MusicClient) : BaseDataSource(true) {
    private var spec: DataSpec? = null
    private var call: Call? = null
    private var response: Response? = null
    private var input: InputStream? = null
    private var remaining = C.LENGTH_UNSET.toLong()
    private var opened = false

    class Factory(private val client: MusicClient) : DataSource.Factory {
        override fun createDataSource(): DataSource = MusicDataSource(client)
    }

    override fun open(dataSpec: DataSpec): Long {
        spec = dataSpec
        transferInitializing(dataSpec)
        val id = trackId(dataSpec.uri) ?: throw IOException("Not a music track")
        val base = client.stream(id)
        val range = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> "bytes=${dataSpec.position}-${dataSpec.position + dataSpec.length - 1}"
            dataSpec.position > 0 -> "bytes=${dataSpec.position}-"
            else -> null
        }
        val request = base.newBuilder().apply { if (range != null) header("Range", range) }.build()
        val sent = MusicClient.http.newCall(request).also { call = it }
        val answer = try {
            sent.execute()
        } catch (e: IOException) {
            throw MusicClient.network(e)
        }
        response = answer
        // Redirects are off, so this is a belt-and-braces check that nothing left the server.
        if (!answer.isSuccessful || !client.owns(answer.request.url)) {
            val code = answer.code
            closeQuietly()
            throw IOException(if (code == 401) JellyfinClient.SESSION_EXPIRED else "The server couldn’t send this song (HTTP $code)")
        }
        val body = answer.body ?: run { closeQuietly(); throw IOException("The server sent no audio") }
        val stream = body.byteStream()
        input = stream
        var length = body.contentLength()
        // A server that ignored the range sends the whole file; skip to the requested place.
        if (answer.code == 200 && dataSpec.position > 0) {
            var skip = dataSpec.position
            while (skip > 0) {
                val skipped = stream.skip(skip)
                if (skipped <= 0) { closeQuietly(); throw IOException("The song ended early") }
                skip -= skipped
            }
            if (length >= 0) length -= dataSpec.position
        }
        remaining = when {
            dataSpec.length != C.LENGTH_UNSET.toLong() -> dataSpec.length
            length >= 0 -> length
            else -> C.LENGTH_UNSET.toLong()
        }
        opened = true
        transferStarted(dataSpec)
        return remaining
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining == 0L) return C.RESULT_END_OF_INPUT
        val want = if (remaining == C.LENGTH_UNSET.toLong()) length else minOf(length.toLong(), remaining).toInt()
        val read = try {
            requireNotNull(input).read(buffer, offset, want)
        } catch (e: IOException) {
            throw MusicClient.network(e)
        }
        if (read == -1) return C.RESULT_END_OF_INPUT
        if (remaining != C.LENGTH_UNSET.toLong()) remaining -= read
        bytesTransferred(read)
        return read
    }

    override fun getUri(): Uri? = spec?.uri

    override fun close() {
        closeQuietly()
        if (opened) {
            opened = false
            transferEnded()
        }
        spec = null
    }

    private fun closeQuietly() {
        call?.cancel()
        runCatching { input?.close() }
        runCatching { response?.close() }
        call = null
        input = null
        response = null
    }

    companion object {
        private const val SCHEME = "jellyfin-music"
        private val ID = Regex("[0-9a-fA-F]{32}|[0-9a-fA-F]{8}(-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}")

        fun uri(trackId: String): Uri = Uri.Builder().scheme(SCHEME).authority("track").appendPath(trackId).build()

        fun trackId(uri: Uri): String? =
            uri.lastPathSegment?.takeIf { uri.scheme == SCHEME && uri.authority == "track" && it.matches(ID) }
    }
}
