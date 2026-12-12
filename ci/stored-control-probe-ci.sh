#!/usr/bin/env bash
set -euo pipefail
out="$1/meshpilot-synthetic-instrument.txt"
probe_class=ru.papajon.meshcentralmobile.security.StoredControlPathProbeTest
adb install -r -t app/build/outputs/apk/direct/debug/app-direct-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/direct/debug/app-direct-debug-androidTest.apk
status=0
timeout 90s adb shell am instrument -w -r -e class "$probe_class" io.github.papajon123.meshcentral.debug.test/androidx.test.runner.AndroidJUnitRunner > "$out" 2>&1 || status=$?
PYTHONPATH=ci python3 -c 'import sys; from pathlib import Path; from live_acceptance_report import parse; names=("failedCredentialRereadStopsPreparationAndFailsTheWorkspaceGate","preparedLoginWaitsForNetworkAndCanReachReadinessWhenItReturns","socketCreationCanBeObservedBeforeTheUpgradeCompletes","rejectedUpgradeCreatesASocketAndFailsBeforeItOpens","delayedFailureOfReplacedSocketKeepsItsOriginalAttempt","expiredOperationStopsAccessKeyPreparationAfterCredentialReread","cancelledCredentialRereadRecordsCancellationForItsAttempt"); data=Path(sys.argv[1]).read_text(errors="replace"); statuses,finished=parse(data,sys.argv[2],names); print(statuses); print("Instrumentation completed:",finished); raise SystemExit(0 if finished and sys.argv[3]=="0" and set(statuses.values())=={"passed"} else 1)' "$out" "$probe_class" "$status"
