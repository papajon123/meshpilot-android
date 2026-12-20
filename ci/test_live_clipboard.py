"""Only fixed, complete clipboard observations can enter the job summary."""
import importlib.util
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
                       "INSTRUMENTATION_STATUS: comparison=x11-owner exact acknowledged\n"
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

    def test_incomplete_control_keeps_other_cases_and_fails_comparison(self):
        channel = MagicMock()
        channel.__enter__.return_value = channel
        channel.recv.side_effect = [b"R", b"S", b"R", b"W"]
        channel.getsockopt.return_value = clip.struct.pack("3i", 1, 123, 123)
        viewer = self.output.replace("Owner", "Viewer").replace("owner", "viewer").replace("acknowledged", "denied")
        control = self.output.replace("x11", "headless").replace("exact", "timeout")
        with (patch.dict(clip.os.environ, RUNNER_ENVIRONMENT="github-hosted", LIVE_SUITE="clipboard-x11"),
              patch.object(clip.socket, "socket") as listener, patch.object(clip.pwd, "getpwnam") as user,
              patch.object(clip.os, "chmod"), patch.object(clip, "control"), patch.object(clip.sp, "run"),
              patch.object(clip.sp, "check_output", side_effect=[b"35", "untrusted", control, viewer, self.output]) as adb,
              patch.object(clip, "report") as report, patch("builtins.print")):
            user.return_value.pw_uid = 123
            listener.return_value.__enter__.return_value.accept.return_value = (channel, None)
            with self.assertRaisesRegex(RuntimeError, "incomplete Android observations"):
                clip.compare("runner")
        methods = [call.args[0][call.args[0].index("class") + 1] for call in adb.call_args_list[1:]]
        self.assertEqual(methods, [clip.CLASS + "#" + method for method in
                                   ("headlessViewer", "headlessOwner", "x11Viewer", "x11Owner")])
        self.assertNotIn("untrusted", str(report.call_args_list))
