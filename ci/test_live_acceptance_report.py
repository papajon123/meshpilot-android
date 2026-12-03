import tempfile
from pathlib import Path
import unittest

from live_acceptance_report import EXPECTED, collect, failure_details, parse


class ReportTest(unittest.TestCase):
    cls, methods = EXPECTED['session']

    def event(self, name, code):
        return f'INSTRUMENTATION_STATUS: class={self.cls}\nINSTRUMENTATION_STATUS: test={name}\nINSTRUMENTATION_STATUS_CODE: {code}\n'

    def test_all_pass(self):
        raw = ''.join(self.event(name, 1) + self.event(name, 0) for name in self.methods) + 'INSTRUMENTATION_CODE: -1\n'
        statuses, ended = parse(raw, self.cls, self.methods)
        self.assertTrue(ended)
        self.assertEqual(set(statuses.values()), {'passed'})

    def test_assumption_is_not_passed(self):
        statuses, ended = parse(self.event(self.methods[0], 1) + self.event(self.methods[0], -4) + 'INSTRUMENTATION_CODE: -1\n', self.cls, self.methods)
        self.assertTrue(ended)
        self.assertEqual(statuses[self.methods[0]], 'skipped')
        self.assertEqual(statuses[self.methods[1]], 'not run')

    def test_duplicate_and_failure(self):
        name = self.methods[0]
        raw = self.event(name, 1) + self.event(name, 0) + self.event(name, 1) + self.event(name, 0)
        raw += self.event(self.methods[1], 1) + self.event(self.methods[1], -2)
        statuses, ended = parse(raw, self.cls, self.methods)
        self.assertFalse(ended)
        self.assertEqual(statuses[name], 'incomplete/duplicate')
        self.assertEqual(statuses[self.methods[1]], 'failed')

    def test_runner_failure_after_successful_method_is_not_success(self):
        name = self.methods[0]
        raw = self.event(name, 1) + self.event(name, 0)
        raw += 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.\nINSTRUMENTATION_CODE: -1\n'
        _, ended = parse(raw, self.cls, self.methods)
        self.assertFalse(ended)

    def test_unexpected_case(self):
        _, ended = parse(self.event('unexpected', 1) + 'INSTRUMENTATION_CODE: -1\n', self.cls, self.methods)
        self.assertFalse(ended)

    def test_failure_detail_is_allowlisted(self):
        name = self.methods[0]
        prefix = f'INSTRUMENTATION_STATUS: test={name}\nINSTRUMENTATION_STATUS: stack='
        end = '\nINSTRUMENTATION_STATUS_CODE: -2\n'
        known = prefix + 'java.lang.AssertionError: Live fixture step failed: Agent terminal marker (TimeoutCancellationException; no-file-status)' + end
        self.assertEqual(failure_details(known, self.cls, self.methods)[name], 'Agent terminal marker (TimeoutCancellationException)')
        unknown = prefix + 'java.lang.AssertionError: secret not in source' + end
        self.assertNotIn('secret', failure_details(unknown, self.cls, self.methods)[name])

    def test_missing_output_is_failure(self):
        with tempfile.TemporaryDirectory() as path:
            rows, success = collect(Path(path))
        self.assertFalse(success)
        self.assertEqual(sum(len(row['tests']) for row in rows), 7)

    def test_nonzero_adb_exit_fails_even_if_all_methods_pass(self):
        with tempfile.TemporaryDirectory() as path:
            directory = Path(path)
            commands = []
            for label, (cls, methods) in EXPECTED.items():
                raw = ''.join(f'INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={name}\nINSTRUMENTATION_STATUS_CODE: {code}\n' for name in methods for code in (1, 0))
                (directory / f'instrument-{label}.txt').write_text(raw + 'INSTRUMENTATION_CODE: -1\n')
                commands.append(f'{label} {cls} {124 if label == "session" else 0} 10')
            (directory / 'classes.txt').write_text('\n'.join(commands))
            rows, success = collect(directory)
            self.assertFalse(success)
            self.assertFalse(rows[0]['commandSucceeded'])
            (directory / 'classes.txt').write_text('\n'.join(commands).replace('124', '0'))
            _, success = collect(directory)
            self.assertTrue(success)
