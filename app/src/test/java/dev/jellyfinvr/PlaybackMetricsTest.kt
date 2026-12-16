package dev.jellyfinvr

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.UUID

class PlaybackMetricsTest {
    @get:Rule val temporary = TemporaryFolder()
    private var now = 0L

    private fun metrics(kind: PlaybackMetrics.Kind = PlaybackMetrics.Kind.MEDIA3) =
        PlaybackMetrics(kind, PlaybackMetrics.Origin.LAB, { now })

    @Test fun separatesStartupPauseSeekAndRebufferWallTime() {
        val run = metrics()
        run.state(false, true, false)
        now = 1_000
        run.ready()
        run.state(false, false, false)
        now = 2_000
        run.state(true, true, false)
        now = 3_000
        run.seek()
        run.state(true, true, true)
        now = 4_000
        run.state(false, true, true)
        now = 5_000
        run.state(false, true, false)
        now = 6_500
        run.state(false, false, false)
        now = 7_000
        run.finish(PlaybackMetrics.End.ENDED)
        val summary = run.snapshot()
        assertEquals(7_000, summary.getLong("wall_ms"))
        assertEquals(1_000, summary.getLong("ready_ms"))
        assertEquals(1, summary.getInt("pause_events"))
        assertEquals(1, summary.getInt("seek_events"))
        assertEquals(1, summary.getInt("rebuffer_events"))
        val phases = summary.getJSONObject("phase_ms")
        assertEquals(1_000, phases.getLong("startup"))
        assertEquals(1_500, phases.getLong("playing"))
        assertEquals(2_000, phases.getLong("paused"))
        assertEquals(1_000, phases.getLong("seeking"))
        assertEquals(1_500, phases.getLong("rebuffering"))
        assertEquals(summary.getLong("wall_ms"), phases.keys().asSequence().sumOf { phases.getLong(it) })
    }

    @Test fun startupAndRepeatedBufferSamplesDoNotInflateRebuffers() {
        val run = metrics()
        repeat(4) { now += 1_000; run.state(false, true, false) }
        assertEquals(0, run.rebufferEvents)
        run.ready()
        run.state(false, false, false)
        repeat(4) { now += 1_000; run.state(false, true, false) }
        assertEquals(1, run.rebufferEvents)
    }

    @Test fun unavailableStateIsUnknownAndNeverCountedAsPlaying() {
        val run = metrics(PlaybackMetrics.Kind.MPV)
        run.ready()
        run.state(null, null, null)
        now = 1_000
        run.finish(PlaybackMetrics.End.CLOSED)
        val summary = run.snapshot()
        assertEquals(1_000, summary.getJSONObject("phase_ms").getLong("unknown"))
        assertEquals(0, summary.getJSONObject("phase_ms").getLong("playing"))
        assertEquals("sampled_1s", summary.getString("state_timing"))
        assertEquals("file_loaded", summary.getString("ready_signal"))
        assertTrue(summary.isNull("first_frame_ms"))
    }

    @Test fun unobservedCountersAndSyncStayExplicitlyUnknown() {
        val summary = metrics().snapshot()
        for (key in listOf("dropped_video_buffers", "rendered_video_buffers", "decoder_dropped_frames",
            "peak_abs_av_offset_ms", "hwdec_last", "audio_output_channels_last", "display_aspect_last",
            "video_frame_rate_last", "video_frame_rate_signal", "hdr_mapping_last", "dolby_vision_profile_last",
            "audio_output_encoding_last", "skipped_video_buffers", "vo_delayed_frames", "paced_frame_intervals",
            "frame_interval_rms_deviation_ms")) {
            assertTrue(key, summary.has(key) && summary.isNull(key))
        }
        assertEquals(0, summary.getInt("av_samples"))
        assertTrue(summary.getJSONObject("device_start").isNull("thermal_status"))
    }

    @Test fun counterBaselinesAndRendererResetsKeepOnlyThisRun() {
        val run = metrics()
        run.video(100, null, 1_000, baseline = true)
        run.video(110, null, 1_100)
        run.video(2, null, 5)
        run.video(5, null, 10)
        run.video(-1, null, null)
        val summary = run.snapshot()
        assertEquals(15, summary.getLong("dropped_video_buffers"))
        assertEquals(110, summary.getLong("rendered_video_buffers"))
        assertTrue(summary.isNull("decoder_dropped_frames"))
    }

    @Test fun peakSyncIsAbsoluteFiniteAndHasAnObservationCount() {
        val run = metrics(PlaybackMetrics.Kind.MPV)
        listOf(null, 8.0, -40.0, 20.0, Double.NaN, Double.POSITIVE_INFINITY).forEach { run.sample(it) }
        val summary = run.snapshot()
        assertEquals(40.0, summary.getDouble("peak_abs_av_offset_ms"), 0.001)
        assertEquals(3, summary.getInt("av_samples"))
        assertEquals(6, summary.getInt("samples"))
    }

    @Test fun finalSnapshotIsFrozenAndOnlyWrittenOnce() {
        val saved = mutableListOf<String>()
        val run = PlaybackMetrics(PlaybackMetrics.Kind.MEDIA3, PlaybackMetrics.Origin.LIBRARY, { now }, persist = saved::add)
        now = 1_000
        run.firstFrame()
        now = 2_000
        run.finish(PlaybackMetrics.End.ERROR)
        val frozen = run.snapshot().toString()
        now = 20_000
        run.finish(PlaybackMetrics.End.CLOSED)
        run.ready()
        run.seek()
        run.state(false, true, false)
        run.sample(100.0)
        assertEquals(frozen, run.snapshot().toString())
        assertEquals(2, saved.size)
        assertEquals("error", JSONObject(saved.last()).getString("end"))
        assertEquals("library", JSONObject(saved.last()).getString("origin"))
    }

    @Test fun checkpointsAreThrottledAndEnvironmentKeepsStartLastAndPeak() {
        val saved = mutableListOf<String>()
        var device = PlaybackMetrics.DeviceSample(1, 90.0, 30.0)
        val run = PlaybackMetrics(PlaybackMetrics.Kind.MEDIA3, PlaybackMetrics.Origin.LAB, { now }, { device }, saved::add)
        for (second in 1..4) { now = second * 1_000L; run.sample() }
        assertEquals(1, saved.size)
        device = PlaybackMetrics.DeviceSample(4, 85.0, 35.0)
        now = 5_000
        run.sample()
        assertEquals(2, saved.size)
        device = PlaybackMetrics.DeviceSample(2, 84.0, 34.0)
        now = 6_000
        run.finish(PlaybackMetrics.End.CLOSED)
        val summary = JSONObject(saved.last())
        assertEquals(90.0, summary.getJSONObject("device_start").getDouble("battery_percent"), 0.01)
        assertEquals(84.0, summary.getJSONObject("device_last").getDouble("battery_percent"), 0.01)
        assertEquals(4, summary.getInt("peak_thermal_status"))
    }

    @Test fun environmentAndStorageFailureCannotBreakPlayback() {
        val run = PlaybackMetrics(PlaybackMetrics.Kind.MPV, PlaybackMetrics.Origin.LAB, { now },
            environment = { error("device unavailable") }, persist = { error("storage unavailable") })
        now = 5_000
        run.sample()
        run.finish(PlaybackMetrics.End.CLOSED)
        assertTrue(run.snapshot().getJSONObject("device_last").isNull("thermal_status"))
    }

    @Test fun aspectUsesPixelShapeAndUnappliedRotationAndRejectsUnknowns() {
        assertEquals(4f / 3, PlaybackMetrics.displayAspect(720, 576, 16f / 15)!!, 0.001f)
        assertEquals(16f / 9, PlaybackMetrics.displayAspect(720, 576, 64f / 45)!!, 0.001f)
        assertEquals(9f / 16, PlaybackMetrics.displayAspect(1920, 1080, 1f, 90)!!, 0.001f)
        assertNull(PlaybackMetrics.displayAspect(0, 1080, 1f))
        assertNull(PlaybackMetrics.displayAspect(1920, 1080, Float.NaN))
        assertNull(PlaybackMetrics.displayAspect(1920, 1080, 0f))
    }

    @Test fun writerKeepsTwelveRunsAndRecoversOrphanTemporaryFiles() {
        val directory = temporary.newFolder()
        File(directory, "orphan.tmp").writeText("partial")
        val ids = (1..20).map { UUID.randomUUID().toString() }
        ids.forEachIndexed { index, id ->
            PlaybackMetrics.writeSummary(directory, id, "{}")
            File(directory, "$id.json").setLastModified((index + 1) * 1_000L)
        }
        assertEquals(ids.takeLast(12).map { "$it.json" }.toSet(), directory.list()!!.toSet())
        val last = ids.last()
        PlaybackMetrics.writeSummary(directory, last, "{\"schema\":1}")
        assertEquals(12, directory.list()!!.size)
        assertEquals(1, JSONObject(File(directory, "$last.json").readText()).getInt("schema"))
    }

    @Test fun summaryHasOnlyFixedMeasurementFieldsAndNoSourceOrExceptionData() {
        val run = metrics()
        run.audio(-1, 2, 48_000)
        run.hardware(PlaybackMetrics.Hardware.MEDIACODEC)
        run.sample(Double.NaN)
        run.finish(PlaybackMetrics.End.ERROR)
        val summary = run.snapshot()
        assertEquals(setOf("schema", "engine", "origin", "end", "wall_ms", "ready_ms", "ready_signal", "first_frame_ms",
            "phase_ms", "pause_events", "seek_events", "rebuffer_events", "state_timing", "samples", "av_samples",
            "peak_abs_av_offset_ms", "dropped_video_buffers", "decoder_dropped_frames", "rendered_video_buffers",
            "hwdec_last", "audio_source_channels_last", "audio_output_channels_last", "audio_output_sample_rate_last",
            "display_aspect_last", "device_start", "device_last", "peak_thermal_status",
            "video_codec_last", "video_width_last", "video_height_last", "video_frame_rate_last", "video_frame_rate_signal",
            "video_source_transfer_last", "video_source_primaries_last", "video_output_transfer_last",
            "video_output_primaries_last", "dolby_vision_profile_last", "hdr_mapping_last", "audio_source_codec_last",
            "audio_output_encoding_last", "skipped_video_buffers", "max_consecutive_dropped_buffers", "vo_delayed_frames",
            "mistimed_frames", "paced_frame_intervals", "frame_interval_rms_deviation_ms", "long_frame_intervals"),
            summary.keys().asSequence().toSet())
        assertEquals(1, summary.getInt("schema"))
        assertTrue(summary.isNull("audio_source_channels_last"))
        assertEquals(2, summary.getInt("audio_output_channels_last"))
    }

    @Test fun videoDiagnosticsKeepFixedValuesAndRejectNonsense() {
        val run = metrics()
        run.videoFormat("hevc", 3840, 2160)
        run.videoFormat(null, 0, 99_999)
        run.frameRate(23.976f, measured = false)
        run.frameRate(Float.NaN, measured = true)
        run.colour(VideoColor.Transfer.PQ, VideoColor.Primaries.BT2020, 8, null, null)
        assertEquals("unverified", run.snapshot().getString("hdr_mapping_last"))
        run.colour(null, null, 99, VideoColor.Transfer.SDR, VideoColor.Primaries.BT709)
        run.audioFormat("truehd", "pcm_float")
        val summary = run.snapshot()
        assertEquals("hevc", summary.getString("video_codec_last"))
        assertEquals(3840, summary.getInt("video_width_last"))
        assertEquals(2160, summary.getInt("video_height_last"))
        assertEquals(23.976, summary.getDouble("video_frame_rate_last"), 0.0)
        assertEquals("stream", summary.getString("video_frame_rate_signal"))
        assertEquals("pq", summary.getString("video_source_transfer_last"))
        assertEquals("bt2020", summary.getString("video_source_primaries_last"))
        assertEquals("sdr", summary.getString("video_output_transfer_last"))
        assertEquals("bt709", summary.getString("video_output_primaries_last"))
        assertEquals(8, summary.getInt("dolby_vision_profile_last"))
        assertEquals("mapped", summary.getString("hdr_mapping_last"))
        assertEquals("truehd", summary.getString("audio_source_codec_last"))
        assertEquals("pcm_float", summary.getString("audio_output_encoding_last"))
    }

    @Test fun measuredFrameRateIsLabelledAndPacingKeepsTheLatestRunTotals() {
        val run = metrics(PlaybackMetrics.Kind.MPV)
        run.frameRate(25f, measured = true)
        run.pacing(3, FramePacing.Snapshot(100, 4.8123, 2))
        run.pacing(1, FramePacing.Snapshot(0, null, 0))
        run.video(10, null, 100, baseline = true, skipped = 4)
        run.video(12, null, 150, skipped = 7)
        run.presentation(2, null)
        run.presentation(5, null)
        val summary = run.snapshot()
        assertEquals("frame_timestamps", summary.getString("video_frame_rate_signal"))
        assertEquals(3, summary.getInt("max_consecutive_dropped_buffers"))
        assertEquals(100, summary.getLong("paced_frame_intervals"))
        assertEquals(4.81, summary.getDouble("frame_interval_rms_deviation_ms"), 0.0)
        assertEquals(2, summary.getLong("long_frame_intervals"))
        assertEquals(3, summary.getLong("skipped_video_buffers"))
        assertEquals(5, summary.getLong("vo_delayed_frames"))
        assertTrue(summary.isNull("mistimed_frames"))
    }
}
