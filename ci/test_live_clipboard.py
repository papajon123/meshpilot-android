"""Only fixed, complete clipboard observations can enter the job summary."""
import importlib.util
from pathlib import Path
import unittest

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
