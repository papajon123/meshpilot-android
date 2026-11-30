"""Fail closed on the store contract of a MeshPilot store APK (the RuStore distribution).

On top of the public release identity checked by verify_apk.py (package, version, signing
certificate, v2 signature, debug/test flags), a store APK must:

- declare `android:allowBackup="false"` explicitly; the report records the verified
  `debuggable`, `testOnly` and `allowBackup` values;
- be built from the expected product flavor as a release build;
- keep the external GitHub update check disabled and the support link empty;
- bundle the offline privacy policy of that flavor, byte for byte as in the source tree;
- contain none of the byte sequences in STORE_REFERENCES (Google Play and Apple App Store links,
  `market://`, the words "Google Play") and not the direct build's support URL in any entry. This
  is a fixed list, not a general detector of every possible store link.

`--unsigned` checks an unsigned CI build of the same variant; it skips only the signature checks.
"""
import argparse
import hashlib
import json
import re
import subprocess
import zipfile
from pathlib import Path

import verify_apk

ROOT = Path(__file__).resolve().parent.parent
BUILD_CONFIG = "Lru/papajon/meshcentralmobile/BuildConfig;"
POLICY_LANGUAGES = ("en", "ru")
# Links or names of other app stores must not ship in a store build.
STORE_REFERENCES = (b"play.google.com", b"market://", b"Google Play", b"apps.apple.com")


def literal(value):
    """A dexdump field value: quoted string, boolean or number; anything else stays raw text."""
    try:
        return json.loads(value)
    except ValueError:
        return value


def parse_build_config(lines):
    """Static field values of the app's BuildConfig from `dexdump` output lines."""
    fields, inside, name = {}, False, None
    for line in lines:
        stripped = line.strip()
        if stripped.startswith("Class descriptor"):
            if inside:
                break
            inside = stripped.endswith(f"'{BUILD_CONFIG}'")
            continue
        if not inside:
            continue
        if stripped.startswith("Instance fields") or stripped.startswith("Direct methods"):
            break
        key, _, value = stripped.partition(":")
        key, value = key.strip(), value.strip()
        if key == "name":
            name = value.strip("'")
        elif key == "value" and name is not None:
            fields[name] = literal(value)
            name = None
    if not inside and not fields:
        raise SystemExit("APK has no MeshPilot BuildConfig class")
    return fields


# Framework resource IDs of the verified `<application>` attributes (android.R.attr).
MANIFEST_FLAGS = {"debuggable": 0x0101000F, "testOnly": 0x01010272, "allowBackup": 0x01010280}
# One line of `aapt dump xmltree`: namespace (N), element (E), attribute (A) or text (C).
XMLTREE_LINE = re.compile(r"( *)([NEAC]): (.*)")
ELEMENT = re.compile(r"([\w.:-]+) \(line=\d+\)")
ATTRIBUTE = re.compile(r"(?:([^\s(=\"]+):)?([\w.-]+)(?:\((0x[0-9a-fA-F]{8})\))?=(.*)")
BOOLEAN = re.compile(r"\(type 0x12\)0x(0|ffffffff)", re.I)


class Node:
    def __init__(self, kind, text, indent):
        self.kind, self.text, self.indent, self.children = kind, text, indent, []

    def elements(self):
        """Child elements; namespace declarations only wrap their scope, so look through them."""
        for child in self.children:
            if child.kind == "E":
                yield child
            elif child.kind == "N":
                yield from child.elements()

    def name(self):
        match = ELEMENT.fullmatch(self.text)
        if not match:
            raise SystemExit(f"Store APK manifest has an unreadable element line: {self.text}")
        return match[1]


def xml_tree(xmltree):
    """The `aapt dump xmltree` output as a tree, nested by indentation; unknown lines fail closed."""
    root = Node("root", "", -1)
    stack = [root]
    for line in xmltree.splitlines():
        if not line.strip():
            continue
        match = XMLTREE_LINE.fullmatch(line)
        if not match:
            raise SystemExit(f"Store APK manifest dump has an unexpected line: {line.strip()}")
        node = Node(match[2], match[3], len(match[1]))
        while stack[-1].indent >= node.indent:
            stack.pop()
        parent = stack[-1]
        if node.kind == "A" and parent.kind != "E":
            raise SystemExit(f"Store APK manifest dump has an attribute outside an element: {line.strip()}")
        parent.children.append(node)
        if node.kind in ("N", "E"):
            stack.append(node)
    return root


def application_element(xmltree):
    """The single `<application>` that is a direct child of the single root `<manifest>`."""
    roots = list(xml_tree(xmltree).elements())
    if len(roots) != 1 or roots[0].name() != "manifest":
        raise SystemExit("Store APK manifest dump must have exactly one root <manifest> element")
    applications = [child for child in roots[0].elements() if child.name() == "application"]
    if len(applications) != 1:
        raise SystemExit(f"Store APK manifest must have exactly one <application>, found {len(applications)}")
    return applications[0]


def manifest_flag(application, name):
    """True/False for an `<application>` attribute set to a boolean literal, None when absent.

    Only the element's own attributes count, never those of `<manifest>` or nested components. Any
    other declaration (a reference to a boolean resource, an unexpected type, a missing namespace
    or resource ID, an unreadable line or a duplicate) fails closed: the report must only confirm
    values actually read from `<application>`.
    """
    resource = MANIFEST_FLAGS[name]
    declared = []
    for attribute in application.children:
        if attribute.kind != "A":
            continue
        match = ATTRIBUTE.fullmatch(attribute.text)
        if not match:
            raise SystemExit(f"Store APK <application> has an unreadable attribute line: {attribute.text}")
        if match[2] == name or (match[3] and int(match[3], 16) == resource):
            declared.append(match)
    if not declared:
        return None
    if len(declared) > 1:
        raise SystemExit(f"Store APK <application> declares android:{name} more than once")
    prefix, local, resource_id, value = declared[0].groups()
    literal = BOOLEAN.fullmatch(value)
    if prefix != "android" or local != name or resource_id is None or int(resource_id, 16) != resource or not literal:
        raise SystemExit(f"Store APK manifest android:{name} is not a readable boolean literal: "
                         f"{declared[0][0]}")
    return literal[1] != "0"


def manifest_flags(xmltree):
    """Verified `<application>` flags from `aapt dump xmltree`: debuggable and testOnly must not be
    true (Android defaults them to false) and allowBackup must be explicitly false (Android defaults
    it to true)."""
    application = application_element(xmltree)
    flags = {name: manifest_flag(application, name) for name in MANIFEST_FLAGS}
    for name in ("debuggable", "testOnly"):
        if flags[name]:
            raise SystemExit(f"Store APK manifest sets android:{name}")
        flags[name] = False
    if flags["allowBackup"] is not False:
        raise SystemExit("Store APK manifest must set android:allowBackup=\"false\" explicitly")
    return flags


def build_config(apk):
    with subprocess.Popen([verify_apk.tool("dexdump"), str(apk)], stdout=subprocess.PIPE,
                          stderr=subprocess.DEVNULL, text=True, encoding="utf-8", errors="replace") as dump:
        return parse_build_config(dump.stdout)


def direct_support_url(gradle):
    match = re.search(r'buildConfigField\("String", "SUPPORT_URL", "\\"(https://[^"\\]+)\\""\)', gradle)
    if not match:
        raise SystemExit("Direct support URL not found in app/build.gradle.kts; update the store verifier")
    return match[1]


def check_contents(apk, flavor, forbidden):
    """Bundled policy hashes; fails on another store's reference or a forbidden string."""
    policies = {}
    with zipfile.ZipFile(apk) as archive:
        for entry in archive.infolist():
            data = archive.read(entry)
            for needle in (*STORE_REFERENCES, *forbidden):
                if needle in data:
                    raise SystemExit(f"Store APK contains {needle.decode()!r} in {entry.filename}")
        for language in POLICY_LANGUAGES:
            name = f"assets/privacy.{language}.txt"
            source = ROOT / f"app/src/{flavor}/assets/privacy.{language}.txt"
            try:
                bundled = archive.read(name)
            except KeyError:
                raise SystemExit(f"Store APK has no bundled privacy policy {name}") from None
            if bundled != source.read_bytes():
                raise SystemExit(f"Bundled {name} differs from app/src/{flavor}/assets")
            policies[language] = hashlib.sha256(bundled).hexdigest()
    return policies


def verify(apk, flavor, version, code=None, signed=True):
    gradle = (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8")
    report = verify_apk.verify(apk, version, require_signed=signed)
    if code is not None and report["versionCode"] != code:
        raise SystemExit(f"Store APK version code {report['versionCode']} differs from the release ({code})")
    flags = manifest_flags(verify_apk.run(verify_apk.tool("aapt"), "dump", "xmltree", str(apk), "AndroidManifest.xml"))
    fields = build_config(apk)
    expected = {"APPLICATION_ID": report["applicationId"], "BUILD_TYPE": "release", "DEBUG": False,
                "FLAVOR": flavor, "EXTERNAL_UPDATES_ENABLED": False, "SUPPORT_URL": "",
                "VERSION_NAME": version, "VERSION_CODE": report["versionCode"]}
    for field, value in expected.items():
        if fields.get(field) != value:
            raise SystemExit(f"Store APK BuildConfig.{field} is {fields.get(field)!r}, expected {value!r}")
    support = direct_support_url(gradle)
    policies = check_contents(apk, flavor, (support.encode(),))
    return {**report, **flags, "distribution": flavor, "signed": signed, "externalUpdatesEnabled": False,
            "supportUrl": "", "storeReferences": [], "privacyPolicySha256": policies}


def main(argv=None):
    parser = argparse.ArgumentParser()
    parser.add_argument("apk", type=Path)
    parser.add_argument("--flavor", default="rustore", choices=("rustore",))
    parser.add_argument("--version", help="defaults to versionName in app/build.gradle.kts")
    parser.add_argument("--code", type=int, help="expected versionCode, e.g. from release-info.json")
    parser.add_argument("--unsigned", action="store_true", help="unsigned CI build: skip signature checks")
    parser.add_argument("--output", type=Path)
    args = parser.parse_args(argv)
    version = args.version
    if version is None:
        match = re.search(r'versionName\s*=\s*"([^"]+)"', (ROOT / "app/build.gradle.kts").read_text(encoding="utf-8"))
        if not match:
            raise SystemExit("versionName not found in app/build.gradle.kts")
        version = match[1]
    report = verify(args.apk, args.flavor, version, args.code, signed=not args.unsigned)
    text = json.dumps(report, indent=2) + "\n"
    if args.output:
        args.output.parent.mkdir(parents=True, exist_ok=True)
        args.output.write_text(text, encoding="utf-8")
    print(text, end="")


if __name__ == "__main__":
    main()
