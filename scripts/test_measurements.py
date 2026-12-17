import unittest
from measurements import describe


class MeasurementsTest(unittest.TestCase):
    def test_unknown_and_unfinished_are_explicit(self):
        result = describe({"engine": "mpv", "origin": "lab", "wall_ms": 5000, "end": None})
        self.assertIn("unfinished", result)
        self.assertIn("video drops ?", result)
        self.assertIn("peak A/V ?", result)

    def test_frame_fraction_is_not_a_pass_verdict(self):
        result = describe({"engine": "media3", "origin": "lab", "wall_ms": 30000,
                           "end": "ended", "dropped_video_buffers": 1, "rendered_video_buffers": 999,
                           "peak_abs_av_offset_ms": 0})
        self.assertIn("0.100%", result)
        self.assertIn("peak A/V 0 ms", result)
        self.assertNotIn("pass", result)

    def test_benchmark_uses_play_time_and_strict_drop_threshold(self):
        from measurements import benchmark
        run = dict(end="closed", phase_ms={"playing": 1800000}, pause_events=0, seek_events=0,
                   rebuffer_events=0, dropped_video_buffers=1, rendered_video_buffers=999,
                   peak_abs_av_offset_ms=40, av_samples=300, peak_thermal_status=0,
                   device_start={"battery_percent": 80}, device_last={"battery_percent": 62})
        metrics = benchmark(run)
        self.assertTrue(metrics["continuous_30min"])
        self.assertFalse(metrics["drops_below_0.1_percent"])
        self.assertTrue(metrics["sampled_clock_within_40ms"])
        self.assertEqual(18, metrics["battery_points_used"])
        for change in [dict(end=None), dict(pause_events=1), dict(seek_events=1), dict(rebuffer_events=1),
                       dict(phase_ms={"playing":1799999})]:
            self.assertFalse(benchmark({**run, **change})["continuous_30min"])

    def test_missing_measurements_stay_unknown(self):
        from measurements import benchmark
        self.assertTrue(all(value is None for value in benchmark({}).values()))
        self.assertIsNone(benchmark({"peak_abs_av_offset_ms": 0})["sampled_clock_within_40ms"])
