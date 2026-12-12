#!/usr/bin/env bash
set -euo pipefail
out="$1/meshpilot-synthetic-instrument.txt"
probe_class=ru.papajon.meshcentralmobile.workspace.LiveWorkspaceFixtureProfileTest
adb install -r -t app/build/outputs/apk/direct/debug/app-direct-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/direct/debug/app-direct-debug-androidTest.apk
status=0
timeout 90s adb shell am instrument -w -r -e class "$probe_class" io.github.papajon123.meshcentral.debug.test/androidx.test.runner.AndroidJUnitRunner > "$out" 2>&1 || status=$?
PYTHONPATH=ci python3 -c 'import sys; from pathlib import Path; from live_acceptance_report import parse; name="retainedWorkspaceCanStartStoredLoginAfterFixtureSettingsAreRestored"; data=Path(sys.argv[1]).read_text(errors="replace"); statuses,finished=parse(data,sys.argv[2],(name,)); failed_gate=any(line.startswith("INSTRUMENTATION_STATUS: stack=java.lang.AssertionError: The saved sign-in did not reach the network gate") for line in data.splitlines()); print(statuses); print("Instrumentation completed:",finished); print("Expected preparation gate assertion observed:",failed_gate); raise SystemExit(0 if finished and sys.argv[3]=="0" and (statuses[name]=="passed" if sys.argv[4]=="pass" else statuses[name]=="failed" and failed_gate) else 1)' "$out" "$probe_class" "$status" fail
