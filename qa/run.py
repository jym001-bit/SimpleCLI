"""Offline test entry point. A fresh report directory is used for every attempt."""

import argparse
import json
import os
import shutil
import subprocess
import sys
import xml.etree.ElementTree as ET
from collections import Counter
from datetime import datetime
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SUITES = {
    "all": ["qa"],
    "core": ["qa/test_agent.py", "qa/test_boundary.py"],
    "coding": ["qa/test_coding.py"],
    "judge": ["qa/test_judge.py"],
    "pipeline": ["qa/test_pipeline.py"],
    "react": ["qa/test_native.py", "-k", "react-"],
    "context": ["qa/test_native.py", "-k", "context-"],
    "tree": ["qa/test_native.py", "-k", "tree-"],
}


def build():
    mvn = shutil.which("mvn")
    if not mvn:
        raise SystemExit("Maven is required")
    if os.getenv("SIMPLECLI_EVAL_JAR"):
        raise SystemExit("Unset SIMPLECLI_EVAL_JAR before building the local JAR")
    subprocess.run(
        [mvn, "-B", "-pl", "simple-eval", "-am", "package", "-DskipTests"],
        cwd=ROOT,
        check=True,
    )
    # Both fixture POMs share the same compiler, Surefire and JUnit versions.
    subprocess.run(
        [mvn, "-B", "-f", "evals/fixtures/fixture-shop/pom.xml", "test"],
        cwd=ROOT,
        check=True,
    )


def parse_cases(xml):
    cases = {}
    for case in ET.parse(xml).iter("testcase"):
        name = case.get("classname", "") + "." + case.get("name")
        row = cases.setdefault(name, {"status": "passed"})
        for status in ("error", "failure", "skipped"):
            detail = case.find(status)
            if detail is not None:
                row.update(status=status, diagnostic=detail.get("message", "")[:1000])
                break
        for prop in case.findall("properties/property"):
            row[prop.get("name")] = prop.get("value")
    return cases


def compare(previous, cases):
    changes = {}
    for name in sorted(previous.keys() | cases.keys()):
        before = previous.get(name, {}).get("status")
        after = cases.get(name, {}).get("status")
        if before != after:
            changes[name] = [before, after]
    return changes


def run_once(suite, previous):
    report_root = Path(os.getenv("SIMPLECLI_QA_OUTPUT", ROOT / "target" / "qa"))
    report = report_root / datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    report.mkdir(parents=True)
    print("Report:", report, flush=True)
    xml = report / "junit.xml"
    scratch = ROOT / "target" / "qa-tmp"
    scratch.mkdir(exist_ok=True)
    env = dict(
        os.environ,
        SIMPLECLI_REPORT_DIR=str(report),
        TMPDIR=str(scratch),
        TEMP=str(scratch),
        TMP=str(scratch),
    )
    if suite in {"react", "context", "tree"}:
        env["SIMPLECLI_NATIVE_GROUP"] = suite
    else:
        env.pop("SIMPLECLI_NATIVE_GROUP", None)
    result = subprocess.run(
        [
            sys.executable,
            "-m",
            "pytest",
            *SUITES[suite],
            "-q",
            "--tb=short",
            f"--junitxml={xml}",
            f"--alluredir={report / 'allure-results'}",
            f"--html={report / 'report.html'}",
            "--self-contained-html",
        ],
        check=False,
        cwd=ROOT,
        env=env,
    )
    if not xml.exists():
        return result.returncode or 1, None
    cases = parse_cases(xml)
    summary = {
        "suite": suite,
        "mode": "scripted-offline",
        "counts": dict(Counter(c["status"] for c in cases.values())),
        "cases": cases,
    }
    if previous is not None:
        summary["changes"] = compare(previous, cases)
    (report / "summary.json").write_text(
        json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8"
    )
    print(summary["counts"], flush=True)
    return result.returncode or int(
        not cases or any(c["status"] != "passed" for c in cases.values())
    ), cases


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--build", action="store_true")
    parser.add_argument("--suite", choices=SUITES, default="all")
    parser.add_argument("--repeat", type=int, default=1)
    parser.add_argument("--baseline", type=Path)
    args = parser.parse_args()
    if args.repeat < 1:
        parser.error("--repeat must be positive")
    previous = None
    if args.baseline:
        baseline = json.loads(args.baseline.read_text(encoding="utf-8"))
        if baseline.get("suite", args.suite) != args.suite:
            parser.error("Use the same suite as the baseline")
        previous = baseline["cases"]
    if args.build:
        build()
    exit_code = 0
    for _ in range(args.repeat):
        code, cases = run_once(args.suite, previous)
        exit_code = exit_code or code
        if previous is None:
            previous = cases
        if code > 1:
            break
    return exit_code


if __name__ == "__main__":
    sys.exit(main())
