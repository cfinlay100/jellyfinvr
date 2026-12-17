import os
import tempfile
import time
import unittest
from pathlib import Path

import fixture

REPORT = '<testsuite name="dev.jellyfinvr.FixtureTest" tests="1" skipped="{}" failures="{}" errors="0"/>'


class FixtureTest(unittest.TestCase):
    def test_container_is_pinned_loopback_and_volume_free(self):
        args = fixture.docker_run_args("jvr-fixture-test")
        self.assertIn(fixture.IMAGE, args)
        self.assertIn("@sha256:", fixture.IMAGE)
        self.assertEqual(args[args.index("-p") + 1], "127.0.0.1::8096")
        self.assertEqual(args[args.index("--pull") + 1], "never")
        self.assertIn("--rm", args)
        self.assertFalse({"-v", "--volume", "--mount"} & set(args))

    def report(self, skipped=0, failures=0, age=0):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        path = Path(directory.name) / "report.xml"
        path.write_text(REPORT.format(skipped, failures))
        stamp = time.time() - age
        os.utime(path, (stamp, stamp))
        return path

    def test_passing_report_accepted(self):
        counts = fixture.check_results(self.report(), time.time() - 5)
        self.assertEqual(counts["tests"], 1)

    def test_skipped_failed_stale_or_missing_report_rejected(self):
        started = time.time() - 5
        for path in (self.report(skipped=1), self.report(failures=1),
                     self.report(age=60), Path("/nonexistent/report.xml")):
            with self.assertRaises(RuntimeError):
                fixture.check_results(path, started)


if __name__ == "__main__":
    unittest.main()
