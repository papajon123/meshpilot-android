import json
import tempfile
from pathlib import Path
import unittest
from unittest.mock import patch

from live_acceptance_report import EXPECTED, collect, failure_details, main, parse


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
        details, _ = failure_details(known, self.cls, self.methods)
        self.assertEqual(details[name], 'Agent terminal marker (TimeoutCancellationException)')
        unknown = prefix + 'java.lang.AssertionError: secret not in source' + end
        details, _ = failure_details(unknown, self.cls, self.methods)
        self.assertNotIn('secret', details[name])

    def test_workspace_readiness_distinguishes_the_failed_conditions(self):
        cases = {
            'transportConnected': 'false@- true@3 true@4 true@5 true@6',
            'signInAccepted': 'true@2 false@- true@4 true@5 true@6',
            'snapshotCurrent': 'true@2 true@3 false@- true@5 true@6',
            'agentPresent': 'true@2 true@3 true@4 false@- true@6',
            'sshPresent': 'true@2 true@3 true@4 true@5 false@-',
        }
        workspace, methods = EXPECTED['workspace']
        for missing, samples in cases.items():
            with self.subTest(missing=missing):
                details, readiness = failure_details(self.workspace_failure(samples), workspace, methods)
                name = methods[1]
                self.assertEqual(details[name], 'authenticate through the Application runtime (TimeoutCancellationException)')
                data = readiness[name]
                self.assertEqual(data['storedLogin'], 'returned_true')
                self.assertEqual(data['elapsedMs'], 60001)
                self.assertEqual([key for key, value in data['conditions'].items() if not value['atFailure']], [missing])
                self.assertIsNone(data['conditions'][missing]['firstObservedMs'])

    def test_workspace_readiness_preserves_dispatch_result_and_earlier_observations(self):
        workspace, methods = EXPECTED['workspace']
        samples = 'false@12 true@14 false@17 true@19 true@19'
        _, readiness = failure_details(self.workspace_failure(samples, 'not_attempted'), workspace, methods)
        data = readiness[methods[1]]
        self.assertEqual(data['storedLogin'], 'not_attempted')
        self.assertEqual(data['conditions']['transportConnected'], {'atFailure': False, 'firstObservedMs': 12})
        details, readiness = failure_details(self.workspace_failure(
            'false@- false@- false@- false@- false@-', 'returned_false', elapsed=2,
        ), workspace, methods)
        self.assertEqual(details[methods[1]], 'Profile-scoped fixture credentials were not available')
        self.assertEqual(readiness[methods[1]]['storedLogin'], 'returned_false')

    def test_workspace_readiness_rejects_malformed_or_unrelated_evidence(self):
        workspace, methods = EXPECTED['workspace']
        samples = 'true@2 false@- false@- false@- false@-'
        raw = self.workspace_failure(samples)
        for modified in (
            raw.replace('false@-)', 'false@- password=secret)'),
            raw.replace('false@-)', 'false@https://example.com/)'),
            raw.replace('true@2', 'true@-'),
            raw.replace('true@2', 'true@999999'),
        ):
            details, readiness = failure_details(modified, workspace, methods)
            self.assertEqual(readiness, {})
            self.assertNotIn('secret', repr(details))
            self.assertNotIn('example.com', repr(details))
        _, readiness = failure_details(raw.replace(methods[1], self.methods[0]), self.cls, self.methods)
        self.assertEqual(readiness, {})
        _, readiness = failure_details(raw.replace(workspace, self.cls), workspace, methods)
        self.assertEqual(readiness, {})

    def test_workspace_readiness_is_written_to_both_public_outputs_on_timeout(self):
        with tempfile.TemporaryDirectory() as path:
            directory = Path(path)
            raw = self.workspace_failure('true@15 true@23 true@100 false@- true@101')
            (directory / 'instrument-workspace.txt').write_text(raw)
            summary, report = directory / 'summary.md', directory / 'results.json'
            argv = ['report', '--results', path, '--versions', str(directory / 'versions.json'),
                    '--summary', str(summary), '--report', str(report)]
            with patch('sys.argv', argv):
                self.assertEqual(main(), 1)
            workspace = json.loads(report.read_text())['classes'][1]
            method = EXPECTED['workspace'][1][1]
            conditions = workspace['readinessDetails'][method]['conditions']
            self.assertFalse(conditions['agentPresent']['atFailure'])
            text = summary.read_text()
            self.assertIn(f'### Workspace readiness — LiveWorkspaceAcceptanceTest.{method}', text)
            self.assertIn('| agentPresent | false | not observed |', text)

    @staticmethod
    def workspace_failure(samples, dispatch='returned_true', elapsed=60001):
        cls, methods = EXPECTED['workspace']
        name = methods[1]
        fields = ('transportConnected', 'signInAccepted', 'snapshotCurrent', 'agentPresent', 'sshPresent')
        conditions = ' '.join(f'{label}={value}' for label, value in zip(fields, samples.split(), strict=True))
        trace = f'workspace-readiness storedLogin={dispatch} elapsedMs={elapsed} {conditions}'
        if dispatch == 'returned_false':
            message = f'Profile-scoped fixture credentials were not available ({trace})'
        else:
            message = f'Live workspace failed at authenticate through the Application runtime (TimeoutCancellationException; {trace})'
        return (f'INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={name}\n'
                f'INSTRUMENTATION_STATUS_CODE: 1\n'
                f'INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={name}\n'
                f'INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: {message}\n'
                'INSTRUMENTATION_STATUS_CODE: -2\nINSTRUMENTATION_CODE: -1\n')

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
