#!/usr/bin/env bash
# Run the ordinary connection, workspace and file-transfer acceptance cases.
# The report validator, not adb's exit status alone, decides the verdict.
set -uo pipefail
out=$1
umask 077
test "${RUNNER_ENVIRONMENT:-}" = github-hosted || exit 2
pkg=io.github.papajon123.meshcentral.debug
apk=app/build/outputs/apk/direct/debug/app-direct-debug.apk
test_apk=app/build/outputs/apk/androidTest/direct/debug/app-direct-debug-androidTest.apk
live_fixture=http://10.0.2.2:19857/fixture
mkdir -p "$out"

prepare_device() {
  timeout 60s adb wait-for-device || return 1
  adb install -r -t "$apk" || return 1
  adb install -r -t "$test_apk" || return 1
  runner=$(adb shell pm list instrumentation | tr -d '\r' | sed -n "s/^instrumentation:\(.*\) (target=$pkg)$/\1/p" | head -n 1) ||
    [[ ${LIVE_SUITE:-ordinary} != clipboard-x11 ]] || return 1
  [ -n "$runner" ] || { echo "No instrumentation targets $pkg" >&2; return 1; }
}

if [[ ${LIVE_SUITE:-ordinary} == clipboard-x11 ]]; then
  prepare_device >/dev/null 2>&1 || {
    python3 ci/live-acceptance/clipboard.py --setup-failed
    exit 1
  }
else
  prepare_device || exit 1
fi
adb shell settings put secure show_ime_with_hard_keyboard 1
adb shell settings put global hide_error_dialogs 1 || true

# Device facts for the run summary.
{
  echo "fingerprint=$(adb shell getprop ro.build.fingerprint | tr -d '\r')"
  echo "release=$(adb shell getprop ro.build.version.release | tr -d '\r')"
  echo "sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  echo "security_patch=$(adb shell getprop ro.build.version.security_patch | tr -d '\r')"
  echo "webview=$(adb shell dumpsys webviewupdate | tr -d '\r' | sed -n 's/^ *Current WebView package (name, version): (\(.*\))$/\1/p' | head -n 1)"
} > "$out/device.txt"
adb shell dumpsys webviewupdate > "$out/webview-provider.txt" 2>&1 || true

run_class() {
  local label=$1 class=$2
  shift 2
  local started ended
  started=$(date +%s)
  echo "::group::$label"
  # `am instrument -w` has no own deadline; a hung relay must not hold the job until its timeout.
  timeout "${deadline:-45m}" adb shell am instrument -w -r -e class "$class" "$@" "$runner" > "$out/instrument-$label.txt" 2>&1
  local status=$?
  ended=$(date +%s)
  echo "$label $class $status $((ended - started))" >> "$out/classes.txt"
  echo "Instrumentation command exit: $status, duration: $((ended - started))s"
  echo "::endgroup::"
}

: > "$out/classes.txt"
if [[ ${LIVE_SUITE:-ordinary} == clipboard-x11 ]]; then
  exec timeout 18m python3 ci/live-acceptance/clipboard.py "$runner"
fi
if [[ ${LIVE_SUITE:-ordinary} == access ]]; then
  deadline=10m run_class access ru.papajon.meshcentralmobile.mesh.LiveAccessAcceptanceTest -e liveAccess isolated
  exit 0
fi
run_class session ru.papajon.meshcentralmobile.mesh.session.LiveSessionAcceptanceTest -e liveFixture "$live_fixture"
run_class workspace ru.papajon.meshcentralmobile.workspace.LiveWorkspaceAcceptanceTest -e liveFixture "$live_fixture"
exit 0
