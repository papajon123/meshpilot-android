"""Allow only reviewed live targets. Check the archive before npm can run package code."""
import base64
import hashlib
import json
from pathlib import Path
import re
import sys

PINS = Path(__file__).with_name("meshcentral-integrity.json")
VERSIONS = ("1.3.1", "1.3.2", "1.3.3")


def select(suite, version):
    if suite not in ("ordinary", "access", "clipboard-x11") or version not in VERSIONS:
        raise ValueError("Unsupported live suite or MeshCentral version")
    if suite == "clipboard-x11" and version == "1.3.1":
        raise ValueError("Clipboard comparison requires 1.3.2 or 1.3.3")
    pin = json.loads(PINS.read_text())["versions"].get(version)
    if not isinstance(pin, str) or not re.fullmatch(r"sha512-[A-Za-z0-9+/]{86}==", pin):
        raise ValueError("Missing or invalid MeshCentral integrity pin")
    return pin


def verify(archive, pin):
    with archive.open("rb") as stream:
        digest = hashlib.file_digest(stream, "sha512").digest()
    if "sha512-" + base64.b64encode(digest).decode("ascii") != pin:
        raise ValueError("MeshCentral archive integrity mismatch")


if __name__ == "__main__":
    if len(sys.argv) not in (3, 4):
        raise SystemExit("Expected suite, version and optionally the local archive")
    try:
        pin = select(sys.argv[1], sys.argv[2])
        if len(sys.argv) == 4:
            verify(Path(sys.argv[3]), pin)
    except ValueError as error:
        raise SystemExit(str(error))
    print(pin)
