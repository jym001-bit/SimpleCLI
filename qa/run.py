"""Run offline regression tests and compare against a previous summary."""

import argparse
import json
import subprocess
import sys
import xml.etree.ElementTree as ET
from collections import Counter
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--baseline", type=Path)
    args = parser.parse_args()
    previous = {}
    if args.baseline:
        previous = json.loads(args.baseline.read_text(encoding="utf-8"))["cases"]
    report = ROOT / "target" / "qa" / datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    report.mkdir(parents=True)
    xml = report / "junit.xml"
    result = subprocess.run(
        [
            sys.executable,
            "-m",
            "pytest",
            "qa",
            "-q",
            "--tb=short",
            f"--junitxml={xml}",
            f"--alluredir={report / 'allure-results'}",
        ],
        cwd=ROOT,
    )
    if not xml.exists():
        return result.returncode or 1
    cases = {}
    for case in ET.parse(xml).iter("testcase"):
        name = case.get("classname", "") + "." + case.get("name")
        status = next(
            (s for s in ("failure", "error", "skipped") if case.find(s) is not None),
            "passed",
        )
        properties = {
            p.get("name"): p.get("value") for p in case.findall("properties/property")
        }
        cases[name] = {"status": status, **properties}
    summary = {
        "counts": dict(Counter(c["status"] for c in cases.values())),
        "cases": cases,
    }
    if args.baseline:
        summary["changes"] = {
            name: [
                previous.get(name, {}).get("status"),
                cases.get(name, {}).get("status"),
            ]
            for name in sorted(previous.keys() | cases.keys())
            if previous.get(name, {}).get("status") != cases.get(name, {}).get("status")
        }
    (report / "summary.json").write_text(
        json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8"
    )
    print("Report:", report)
    return result.returncode


if __name__ == "__main__":
    sys.exit(main())
