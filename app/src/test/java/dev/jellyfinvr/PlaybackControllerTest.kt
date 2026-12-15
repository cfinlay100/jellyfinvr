package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PlaybackControllerTest {
    @Test fun speedStepsStayWithinQuarterToTriple() {
        assertEquals(1.25f, PlaybackUi.faster(1f))
        assertEquals(0.75f, PlaybackUi.slower(1f))
        assertEquals(3f, PlaybackUi.faster(3f))
        assertEquals(0.25f, PlaybackUi.slower(0.25f))
        var speed = 1f
        repeat(20) { speed = PlaybackUi.faster(speed) }
        assertEquals(Engine.MAX_SPEED, speed)
        repeat(20) { speed = PlaybackUi.slower(speed) }
        assertEquals(Engine.MIN_SPEED, speed)
    }

    @Test fun speedLabelsAreShort() {
        assertEquals("0.25×", PlaybackUi.speedLabel(0.25f))
        assertEquals("1×", PlaybackUi.speedLabel(1f))
        assertEquals("1.5×", PlaybackUi.speedLabel(1.5f))
        assertEquals("3×", PlaybackUi.speedLabel(3f))
    }

    @Test fun durationPrefersTheEngineForOriginalsAndNeverShrinksForCompatibility() {
        assertEquals(5_400_000, PlaybackUi.duration(5_400_000, 5_000_000, compatibility = false))
        assertEquals(5_000_000, PlaybackUi.duration(0, 5_000_000, compatibility = false))
        assertEquals(0, PlaybackUi.duration(-1, 0, compatibility = false))
        // A transcode playlist that is still growing shows the title's full length.
        assertEquals(5_000_000, PlaybackUi.duration(600_000, 5_000_000, compatibility = true))
        assertEquals(5_100_000, PlaybackUi.duration(5_100_000, 5_000_000, compatibility = true))
    }

    @Test fun onlyCredentialFreeLoopbackPlaylistsArePlayed() {
        assertTrue(PlaybackUi.loopbackPlaylist("http://127.0.0.1:41234/0f3c/master.m3u8"))
        assertFalse(PlaybackUi.loopbackPlaylist("https://jellyfin.example/videos/1/master.m3u8"))
        assertFalse(PlaybackUi.loopbackPlaylist("http://127.0.0.1:41234/master.m3u8?api_key=secret"))
        assertFalse(PlaybackUi.loopbackPlaylist("http://user:pass@127.0.0.1:41234/master.m3u8"))
        assertFalse(PlaybackUi.loopbackPlaylist("http://127.0.0.1:41234/stream"))
        assertFalse(PlaybackUi.loopbackPlaylist("http://localhost:41234/master.m3u8"))
        assertFalse(PlaybackUi.loopbackPlaylist("not a url"))
    }

    @Test fun decoderFailuresSuggestTheOtherPlayerAndCompatibilityWithoutUsingIt() {
        assertEquals(
            "Media3 can't decode this video on the headset. Try mpv, or Compatibility to have the server convert it.",
            PlaybackUi.failureMessage(PlaybackFailure.DECODER, mpv = false, compatibility = false,
                library = true, compatibilityAvailable = true))
        // The lab has no server item to convert.
        assertEquals("mpv can't decode this video on the headset. Try Media3.",
            PlaybackUi.failureMessage(PlaybackFailure.DECODER, mpv = true, compatibility = false,
                library = false, compatibilityAvailable = true))
        assertEquals("The headset couldn't play the server's compatibility stream with Media3. Try mpv.",
            PlaybackUi.failureMessage(PlaybackFailure.DECODER, mpv = false, compatibility = true,
                library = true, compatibilityAvailable = true))
        assertTrue(PlaybackUi.failureMessage(PlaybackFailure.SOURCE, mpv = false, compatibility = false,
            library = true, compatibilityAvailable = true).startsWith("Couldn't load the video."))
    }

    @Test fun engineErrorsAreClassified() {
        assertEquals(PlaybackFailure.SOURCE, failureOf(2001))
        assertEquals(PlaybackFailure.DECODER, failureOf(3003))
        assertEquals(PlaybackFailure.DECODER, failureOf(4003))
        assertEquals(PlaybackFailure.DECODER, failureOf(5001))
        assertEquals(PlaybackFailure.OTHER, failureOf(6000))
        assertEquals(PlaybackFailure.DECODER, mpvFailure("unrecognized file format"))
        assertEquals(PlaybackFailure.DECODER, mpvFailure("no audio or video data played"))
        assertEquals(PlaybackFailure.SOURCE, mpvFailure("loading failed"))
        assertEquals(PlaybackFailure.OTHER, mpvFailure(null))
    }
}
