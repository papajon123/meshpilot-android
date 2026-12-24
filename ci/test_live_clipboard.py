"""Only fixed labels enter the summary. Only complete observations count for acceptance."""
import importlib.util
import os
import threading
import subprocess
import tempfile
from pathlib import Path
import unittest
from unittest.mock import MagicMock, patch

path = Path(__file__).parent / "live-acceptance" / "clipboard.py"
spec = importlib.util.spec_from_file_location("clipboard", path)
clip = importlib.util.module_from_spec(spec)
spec.loader.exec_module(clip)
spec = importlib.util.spec_from_file_location("fixture_service", path.with_name("fixture_service.py"))
fixture = importlib.util.module_from_spec(spec)
spec.loader.exec_module(fixture)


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
        self.desktop = self.output
        self.decision = ("INSTRUMENTATION_STATUS: comparison=x11-owner decision no-stop no-stop no-gap-seen queued\n"
                         "INSTRUMENTATION_STATUS_CODE: 2\n")
        write = "INSTRUMENTATION_STATUS: comparison=x11-owner write"
        self.output = self.output.replace(write, self.decision + write)
        viewer = self.output.replace("Owner", "Viewer").replace("owner", "viewer").replace("acknowledged", "denied")
        owner_control = self.output.replace("x11", "headless").replace("exact", "timeout")
        viewer_control = owner_control.replace("Owner", "Viewer").replace("owner", "viewer")
        self.cases = [viewer_control, owner_control, viewer, self.output]

    def test_desktop_requires_matching_frame_and_independent_field_readback(self):
        queued = (self.desktop.replace(clip.CLASS, clip.DESKTOP_CLASS)
                  .replace("read exact", "desktop frame").replace("write acknowledged", "desktop queued"))
        output = queued.replace("desktop queued\n", "desktop queued\nINSTRUMENTATION_STATUS_CODE: 2\n"
                                "INSTRUMENTATION_STATUS: comparison=x11-owner desktop matched\n")
        for raw, reply, passed in [
            (queued, b"M", False), (output.replace("desktop matched", "desktop timeout"), b"M", False),
            (output.replace("desktop matched", "desktop disconnected"), b"M", False),
            (output, b"M", True), (output, b"E", False), (output, b"O", False),
            (output, b"", False), (output * 2, b"M", False), (self.output, b"M", False),
            (output.replace("CODE: 0", "CODE: -2"), b"M", False),
            (output.replace("desktop frame", "untrusted"), b"M", False),
            (output.replace("desktop queued", "untrusted"), b"M", False),
        ]:
            channel = MagicMock()
            channel.recv.side_effect = [b"R", clip.FIELD.pack(b"K", reply, 12, 12, 0, 0) if reply else b""]
            with (patch.object(clip, "TRIALS", {b"K": clip.TRIALS[b"K"]}),
                  patch.object(clip.sp, "check_output", return_value=raw) as adb,
                  patch.object(clip, "report") as report):
                if passed:
                    clip.check_desktop("runner", channel)
                    self.assertIn("X11 field matched", str(report.call_args_list))
                else:
                    with self.assertRaises(RuntimeError):
                        clip.check_desktop("runner", channel)
                self.assertNotIn("untrusted", str(report.call_args_list))
                adb.assert_called_once()

    def test_isolated_controls_continue_after_failed_delivery(self):
        for failed in [None, "inject", "local", "reference", "android", "focus", "readback"]:
            channel = MagicMock()
            replies = []
            for tag, (_, _, marker) in clip.TRIALS.items():
                replies.append(b"F" if tag == b"L" and failed == "inject" else b"R")
                result = b"O" if tag == b"R" and failed == "readback" else b"M"
                lost = int(tag == b"K" and failed == "focus")
                count = 0 if tag == b"L" and failed == "local" else len(marker)
                data = clip.FIELD.pack(tag, result, count, count, lost, lost)
                replies.extend([data[:3], data[3:]])
            channel.recv.side_effect = replies
            with (self.subTest(failed=failed), patch.object(clip, "report") as report,
                  patch.object(clip, "android_input", return_value=failed != "android") as android,
                  patch.object(clip, "reference_input", return_value=failed != "reference") as reference):
                if failed:
                    with self.assertRaisesRegex(RuntimeError, "delivery not verified"):
                        clip.check_desktop("runner", channel)
                else:
                    clip.check_desktop("runner", channel)
                modes = ["desktop", "unicode", "keys"]
                self.assertEqual([call.args[1] for call in android.call_args_list], modes)
                self.assertEqual([call.args[0] for call in reference.call_args_list], modes)
                results = [call.args[0] for call in report.call_args_list if call.args[0].startswith("Result ·")]
                self.assertEqual(len(results), len(clip.TRIALS))
                self.assertEqual(all(line.endswith("PASS") for line in results), failed is None)
                for _, _, marker in clip.TRIALS.values():
                    self.assertNotIn(marker, str(report.call_args_list))

    def test_late_reference_input_in_new_android_field_cannot_signal_or_match(self):
        for first, second in [(b"R", b"K"), (b"B", b"U"), (b"C", b"P")]:
            previous, expected = (clip.TRIALS[tag][2] for tag in (first, second))
            with self.subTest(mode=clip.TRIALS[second][1]), tempfile.TemporaryDirectory() as root:
                self.assertEqual(len(previous), len(expected))
                for a, b in zip(previous, expected):
                    self.assertEqual((a.isascii(), a.islower(), a.isdigit()),
                                     (b.isascii(), b.islower(), b.isdigit()))
                pipe = Path(root) / "reply"
                os.mkfifo(pipe)
                value = MagicMock()
                with pipe.open("r+b", buffering=0) as reader:
                    clip.watch_field(value, lambda: True, pipe, expected)
                    changed = value.trace_add.call_args.args[1]
                    value.get.return_value = previous
                    changed()
                    self.assertFalse(fixture.wait_for_field(reader, 0)["matched"])
                    self.assertNotEqual(previous, expected)
                    value.get.return_value = expected
                    changed()
                    self.assertTrue(fixture.wait_for_field(reader, 0)["matched"])

    def test_pre_send_check_refuses_dirty_unfocused_or_refocused_entry(self):
        for text, focus, lost, ready in [("", True, 0, True), ("late", True, 0, False),
                                         ("", False, 1, False), ("", True, 1, False)]:
            with self.subTest(ready=ready, focus=focus, lost=lost), tempfile.TemporaryDirectory() as root:
                pipe = Path(root) / "reply"
                request = Path(root) / "ready"
                os.mkfifo(pipe)
                os.mkfifo(request)
                value = MagicMock()
                value.get.return_value = text
                with pipe.open("r+b", buffering=0) as reader, request.open("r+b", buffering=0) as writer:
                    def respond():
                        if writer.read(1) == b"?":
                            clip.arm_field(value, lambda: focus, pipe, clip.MARKER, lost)

                    responder = threading.Thread(target=respond, daemon=True)
                    responder.start()
                    self.assertEqual(fixture.prepare_field(writer, reader), {"ready": ready})
                    responder.join(timeout=1)
                    self.assertFalse(responder.is_alive())
                    self.assertEqual(value.trace_add.called, ready)

    def test_failed_instrumentation_with_matching_field_is_explicit(self):
        raw = (self.desktop.replace(clip.CLASS, clip.DESKTOP_CLASS)
               .replace("read exact", "desktop frame").replace("write acknowledged", "desktop queued\n"
                        "INSTRUMENTATION_STATUS_CODE: 2\nINSTRUMENTATION_STATUS: comparison=x11-owner desktop matched"))
        for result, label in [(raw.replace("CODE: 0", "CODE: -2"), "instrumentation -2"),
                              (subprocess.CalledProcessError(1, "untrusted", raw), "adb 1")]:
            channel = MagicMock()
            channel.recv.side_effect = [b"R", clip.FIELD.pack(b"K", b"M", 12, 12, 0, 0)]
            with (patch.object(clip, "TRIALS", {b"K": clip.TRIALS[b"K"]}),
                  patch.object(clip.sp, "check_output", side_effect=[result]), patch.object(clip, "report") as report):
                with self.assertRaises(RuntimeError):
                    clip.check_desktop("runner", channel)
                messages = str(report.call_args_list)
                self.assertIn("X11 field matched", messages)
                self.assertIn(label, messages)
                self.assertIn("MeshPilot · desktop · FAIL", messages)
                self.assertNotIn("untrusted", messages)

    def test_wrong_or_incomplete_readback_cannot_satisfy_another_trial(self):
        for data in [clip.FIELD.pack(b"R", b"M", 12, 12, 0, 0), b"K", b""]:
            channel = MagicMock()
            channel.recv.side_effect = [data, b""]
            with self.assertRaises(RuntimeError):
                clip.field_result(channel, b"K")

    def test_reference_requires_success_and_exact_response_and_redacts_errors(self):
        success = "tile received · text queued · delivery matched"
        for status, output, passed in [
            (0, success, True), (1, success, False), (0, "untrusted", False),
            (0, success.replace("matched", "timeout"), False), (1, "relay", False),
            (1, "untrusted", False), (None, None, False),
        ]:
            with (patch.dict(os.environ, RUNNER_TEMP="test", LIVE_STATE="test"),
                  patch.object(clip.sp, "run") as run, patch.object(clip, "report") as report):
                if status is None:
                    run.side_effect = subprocess.TimeoutExpired("untrusted", 65)
                else:
                    run.return_value = subprocess.CompletedProcess([], status, output, "untrusted")
                self.assertEqual(clip.reference_input("keys"), passed)
                self.assertNotIn("untrusted", str(report.call_args_list))

    def test_only_exact_focused_text_wakes_the_waiter(self):
        with tempfile.TemporaryDirectory() as root:
            pipe = Path(root) / "field"
            os.mkfifo(pipe)
            with pipe.open("r+b", buffering=0) as reader:
                value = MagicMock()
                focused = MagicMock(return_value=True)
                clip.watch_field(value, focused, pipe)
                changed = value.trace_add.call_args.args[1]

                def type_text(text):
                    value.get.return_value = text
                    changed()

                for text in ("", "meshpilot", "meshpilot133x", "MESHPILOT133"):
                    type_text(text)
                    self.assertEqual(fixture.wait_for_field(reader, 0), {"matched": False})
                focused.return_value = False
                type_text("meshpilot133")
                self.assertEqual(fixture.wait_for_field(reader, 0.01), {"matched": False})
                focused.return_value = True
                delivery = threading.Timer(0.02, type_text, args=("meshpilot133",))
                delivery.start()
                try:
                    self.assertEqual(fixture.wait_for_field(reader, 1), {"matched": True})
                finally:
                    delivery.join()
                type_text("meshpilot133")
                self.assertEqual(fixture.wait_for_field(reader, 0), {"matched": False})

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
        for write in ["unconfirmed", "rejected", "acknowledged", "failed", "local-restricted"]:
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

    def exercise(self, outputs=None, replies=None, control=None, setup=None, passes=False, version="1.3.2", reason=None):
        channel = MagicMock()
        channel.__enter__.return_value = channel
        channel.recv.side_effect = replies or [b"R", b"S", b"R", b"W"]
        channel.getsockopt.return_value = clip.struct.pack("3i", 1, 123, 123)
        cases = self.cases.copy()
        for index, value in (outputs or {}).items():
            cases[index] = value(cases[index]) if callable(value) else value
        with (patch.dict(clip.os.environ, RUNNER_ENVIRONMENT="github-hosted", LIVE_SUITE="clipboard-x11", MESH_VERSION=version),
              patch.object(clip.socket, "socket") as listener, patch.object(clip.pwd, "getpwnam") as user,
              patch.object(clip.os, "chmod"), patch.object(clip, "control", side_effect=control),
              patch.object(clip.sp, "run", side_effect=setup), patch.object(clip.sp, "check_output", side_effect=[b"35", *cases]) as adb,
              patch.object(clip, "report") as report, patch("builtins.print")):
            user.return_value.pw_uid = 123
            listener.return_value.__enter__.return_value.accept.return_value = (channel, None)
            if passes:
                clip.compare("runner")
            else:
                with self.assertRaises((RuntimeError, OSError, subprocess.SubprocessError)) as caught:
                    clip.compare("runner")
                if reason:
                    self.assertEqual(str(caught.exception), reason)
        methods = [call.args[0][call.args[0].index("class") + 1] for call in adb.call_args_list[1:]]
        self.assertNotIn("untrusted", str(report.call_args_list))
        rows = [call.args[0] for call in report.call_args_list if call.args[0].startswith("| ")]
        self.assertEqual([line.split(" | ")[0] for line in rows],
                         ["| headless-viewer", "| headless-owner", "| x11-viewer", "| x11-owner"])
        started = [clip.CLASS + "#" + name for name in
                   ("headlessViewer", "headlessOwner", "x11Viewer", "x11Owner")]
        self.assertEqual(methods, started[:len(methods)])
        return rows, len(methods)

    def test_decision_is_closed_ordered_and_allowlisted(self):
        for decision in ("", self.decision * 2, self.decision.replace("queued", "not-queued"),
                         self.decision.replace("no-stop no-stop", "no-stop restricted"),
                         self.decision.replace("no-stop", "untrusted"), self.decision.replace("no-gap-seen", "gap"),
                         self.decision.replace("x11-owner", "x11-viewer")):
            with self.subTest(decision=decision):
                rows, _ = self.exercise({3: self.output.replace(self.decision, decision)})
                self.assertNotIn("complete", rows[3])
        start, rest = self.output.split("INSTRUMENTATION_STATUS_CODE: 1\n")
        with self.assertRaises(RuntimeError):
            clip.parse(start + "INSTRUMENTATION_STATUS_CODE: 1\n" + self.decision +
                       rest.replace(self.decision, ""), "x11-owner")

    def test_local_and_unconfirmed_are_different_incomplete_cases(self):
        def local(raw):
            return (raw.replace("write acknowledged", "write local-restricted")
                    .replace("write denied", "write local-restricted").replace("CODE: 0", "CODE: -2")
                    .replace("no-stop no-stop no-gap-seen queued", "restricted restricted no-gap-seen not-queued"))

        def unconfirmed(raw):
            return (raw.replace("write denied", "write unconfirmed")
                    .replace("no-stop no-stop", "restricted node-uncertain"))

        for viewer, omitted in [(local, "headless-viewer, x11-viewer"), (unconfirmed, "headless-viewer")]:
            rows, _ = self.exercise({0: local, 2: viewer}, reason="incomplete Android observations: " + omitted)
            self.assertIn("restricted | restricted | no-gap-seen | not-queued", rows[0])
            self.assertIn("original", rows[2])
            if viewer is unconfirmed:
                self.assertIn("unconfirmed | original | complete | restricted | node-uncertain | no-gap-seen | queued", rows[2])

    def test_closed_decision_survives_missing_reply_without_inventing_one(self):
        partial = self.output.split("INSTRUMENTATION_STATUS: comparison=x11-owner write")[0]
        for output, expected in [(partial, "no-stop | no-stop | no-gap-seen | queued"),
                                 (partial.removesuffix("INSTRUMENTATION_STATUS_CODE: 2\n"),
                                  "unknown | unknown | unknown | unknown")]:
            rows, _ = self.exercise({3: subprocess.TimeoutExpired("adb", 100, output=output)})
            self.assertIn("exact | unknown | unavailable | adb timeout | " + expected, rows[3])

    def test_new_target_runs_desktop_even_after_confirmed_local_stops(self):
        local = lambda raw: raw.replace("write denied", "write local-restricted").replace("CODE: 0", "CODE: -2")
        with patch.object(clip, "check_desktop") as check, patch.object(clip, "record_x11_agent") as core:
            rows, count = self.exercise(outputs={0: local, 2: local}, version="1.3.3")
            self.assertEqual(count, 4)
            self.assertIn("local-restricted", rows[2])
            core.assert_called_once()
            check.assert_called_once()

    def test_synthetic_complete_comparison(self):
        self.assertEqual(self.exercise(passes=True)[1], 4)

    def test_runner_code_cannot_precede_the_end_of_the_test(self):
        end = "INSTRUMENTATION_CODE: -1\n"
        for marker, expected in (("CODE: 1\n", "unknown | unknown"),
                                 ("CODE: 2\n", "timeout | unknown")):
            with self.subTest(marker=marker):
                early_end = self.cases[0].removesuffix(end).replace(marker, marker + end, 1)
                rows, calls = self.exercise({0: early_end})
                self.assertEqual(calls, 1)
                self.assertIn(expected + " | unavailable | invalid instrumentation envelope", rows[0])
                self.assertTrue(all("skipped" in row for row in rows[1:]))

    def test_terminal_fields_must_belong_to_one_matching_bundle(self):
        *events, name, test, status, end = self.cases[0].splitlines(keepends=True)
        for invalid in (status + end + name + test, status + name + test + end,
                        status.replace("CODE: 0", "CODE: -2") + end + name + test,
                        name + status + test + end, name + test + status + end + end,
                        name + name + test + status + end, name + test + test + status + end,
                        name + test + "INSTRUMENTATION_STATUS: comparison=untrusted\n" + status + end,
                        name + test + "INSTRUMENTATION_RESULT: stream=untrusted\n" + status + end):
            with self.subTest(invalid=invalid):
                rows, calls = self.exercise({0: "".join(events) + invalid})
                self.assertEqual(calls, 1)
                self.assertIn("timeout | acknowledged | unavailable | invalid instrumentation envelope", rows[0])
                self.assertIn("skipped", rows[1])
        for foreign in (name.replace(clip.CLASS, "untrusted") + test, name + test.replace("Viewer", "Owner")):
            rows, calls = self.exercise({0: "".join(events) + foreign + status + end})
            self.assertEqual(calls, 1)
            self.assertNotIn("complete", rows[0])

    def test_comparison_cannot_supply_the_terminal_identity(self):
        *events, name, test, status, end = self.cases[0].splitlines(keepends=True)
        output = "".join(events[:-1]) + name + test + events[-1] + status + end
        rows, calls = self.exercise({0: output})
        self.assertEqual(calls, 1)
        self.assertIn("timeout | unknown | unavailable | invalid instrumentation envelope", rows[0])

    def test_android_stream_and_unordered_bundle_fields_are_valid(self):
        def android(output):
            *events, name, test, status, end = output.splitlines(keepends=True)
            return ("".join(events) + test + "INSTRUMENTATION_STATUS: current=1\n" + name
                    + "INSTRUMENTATION_STATUS: stream=.\n" + status
                    + "INSTRUMENTATION_RESULT: stream=\nTime: 0.1\n\nOK (1 test)\n\n" + end)
        rows, calls = self.exercise(dict.fromkeys(range(4), android), passes=True)
        self.assertEqual(calls, 4)
        self.assertTrue(all("complete" in row for row in rows))

    def test_local_stop_preserves_read_and_xclip_without_passing(self):
        def stopped(output):
            return (output.replace("write denied", "write local-restricted")
                    .replace("write acknowledged", "write local-restricted")
                    .replace("INSTRUMENTATION_STATUS_CODE: 0", "INSTRUMENTATION_STATUS: stack="
                             "java.lang.AssertionError: Live fixture step failed: write clipboard (untrusted)\n"
                             "INSTRUMENTATION_STATUS_CODE: -2"))
        rows, calls = self.exercise({0: stopped, 2: stopped})
        self.assertEqual(calls, 4)
        self.assertIn("timeout | local-restricted | unavailable | write clipboard", rows[0])
        self.assertIn("exact | local-restricted | original | write clipboard", rows[2])
        self.assertIn("exact | acknowledged | written | complete", rows[3])

    def test_local_stop_is_write_evidence_only_even_with_a_passing_test_code(self):
        for case, output in zip(clip.CASES, self.cases):
            read, _, after = self.rows[case]
            local = output.replace("write denied", "write local-restricted").replace(
                "write acknowledged", "write local-restricted")
            with self.subTest(case=case):
                self.assertEqual(clip.observations(local, case), [read, "local-restricted"])
                with self.assertRaises(RuntimeError):
                    clip.parse(local, case)
                self.assertFalse(clip.accepted({**self.rows, case: [read, "local-restricted", after]}))
                bad_read = output.replace("read " + read, "read local-restricted")
                self.assertEqual(clip.observations(bad_read, case)[0], "unknown")

    def test_unchanged_xclip_does_not_identify_a_local_stop(self):
        for write in ("failed", "rejected", "unconfirmed", "acknowledged"):
            rows, _ = self.exercise({2: self.cases[2].replace("write denied", f"write {write}")})
            self.assertIn(f"exact | {write} | original", rows[2])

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

    def test_interrupted_final_identity_keeps_both_closed_events(self):
        events = self.output.rsplit("INSTRUMENTATION_STATUS: class=", 1)[0]
        for field in ("test=x11O", "class=ru.p", "test=x11O\n",
                      f"class={clip.CLASS}\nINSTRUMENTATION_STATUS: test=x11O"):
            partial = events + "INSTRUMENTATION_STATUS: " + field
            for error, status in (
                    (subprocess.CalledProcessError(1, "adb", output=partial), "adb error"),
                    (subprocess.TimeoutExpired("adb", 100, output=partial.replace("\n", "\r\n").encode()),
                     "adb timeout")):
                with self.subTest(field=field, status=status):
                    rows, calls = self.exercise({3: error})
                    self.assertEqual(calls, 4)
                    self.assertIn(f"exact | acknowledged | unavailable | {status}", rows[3])
                    self.assertFalse(clip.finished(partial, "x11-owner"))
                    with self.assertRaises(RuntimeError):
                        clip.parse(partial, "x11-owner")

    def test_zero_exit_with_interrupted_identity_still_stops_requests(self):
        def partial(output):
            return output.rsplit("INSTRUMENTATION_STATUS: class=", 1)[0] + "INSTRUMENTATION_STATUS: test=x11V"
        rows, calls = self.exercise({2: partial})
        self.assertEqual(calls, 3)
        self.assertIn("exact | denied | unavailable | invalid instrumentation envelope", rows[2])
        self.assertIn("skipped", rows[3])

    def test_unclosed_or_ambiguous_event_is_not_evidence(self):
        events = self.output.rsplit("INSTRUMENTATION_STATUS: class=", 1)[0]
        write = "INSTRUMENTATION_STATUS: comparison=x11-owner write acknowledged\n"
        for partial in (events.removesuffix("INSTRUMENTATION_STATUS_CODE: 2\n"),
                        events.rstrip("\n"), events + write + "INSTRUMENTATION_STATUS_CODE: 2\n",
                        events.replace(write, write + "INSTRUMENTATION_STATUS: comparison=untrusted\n")):
            with self.subTest(partial=partial):
                rows, _ = self.exercise({3: subprocess.CalledProcessError(1, "adb", output=partial)})
                self.assertIn("exact | unknown | unavailable | adb error", rows[3])

    def test_missing_start_or_conflicting_identity_invalidates_observations(self):
        events = self.output.rsplit("INSTRUMENTATION_STATUS: class=", 1)[0]
        for partial in (events.replace("INSTRUMENTATION_STATUS_CODE: 1\n", ""),
                        events.replace("x11Owner", "x11Viewer"), events + events,
                        events + "INSTRUMENTATION_STATUS_CODE: 1\n",
                        events.replace("comparison=x11-owner read",
                                       "test=x11Viewer\nINSTRUMENTATION_STATUS: comparison=x11-owner read"),
                        events.replace("CODE: 1\n", "CODE: 1\nINSTRUMENTATION_CODE: -1\n"),
                        events + "INSTRUMENTATION_STATUS: test=x11Viewer\n",
                        events + "INSTRUMENTATION_STATUS: class=untrusted",
                        events + "INSTRUMENTATION_STATUS: test=x11O\nINSTRUMENTATION_STATUS_CODE: 0\n"):
            with self.subTest(partial=partial):
                rows, _ = self.exercise({3: subprocess.TimeoutExpired("adb", 100, output=partial.encode())})
                self.assertIn("unknown | unknown | unavailable | adb timeout", rows[3])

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


class AdbSetupTest(unittest.TestCase):
    def run_setup(self, suite, failure):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            summary = root / "summary"
            adb = root / "adb"
            adb.write_text("""#!/bin/bash
echo "$1" >> "$CALLS"
if [[ $(wc -l < "$CALLS") == "$FAIL_AT" ]]; then
    if [[ $1 == shell ]]; then
        echo 'instrumentation:fake/runner (target=io.github.papajon123.meshcentral.debug)'
    fi
    echo untrusted >&2
    exit 1
fi
""")
            adb.chmod(0o700)
            result = subprocess.run(
                ["bash", "ci/live-acceptance/run-tests.sh", str(root / "out")],
                cwd=path.resolve().parents[2], timeout=10, capture_output=True, text=True,
                env=dict(os.environ, PATH=directory + os.pathsep + os.environ["PATH"],
                         RUNNER_ENVIRONMENT="github-hosted", LIVE_SUITE=suite, MESH_VERSION="1.3.2",
                         GITHUB_STEP_SUMMARY=str(summary), CALLS=str(root / "calls"), FAIL_AT=str(failure)))
            self.assertEqual(result.returncode, 1)
            self.assertEqual((root / "calls").read_text().splitlines(),
                             ["wait-for-device", "install", "install", "shell"][:failure])
            if suite != "clipboard-x11":
                self.assertFalse(summary.exists())
                return
            self.assertTrue(summary.exists())
            self.assertNotIn("untrusted", summary.read_text() + result.stdout + result.stderr)
            rows = [line for line in summary.read_text().splitlines() if "| skipped |" in line]
            self.assertEqual(rows, [f"| {row} | skipped | skipped | skipped | skipped | adb setup failed | unknown | unknown | unknown | unknown |"
                                    for row in clip.CASES])

    def test_setup_failure_skips_all_cases_without_retry(self):
        for failure in range(1, 5):
            with self.subTest(failure=failure):
                self.run_setup("clipboard-x11", failure)

    def test_other_suites_do_not_publish_clipboard_summary(self):
        for suite in ("ordinary", "access"):
            with self.subTest(suite=suite):
                self.run_setup(suite, 1)
