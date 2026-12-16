package dev.jellyfinvr

import android.media.MediaFormat
import androidx.media3.common.C
import org.junit.Assert.*
import org.junit.Test

class PlaybackDiagnosticsTest {
    private val pq = VideoColor.Transfer.PQ
    private val sdr = VideoColor.Transfer.SDR
    private val bt709 = VideoColor.Primaries.BT709
    private val bt2020 = VideoColor.Primaries.BT2020

    @Test fun colourSignalsMapToFixedNamesAndUnsetIsUnknown() {
        assertEquals(pq, VideoColor.media3Transfer(C.COLOR_TRANSFER_ST2084))
        assertEquals(VideoColor.Transfer.HLG, VideoColor.media3Transfer(C.COLOR_TRANSFER_HLG))
        assertEquals(sdr, VideoColor.media3Transfer(C.COLOR_TRANSFER_SDR))
        assertNull(VideoColor.media3Transfer(-1))
        assertNull(VideoColor.media3Transfer(null))
        assertEquals(bt2020, VideoColor.media3Primaries(C.COLOR_SPACE_BT2020))
        assertEquals(sdr, VideoColor.codecTransfer(MediaFormat.COLOR_TRANSFER_SDR_VIDEO))
        assertEquals(pq, VideoColor.codecTransfer(MediaFormat.COLOR_TRANSFER_ST2084))
        assertNull(VideoColor.codecTransfer(null))
        assertEquals(VideoColor.Primaries.BT601, VideoColor.codecPrimaries(MediaFormat.COLOR_STANDARD_BT601_NTSC))
        assertEquals(sdr, VideoColor.mpvTransfer("bt.1886"))
        assertEquals(pq, VideoColor.mpvTransfer("pq"))
        assertEquals(VideoColor.Transfer.OTHER, VideoColor.mpvTransfer("v-log"))
        assertNull(VideoColor.mpvTransfer("auto"))
        assertEquals(bt2020, VideoColor.mpvPrimaries("bt.2020"))
        assertEquals(VideoColor.Primaries.BT601, VideoColor.mpvPrimaries("bt.601-625"))
    }

    @Test fun dolbyVisionProfilesComeFromCodecsStrings() {
        assertEquals(8, DolbyVision.profile("dvhe.08.06"))
        assertEquals(5, DolbyVision.profile("dvh1.05.06"))
        assertEquals(9, DolbyVision.profile("dvav.09.05"))
        assertEquals(10, DolbyVision.profile("dav1.10.09"))
        assertEquals(7, DolbyVision.profile("hvc1.2.4.L153.B0, dvhe.07.06"))
        assertNull(DolbyVision.profile("hvc1.2.4.L153.B0"))
        assertNull(DolbyVision.profile(null))
        assertNull(DolbyVision.profile("dvhex.08"))
    }

    @Test fun onlyCompatibleBaseLayersAreSafeWithoutDolbyVision() {
        for (profile in listOf(1, 3, 5)) assertFalse(DolbyVision.hasCompatibleBaseLayer(profile, pq))
        for (profile in listOf(4, 7, 8, 9)) assertTrue(DolbyVision.hasCompatibleBaseLayer(profile, null))
        assertTrue(DolbyVision.hasCompatibleBaseLayer(10, pq))
        assertFalse(DolbyVision.hasCompatibleBaseLayer(10, null))
        assertFalse(DolbyVision.hasCompatibleBaseLayer(10, VideoColor.Transfer.OTHER))
    }

    @Test fun mappingVerdictsPreventDoubleMappingAndFlagUnmappedHdr() {
        assertNull(HdrMapping.of(null, sdr, bt709))
        assertEquals(HdrMapping.NOT_NEEDED, HdrMapping.of(sdr, sdr, bt709))
        assertEquals(HdrMapping.NOT_NEEDED, HdrMapping.of(sdr, null, null))
        assertEquals(HdrMapping.MAPPED, HdrMapping.of(pq, sdr, bt709))
        assertEquals(HdrMapping.MAPPED, HdrMapping.of(VideoColor.Transfer.HLG, sdr, null))
        assertEquals(HdrMapping.MAPPED_WIDE_GAMUT, HdrMapping.of(pq, sdr, bt2020))
        assertEquals(HdrMapping.UNMAPPED, HdrMapping.of(pq, pq, bt2020))
        assertEquals(HdrMapping.UNVERIFIED, HdrMapping.of(pq, null, null))
    }

    @Test fun colourLineSaysWhatHappened() {
        assertEquals("colour PQ BT.2020 → SDR BT.709 by decoder",
            HdrMapping.describe(pq, bt2020, null, sdr, bt709, "decoder"))
        assertEquals("colour Dolby Vision 8 base layer · PQ BT.2020 → SDR BT.709 by mpv",
            HdrMapping.describe(pq, bt2020, 8, sdr, bt709, "mpv"))
        assertEquals("colour Dolby Vision 5, no compatible base layer · unsignalled",
            HdrMapping.describe(null, null, 5, null, null, "decoder"))
        assertEquals("colour SDR BT.709 · no mapping needed", HdrMapping.describe(sdr, bt709, null, null, null, "decoder"))
        assertTrue(HdrMapping.describe(pq, bt2020, null, pq, bt2020, "decoder").endsWith("unmapped; use Compatibility"))
        assertTrue(HdrMapping.describe(pq, bt2020, null, null, null, "decoder").endsWith("output unreported"))
    }

    @Test fun codecsAndAudioOutputUseFixedTokens() {
        assertEquals("hevc", MediaNames.codec("video/hevc"))
        assertEquals("hevc", MediaNames.codec("hevc"))
        assertEquals("dolby_vision", MediaNames.codec("video/dolby-vision"))
        assertEquals("eac3", MediaNames.codec("audio/eac3-joc"))
        assertEquals("truehd", MediaNames.codec("audio/true-hd"))
        assertEquals("dts", MediaNames.codec("dca"))
        assertEquals("pcm", MediaNames.codec("pcm_s24le"))
        assertEquals("other", MediaNames.codec("Some Title.mkv"))
        assertNull(MediaNames.codec(" "))
        assertEquals("pcm_16", MediaNames.media3Encoding(C.ENCODING_PCM_16BIT))
        assertEquals("pcm_float", MediaNames.media3Encoding(C.ENCODING_PCM_FLOAT))
        assertEquals("passthrough", MediaNames.media3Encoding(C.ENCODING_E_AC3))
        assertEquals("offload", MediaNames.media3Encoding(C.ENCODING_AAC_LC, offload = true))
        assertEquals("other", MediaNames.media3Encoding(C.ENCODING_INVALID))
        assertEquals("pcm_float", MediaNames.mpvEncoding("floatp"))
        assertEquals("passthrough", MediaNames.mpvEncoding("spdif-eac3"))
        assertNull(MediaNames.mpvEncoding(null))
        assertEquals("PCM 16-bit", MediaNames.encodingLabel("pcm_16"))
        assertEquals("PCM float", MediaNames.encodingLabel("pcm_float"))
        assertEquals("passthrough", MediaNames.encodingLabel("passthrough"))
        assertEquals("?", MediaNames.encodingLabel(null))
    }

    @Test fun frameRateLabels() {
        assertEquals("23.976 fps", fpsLabel(24000f / 1001))
        assertEquals("24 fps", fpsLabel(24f))
        assertEquals("— fps", fpsLabel(null))
    }

    @Test fun mpvDolbyVisionProfileComesFromTheSelectedVideoTrack() {
        val entries = listOf(
            mapOf("type" to "video", "selected" to false, "dolby-vision-profile" to 5L),
            mapOf("type" to "video", "selected" to true, "dolby-vision-profile" to 8L),
            mapOf("type" to "audio", "selected" to true),
        )
        assertEquals(8, mpvDolbyVisionProfile(entries))
        assertNull(mpvDolbyVisionProfile(listOf(mapOf("type" to "video", "selected" to true))))
        assertNull(mpvDolbyVisionProfile(listOf(mapOf("type" to "video", "selected" to true, "dolby-vision-profile" to 0L))))
        assertNull(mpvDolbyVisionProfile(emptyList()))
    }

    @Test fun enginesWithoutFrameRatesKeepTheDefaultNoOp() {
        val engine = object : Engine {
            override var onAspect: (Float) -> Unit = {}
            override var onTime: (Long, Long, Boolean) -> Unit = { _, _, _ -> }
            override var onEnded: () -> Unit = {}
            override var onFailed: (PlaybackFailure) -> Unit = {}
            override var onTracks: (TrackList) -> Unit = {}
            override val canDelaySubtitles = false
            override fun play(uri: android.net.Uri, surface: android.view.Surface) = Unit
            override fun playFrom(uri: android.net.Uri, surface: android.view.Surface, startMs: Long, reporter: ProgressReporter?) = Unit
            override fun toggle() = Unit
            override fun seekBy(seconds: Int) = Unit
            override fun seekTo(positionMs: Long) = Unit
            override fun setSpeed(speed: Float) = Unit
            override fun selectTrack(kind: TrackKind, id: String?) = Unit
            override fun setSubtitleDelay(delayMs: Long) = Unit
            override fun pause() = Unit
            override fun close() = Unit
        }
        var called = false
        engine.onFrameRate = { called = true }
        engine.onFrameRate(24f)
        assertFalse(called)
    }
}
