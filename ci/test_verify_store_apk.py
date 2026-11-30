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


def xmltree(allowBackup="0x0", **flags):
    """Minimal `aapt dump xmltree` of the manifest's application element."""
    attributes = {"allowBackup": allowBackup, **flags}
    lines = ["N: android=http://schemas.android.com/apk/res/android", "  E: manifest (line=2)",
             "    E: application (line=32)"]
    lines += [f"      A: android:{name}(0x{store.MANIFEST_FLAGS[name]:08x})="
              + (f"(type 0x12){value}" if value.startswith("0x") else value)
              for name, value in attributes.items() if value is not None]
    return "\n".join(lines) + "\n"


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


def flag(name, value="0x0", indent=6):
    return " " * indent + f"A: android:{name}(0x{store.MANIFEST_FLAGS[name]:08x})=(type 0x12){value}"


def dump(*lines):
    return "\n".join(lines) + "\n"


NS = "N: android=http://schemas.android.com/apk/res/android"
MANIFEST = "  E: manifest (line=2)"
APPLICATION = "    E: application (line=32)"
APP_ATTRS = ('      A: android:label(0x01010001)=@0x7f0e0042', flag("allowBackup"))


class ManifestStructure(unittest.TestCase):
    """Only the own attributes of the single <application> under the single <manifest> count."""

    def flags(self, *lines):
        return store.manifest_flags(dump(*lines))

    def test_real_layout_with_nested_components(self):
        flags = self.flags(
            NS, MANIFEST, '    A: android:versionCode(0x0101021b)=(type 0x10)0x31',
            '    A: package="io.example.app" (Raw: "io.example.app")',
            "    E: uses-sdk (line=7)", '      A: android:minSdkVersion(0x0101020c)=(type 0x10)0x1a',
            APPLICATION, *APP_ATTRS,
            "      E: activity (line=44)", '        A: android:name(0x01010003)="x:testOnly=1" (Raw: "x:testOnly=1")',
            "        E: intent-filter (line=50)", "          E: action (line=51)",
            '            A: android:name(0x01010003)="android.intent.action.MAIN" (Raw: "android.intent.action.MAIN")',
            '      C: "text"')
        self.assertEqual({"debuggable": False, "testOnly": False, "allowBackup": False}, flags)

    def test_nested_attribute_does_not_satisfy_the_application(self):
        for component in ("activity", "provider", "meta-data", "service"):
            with self.subTest(component=component), self.assertRaisesRegex(SystemExit, "explicitly"):
                self.flags(NS, MANIFEST, APPLICATION, '      A: android:label(0x01010001)=@0x7f0e0042',
                           f"      E: {component} (line=40)", flag("allowBackup", indent=8))

    def test_manifest_attribute_does_not_satisfy_the_application(self):
        with self.assertRaisesRegex(SystemExit, "explicitly"):
            self.flags(NS, MANIFEST, flag("allowBackup", indent=4), APPLICATION,
                       '      A: android:label(0x01010001)=@0x7f0e0042')

    def test_same_values_on_application_and_components_are_not_duplicates(self):
        flags = self.flags(
            NS, MANIFEST, flag("debuggable", indent=4), APPLICATION, *APP_ATTRS, flag("testOnly"),
            "      E: activity (line=44)", flag("allowBackup", indent=8), flag("testOnly", indent=8),
            "      E: provider (line=60)", flag("debuggable", indent=8),
            "        E: meta-data (line=61)", flag("allowBackup", indent=10))
        self.assertEqual({"debuggable": False, "testOnly": False, "allowBackup": False}, flags)

    def test_component_flags_never_reach_the_report(self):
        # A nested true is not the application's setting: the report reflects <application> only.
        flags = self.flags(NS, MANIFEST, APPLICATION, *APP_ATTRS,
                           "      E: activity (line=44)", flag("debuggable", "0xffffffff", indent=8))
        self.assertIs(False, flags["debuggable"])

    def test_application_count_must_be_exactly_one(self):
        cases = {
            "none": (NS, MANIFEST, '    A: package="io.example.app" (Raw: "io.example.app")'),
            "two": (NS, MANIFEST, APPLICATION, *APP_ATTRS, APPLICATION, *APP_ATTRS),
            "only nested": (NS, MANIFEST, "    E: activity (line=3)", "      E: application (line=4)",
                            flag("allowBackup", indent=8)),
        }
        for label, lines in cases.items():
            with self.subTest(case=label), self.assertRaisesRegex(SystemExit, "exactly one <application>"):
                self.flags(*lines)

    def test_application_inside_a_namespace_scope_is_found(self):
        flags = self.flags(NS, MANIFEST, "    N: tools=http://schemas.android.com/tools",
                           "      E: application (line=32)", flag("allowBackup", indent=8))
        self.assertIs(False, flags["allowBackup"])

    def test_root_must_be_one_manifest(self):
        for lines in ((NS, "  E: package (line=2)", "    E: application (line=3)", flag("allowBackup")),
                      (NS, MANIFEST, APPLICATION, *APP_ATTRS, MANIFEST, APPLICATION, *APP_ATTRS),
                      ("",)):
            with self.subTest(lines=lines), self.assertRaisesRegex(SystemExit, "exactly one root <manifest>"):
                self.flags(*lines)

    def test_unexpected_output_fails_closed(self):
        cases = {
            "unknown line": (NS, MANIFEST, APPLICATION, *APP_ATTRS, "      X: something"),
            "unprefixed text": (NS, MANIFEST, APPLICATION, *APP_ATTRS, "garbage"),
            "attribute outside an element": (NS, "  A: android:allowBackup(0x01010280)=(type 0x12)0x0", MANIFEST),
            "unreadable element": (NS, "  E: manifest", APPLICATION, *APP_ATTRS),
            "unreadable attribute": (NS, MANIFEST, APPLICATION, *APP_ATTRS, "      A: =(type 0x12)0x0"),
        }
        for label, lines in cases.items():
            with self.subTest(case=label), self.assertRaises(SystemExit):
                self.flags(*lines)

    def test_flag_named_by_resource_id_or_other_prefix_fails_closed(self):
        for line in ("      A: http://schemas.android.com/apk/res/android:testOnly(0x01010272)=(type 0x12)0x0",
                     "      A: a:testOnly(0x01010272)=(type 0x12)0x0",
                     "      A: android:testOnly=(type 0x12)0x0",
                     "      A: android:renamed(0x01010272)=(type 0x12)0x0"):
            with self.subTest(line=line), self.assertRaisesRegex(SystemExit, "testOnly is not a readable"):
                self.flags(NS, MANIFEST, APPLICATION, *APP_ATTRS, line)


class StoreContract(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.apk = make_apk(Path(self.temp.name) / "store.apk")
        self.identity = {"applicationId": PACKAGE, "versionCode": 49, "versionName": "0.13.0",
                         "sha256": "0" * 64, "certificateSha256": "a" * 64, "sizeBytes": 1}

    def tearDown(self):
        self.temp.cleanup()

    def run_verify(self, overrides=None, manifest=None, **kwargs):
        fields = store.parse_build_config(dexdump({**STORE_FIELDS, **(overrides or {})}))
        with mock.patch.object(store.verify_apk, "verify", return_value=dict(self.identity)) as identity, \
                mock.patch.object(store.verify_apk, "tool", side_effect=lambda name: name), \
                mock.patch.object(store.verify_apk, "run", return_value=manifest or xmltree()), \
                mock.patch.object(store, "build_config", return_value=fields):
            report = store.verify(self.apk, "rustore", "0.13.0", **kwargs)
        return report, identity

    def test_report_has_exactly_the_verified_fields(self):
        report, _ = self.run_verify(code=49)
        self.assertEqual({
            "applicationId", "versionCode", "versionName", "sha256", "certificateSha256", "sizeBytes",
            "debuggable", "testOnly", "allowBackup", "distribution", "signed", "externalUpdatesEnabled",
            "supportUrl", "storeReferences", "privacyPolicySha256",
        }, set(report))
        self.assertEqual({"debuggable": False, "testOnly": False, "allowBackup": False},
                         {key: report[key] for key in ("debuggable", "testOnly", "allowBackup")})

    def test_rejects_debug_test_and_backup_manifest_flags(self):
        cases = {"debuggable": xmltree(debuggable="0xffffffff"), "testOnly": xmltree(testOnly="0xffffffff"),
                 "allowBackup": xmltree(allowBackup="0xffffffff")}
        for name, manifest in cases.items():
            with self.subTest(flag=name), self.assertRaisesRegex(SystemExit, f"android:{name}"):
                self.run_verify(manifest=manifest)
        with self.assertRaisesRegex(SystemExit, "allowBackup=\"false\" explicitly"):
            self.run_verify(manifest=xmltree(allowBackup=None))

    def test_flags_that_cannot_be_read_unambiguously_fail_closed(self):
        # aapt prints a reference to a boolean resource instead of its value; never report it as false.
        for name in store.MANIFEST_FLAGS:
            with self.subTest(flag=name), self.assertRaisesRegex(SystemExit, f"android:{name} is not a readable"):
                self.run_verify(manifest=xmltree(**{name: "@0x7f050001"}))
        for value in ('(type 0x3)"false"', "(type 0x12)0x1"):
            with self.subTest(value=value), self.assertRaisesRegex(SystemExit, "android:testOnly is not a readable"):
                self.run_verify(manifest=xmltree(testOnly=value))
        unnamed = xmltree() + "      A: testOnly(0x01010272)=(type 0x12)0x0\n"
        with self.assertRaisesRegex(SystemExit, "android:testOnly is not a readable"):
            self.run_verify(manifest=unnamed)
        duplicate = xmltree(debuggable="0x0") + "      A: android:debuggable(0x0101000f)=(type 0x12)0x0\n"
        with self.assertRaisesRegex(SystemExit, "more than once"):
            self.run_verify(manifest=duplicate)

    def test_explicit_false_and_absent_debug_flags_are_reported_false(self):
        for manifest in (xmltree(), xmltree(debuggable="0x0", testOnly="0x0")):
            with self.subTest(manifest=manifest):
                report, _ = self.run_verify(manifest=manifest)
                self.assertEqual((False, False, False),
                                 (report["debuggable"], report["testOnly"], report["allowBackup"]))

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
