import json
import tempfile
from pathlib import Path
import unittest
from unittest.mock import patch

from live_acceptance_report import EXPECTED, collect, failure_details, main, parse, stored_control_trace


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
            'clientDoesNotRequireSignIn': 'true@2 false@- true@4 true@5 true@6',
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
                self.assertEqual(data['scope'], 'client_state')
                self.assertEqual(data['socketSignIn'], 'unknown')
                self.assertEqual(data['storedLogin'], 'returned_true')
                self.assertEqual(data['elapsedMs'], 60001)
                self.assertEqual([key for key, value in data['conditions'].items() if not value['lastObserved']], [missing])
                self.assertIsNone(data['conditions'][missing]['firstObservedMs'])

    def test_workspace_readiness_preserves_dispatch_result_and_earlier_observations(self):
        workspace, methods = EXPECTED['workspace']
        samples = 'false@12 true@14 false@17 true@19 true@19'
        _, readiness = failure_details(self.workspace_failure(samples, 'not_attempted'), workspace, methods)
        data = readiness[methods[1]]
        self.assertEqual(data['storedLogin'], 'not_attempted')
        self.assertEqual(data['conditions']['transportConnected'], {'lastObserved': False, 'firstObservedMs': 12})
        details, readiness = failure_details(self.workspace_failure(
            'false@- false@- false@- false@- false@-', 'returned_false', elapsed=2,
        ), workspace, methods)
        self.assertEqual(details[methods[1]], 'Profile-scoped fixture credentials were not available')
        self.assertEqual(readiness[methods[1]]['storedLogin'], 'returned_false')

    def test_workspace_readiness_rejects_malformed_or_unrelated_evidence(self):
        workspace, methods = EXPECTED['workspace']
        samples = 'true@2 false@- false@- false@- false@-'
        expected = {methods[1]: 'failure reason unavailable (raw output not exported)'}
        for dispatch in ('returned_true', 'returned_false'):
            raw = self.workspace_failure(samples, dispatch)
            wrong_dispatch = 'returned_false' if dispatch == 'returned_true' else 'returned_true'
            for modified in (
                raw.replace('false@-)', 'false@- password=secret)'),
                raw.replace('false@-)', 'false@https://example.com/)'),
                raw.replace('true@2', 'true@-'),
                raw.replace('true@2', 'true@999999'),
                raw.replace('true@2', 'unknown@2'),
                raw.replace('scope=client_state', 'scope=socket'),
                raw.replace('workspace-readiness', 'workspace-unknown'),
                raw.replace('false@-)', 'false@-'),
                raw.replace(f'storedLogin={dispatch}', f'storedLogin={wrong_dispatch}'),
            ):
                with self.subTest(dispatch=dispatch, modified=modified):
                    details, readiness = failure_details(modified, workspace, methods)
                    self.assertEqual(readiness, {})
                    self.assertEqual(details, expected)
        raw = self.workspace_failure(samples)
        for modified in (
            raw.replace('TimeoutCancellationException;', 'SensitiveValue;'),
            raw.replace(workspace, self.cls),
        ):
            details, readiness = failure_details(modified, workspace, methods)
            self.assertEqual(readiness, {})
            self.assertEqual(details, expected)
        _, readiness = failure_details(raw.replace(methods[1], self.methods[0]), self.cls, self.methods)
        self.assertEqual(readiness, {})

        details, readiness = failure_details(raw + raw.replace('scope=client_state', 'scope=socket'), workspace, methods)
        self.assertEqual(details, expected)
        self.assertEqual(readiness, {})

    def test_workspace_readiness_retains_historical_fixed_failure_reasons(self):
        workspace, methods = EXPECTED['workspace']
        stored = 'Profile-scoped fixture credentials were not available'
        stage = 'authenticate through the Application runtime'
        for message, detail in (
            (stored, stored),
            (f'Live workspace failed at {stage} (TimeoutCancellationException; origin=example.Test.run:42)',
             f'{stage} (TimeoutCancellationException)'),
        ):
            details, readiness = failure_details(self.workspace_stack(message), workspace, methods)
            self.assertEqual(details, {methods[1]: detail})
            self.assertEqual(readiness, {})

    def test_workspace_readiness_marks_a_wait_without_samples_unknown(self):
        workspace, methods = EXPECTED['workspace']
        raw = self.workspace_failure('unknown@- unknown@- unknown@- unknown@- unknown@-')
        _, readiness = failure_details(raw, workspace, methods)
        conditions = readiness[methods[1]]['conditions']
        self.assertTrue(all(sample == {'lastObserved': None, 'firstObservedMs': None} for sample in conditions.values()))

    def test_workspace_readiness_is_written_to_both_public_outputs_on_timeout(self):
        raw = self.workspace_failure('true@15 true@23 true@100 false@- true@101')
        workspace, text = self.render_workspace_failure(raw)
        method = EXPECTED['workspace'][1][1]
        conditions = workspace['readinessDetails'][method]['conditions']
        self.assertFalse(conditions['agentPresent']['lastObserved'])
        self.assertIn(f'### Workspace readiness — LiveWorkspaceAcceptanceTest.{method}', text)
        self.assertIn('Sign-in for an individual socket: unknown.', text)
        self.assertIn('| agentPresent | false | not observed |', text)

    def test_bad_readiness_records_publish_only_the_fixed_failure_in_both_outputs(self):
        method = EXPECTED['workspace'][1][1]
        fixed = 'failure reason unavailable (raw output not exported)'
        for dispatch in ('returned_true', 'returned_false'):
            with self.subTest(dispatch=dispatch):
                raw = self.workspace_failure('true@15 true@23 true@100 false@- true@101', dispatch)
                workspace, text = self.render_workspace_failure(raw.replace('client_state', 'SensitiveValue'))
                self.assertEqual(workspace['failureDetails'], {method: fixed})
                self.assertEqual(workspace['readinessDetails'], {})
                self.assertIn(f'| LiveWorkspaceAcceptanceTest.{method} | failed — {fixed} |', text)
                self.assertNotIn('### Workspace readiness', text)
                self.assertNotIn('SensitiveValue', text)

    def render_workspace_failure(self, raw):
        with tempfile.TemporaryDirectory() as path:
            directory = Path(path)
            (directory / 'instrument-workspace.txt').write_text(raw)
            summary, report = directory / 'summary.md', directory / 'results.json'
            argv = ['report', '--results', path, '--versions', str(directory / 'versions.json'),
                    '--summary', str(summary), '--report', str(report)]
            with patch('sys.argv', argv):
                self.assertEqual(main(), 1)
            return json.loads(report.read_text())['classes'][1], summary.read_text()

    @staticmethod
    def workspace_failure(samples, dispatch='returned_true', elapsed=60001):
        fields = ('transportConnected', 'clientDoesNotRequireSignIn', 'snapshotCurrent', 'agentPresent', 'sshPresent')
        conditions = ' '.join(f'{label}={value}' for label, value in zip(fields, samples.split(), strict=True))
        trace = f'workspace-readiness scope=client_state storedLogin={dispatch} elapsedMs={elapsed} {conditions}'
        if dispatch == 'returned_false':
            message = f'Profile-scoped fixture credentials were not available ({trace})'
        else:
            message = f'Live workspace failed at authenticate through the Application runtime (TimeoutCancellationException; {trace})'
        return ReportTest.workspace_stack(message)

    @staticmethod
    def workspace_stack(message):
        cls, methods = EXPECTED['workspace']
        name = methods[1]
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

    def test_control_trace_keeps_stale_callback_on_its_original_attempt(self):
        raw = ('stored-control-trace truncated=false 1:0:PREPARING:0 1:1:SOCKET_CREATE:1 '
               '2:0:PREPARING:0 2:1:SOCKET_CREATE:2 2:1:SOCKET_OPEN:5 1:1:STALE_CALLBACK:9')
        trace = stored_control_trace(raw)
        self.assertEqual(trace['latestAttempt'], 2)
        self.assertEqual(trace['lastPhase'], 'SOCKET_OPEN')
        self.assertEqual(trace['events'][-1]['attempt'], 1)

    def test_control_trace_rejects_non_enum_values_and_unrelated_socket_ordinals(self):
        for raw in ('stored-control-trace truncated=false 1:0:PREPARING:0 unexpected-value',
                    'stored-control-trace truncated=false 1:0:PREPARING:0 1:1:SOCKET_OPEN:4',
                    'stored-control-trace truncated=false 1:0:PREPARING:0 1:0:PREPARATION_STOPPED:4:unexpected',
                    'stored-control-trace truncated=false 1:0:PREPARING:0:CANCELLED'):
            self.assertEqual(stored_control_trace(raw), {'status': 'rejected'})

    def test_control_trace_retains_fixed_stop_reasons_and_accepts_historical_stops(self):
        prefix = 'stored-control-trace truncated=false 1:0:PREPARING:0 1:0:PREPARATION_STOPPED:4'
        self.assertNotIn('stopReason', stored_control_trace(prefix)['events'][-1])
        for reason in ('CREDENTIAL_REREAD_UNAVAILABLE', 'ACCESS_KEY_SNAPSHOT_NOT_CURRENT', 'CANCELLED'):
            with self.subTest(reason=reason):
                trace = stored_control_trace(f'{prefix}:{reason}')
                self.assertEqual(trace['lastPhase'], 'PREPARATION_STOPPED')
                self.assertEqual(trace['events'][-1], {'attempt': 1, 'socket': 0, 'phase': 'PREPARATION_STOPPED',
                                                      'elapsedMs': 4, 'stopReason': reason})
