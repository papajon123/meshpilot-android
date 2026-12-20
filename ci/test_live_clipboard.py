"""Only fixed labels enter the summary. Only complete observations count for acceptance."""
import importlib.util
import subprocess
from pathlib import Path
import unittest
from unittest.mock import MagicMock, patch

path = Path(__file__).parent / "live-acceptance" / "clipboard.py"
spec = importlib.util.spec_from_file_location("clipboard", path)
clip = importlib.util.module_from_spec(spec)
spec.loader.exec_module(clip)


class ClipboardComparisonTest(unittest.TestCase):
    def setUp(self):
        self.rows = {
            "headless-owner": ["timeout", "acknowledged", "unavailable"],
            "headless-viewer": ["timeout", "unconfirmed", "unavailable"],
            "x11-owner": ["exact", "acknowledged", "written"],
            "x11-viewer": ["exact", "denied", "original"],
        }
        case = f"INSTRUMENTATION_STATUS: class={clip.CLASS}\nINSTRUMENTATION_STATUS: test=x11Owner\n"
        self.output = (case + "INSTRUMENTATION_STATUS_CODE: 1\n"
                       "INSTRUMENTATION_STATUS: comparison=x11-owner read exact\n"
                       "INSTRUMENTATION_STATUS_CODE: 2\n"
                       "INSTRUMENTATION_STATUS: comparison=x11-owner write acknowledged\n"
                       "INSTRUMENTATION_STATUS_CODE: 2\n" + case + "INSTRUMENTATION_STATUS_CODE: 0\n"
                       "INSTRUMENTATION_CODE: -1\n")

    def test_require_complete_comparison(self):
        self.assertTrue(clip.accepted(self.rows))
        for case in self.rows:
            self.assertFalse(clip.accepted({key: value for key, value in self.rows.items() if key != case}))

    def test_ack_and_empty_or_missing_text_are_not_enough(self):
        for bad in ["empty", "missing", "different", "timeout", "failed", "rejected"]:
            row = [bad, "acknowledged", "written"]
            self.assertFalse(clip.accepted({**self.rows, "x11-owner": row}))
        for after in ["original", "different", "unavailable"]:
            row = ["exact", "acknowledged", after]
            self.assertFalse(clip.accepted({**self.rows, "x11-owner": row}))

    def test_view_only_write_must_be_denied_and_unchanged(self):
        for write in ["unconfirmed", "rejected", "acknowledged"]:
            row = ["exact", write, "original"]
            self.assertFalse(clip.accepted({**self.rows, "x11-viewer": row}))
        self.rows["x11-viewer"][2] = "written"
        self.assertFalse(clip.accepted(self.rows))

    def test_reject_skips_duplicates_unexpected_content_and_crashes(self):
        self.assertEqual(clip.parse(self.output, "x11-owner"), ["exact", "acknowledged"])
        for bad in [self.output.replace("CODE: 0", "CODE: -4"), self.output * 2,
                    self.output.replace("exact", "untrusted"), self.output.replace("x11Owner", "x11Viewer"),
                    self.output.replace("x11-owner", "x11-viewer"), self.output.split("INSTRUMENTATION_CODE")[0],
                    self.output + "INSTRUMENTATION_RESULT: shortMsg=crash"]:
            with self.assertRaises(RuntimeError):
                clip.parse(bad, "x11-owner")

    def test_only_fixed_failure_stages_leave_the_runner(self):
        prefix = "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: Live fixture step failed: "
        self.assertEqual(clip.failure_stage(prefix + "open pinned client (untrusted)"), "open pinned client")
        self.assertEqual(clip.failure_stage(prefix + "untrusted"), "no observation")
        self.assertEqual(clip.failure_stage("INSTRUMENTATION_RESULT: shortMsg=untrusted"), "runner failure")
        self.assertEqual(clip.failure_stage("INSTRUMENTATION_STATUS_CODE: -4"), "skipped")
        self.assertEqual(clip.failure_stage(self.output), "invalid instrumentation envelope")

    def test_failed_controls_are_not_evidence(self):
        for case in ("headless-viewer", "headless-owner"):
            for read, write in (("failed", "failed"), ("failed", "acknowledged"), ("timeout", "failed")):
                self.assertFalse(clip.accepted({**self.rows, case: [read, write, "unavailable"]}))

    def exercise(self, outputs=None, replies=None, control=None, setup=None, passes=False):
        channel = MagicMock()
        channel.__enter__.return_value = channel
        channel.recv.side_effect = replies or [b"R", b"S", b"R", b"W"]
        channel.getsockopt.return_value = clip.struct.pack("3i", 1, 123, 123)
        viewer = self.output.replace("Owner", "Viewer").replace("owner", "viewer").replace("acknowledged", "denied")
        owner_control = self.output.replace("x11", "headless").replace("exact", "timeout")
        viewer_control = owner_control.replace("Owner", "Viewer").replace("owner", "viewer")
        cases = [viewer_control, owner_control, viewer, self.output]
        for index, value in (outputs or {}).items():
            cases[index] = value(cases[index]) if callable(value) else value
        with (patch.dict(clip.os.environ, RUNNER_ENVIRONMENT="github-hosted", LIVE_SUITE="clipboard-x11"),
              patch.object(clip.socket, "socket") as listener, patch.object(clip.pwd, "getpwnam") as user,
              patch.object(clip.os, "chmod"), patch.object(clip, "control", side_effect=control),
              patch.object(clip.sp, "run", side_effect=setup), patch.object(clip.sp, "check_output", side_effect=[b"35", *cases]) as adb,
              patch.object(clip, "report") as report, patch("builtins.print")):
            user.return_value.pw_uid = 123
            listener.return_value.__enter__.return_value.accept.return_value = (channel, None)
            if passes:
                clip.compare("runner")
            else:
                with self.assertRaises((RuntimeError, OSError, subprocess.SubprocessError)):
                    clip.compare("runner")
        methods = [call.args[0][call.args[0].index("class") + 1] for call in adb.call_args_list[1:]]
        self.assertNotIn("untrusted", str(report.call_args_list))
        rows = [call.args[0] for call in report.call_args_list if call.args[0].startswith("| ")]
        self.assertEqual([line.split(" | ")[0] for line in rows],
                         ["| headless-viewer", "| headless-owner", "| x11-viewer", "| x11-owner"])
        started = [clip.CLASS + "#" + name for name in
                   ("headlessViewer", "headlessOwner", "x11Viewer", "x11Owner")]
        self.assertEqual(methods, started[:len(methods)])
        return rows, len(methods)

    def test_synthetic_complete_comparison(self):
        self.assertEqual(self.exercise(passes=True)[1], 4)

    def test_completed_write_failure_retains_read_and_independent_result(self):
        def failed_write(output):
            start, end = output.split("INSTRUMENTATION_STATUS: comparison=x11-viewer write denied\n"
                                      "INSTRUMENTATION_STATUS_CODE: 2\n")
            return (start + "INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: Live fixture step failed: "
                    "write clipboard (untrusted)\n" + end.replace("CODE: 0", "CODE: -2"))
        rows, calls = self.exercise({2: failed_write})
        self.assertEqual(calls, 4)
        self.assertIn("exact | unknown | original", rows[2])
        self.assertIn("write clipboard", rows[2])
        self.assertIn("exact | acknowledged | written", rows[3])

    def test_adb_failure_stops_and_keeps_partial_output(self):
        def timeout(output):
            partial = output.split("INSTRUMENTATION_STATUS: comparison=headless-owner write")[0]
            return subprocess.TimeoutExpired("untrusted", 100, output=partial.encode() + b"untrusted\xff")
        for failure, expected in [(timeout, "timeout | unknown"),
                                  (lambda out: subprocess.CalledProcessError(1, "untrusted", output=out),
                                   "timeout | acknowledged"), (OSError("untrusted"), "unknown | unknown")]:
            rows, calls = self.exercise({1: failure})
            self.assertEqual(calls, 2)
            self.assertIn("timeout | acknowledged", rows[0])
            self.assertIn(expected, rows[1])
            self.assertIn("adb", rows[1])
            self.assertIn("skipped", rows[2])
            self.assertIn("skipped", rows[3])

    def test_xclip_loss_before_or_after_android(self):
        rows, calls = self.exercise(replies=[b""])
        self.assertEqual(calls, 2)
        self.assertIn("unavailable | skipped | skipped", rows[2])
        for failure in (b"", TimeoutError("untrusted")):
            rows, calls = self.exercise(replies=[b"R", failure])
            self.assertEqual(calls, 3)
            self.assertIn("exact | denied | unavailable", rows[2])
            self.assertIn("skipped", rows[3])

    def test_unverified_completion_or_control_stops_requests(self):
        for reason in ("untrusted", self.output, self.output.replace("CODE: 0", "CODE: -2")):
            self.assertEqual(self.exercise({0: reason})[1], 1)
        rows, calls = self.exercise(control=[None, RuntimeError("untrusted")])
        self.assertEqual(calls, 1)
        self.assertIn("timeout | acknowledged", rows[0])
        self.assertIn("skipped", rows[1])

    def test_setup_failure_reports_unavailable_and_skipped_separately(self):
        rows, calls = self.exercise(setup=[None, subprocess.TimeoutExpired("untrusted", 240)])
        self.assertEqual(calls, 2)
        self.assertIn("desktop unavailable", rows[2])
        self.assertIn("skipped | skipped", rows[3])

    def test_observations_are_independent_but_never_accepted_alone(self):
        for bad in [self.output.replace("read exact", "read untrusted"),
                    self.output.replace("read exact", "read exact\nINSTRUMENTATION_STATUS: comparison=x11-owner read failed")]:
            self.assertEqual(clip.observations(bad, "x11-owner"), ["unknown", "acknowledged"])
            with self.assertRaises(RuntimeError):
                clip.parse(bad, "x11-owner")
