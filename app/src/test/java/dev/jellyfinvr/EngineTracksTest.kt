package dev.jellyfinvr

import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import `is`.xyz.mpv.MPVNode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** How each engine's native track description becomes a [TrackList]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)
class EngineTracksTest {
    private fun node(vararg pairs: Pair<String, Any>) = MPVNode.MapNode(pairs.associate { (key, value) ->
        key to when (value) {
            is String -> MPVNode.StringNode(value)
            is Long -> MPVNode.IntNode(value)
            is Int -> MPVNode.IntNode(value.toLong())
            is Boolean -> MPVNode.BooleanNode(value)
            is Double -> MPVNode.DoubleNode(value)
            else -> error("unsupported $value")
        }
    })

    @Test fun mpvTrackListBecomesAudioAndSubtitleTracks() {
        val list = MPVNode.ArrayNode(arrayOf(
            node("id" to 1, "type" to "video", "codec" to "hevc", "selected" to true),
            node("id" to 1, "type" to "audio", "lang" to "jpn", "codec" to "dts", "codec-profile" to "DTS-HD MA",
                "demux-channel-count" to 6, "default" to true, "selected" to true, "title" to "Main"),
            node("id" to 2, "type" to "audio", "lang" to "eng", "codec" to "aac", "demux-channel-count" to 2),
            node("id" to 1, "type" to "sub", "lang" to "eng", "codec" to "hdmv_pgs_subtitle", "forced" to true,
                "hearing-impaired" to false),
            node("id" to 2, "type" to "sub", "codec" to "ass", "title" to "Signs", "selected" to true, "external" to true),
            node("type" to "sub", "codec" to "ass"),
        ))
        val tracks = mpvTracks(mpvEntries(list))
        assertEquals(listOf("1", "2"), tracks.audio.map { it.id })
        assertEquals(listOf("1", "2"), tracks.subtitles.map { it.id })
        val main = tracks.audio[0]
        assertEquals("jpn", main.language)
        assertEquals("DTS-HD MA", main.codec)
        assertEquals(6, main.channels)
        assertTrue(main.isDefault && main.selected)
        assertEquals("AAC · Stereo", TrackUi.detailLabel(tracks.audio[1]))
        assertTrue(tracks.subtitles[0].isForced)
        assertNull(tracks.subtitles[0].channels)
        assertEquals("Signs", TrackUi.primaryLabel(tracks.subtitles[1], 2))
        assertTrue(tracks.subtitles[1].selected && tracks.subtitles[1].external)
        assertEquals(TrackList(), mpvTracks(mpvEntries(null)))
    }

    private fun format(id: String, mime: String, language: String?, configure: Format.Builder.() -> Unit = {}) =
        Format.Builder().setId(id).setSampleMimeType(mime).setLanguage(language).apply(configure).build()

    private fun group(format: Format, supported: Boolean = true, selected: Boolean = false) = Tracks.Group(
        TrackGroup(format), false,
        intArrayOf(if (supported) C.FORMAT_HANDLED else C.FORMAT_UNSUPPORTED_SUBTYPE), booleanArrayOf(selected))

    private val video = group(format("1", MimeTypes.VIDEO_H265, null), selected = true)
    private val english = group(format("2", MimeTypes.AUDIO_AC3, "en") {
        setChannelCount(6).setSelectionFlags(C.SELECTION_FLAG_DEFAULT).setLabel("Surround")
    }, selected = true)
    private val japanese = group(format("3", MimeTypes.AUDIO_TRUEHD, "ja") { setChannelCount(8) }, supported = false)
    // Subtitles parsed during extraction carry their original type in codecs.
    private val pgs = group(format("4", MimeTypes.APPLICATION_MEDIA3_CUES, "en") {
        setCodecs(MimeTypes.APPLICATION_PGS).setSelectionFlags(C.SELECTION_FLAG_FORCED)
            .setRoleFlags(C.ROLE_FLAG_DESCRIBES_MUSIC_AND_SOUND)
    })

    @Test fun onlyAnEntirelyUnsupportedSoundtrackNeedsConversion() {
        assertNull(missingDecoder(Tracks(listOf(video, pgs))))
        assertNull(missingDecoder(Tracks(listOf(video, japanese, english))))
        assertEquals(PlaybackFailure.AUDIO, missingDecoder(Tracks(listOf(video, japanese))))
        val unsupported = group(format("5", MimeTypes.VIDEO_H265, null), supported = false)
        assertEquals(PlaybackFailure.DECODER, missingDecoder(Tracks(listOf(unsupported, japanese))))
    }

    @Test fun media3TracksDescribeEachAudioAndTextTrack() {
        val tracks = media3Tracks(Tracks(listOf(video, english, japanese, pgs)))
        assertEquals(listOf("1:0:2", "2:0:3"), tracks.audio.map { it.id })
        val surround = tracks.audio[0]
        assertEquals("English", TrackUi.primaryLabel(surround, 1))
        assertEquals("Surround · AC3 · 5.1 · Default", TrackUi.detailLabel(surround))
        assertTrue(surround.selected)
        assertFalse(tracks.audio[1].supported)
        val subtitle = tracks.subtitles.single()
        assertEquals("3:0:4", subtitle.id)
        assertEquals("PGS · Forced · SDH", TrackUi.detailLabel(subtitle))
        assertFalse(subtitle.selected)
    }

    @Test fun mergedSidecarsKeepTheirExternalLabelAndSelectionId() {
        // MergingMediaPeriod prefixes each format id with the source index.
        val captions = group(format("1:external-3", MimeTypes.APPLICATION_SUBRIP, "en"), selected = true)
        val embedded = group(format("0:3", MimeTypes.APPLICATION_SUBRIP, "en"))
        val tracks = Tracks(listOf(video, embedded, captions))
        val list = media3Tracks(tracks).subtitles
        assertFalse(list.first().external)
        assertTrue(list.last().external && list.last().selected)
        assertEquals(captions, findMedia3Track(tracks, C.TRACK_TYPE_TEXT, list.last().id)?.first)
    }

    @Test fun media3IdsOnlyEverNameTheTrackTheyWereGivenFor() {
        val tracks = Tracks(listOf(video, english, japanese, pgs))
        val (group, index) = findMedia3Track(tracks, C.TRACK_TYPE_TEXT, "3:0:4")!!
        assertEquals("4", group.getTrackFormat(index).id)
        // Wrong type, unplayable, malformed or unknown ids select nothing.
        assertNull(findMedia3Track(tracks, C.TRACK_TYPE_AUDIO, "3:0:4"))
        assertNull(findMedia3Track(tracks, C.TRACK_TYPE_AUDIO, "2:0:3"))
        assertNull(findMedia3Track(tracks, C.TRACK_TYPE_AUDIO, "nonsense"))
        assertNull(findMedia3Track(tracks, C.TRACK_TYPE_AUDIO, "1:0:9"))
        // After the groups are renumbered, the container's track id still finds it.
        val renumbered = Tracks(listOf(english, video, pgs))
        val moved = findMedia3Track(renumbered, C.TRACK_TYPE_AUDIO, "1:0:2")!!
        assertEquals("2", moved.first.getTrackFormat(moved.second).id)
        // Without a container id a stale position isn't trusted.
        val anonymous = Tracks(listOf(group(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build())))
        assertNull(findMedia3Track(anonymous, C.TRACK_TYPE_AUDIO, "1:0:"))
        assertEquals(0, findMedia3Track(anonymous, C.TRACK_TYPE_AUDIO, "0:0:")?.second)
    }

    @Test fun media3CodecPrefersTheOriginalSubtitleType() {
        assertEquals(MimeTypes.APPLICATION_SUBRIP, media3Codec(Format.Builder()
            .setSampleMimeType(MimeTypes.APPLICATION_MEDIA3_CUES).setCodecs(MimeTypes.APPLICATION_SUBRIP).build()))
        assertEquals(MimeTypes.AUDIO_AAC, media3Codec(Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AAC).build()))
    }
}
