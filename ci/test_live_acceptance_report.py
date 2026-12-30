import json
import tempfile
from pathlib import Path
import unittest
from unittest.mock import patch

from live_acceptance_report import ACCESS, EXPECTED, collect, failure_details, main, parse


class ReportTest(unittest.TestCase):
    cls, methods = EXPECTED['session']

    def test_require_provenance_only_for_133(self):
        legacy = {'agentRelease': 'release'}
        current = dict(legacy, meshcentral='1.3.3', distribution='npm',
                       coreSource='meshcore.js + modules_meshcore (minifycore=false)',
                       agentReportedVersion=0, agentCore='Feb 15 2026, -1425611348')
        with tempfile.TemporaryDirectory() as path:
            directory = Path(path)
            (directory / 'device.txt').write_text('fingerprint=device\nwebview=provider\nsdk=35\n')
            versions, report = directory / 'versions.json', directory / 'results.json'
            argv = ['report', '--results', path, '--versions', str(versions),
                    '--summary', str(directory / 'summary.md'), '--report', str(report)]

            def verify(data, expected):
                versions.write_text(json.dumps(data))
                with patch('sys.argv', argv), patch('live_acceptance_report.collect', return_value=([], True)):
                    self.assertEqual(main(), 0 if expected else 1)
                self.assertEqual(json.loads(report.read_text())['success'], expected)

            for version in ('1.3.1', '1.3.2'):
                verify(dict(legacy, meshcentral=version), True)
            verify(current, True)
            verify(dict(current, agentReportedVersion=12, agentCore='MeshCore v123'), True)
            for key, invalid in {
                'distribution': ['tarball'], 'coreSource': ['meshcore.min.js'],
                'agentReportedVersion': [True, -1, 0.1, '0', 'unknown'],
                'agentCore': ['unknown', 'MeshCore v', 'MeshCore v' + '1' * 250, 'Feb 15 2026, 123 extra', 123],
            }.items():
                with self.subTest(missing=key):
                    verify({k: v for k, v in current.items() if k != key}, False)
                for bad in [None, '', 'unavailable', *invalid]:
                    with self.subTest(key=key, bad=bad):
                        verify({**current, key: bad}, False)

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

    def test_access_requires_its_own_complete_suite(self):
        cls, methods = ACCESS['access']
        self.assertEqual(len(set(methods)), 8)
        with tempfile.TemporaryDirectory() as path:
            directory = Path(path)
            (directory / 'classes.txt').write_text(f'access {cls} 0 42')
            raw = ''.join(self.event(name, code).replace(self.cls, cls)
                          for name in methods for code in (1, 0)) + 'INSTRUMENTATION_CODE: -1\n'
            output = directory / 'instrument-access.txt'
            output.write_text(raw)
            self.assertTrue(collect(directory, ACCESS)[1])
            self.assertFalse(collect(directory)[1])
            output.write_text(raw.replace('INSTRUMENTATION_STATUS_CODE: 0',
                'INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: Unexpected device rights private-data\n'
                'INSTRUMENTATION_STATUS_CODE: -2', 1))
            rows, passed = collect(directory, ACCESS)
            self.assertFalse(passed)
            self.assertEqual(rows[0]['failureDetails'], {methods[0]: 'Unexpected device rights'})
            self.assertNotIn('private-data', json.dumps(rows))

    def test_missing_output_is_failure(self):
        with tempfile.TemporaryDirectory() as path:
            rows, success = collect(Path(path))
        self.assertFalse(success)
        self.assertEqual(sum(len(row['tests']) for row in rows), 9)

    def test_nonzero_adb_exit_fails_even_if_all_methods_pass(self):
        with tempfile.TemporaryDirectory() as path:
            directory = Path(path)
            commands = []
            for label, (cls, methods) in EXPECTED.items():
                raw = ''.join(f'INSTRUMENTATION_STATUS: class={cls}\nINSTRUMENTATION_STATUS: test={name}\nINSTRUMENTATION_STATUS_CODE: {code}\n' for name in methods for code in (1, 0))
                (directory / f'instrument-{label}.txt').write_text(raw + 'INSTRUMENTATION_CODE: -1\n')
                commands.append(f'{label} {cls} {124 if label == "session" else 0} 10')
            (directory / 'classes.txt').write_text('\n'.join(commands))
            session = directory / 'instrument-session.txt'
            passed = session.read_text()
            def event(value):
                return f'INSTRUMENTATION_STATUS: meshpilotProbe={value}\nINSTRUMENTATION_STATUS_CODE: 2\n'

            cleanup = event('cleanup cleanup directory removed 0 none unknown ready')
            for method in self.methods[2:4]:
                start = self.event(method, 1)
                passed = passed.replace(start, start + cleanup)
            for sent, method in [(32760, 'agentPreservesOriginalDuringSeparateUploads'),
                                 (16380, 'sftpPreservesOriginalDuringSeparateUploads')]:
                start = self.event(method, 1)
                observations = event('conflict setup original ok 0 26 unknown ready')
                observations += event('copy setup complete ok 0 49159 unknown ready')
                visible = 28672 if sent == 32760 else sent
                for action in ('cancel', 'disconnect'):
                    observations += event(f'{action} before partial ok {sent} {visible} match ready')
                    observations += event(f'{action} after partial absent {sent} none unknown ready' if action == 'cancel'
                                          else f'{action} after partial ok {sent} {sent} match ready')
                passed = passed.replace(start, start + observations + cleanup)
            session.write_text(passed)
            rows, success = collect(directory)
            self.assertFalse(success)
            self.assertFalse(rows[0]['commandSucceeded'])
            (directory / 'classes.txt').write_text('\n'.join(commands).replace('124', '0'))
            rows, success = collect(directory)
            self.assertTrue(success)
            self.assertEqual(rows[0]['uploadResidues']['AgentFiles'], {'cancel': 'absent', 'disconnect': '32760'})
            before = event('cancel before partial ok 32760 28672 match ready')
            for bad in ['', before * 2, before.replace('32760', '16380'), before.replace('match', 'mismatch'),
                        before.replace('28672', '12288'), before.replace('28672', '32761'),
                        before.replace('ready', 'ready private-data'), before.replace('partial', 'private-data'),
                        before.replace('28672', '99999'), before.replace('ok', 'missing')]:
                session.write_text(passed.replace(before, bad))
                rows, success = collect(directory)
                self.assertFalse(success)
                self.assertNotIn('private-data', json.dumps(rows))
            session.write_text(passed.replace(cleanup, '', 1))
            self.assertFalse(collect(directory)[1])

    def test_bounded_failure_probes(self):
        for value in ('terminal setup terminal timeout 0 none unknown output',
                      'reserve setup terminal command 0 none unknown marker',
                      'disconnect before partial short 32760 12288 match ready',
                      'cancel before partial content 32760 16380 mismatch ready',
                      'cancel before partial missing 32760 none unknown ready',
                      'cancel interrupt controller timeout 32760 none unknown ready'):
            name = self.methods[-2]
            probes = {}
            raw = self.event(name, 1) + f'INSTRUMENTATION_STATUS: meshpilotProbe={value}\n'
            raw += 'INSTRUMENTATION_STATUS_CODE: 2\n' + self.event(name, -2) + 'INSTRUMENTATION_CODE: -1\n'
            statuses, ended = parse(raw, self.cls, self.methods, probes)
            self.assertTrue(ended)
            self.assertEqual(statuses[name], 'failed')
            self.assertEqual(probes[name][0]['reason'], value.split()[3])
