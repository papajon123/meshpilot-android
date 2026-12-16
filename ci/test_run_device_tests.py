"""Shard and retry wiring of ci/run-device-tests.sh, exercised with stub gradlew/adb."""
import os
import shutil
import subprocess
import tempfile
import textwrap
import unittest
from pathlib import Path

SCRIPT = Path(__file__).resolve().parent / "run-device-tests.sh"
BASH = shutil.which("bash")
SHARD_FLAG = "-Pandroid.testInstrumentationRunnerArguments.numShards="
INDEX_FLAG = "-Pandroid.testInstrumentationRunnerArguments.shardIndex="
FLAVORS = Path("app/build/outputs/androidTest-results/connected/debug/flavors")
STORE_XML = """<testsuites tests="3" errors="0">
  <testsuite tests="2">
    <testcase classname="ru.papajon.meshcentralmobile.update.PlayDistributionTest" name="storeBuildShowsNoSupportCard"/>
    <testcase classname="ru.papajon.meshcentralmobile.update.PlayDistributionTest"
              name="playNeverOffersOrChecksExternalUpdatesEvenAfterADirectInstall"/>
  </testsuite>
  <testsuite tests="1">
    <testcase classname="ru.papajon.meshcentralmobile.update.PlayPrivacyPolicyTest"
              name="policyOpensOfflineWithoutAServerAccountAndCanBeDismissed"/>
  </testsuite>
</testsuites>"""


@unittest.skipUnless(BASH, "bash is not available")
class RunDeviceTestsTest(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(shutil.rmtree, self.tmp, True)
        (self.tmp / "ci").mkdir()
        for name in (SCRIPT.name, "verify_store_tests.py", "failed_device_tests.py"):
            shutil.copyfile(SCRIPT.with_name(name), self.tmp / "ci" / name)
        (self.tmp / "valid.xml").write_text(STORE_XML)
        self.bin = self.tmp / "bin"
        self.bin.mkdir()
        self.log = self.tmp / "calls.log"
        self.stub("gradlew", f"""
            echo "gradlew $*" >> "$CALL_LOG"
            flavors={FLAVORS}
            case "$*" in *connectedDirectDebugAndroidTest*)
                mkdir -p "$flavors/direct"
                failure=""
                if [ -n "${{FAIL_FIRST:-}}" ] && [ ! -e "$CALL_LOG.failed" ]; then
                    touch "$CALL_LOG.failed"
                    failure="<failure/>"
                fi
                echo '<testsuite><testcase classname="a.B" name="c">'"$failure"'</testcase></testsuite>' > "$flavors/direct/TEST.xml"
                [ -z "$failure" ]
                exit $?;;
            esac
            if [ -e "$CALL_LOG.play" ]; then
                status=${{RETRY_STATUS:-0}}
                source=${{RETRY_XML:-valid.xml}}
            else
                touch "$CALL_LOG.play"
                status=${{FIRST_STATUS:-0}}
                source=${{FIRST_XML:-valid.xml}}
            fi
            if [ "$source" = none ]; then exit "$status"; fi
            for flavor in play rustore; do
                mkdir -p "$flavors/$flavor"
                file=valid.xml
                if [ "$flavor" = "${{TARGET:-rustore}}" ]; then file="$source"; fi
                if [ "$file" != missing ]; then cp "$file" "$flavors/$flavor/TEST.xml"; fi
            done
            exit "$status"
        """, directory=self.tmp)
        self.stub("adb", 'exit 0')

    def stub(self, name, body, directory=None):
        path = (directory or self.bin) / name
        path.write_text("#!/usr/bin/env bash\n" + textwrap.dedent(body).strip() + "\n", newline="\n")
        path.chmod(0o755)

    def run_script(self, **env):
        for log in self.tmp.glob("calls.log*"):
            log.unlink()
        full_env = dict(os.environ, CALL_LOG=str(self.log), PATH=f"{self.bin}{os.pathsep}{os.environ['PATH']}")
        full_env.pop("NUM_SHARDS", None)
        full_env.pop("SHARD_INDEX", None)
        full_env.update(env)
        result = subprocess.run([BASH, "ci/run-device-tests.sh"], cwd=self.tmp, env=full_env,
                                capture_output=True, text=True, timeout=60)
        calls = self.log.read_text().splitlines() if self.log.exists() else []
        return result.returncode, [c for c in calls if c.startswith("gradlew")], calls

    def test_unsharded_runs_direct_suite_then_play_suite(self):
        status, gradle, _ = self.run_script()
        self.assertEqual(0, status)
        self.assertEqual(2, len(gradle))
        self.assertIn("connectedDirectDebugAndroidTest", gradle[0])
        self.assertNotIn(SHARD_FLAG, gradle[0])
        self.assertIn("connectedPlayDebugAndroidTest", gradle[1])

    def test_first_shard_runs_only_its_part_without_play_suite(self):
        status, gradle, _ = self.run_script(NUM_SHARDS="2", SHARD_INDEX="0")
        self.assertEqual(0, status)
        self.assertEqual(1, len(gradle))
        self.assertIn(SHARD_FLAG + "2", gradle[0])
        self.assertIn(INDEX_FLAG + "0", gradle[0])

    def test_last_shard_also_runs_play_suite_once(self):
        status, gradle, _ = self.run_script(NUM_SHARDS="2", SHARD_INDEX="1")
        self.assertEqual(0, status)
        self.assertEqual(2, len(gradle))
        self.assertIn(INDEX_FLAG + "1", gradle[0])
        self.assertIn("connectedPlayDebugAndroidTest", gradle[1])
        self.assertIn("connectedRustoreDebugAndroidTest", gradle[1])
        self.assertNotIn(SHARD_FLAG, gradle[1])

    def test_retry_names_failed_tests_without_shard_arguments(self):
        status, gradle, _ = self.run_script(NUM_SHARDS="2", SHARD_INDEX="0", FAIL_FIRST="1")
        self.assertEqual(0, status)
        self.assertEqual(2, len(gradle))
        self.assertIn(SHARD_FLAG + "2", gradle[0])
        self.assertIn("class=a.B#c", gradle[1])
        self.assertNotIn(SHARD_FLAG, gradle[1])
        self.assertNotIn(INDEX_FLAG, gradle[1])
        self.assertTrue((self.tmp / FLAVORS / "direct/TEST.xml").exists())

    def test_play_suite_is_rerun_completely_once(self):
        status, gradle, _ = self.run_script(NUM_SHARDS="2", SHARD_INDEX="1", FIRST_STATUS="7")
        self.assertEqual(0, status)
        play = [call for call in gradle if "connectedPlayDebugAndroidTest" in call]
        self.assertEqual(2, len(play))
        self.assertEqual(play[0], play[1])
        self.assertIn("PlayDistributionTest,", play[1])
        self.assertIn("connectedRustoreDebugAndroidTest", play[1])

    def test_play_suite_failing_twice_fails_the_shard(self):
        status, gradle, _ = self.run_script(FIRST_STATUS="7", RETRY_STATUS="9")
        self.assertEqual(9, status)
        self.assertEqual(2, len([call for call in gradle if "connectedPlayDebugAndroidTest" in call]))

    def test_zero_exit_retry_without_any_xml_preserves_failure(self):
        status, gradle, _ = self.run_script(FIRST_STATUS="7", RETRY_XML="none")
        self.assertEqual(7, status)
        self.assertEqual(3, len(gradle))

    def test_store_retry_keeps_both_direct_attempts(self):
        status, gradle, _ = self.run_script(FAIL_FIRST="1", FIRST_STATUS="7")
        self.assertEqual(0, status)
        self.assertEqual(4, len(gradle))
        root = self.tmp / "app/build/outputs/androidTest-results"
        direct = Path("connected/debug/flavors/direct/TEST.xml")
        self.assertIn("<failure/>", (root / "first-attempt" / direct).read_text())
        self.assertNotIn("<failure/>", (root / direct).read_text())

    def test_zero_exit_with_invalid_first_report_requires_a_complete_retry(self):
        status, gradle, _ = self.run_script(FIRST_XML="missing", TARGET="play")
        self.assertEqual(0, status)
        self.assertEqual(3, len(gradle))

    def test_stale_reports_cannot_supply_a_missing_flavor_on_either_attempt(self):
        for flavor in ("play", "rustore"):
            with self.subTest(flavor=flavor):
                old = self.tmp / FLAVORS / flavor / "old.xml"
                old.parent.mkdir(parents=True, exist_ok=True)
                old.write_text(STORE_XML)
                status, gradle, _ = self.run_script(FIRST_XML="missing", RETRY_XML="missing", TARGET=flavor)
                self.assertEqual(1, status)
                self.assertEqual(3, len(gradle))
                self.assertFalse(old.exists())

    def test_retry_cannot_replace_failure_with_invalid_xml(self):
        for label, xml in {
            "missing": None,
            "empty": "",
            "truncated": STORE_XML[:-10],
            "no cases": '<testsuite tests="0"/>',
            "partial": STORE_XML.split('  <testsuite tests="1">')[0].replace('tests="3"', 'tests="2"') + "</testsuites>",
            "duplicate": STORE_XML.replace("storeBuildShowsNoSupportCard",
                                           "playNeverOffersOrChecksExternalUpdatesEvenAfterADirectInstall"),
            "wrong test": STORE_XML.replace("storeBuildShowsNoSupportCard", "unrelated"),
            "wrong count": STORE_XML.replace('tests="2"', 'tests="3"'),
            "suite errors": STORE_XML.replace('errors="0"', 'errors="1"'),
            "suite skips": STORE_XML.replace('errors="0"', 'skipped="1"'),
            **{tag: STORE_XML.replace('/>', f'><{tag}/></testcase>', 1) for tag in ("failure", "error", "skipped")},
        }.items():
            with self.subTest(label=label):
                if xml is not None:
                    (self.tmp / "invalid.xml").write_text(xml)
                status, gradle, _ = self.run_script(FIRST_STATUS="7", RETRY_XML="missing" if xml is None else "invalid.xml")
                self.assertEqual(7, status)
                self.assertEqual(3, len(gradle))

    def test_archive_failure_stops_retry_and_preserves_original_status(self):
        for command in ("mkdir", "mv"):
            with self.subTest(command=command):
                self.stub(command, f"""
                    case "$*" in *first-attempt*rustore*|*first-attempt*/flavors) exit 6;; esac
                    exec "{shutil.which(command)}" "$@"
                """)
                status, gradle, _ = self.run_script(FIRST_STATUS="7")
                self.assertEqual(7, status)
                self.assertEqual(2, len(gradle))
                (self.bin / command).unlink()

    def test_store_retry_stops_at_play_without_reusing_first_rustore_report(self):
        self.stub("gradlew", """
            case "$*" in *connectedDirectDebugAndroidTest*) exit 0;; esac
            for root in app/build/outputs/androidTest-results app/build/reports/androidTests; do
                flavors="$root/connected/debug/flavors"
                mkdir -p "$flavors/play"
                if [ -e "$CALL_LOG.retry" ]; then
                    echo failed > "$flavors/play/result"
                else
                    mkdir -p "$flavors/rustore"
                    echo passed > "$flavors/play/result"
                    echo failed > "$flavors/rustore/result"
                fi
            done
            if [ -e "$CALL_LOG.retry" ]; then exit 7; fi
            touch "$CALL_LOG.retry"
            exit 1
        """, directory=self.tmp)
        status, _, _ = self.run_script()
        self.assertEqual(7, status)
        for folder in ("outputs/androidTest-results", "reports/androidTests"):
            root = self.tmp / "app/build" / folder
            first = root / "first-attempt/connected/debug/flavors"
            retry = root / "connected/debug/flavors"
            self.assertEqual("passed", (first / "play/result").read_text().strip())
            self.assertEqual("failed", (first / "rustore/result").read_text().strip())
            self.assertEqual("failed", (retry / "play/result").read_text().strip())
            self.assertFalse((retry / "rustore").exists())

    def test_error_dialogs_are_hidden_before_tests(self):
        self.stub("adb", 'echo "adb $*" >> "$CALL_LOG"')
        self.run_script()
        calls = self.log.read_text().splitlines()
        hide = calls.index("adb shell settings put global hide_error_dialogs 1")
        first_gradle = next(i for i, c in enumerate(calls) if c.startswith("gradlew"))
        self.assertLess(hide, first_gradle)

    def test_invalid_shard_configuration_fails_before_running_tests(self):
        for env in ({"NUM_SHARDS": "2", "SHARD_INDEX": "2"}, {"NUM_SHARDS": "0", "SHARD_INDEX": "0"},
                    {"NUM_SHARDS": "x", "SHARD_INDEX": "0"}):
            with self.subTest(env=env):
                status, gradle, _ = self.run_script(**env)
                self.assertEqual(2, status)
                self.assertEqual([], gradle)


if __name__ == "__main__":
    unittest.main()
