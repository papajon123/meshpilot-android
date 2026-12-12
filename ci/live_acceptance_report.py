#!/usr/bin/env python3
"""Fail closed unless every selected ordinary live test finishes exactly once and passes.

Only an allowlisted test name/status and version fields enter the public report; raw
instrumentation output and credential-bearing fixture logs stay on the disposable runner.
"""
import argparse
from collections import Counter
import json
from pathlib import Path
import re

PREFIX = 'ru.papajon.meshcentralmobile.'
EXPECTED = {
    'session': (PREFIX + 'mesh.session.LiveSessionAcceptanceTest', (
        'agentTerminalExecutesUniqueMarker',
        'sshTerminalAuthenticatesWithoutSavingAndWaitsForShell',
        'agentFilesBrowseUploadAndDownloadBytes',
        'sftpMarkerEmptyExactBlockAndUploadReadback',
    )),
    'workspace': (PREFIX + 'workspace.LiveWorkspaceAcceptanceTest', (
        'twoSlotsSurviveNavigationCapacityAndScopeChanges',
        'companionDiagnosticsAndProcessesSurviveControlReconnect',
        'transferQueueUploadsContentUrisAndVerifiesReadback',
    )),
}
TERMINAL = {0: 'passed', -1: 'error', -2: 'failed', -3: 'skipped', -4: 'skipped'}
FAILURE_UNAVAILABLE = 'failure reason unavailable (raw output not exported)'
WORKSPACE_READINESS_CONDITIONS = (
    'transportConnected', 'clientDoesNotRequireSignIn', 'snapshotCurrent', 'agentPresent', 'sshPresent',
)
WORKSPACE_SIGN_IN_STAGE = 'authenticate through the Application runtime'
WORKSPACE_STORED_LOGIN_FAILURE = 'Profile-scoped fixture credentials were not available'
WORKSPACE_RUNTIME_STACK = f'java.lang.AssertionError: Live workspace failed at {WORKSPACE_SIGN_IN_STAGE}'
WORKSPACE_STORED_LOGIN_STACK = f'java.lang.AssertionError: {WORKSPACE_STORED_LOGIN_FAILURE}'
WORKSPACE_TIMEOUT_STACK = f'{WORKSPACE_RUNTIME_STACK} (TimeoutCancellationException'
WORKSPACE_LEGACY_TIMEOUT = re.compile(
    re.escape(WORKSPACE_TIMEOUT_STACK)
    + r'(?:; origin=[A-Za-z0-9_.$<>-]+:-?[0-9]+(?: <- [A-Za-z0-9_.$<>-]+:-?[0-9]+){0,3})?\)'
)
WORKSPACE_READINESS = re.compile(
    r'workspace-readiness scope=client_state storedLogin=(?P<storedLogin>not_attempted|returned_false|returned_true)'
    r' elapsedMs=(?P<elapsedMs>[0-9]{1,6})'
    + ''.join(rf' {key}=(?P<{key}>true|false|unknown)@(?P<{key}Ms>[0-9]{{1,6}}|-)' for key in WORKSPACE_READINESS_CONDITIONS)
)


def parse(output, class_name, methods):
    fields = {}
    starts = Counter()
    results = {name: [] for name in methods}
    final_codes = []
    invalid = False
    for line in output.splitlines():
        if line.startswith('INSTRUMENTATION_STATUS: '):
            key, sep, value = line.removeprefix('INSTRUMENTATION_STATUS: ').partition('=')
            if sep and key in ('class', 'test'):
                fields[key] = value
        elif line.startswith('INSTRUMENTATION_STATUS_CODE: '):
            try:
                code = int(line.split(': ', 1)[1])
            except ValueError:
                invalid = True
                fields.clear()
                continue
            name = fields.get('test')
            if fields.get('class') != class_name or name not in results:
                invalid = True
            elif code == 1:
                starts[name] += 1
            elif code in TERMINAL:
                results[name].append(TERMINAL[code])
            else:
                invalid = True
            fields.clear()
        elif line.startswith(('INSTRUMENTATION_FAILED:', 'INSTRUMENTATION_RESULT: shortMsg=')):
            invalid = True
        elif line.startswith('INSTRUMENTATION_CODE: '):
            final_codes.append(line.split(': ', 1)[1])
    statuses = {}
    for name in methods:
        outcomes = results[name]
        if len(outcomes) == 1 and outcomes[0] == 'skipped':
            statuses[name] = 'skipped'  # ignored tests may have no start event
        elif starts[name] == 1 and len(outcomes) == 1:
            statuses[name] = outcomes[0]
        elif not starts[name] and not outcomes:
            statuses[name] = 'not run'
        else:
            statuses[name] = 'incomplete/duplicate'
    return statuses, not invalid and final_codes == ['-1']


def workspace_failure_detail(stack):
    timeout_detail = WORKSPACE_SIGN_IN_STAGE + ' (TimeoutCancellationException)'
    if stack == WORKSPACE_STORED_LOGIN_STACK:
        return WORKSPACE_STORED_LOGIN_FAILURE, None
    if WORKSPACE_LEGACY_TIMEOUT.fullmatch(stack):
        return timeout_detail, None

    for prefix, detail, dispatch_failed in (
        (WORKSPACE_TIMEOUT_STACK + '; ', timeout_detail, False),
        (WORKSPACE_STORED_LOGIN_STACK + ' (', WORKSPACE_STORED_LOGIN_FAILURE, True),
    ):
        if stack.startswith(prefix) and stack.endswith(')'):
            match = WORKSPACE_READINESS.fullmatch(stack[len(prefix):-1])
            if not match or (match['storedLogin'] == 'returned_false') != dispatch_failed:
                break
            elapsed = int(match['elapsedMs'])
            conditions = {}
            for key in WORKSPACE_READINESS_CONDITIONS:
                observed = None if match[key] == 'unknown' else match[key] == 'true'
                first = match[key + 'Ms']
                first_ms = None if first == '-' else int(first)
                if (observed and first_ms is None) or (first_ms is not None and (observed is None or first_ms > elapsed)):
                    return FAILURE_UNAVAILABLE, None
                conditions[key] = {'lastObserved': observed, 'firstObservedMs': first_ms}
            return detail, {
                'scope': 'client_state', 'socketSignIn': 'unknown', 'storedLogin': match['storedLogin'],
                'elapsedMs': elapsed, 'conditions': conditions,
            }
    return FAILURE_UNAVAILABLE, None


def failure_details(output, class_name, methods):
    """Extract proof-safe literals and strictly typed Workspace readiness observations.

    Never copy exception messages, arbitrary stack frames or UI trees to artifacts.
    """
    source_path = Path(__file__).resolve().parent.parent / 'app/src/androidTest/java' / (class_name.replace('.', '/') + '.kt')
    source = source_path.read_text(encoding='utf-8')
    stages = set(re.findall(r'stage = "([^"\n]+)"', source))
    stages.update(re.findall(r'downloadAndCheck\([^\n]+, "([^"\n]+)"\)', source))
    expanded = {item.replace('$fileProtocol', protocol) for item in stages for protocol in ('AgentFiles', 'SshFiles')}
    expanded.update(item + ' refresh' for item in list(expanded))
    safe_stages = {item for item in expanded if re.fullmatch(r"[A-Za-z0-9 /_'\-]{1,120}", item)}
    assertions = {item for item in re.findall(r'assert\w+\("([^"\n]+)"', source)
                  if re.fullmatch(r"[A-Za-z0-9 /_'\-]{1,160}", item)}
    details = {}
    readiness = {}
    workspace_class, workspace_methods = EXPECTED['workspace']
    actual_class = None
    name = None
    stack = None
    for line in output.splitlines():
        if line.startswith('INSTRUMENTATION_STATUS: class='):
            actual_class = line.split('=', 1)[1]
        elif line.startswith('INSTRUMENTATION_STATUS: test='):
            name = line.split('=', 1)[1]
        elif line.startswith('INSTRUMENTATION_STATUS: stack='):
            stack = line.split('=', 1)[1]
        elif line.startswith('INSTRUMENTATION_STATUS_CODE: '):
            if name in methods and line.split(': ', 1)[1] in ('-1', '-2'):
                stack = stack or ''
                detail = FAILURE_UNAVAILABLE
                readiness.pop(name, None)
                if 'workspace-readiness' in stack or stack.startswith((WORKSPACE_RUNTIME_STACK, WORKSPACE_STORED_LOGIN_STACK)):
                    # A malformed or misplaced readiness record must not reach the general stack parser.
                    if actual_class == class_name == workspace_class and name in workspace_methods:
                        detail, evidence = workspace_failure_detail(stack)
                        if evidence is not None:
                            readiness[name] = evidence
                else:
                    wrapped = re.fullmatch(r'java\.lang\.AssertionError: Live (?:fixture step failed:|workspace failed at) (.+?) \(([A-Za-z][A-Za-z0-9]{0,60})(?:[;)].*)?', stack)
                    if wrapped and wrapped.group(1) in safe_stages:
                        detail = wrapped.group(1) + ' (' + wrapped.group(2) + ')'
                    else:
                        for assertion in sorted(assertions, key=len, reverse=True):
                            if stack.startswith('java.lang.AssertionError: ' + assertion):
                                detail = assertion
                                break
                details[name] = detail
            actual_class = None
            name = None
            stack = None
    return details, readiness


def collect(directory):
    directory = Path(directory)
    rows = []
    complete = True
    try:
        class_lines = (directory / 'classes.txt').read_text().splitlines()
    except OSError:
        class_lines = []
    for label, (class_name, methods) in EXPECTED.items():
        try:
            raw = (directory / f'instrument-{label}.txt').read_text(errors='replace')
        except OSError:
            raw = ''
        statuses, ended = parse(raw, class_name, methods)
        entries = [line.split() for line in class_lines if line.split()[:1] == [label]]
        command_ok = len(entries) == 1 and len(entries[0]) == 4 and entries[0][1:3] == [class_name, '0']
        duration = None
        if len(entries) == 1 and len(entries[0]) == 4 and entries[0][3].isdigit():
            duration = int(entries[0][3])
        complete &= ended and command_ok and all(status == 'passed' for status in statuses.values())
        details, readiness = failure_details(raw, class_name, methods)
        rows.append({'class': class_name, 'durationSeconds': duration, 'commandSucceeded': command_ok,
                     'instrumentationFinished': ended, 'tests': statuses,
                     'failureDetails': details, 'readinessDetails': readiness})
    return rows, complete and len(class_lines) == len(EXPECTED)


def safe_version(value):
    # Version values are non-secret but may contain Markdown delimiters; reject arbitrary text.
    text = str(value)
    return text if re.fullmatch(r'[a-zA-Z0-9 ._+:/(),=@\-]{1,250}', text) else 'unavailable'


def stored_control_trace(raw):
    """Accept only the temporary Companion probe's fixed, bounded wire format."""
    header = 'stored-control-trace truncated='
    lines = [line for line in raw.splitlines() if line.startswith('stored-control-trace')]
    if not lines:
        return {'status': 'unavailable'}
    invalid = {'status': 'rejected'}
    if len(lines) != 1 or len(lines[0]) > 4096 or not lines[0].startswith(header):
        return invalid
    truncated, *tokens = lines[0][len(header):].split(' ')
    if truncated not in ('true', 'false') or len(tokens) > 32:
        return invalid

    phases = ('PREPARING', 'PREPARATION_READY', 'PREPARATION_STOPPED', 'NETWORK_WAIT',
              'SOCKET_CREATE', 'SOCKET_OPEN', 'SOCKET_FAILED_BEFORE_OPEN', 'STALE_CALLBACK')
    stop_reasons = (
        'AUTOMATIC_SIGN_IN_BLOCKED', 'INVALID_SERVER', 'BLANK_USERNAME', 'INITIAL_CREDENTIALS_UNAVAILABLE',
        'CREDENTIAL_SNAPSHOT_NOT_CURRENT', 'CREDENTIAL_REREAD_MISSING', 'CREDENTIAL_REREAD_UNREADABLE',
        'CREDENTIAL_REREAD_UNAVAILABLE', 'CREDENTIAL_REREAD_MISMATCH', 'ACCESS_KEY_SNAPSHOT_NOT_CURRENT',
        'OPERATION_REPLACED', 'OPERATION_NOT_CURRENT', 'SIGN_IN_RECORDS_CHANGED', 'CONTROL_REQUEST_UNAVAILABLE',
        'CANCELLED', 'INTERNAL_FAILURE',
    )
    pattern = re.compile(r'([1-9][0-9]{0,2}):([0-9]{1,3}):(' + '|'.join(phases) +
                         r'):([0-9]{1,6})(?::(' + '|'.join(stop_reasons) + r'))?')
    attempts = {}
    events = []
    for token in tokens:
        match = pattern.fullmatch(token)
        if not match:
            return invalid
        attempt, socket, phase, elapsed, reason = match.groups()
        attempt, socket, elapsed = int(attempt), int(socket), int(elapsed)
        if (phase in phases[:4]) != (socket == 0):
            return invalid
        if reason is not None and phase != 'PREPARATION_STOPPED':
            return invalid
        if phase == 'PREPARING':
            if attempt != len(attempts) + 1:
                return invalid
            attempts[attempt] = {'sockets': 0, 'elapsed': elapsed}
        current = attempts.get(attempt)
        if current is None or elapsed < current['elapsed']:
            return invalid
        current['elapsed'] = elapsed
        if phase == 'SOCKET_CREATE':
            if socket != current['sockets'] + 1:
                return invalid
            current['sockets'] = socket
        if socket > current['sockets']:
            return invalid
        event = {'attempt': attempt, 'socket': socket, 'phase': phase, 'elapsedMs': elapsed}
        if reason is not None:
            event['stopReason'] = reason
        events.append(event)

    latest = max(attempts, default=0)
    last = next((e['phase'] for e in reversed(events) if e['attempt'] == latest and e['phase'] != 'STALE_CALLBACK'), None)
    return {'status': 'recorded', 'truncated': truncated == 'true', 'latestAttempt': latest,
            'lastPhase': last, 'events': events}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--results', type=Path, required=True)
    parser.add_argument('--versions', type=Path, required=True)
    parser.add_argument('--summary', type=Path, required=True)
    parser.add_argument('--report', type=Path, required=True)
    args = parser.parse_args()
    rows, success = collect(args.results)
    trace_path = args.results / 'stored-control-trace.txt'
    try:
        trace = stored_control_trace(trace_path.read_text(errors='replace'))
    except OSError:
        trace = {'status': 'unavailable'}
    versions = {}
    try:
        data = json.loads(args.versions.read_text())
        for key in ('meshcentral', 'agentRelease', 'agentSha384', 'agentReportedVersion', 'agentCore',
                    'node', 'openssh', 'mobileCompanion', 'runnerKernel'):
            if data.get(key) is not None:
                versions[key] = safe_version(data[key])
    except (OSError, ValueError):
        success = False
    try:
        for line in (args.results / 'device.txt').read_text().splitlines():
            key, sep, value = line.partition('=')
            if sep and key in ('fingerprint', 'release', 'sdk', 'security_patch', 'webview'):
                versions[key] = safe_version(value)
    except OSError:
        success = False
    success &= all(versions.get(key, 'unavailable') != 'unavailable' for key in ('meshcentral', 'agentRelease', 'fingerprint', 'webview')) and versions.get('sdk') == '35'
    counts = Counter(status for row in rows for status in row['tests'].values())
    lines = ['## Live acceptance (ordinary authorized scenarios)', '',
             f"**{'PASS' if success else 'FAIL'}** — {counts['passed']}/{sum(counts.values())} passed; "
             f"{counts['skipped']} skipped; {counts['failed'] + counts['error']} failed/error; "
             f"{counts['not run'] + counts['incomplete/duplicate']} missing/incomplete.", '',
             '### Versions', '', '| Component | Actual value |', '|---|---|']
    lines.extend(f'| {key} | {value} |' for key, value in versions.items())
    lines += ['', '### Cases', '', '| Test | Status |', '|---|---|']
    for row in rows:
        short = row['class'].rsplit('.', 1)[-1]
        lines.extend(f'| {short}.{name} | {status}' + (f' — {row["failureDetails"][name]}' if name in row['failureDetails'] else '') + ' |'
                     for name, status in row['tests'].items())
        lines.append(f"| {short} runner ({row['durationSeconds']}s) | {'complete' if row['commandSucceeded'] and row['instrumentationFinished'] else 'incomplete'} |")
    for row in rows:
        short = row['class'].rsplit('.', 1)[-1]
        for name, readiness in row['readinessDetails'].items():
            lines += ['', f'### Workspace readiness — {short}.{name}', '',
                      f"Stored-login call: `{readiness['storedLogin']}`. Elapsed: {readiness['elapsedMs']} ms.", '',
                      'Scope: observations of client state. Sign-in for an individual socket: unknown.', '',
                      '| Condition | Last observed | First observed true (ms) |', '|---|---|---|']
            for label, sample in readiness['conditions'].items():
                first = sample['firstObservedMs']
                last = sample['lastObserved']
                lines.append(f"| {label} | {'unknown' if last is None else str(last).lower()} | {'not observed' if first is None else first} |")
    if trace['status'] != 'unavailable':
        lines += ['', '### Stored control trace (Companion)', '', f"Trace status: {trace['status']}.", '']
        if trace['status'] == 'recorded':
            lines += [f"Truncated: {str(trace['truncated']).lower()}.", '',
                      '| Attempt | Socket | Phase | Elapsed (ms) | Stop reason |', '|---|---|---|---|---|']
            for event in trace['events']:
                lines.append(f"| {event['attempt']} | {event['socket']} | {event['phase']} | "
                             f"{event['elapsedMs']} | {event.get('stopReason', '—')} |")
    lines += ['', 'Excluded: SFTP denial/hazard scenarios, limited server rights, 2FA, real computers and physical phones.', '']
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps({'success': success, 'versions': versions, 'classes': rows,
                                      'counts': dict(counts), 'storedControlTrace': trace}, indent=2) + '\n')
    with args.summary.open('a') as handle:
        handle.write('\n'.join(lines))
    return 0 if success else 1


if __name__ == '__main__':
    raise SystemExit(main())
