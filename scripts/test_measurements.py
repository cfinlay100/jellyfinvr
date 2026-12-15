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
