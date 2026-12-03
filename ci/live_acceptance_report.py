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
        rows.append({'class': class_name, 'durationSeconds': duration, 'commandSucceeded': command_ok,
                     'instrumentationFinished': ended, 'tests': statuses})
    return rows, complete and len(class_lines) == len(EXPECTED)


def safe_version(value):
    # Version values are non-secret but may contain Markdown delimiters; reject arbitrary text.
    text = str(value)
    return text if re.fullmatch(r'[a-zA-Z0-9 ._+:/(),=@\-]{1,250}', text) else 'unavailable'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--results', type=Path, required=True)
    parser.add_argument('--versions', type=Path, required=True)
    parser.add_argument('--summary', type=Path, required=True)
    parser.add_argument('--report', type=Path, required=True)
    args = parser.parse_args()
    rows, success = collect(args.results)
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
        lines.extend(f'| {short}.{name} | {status} |' for name, status in row['tests'].items())
        lines.append(f"| {short} runner ({row['durationSeconds']}s) | {'complete' if row['commandSucceeded'] and row['instrumentationFinished'] else 'incomplete'} |")
    lines += ['', 'Excluded: SFTP denial/hazard scenarios, limited server rights, 2FA, real computers and physical phones.', '']
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps({'success': success, 'versions': versions, 'classes': rows, 'counts': dict(counts)}, indent=2) + '\n')
    with args.summary.open('a') as handle:
        handle.write('\n'.join(lines))
    return 0 if success else 1


if __name__ == '__main__':
    raise SystemExit(main())
