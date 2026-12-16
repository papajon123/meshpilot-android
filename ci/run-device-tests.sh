#!/usr/bin/env bash
# android-emulator-runner starts each script line in a separate shell. Keep status and diagnostics
# in this single process so reporting never changes a failed test result into success.
#
# Optional sharding: NUM_SHARDS=N SHARD_INDEX=i runs only AndroidJUnitRunner shard i of N.
# Every test belongs to exactly one shard, so the union of all shard jobs is the complete suite.
# A retry names its failed tests explicitly and therefore never carries shard arguments.
# The small store-distribution suite (Google Play and RuStore) runs once, in the last shard
# (or in an unsharded run).
set -uo pipefail
num_shards=${NUM_SHARDS:-1}
shard_index=${SHARD_INDEX:-0}
if ! [[ "$num_shards" =~ ^[1-9][0-9]*$ && "$shard_index" =~ ^[0-9]+$ ]] || [ "$shard_index" -ge "$num_shards" ]; then
  echo "Invalid shard configuration: NUM_SHARDS=$num_shards SHARD_INDEX=$shard_index" >&2
  exit 2
fi
shard_args=()
if [ "$num_shards" -gt 1 ]; then
  shard_args=(
    "-Pandroid.testInstrumentationRunnerArguments.numShards=$num_shards"
    "-Pandroid.testInstrumentationRunnerArguments.shardIndex=$shard_index"
  )
  echo "Running device-test shard $((shard_index + 1)) of $num_shards"
fi
adb shell settings put secure show_ime_with_hard_keyboard 1
# A slow emulator can leave the system launcher unresponsive after Home/PiP tests; its ANR dialog
# would take window focus from the app under test. Hide system error dialogs (Android 9+ honours it).
adb shell settings put global hide_error_dialogs 1 || true
results=app/build/outputs/androidTest-results
test_status=0
./gradlew --no-daemon --max-workers=2 --stacktrace connectedDirectDebugAndroidTest ${shard_args[@]+"${shard_args[@]}"} || test_status=$?
if [ "$test_status" -ne 0 ] && retry=$(python3 ci/failed_device_tests.py "$results"); then
  first_attempt=$(mktemp -d)
  cp -R "$results/." "$first_attempt/"
  echo "Retrying failed device tests once: $retry"
  test_status=0
  ./gradlew --no-daemon --max-workers=2 --stacktrace connectedDirectDebugAndroidTest \
    "-Pandroid.testInstrumentationRunnerArguments.class=$retry" || test_status=$?
  if [ "$test_status" -eq 0 ]; then
    python3 ci/failed_device_tests.py --verify-retry "$results" "$retry" || test_status=$?
  fi
  mkdir -p "$results/first-attempt"
  cp -R "$first_attempt/." "$results/first-attempt/"
fi
if [ "$test_status" -eq 0 ] && [ "$shard_index" -eq $((num_shards - 1)) ]; then
  play_classes='-Pandroid.testInstrumentationRunnerArguments.class=ru.papajon.meshcentralmobile.update.PlayDistributionTest,ru.papajon.meshcentralmobile.update.PlayPrivacyPolicyTest'
  # The store suite is two small classes run for both store flavors (Google Play and RuStore) in one
  # Gradle invocation; on failure rerun it completely once, never a subset.
  store_tasks=(connectedPlayDebugAndroidTest connectedRustoreDebugAndroidTest)
  store_reports=app/build/reports/androidTests
  store_path=connected/debug/flavors
  run_store_tests() {
    ./gradlew --no-daemon --max-workers=2 --stacktrace "${store_tasks[@]}" "$play_classes" || return $?
    python3 ci/verify_store_tests.py "$results" || return "${1:-1}"
  }

  archive_store_reports() {
    local root flavor path
    for root in "$results" "$store_reports"; do
      for flavor in play rustore; do
        path="$store_path/$flavor"
        if [ -d "$root/$path" ]; then
          mkdir -p "$root/first-attempt/$store_path" || return 1
          mv "$root/$path" "$root/first-attempt/$path" || return 1
        fi
      done
    done
  }

  # A reused workspace can contain reports from an earlier invocation. Only clear
  # generated store outputs, keeping Direct and its first attempt intact.
  for root in "$results" "$store_reports"; do
    for flavor in play rustore; do
      rm -rf "$root/$store_path/$flavor" "$root/first-attempt/$store_path/$flavor" || exit 1
    done
  done
  run_store_tests || test_status=$?
  if [ "$test_status" -ne 0 ] && archive_store_reports; then
    echo "Retrying the store distribution suite once"
    # Preserve the initial failure if Gradle returns zero without valid retry evidence.
    run_store_tests "$test_status"
    test_status=$?
  fi
fi
mkdir -p app/build/reports/webview
adb shell dumpsys webviewupdate > app/build/reports/webview/provider.txt || true
exit "$test_status"
