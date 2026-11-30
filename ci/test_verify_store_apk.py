"""Contract tests for the RuStore store APK: ci/verify_store_apk.py and the unsigned mode of verify_apk.py."""
import re
import sys
import tempfile
import unittest
import zipfile
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import verify_apk
import verify_store_apk as store

ROOT = Path(__file__).resolve().parent.parent
PACKAGE = "io.github.papajon123.meshcentral"
SUPPORT = b"https://boosty.to/papajon123"


def dexdump(fields, *, other_first=True):
    """Minimal `dexdump` output with the app's BuildConfig, optionally after a library's BuildConfig."""
    lines = []
    if other_first:
        lines += ["  Class descriptor  : 'Landroidx/window/core/BuildConfig;'", "  Static fields     -",
                  "      name          : 'FLAVOR'", "      value         : \"library\""]
    lines += [f"  Class descriptor  : '{store.BUILD_CONFIG}'", "  Access flags      : 0x0011 (PUBLIC FINAL)",
              "  Static fields     -"]
    for index, (name, value) in enumerate(fields.items()):
        lines += [f"    #{index}              : (in {store.BUILD_CONFIG})",
                  f"      name          : '{name}'", "      access        : 0x0019 (PUBLIC STATIC FINAL)",
                  f"      value         : {value}"]
    lines += ["  Instance fields   -", "  Direct methods    -", "      name          : '<init>'"]
    return [line + "\n" for line in lines]


STORE_FIELDS = {"APPLICATION_ID": f'"{PACKAGE}"', "BUILD_TYPE": '"release"', "DEBUG": "false",
                "EXTERNAL_UPDATES_ENABLED": "false", "FLAVOR": '"rustore"', "SUPPORT_URL": '""',
                "VERSION_CODE": "49", "VERSION_NAME": '"0.13.0"'}


def policy(language, flavor="rustore"):
    return (ROOT / f"app/src/{flavor}/assets/privacy.{language}.txt").read_bytes()


def make_apk(path, *, dex=b"dex\n", extra=None, policies=None):
    policies = {"en": policy("en"), "ru": policy("ru")} if policies is None else policies
    with zipfile.ZipFile(path, "w", zipfile.ZIP_DEFLATED) as archive:
        archive.writestr("classes.dex", dex)
        archive.writestr("resources.arsc", b"api.github.com GitHub")
        for language, data in policies.items():
            archive.writestr(f"assets/privacy.{language}.txt", data)
        for name, data in (extra or {}).items():
            archive.writestr(name, data)
    return path


class BuildConfigParsing(unittest.TestCase):
    def test_reads_only_the_app_build_config(self):
        fields = store.parse_build_config(dexdump(STORE_FIELDS))
        self.assertEqual("rustore", fields["FLAVOR"])
        self.assertIs(False, fields["EXTERNAL_UPDATES_ENABLED"])
        self.assertEqual("", fields["SUPPORT_URL"])
        self.assertEqual(49, fields["VERSION_CODE"])

    def test_missing_build_config_fails_closed(self):
        with self.assertRaisesRegex(SystemExit, "no MeshPilot BuildConfig"):
            store.parse_build_config(["  Class descriptor  : 'Lother/BuildConfig;'\n"])


class Contents(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.apk = Path(self.temp.name) / "store.apk"

    def tearDown(self):
        self.temp.cleanup()

    def test_bundled_rustore_policy_and_no_store_references(self):
        make_apk(self.apk)
        hashes = store.check_contents(self.apk, "rustore", (SUPPORT,))
        self.assertEqual({"en", "ru"}, set(hashes))

    def test_rejects_other_store_links_and_the_support_link(self):
        for needle in (b"https://play.google.com/store/apps", b"market://details?id=x", b"Google Play", SUPPORT):
            with self.subTest(needle=needle):
                make_apk(self.apk, dex=b"code " + needle)
                with self.assertRaisesRegex(SystemExit, "Store APK contains"):
                    store.check_contents(self.apk, "rustore", (SUPPORT,))

    def test_rejects_the_google_play_policy(self):
        make_apk(self.apk, policies={"en": policy("en", "play"), "ru": policy("ru")})
        with self.assertRaisesRegex(SystemExit, "Google Play"):
            store.check_contents(self.apk, "rustore", (SUPPORT,))

    def test_rejects_a_modified_or_missing_policy(self):
        make_apk(self.apk, policies={"en": policy("en") + b"\nchanged", "ru": policy("ru")})
        with self.assertRaisesRegex(SystemExit, "differs"):
            store.check_contents(self.apk, "rustore", (SUPPORT,))
        make_apk(self.apk, policies={"en": policy("en")})
        with self.assertRaisesRegex(SystemExit, "no bundled privacy policy"):
            store.check_contents(self.apk, "rustore", (SUPPORT,))


class StoreContract(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.apk = make_apk(Path(self.temp.name) / "store.apk")
        self.identity = {"applicationId": PACKAGE, "versionCode": 49, "versionName": "0.13.0",
                         "sha256": "0" * 64, "certificateSha256": "a" * 64, "sizeBytes": 1}

    def tearDown(self):
        self.temp.cleanup()

    def run_verify(self, overrides=None, **kwargs):
        fields = store.parse_build_config(dexdump({**STORE_FIELDS, **(overrides or {})}))
        with mock.patch.object(store.verify_apk, "verify", return_value=dict(self.identity)) as identity, \
                mock.patch.object(store, "build_config", return_value=fields):
            report = store.verify(self.apk, "rustore", "0.13.0", **kwargs)
        return report, identity

    def test_report_records_the_store_contract(self):
        report, identity = self.run_verify(code=49)
        identity.assert_called_once_with(self.apk, "0.13.0", require_signed=True)
        self.assertEqual("rustore", report["distribution"])
        self.assertIs(True, report["signed"])
        self.assertIs(False, report["externalUpdatesEnabled"])
        self.assertEqual("", report["supportUrl"])
        self.assertEqual("a" * 64, report["certificateSha256"])

    def test_unsigned_ci_mode_skips_only_signature_checks(self):
        report, identity = self.run_verify(signed=False)
        identity.assert_called_once_with(self.apk, "0.13.0", require_signed=False)
        self.assertIs(False, report["signed"])

    def test_rejects_direct_or_debug_behaviour(self):
        cases = {"EXTERNAL_UPDATES_ENABLED": "true", "SUPPORT_URL": f'"{SUPPORT.decode()}"',
                 "FLAVOR": '"play"', "DEBUG": "true", "BUILD_TYPE": '"debug"', "VERSION_NAME": '"0.12.0"'}
        for field, value in cases.items():
            with self.subTest(field=field), self.assertRaisesRegex(SystemExit, f"BuildConfig.{field}"):
                self.run_verify({field: value})

    def test_rejects_a_version_code_other_than_the_release(self):
        with self.assertRaisesRegex(SystemExit, "version code 49 differs"):
            self.run_verify(code=50)

    def test_support_link_comes_from_the_direct_distribution(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        self.assertEqual(SUPPORT.decode(), store.direct_support_url(gradle))


class GradleContract(unittest.TestCase):
    def test_rustore_inherits_the_play_store_behaviour(self):
        gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
        block = re.search(r'listOf\("play", "rustore"\)\.forEach \{ store ->(.*?)\n        \}\n', gradle, re.S)
        self.assertIsNotNone(block, "play and rustore must share one store flavor definition")
        self.assertIn('buildConfigField("boolean", "EXTERNAL_UPDATES_ENABLED", "false")', block[1])
        self.assertIn('buildConfigField("String", "SUPPORT_URL", "\\"\\"")', block[1])


class ReleaseWiring(unittest.TestCase):
    """The tag release builds, verifies and retains the signed RuStore APK; checks build it unsigned."""
    build = (ROOT / "ci/build-release.sh").read_text(encoding="utf-8")
    release = (ROOT / ".github/workflows/release.yml").read_text(encoding="utf-8")
    checks = (ROOT / ".github/workflows/android.yml").read_text(encoding="utf-8")

    def test_signed_release_verifies_the_store_apk_with_signature_checks(self):
        self.assertIn("assembleRustoreRelease", self.build)
        command = re.search(r"python3 ci/verify_store_apk\.py (.*?)--output", self.build, re.S)
        self.assertIsNotNone(command)
        self.assertNotIn("--unsigned", command[1])
        self.assertIn('--code "$code"', command[1])

    def test_store_apk_is_retained_but_not_published_on_github(self):
        self.assertRegex(self.release, r"name: rustore-apk\n\s+path: \|\n\s+dist/rustore/\*\.apk\n\s+dist/rustore/rustore-apk-report\.json")
        publish = re.search(r"gh release create .*", self.release)[0]
        self.assertNotIn("rustore", publish)
        self.assertIn(" dist/*.apk ", publish)
        self.assertIn('"dist/rustore/meshpilot-rustore-', self.build)

    def test_android_checks_build_and_verify_the_store_variant(self):
        self.assertIn("assembleRustoreRelease", self.checks)
        self.assertIn("ci/verify_store_apk.py app/build/outputs/apk/rustore/release/app-rustore-release-unsigned.apk", self.checks)


class UnsignedIdentity(unittest.TestCase):
    """verify_apk.py against the current source version; the tools' output is simulated."""
    gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
    CODE = re.search(r"versionCode\s*=\s*(\d+)", gradle)[1]
    NAME = re.search(r'versionName\s*=\s*"([^"]+)"', gradle)[1]

    def outputs(self, *args):
        if args[1] == "verify":
            return ("Signer #1 certificate SHA-256 digest: " + "b" * 64 +
                    "\nVerified using v2 scheme (APK Signature Scheme v2): true\n")
        if args[1:3] == ("dump", "badging"):
            return f"package: name='{PACKAGE}' versionCode='{self.CODE}' versionName='{self.NAME}'\n"
        return "E: application\n  A: android:allowBackup(0x01010280)=(type 0x12)0x0\n"

    def run_identity(self, require_signed):
        with tempfile.TemporaryDirectory() as temp:
            apk = Path(temp) / "app.apk"
            apk.write_bytes(b"apk")
            with mock.patch.object(verify_apk, "tool", side_effect=lambda name: name), \
                    mock.patch.object(verify_apk, "run", side_effect=self.outputs) as run:
                return verify_apk.verify(apk, self.NAME, require_signed=require_signed), run

    def test_unsigned_mode_does_not_call_apksigner(self):
        report, run = self.run_identity(False)
        self.assertNotIn("apksigner", [call.args[0] for call in run.call_args_list])
        self.assertIsNone(report["certificateSha256"])
        self.assertEqual(int(self.CODE), report["versionCode"])

    def test_signed_mode_still_rejects_a_foreign_certificate(self):
        with self.assertRaisesRegex(SystemExit, "signing certificate"):
            self.run_identity(True)


if __name__ == "__main__":
    unittest.main()
