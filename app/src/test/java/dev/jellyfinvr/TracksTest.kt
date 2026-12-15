package dev.jellyfinvr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TracksTest {
    private fun audio(id: String, language: String?, codec: String?, channels: Int? = null, title: String? = null,
                      selected: Boolean = false, supported: Boolean = true) =
        MediaTrack(TrackKind.AUDIO, id, language, title, codec, channels, selected = selected, supported = supported)

    private fun sub(id: String, language: String?, codec: String? = "subrip", title: String? = null,
                    forced: Boolean = false, selected: Boolean = false) =
        MediaTrack(TrackKind.SUBTITLE, id, language, title, codec, isForced = forced, selected = selected)

    @Test fun languagesReadAsEnglishNamesWhateverTheCodeStyle() {
        assertEquals("English", TrackUi.languageName("eng"))
        assertEquals("English", TrackUi.languageName("en"))
        assertEquals("German", TrackUi.languageName("ger"))
        assertEquals("German", TrackUi.languageName("deu"))
        assertEquals("French", TrackUi.languageName("fre"))
        assertEquals("Japanese", TrackUi.languageName("jpn"))
        assertEquals("Portuguese (Brazil)", TrackUi.languageName("pt-BR"))
        assertEquals("Portuguese (Brazil)", TrackUi.languageName("pt_BR"))
        assertNull(TrackUi.languageName("und"))
        assertNull(TrackUi.languageName(null))
        assertNull(TrackUi.languageName(" "))
        // Unknown codes are shown as given rather than hidden.
        assertEquals("QQX", TrackUi.languageName("qqx"))
    }

    @Test fun languageKeysMatchAcrossEngines() {
        assertEquals("en", TrackUi.languageKey("eng"))
        assertEquals("en", TrackUi.languageKey("en-US"))
        assertEquals("zh", TrackUi.languageKey("chi"))
        assertEquals("zh", TrackUi.languageKey("zho"))
        assertNull(TrackUi.languageKey("und"))
    }

    @Test fun codecsReadTheSameFromMimeTypesAndFfmpegNames() {
        assertEquals("AAC", TrackUi.codecName("audio/mp4a-latm"))
        assertEquals("AAC", TrackUi.codecName("aac"))
        assertEquals("E-AC3 Atmos", TrackUi.codecName("audio/eac3-joc"))
        assertEquals("TrueHD", TrackUi.codecName("truehd"))
        assertEquals("DTS-HD MA", TrackUi.codecName("DTS-HD MA"))
        assertEquals("PCM", TrackUi.codecName("pcm_s16le"))
        assertEquals("PGS", TrackUi.codecName("hdmv_pgs_subtitle"))
        assertEquals("PGS", TrackUi.codecName("application/pgs"))
        assertEquals("ASS", TrackUi.codecName("text/x-ssa"))
        assertEquals("SRT", TrackUi.codecName("subrip"))
        assertEquals("XYZ", TrackUi.codecName("audio/x-xyz"))
        assertNull(TrackUi.codecName(""))
    }

    @Test fun channelLayoutsHaveFamiliarNames() {
        assertEquals("Mono", TrackUi.channelsName(1))
        assertEquals("Stereo", TrackUi.channelsName(2))
        assertEquals("5.1", TrackUi.channelsName(6))
        assertEquals("7.1", TrackUi.channelsName(8))
        assertEquals("4 ch", TrackUi.channelsName(4))
        assertNull(TrackUi.channelsName(0))
        assertNull(TrackUi.channelsName(null))
    }

    @Test fun titlesNeverShowUrlsOrCredentials() {
        assertEquals("Director's commentary", TrackUi.cleanTitle("  Director's\tcommentary \n"))
        assertNull(TrackUi.cleanTitle("http://jellyfin.local/Audio/1?api_key=abc"))
        assertNull(TrackUi.cleanTitle("subs api_key=abc"))
        assertNull(TrackUi.cleanTitle("Token: 123"))
        assertNull(TrackUi.cleanTitle("   "))
        val long = TrackUi.cleanTitle("x".repeat(80))!!
        assertEquals(40, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test fun rowsLeadWithLanguageAndListDetails() {
        val track = audio("1", "eng", "ac3", 6, title = "Commentary").copy(isDefault = true)
        assertEquals("English", TrackUi.primaryLabel(track, 1))
        assertEquals("Commentary · AC3 · 5.1 · Default", TrackUi.detailLabel(track))
        // A title that just repeats the language is not shown twice.
        assertEquals("AAC · Stereo", TrackUi.detailLabel(audio("2", "en", "aac", 2, title = "English")))
        // Without a language, the title leads; without either, the position does.
        assertEquals("Signs & Songs", TrackUi.primaryLabel(sub("3", null, title = "Signs & Songs"), 2))
        assertEquals("Track 4", TrackUi.primaryLabel(sub("9", "und"), 4))
        assertEquals("PGS · Forced · SDH · External",
            TrackUi.detailLabel(sub("4", "en", "hdmv_pgs_subtitle", forced = true)
                .copy(hearingImpaired = true, external = true)))
        // Subtitles don't show channel counts; unplayable tracks say so.
        assertEquals("SRT", TrackUi.detailLabel(sub("5", "en").copy(channels = 2)))
        assertEquals("DTS · 5.1 · Can't play", TrackUi.detailLabel(audio("6", "en", "dts", 6, supported = false)))
    }

    @Test fun currentLabelNamesTheSelectedTrackOrOff() {
        assertEquals("off", TrackUi.currentLabel(listOf(sub("1", "en")), TrackKind.SUBTITLE))
        assertEquals("Japanese", TrackUi.currentLabel(listOf(audio("1", "en", "aac"), audio("2", "jpn", "aac", selected = true)), TrackKind.AUDIO))
    }

    @Test fun delayStepsAreBoundedAndReset() {
        assertEquals(100, TrackUi.stepDelay(0, TrackUi.DELAY_STEP_MS))
        assertEquals(-400, TrackUi.stepDelay(100, -TrackUi.DELAY_JUMP_MS))
        assertEquals(0, TrackUi.stepDelay(2_300, 0))
        assertEquals(TrackUi.MAX_DELAY_MS, TrackUi.stepDelay(TrackUi.MAX_DELAY_MS, TrackUi.DELAY_JUMP_MS))
        assertEquals(-TrackUi.MAX_DELAY_MS, TrackUi.stepDelay(-TrackUi.MAX_DELAY_MS, -TrackUi.DELAY_STEP_MS))
        assertEquals("0.0 s", TrackUi.delayLabel(0))
        assertEquals("+0.3 s", TrackUi.delayLabel(300))
        assertEquals("−1.5 s", TrackUi.delayLabel(-1_500))
    }

    @Test fun choicesFollowTheTrackAcrossEngines() {
        // Chosen in mpv (FFmpeg names, ISO 639-2), restored in Media3 (MIME types, BCP 47).
        val chosen = audio("2", "jpn", "ac3", 6)
        val media3 = listOf(
            audio("0:0:1", "en", "audio/ac3", 6, selected = true),
            audio("1:0:2", "ja", "audio/mp4a-latm", 2),
            audio("2:0:3", "ja", "audio/ac3", 6),
        )
        assertEquals("2:0:3", TrackUi.match(chosen, media3)?.id)
        // Another language is never a substitute.
        assertNull(TrackUi.match(audio("4", "fre", "ac3", 6), media3))
        // Unplayable candidates are skipped.
        assertEquals("1:0:2", TrackUi.match(chosen, media3.map { if (it.id == "2:0:3") it.copy(supported = false) else it })?.id)
        // A titled track without a language is matched by its title.
        val signs = sub("3", null, title = "Signs")
        assertEquals("1:0:9", TrackUi.match(signs, listOf(sub("0:0:8", null, title = "Full"), sub("1:0:9", null, title = "Signs")))?.id)
        // Forced and full subtitles in the same language are told apart.
        val full = sub("1", "en")
        val candidates = listOf(sub("a", "eng", forced = true), sub("b", "eng"))
        assertEquals("b", TrackUi.match(full, candidates)?.id)
    }

    @Test fun restoreOnlySendsChangesItCanHonour() {
        val tracks = TrackList(
            audio = listOf(audio("1", "eng", "ac3", selected = true), audio("2", "jpn", "ac3")),
            subtitles = listOf(sub("1", "eng", selected = true), sub("2", "jpn")),
        )
        assertEquals(emptyList<Pair<TrackKind, String?>>(), TrackUi.restore(null, null, tracks))
        assertEquals(listOf(TrackKind.AUDIO to "2", TrackKind.SUBTITLE to null),
            TrackUi.restore(TrackPick(audio("x", "ja", "audio/ac3")), TrackPick(null), tracks))
        // Already selected, or nothing to match: no action.
        assertEquals(emptyList<Pair<TrackKind, String?>>(),
            TrackUi.restore(TrackPick(audio("x", "en", "ac3")), TrackPick(sub("y", "kor")), tracks))
        assertEquals(listOf(TrackKind.SUBTITLE to "2"), TrackUi.restore(null, TrackPick(sub("y", "ja")), tracks))
        val off = tracks.copy(subtitles = tracks.subtitles.map { it.copy(selected = false) })
        assertEquals(emptyList<Pair<TrackKind, String?>>(), TrackUi.restore(null, TrackPick(null), off))
    }

    @Test fun selectionUpdatesOnlyTheChosenKind() {
        val tracks = TrackList(
            audio = listOf(audio("1", "en", "aac", selected = true), audio("2", "ja", "aac")),
            subtitles = listOf(sub("1", "en", selected = true)),
        )
        val audioSwitched = TrackUi.withSelection(tracks, TrackKind.AUDIO, "2")
        assertEquals(listOf(false, true), audioSwitched.audio.map { it.selected })
        assertEquals(listOf(true), audioSwitched.subtitles.map { it.selected })
        assertEquals(listOf(false), TrackUi.withSelection(tracks, TrackKind.SUBTITLE, null).subtitles.map { it.selected })
    }
}
