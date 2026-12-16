"""Check the current AndroidJUnitRunner reports for both store builds."""
import sys
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = "ru.papajon.meshcentralmobile.update"
EXPECTED = {
    (f"{PACKAGE}.PlayDistributionTest", "storeBuildShowsNoSupportCard"),
    (f"{PACKAGE}.PlayDistributionTest", "playNeverOffersOrChecksExternalUpdatesEvenAfterADirectInstall"),
    (f"{PACKAGE}.PlayPrivacyPolicyTest", "policyOpensOfflineWithoutAServerAccountAndCanBeDismissed"),
}


def verify_reports(directory: Path) -> None:
    passed = []
    for report in sorted(directory.glob("*.xml")):
        root = ET.parse(report).getroot()
        if root.tag not in ("testsuite", "testsuites"):
            raise ValueError(f"{report}: unexpected report format")
        for suite in root.iter():
            if suite.tag not in ("testsuite", "testsuites"):
                continue
            if any(int(suite.get(key, "0")) for key in ("errors", "failures", "skipped")):
                raise ValueError(f"{report}: failed or skipped tests")
            count = len(list(suite.iter("testcase")))
            if not count or int(suite.get("tests", count)) != count:
                raise ValueError(f"{report}: incomplete test count")
        for case in root.iter("testcase"):
            if any(case.find(tag) is not None for tag in ("error", "failure", "skipped")):
                raise ValueError(f"{report}: failed or skipped test")
            passed.append((case.get("classname"), case.get("name")))
    if len(passed) != len(EXPECTED) or set(passed) != EXPECTED:
        raise ValueError(f"{directory}: expected all three store tests exactly once")


if __name__ == "__main__":
    try:
        for flavor in ("play", "rustore"):
            verify_reports(Path(sys.argv[1]) / "connected/debug/flavors" / flavor)
    except (OSError, ValueError, ET.ParseError) as error:
        sys.exit(f"Invalid {flavor} test results: {error}")
