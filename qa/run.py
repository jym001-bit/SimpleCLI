"""Offline test entry point. A fresh report directory is used for every attempt."""

import argparse
import html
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
    return {row["key"]: row["data"] for row in parse_records(xml)}


def parse_records(xml):
    records = []
    for case in ET.parse(xml).iter("testcase"):
        classname = case.get("classname", "")
        name = case.get("name", "")
        row = {"status": "passed"}
        for status in ("error", "failure", "skipped"):
            detail = case.find(status)
            if detail is not None:
                row.update(status=status, diagnostic=detail.get("message", "")[:1000])
                break
        for prop in case.findall("properties/property"):
            row[prop.get("name")] = prop.get("value")
        records.append(
            {"key": classname + "." + name, "classname": classname, "name": name, "data": row}
        )
    return records


def nodeid(classname, name):
    """Map a JUnit classname/name pair back to the pytest nodeid used in cases.jsonl."""
    parts = classname.split(".")
    for split in range(len(parts), 0, -1):
        candidate = "/".join(parts[:split]) + ".py"
        if (ROOT / candidate).is_file():
            return "::".join([candidate, *parts[split:], name])
    return classname + "::" + name


def pytest_command(
    suite, xml, *, html_path=None, allure_dir=None, cache_dir=None, last_failed=False
):
    command = [
        sys.executable,
        "-m",
        "pytest",
        *SUITES[suite],
        "-q",
        "--tb=short",
        f"--junitxml={xml}",
    ]
    if html_path is not None:
        command.extend([f"--html={html_path}", "--self-contained-html"])
    if allure_dir is not None:
        command.append(f"--alluredir={allure_dir}")
    if cache_dir is not None:
        command.extend(["-o", f"cache_dir={cache_dir}"])
    if last_failed:
        command.append("--lf")
    return command


def rerun_failures(suite, report, env, failed):
    """Rerun each failed case up to twice; return recovered nodeids and attempts used."""
    remaining = dict(failed)
    recovered = {}
    attempts_run = 0
    for attempt in (1, 2):
        if not remaining:
            break
        xml = report / "reruns" / f"attempt-{attempt}.xml"
        xml.parent.mkdir(exist_ok=True)
        rerun_env = dict(env, SIMPLECLI_REPORT_DIR=str(xml.parent))
        subprocess.run(
            pytest_command(
                suite,
                xml,
                cache_dir=report / "pytest-cache",
                last_failed=True,
            ),
            check=False,
            cwd=ROOT,
            env=rerun_env,
        )
        attempts_run = attempt
        if not xml.exists():
            break
        for record in parse_records(xml):
            key = record["key"]
            if key in remaining and record["data"]["status"] == "passed":
                recovered[remaining.pop(key)] = attempt
    return recovered, attempts_run


def update_cases_jsonl(report, recovered, reruns_failed):
    path = report / "cases.jsonl"
    if not path.exists():
        return
    rows = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if not line.strip():
            continue
        try:
            row = json.loads(line)
        except json.JSONDecodeError:
            continue
        case = row.get("case")
        if case in recovered:
            row.setdefault("first_status", row.get("status", "failed"))
            row["status"] = "flaky"
            row["reruns"] = recovered[case]
        elif case in reruns_failed and row.get("phase") == "call":
            row["status"] = "failed"
            row["reruns"] = reruns_failed[case]
        rows.append(json.dumps(row, ensure_ascii=False))
    path.write_text("\n".join(rows) + ("\n" if rows else ""), encoding="utf-8")


def render_flaky_section(recovered):
    rows = "".join(
        "<tr><td>" + html.escape(case) + "</td><td>" + str(attempt) + "</td>"
        "<td>failed → flaky</td></tr>"
        for case, attempt in sorted(recovered.items())
    )
    if rows:
        body = (
            "<table><thead><tr><th>用例</th><th>重跑通过次数</th><th>状态变化</th></tr></thead>"
            "<tbody>" + rows + "</tbody></table>"
        )
    else:
        body = "<p>本轮没有 Flaky 用例。</p>"
    return (
        '<section id="flaky-cases" style="margin:24px;padding:16px;border:1px solid #d0d7de;'
        'border-radius:8px;font-family:system-ui,sans-serif;">'
        '<h2 style="margin-top:0;">Flaky 列表（失败后重跑通过）</h2>'
        f'<p>共 {len(recovered)} 项</p>{body}</section>'
    )


def inject_flaky_section(report_path, recovered):
    if not report_path.exists():
        return
    content = report_path.read_text(encoding="utf-8")
    section = render_flaky_section(recovered)
    if "</body>" in content:
        content = content.replace("</body>", section + "</body>", 1)
    else:
        content += section
    report_path.write_text(content, encoding="utf-8")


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
        pytest_command(
            suite,
            xml,
            html_path=report / "report.html",
            allure_dir=report / "allure-results",
            cache_dir=report / "pytest-cache",
        ),
        check=False,
        cwd=ROOT,
        env=env,
    )
    if not xml.exists():
        return result.returncode or 1, None
    records = parse_records(xml)
    cases = {record["key"]: record["data"] for record in records}
    nodeids = {
        record["key"]: nodeid(record["classname"], record["name"])
        for record in records
    }
    failed = {
        key: row
        for key, row in cases.items()
        if row["status"] in ("failure", "error")
    }
    recovered = {}
    attempts_run = 0
    if failed:
        recovered, attempts_run = rerun_failures(
            suite, report, env, {key: nodeids[key] for key in failed}
        )
        for key, row in failed.items():
            case_id = nodeids[key]
            if case_id in recovered:
                row["first_status"] = row["status"]
                row["status"] = "flaky"
                row["reruns"] = recovered[case_id]
            elif attempts_run:
                row["reruns"] = attempts_run
        still_failed = {
            nodeids[key]: attempts_run
            for key in failed
            if nodeids[key] not in recovered
        }
        update_cases_jsonl(report, recovered, still_failed)
    inject_flaky_section(report / "report.html", recovered)
    summary = {
        "suite": suite,
        "mode": "scripted-offline",
        "counts": dict(Counter(c["status"] for c in cases.values())),
        "flaky": len(recovered),
        "cases": cases,
    }
    if previous is not None:
        summary["changes"] = compare(previous, cases)
    (report / "summary.json").write_text(
        json.dumps(summary, indent=2, ensure_ascii=False), encoding="utf-8"
    )
    print(summary["counts"], "flaky:", summary["flaky"], flush=True)
    passed = bool(cases) and all(
        c["status"] in ("passed", "flaky") for c in cases.values()
    )
    return int(not passed), cases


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
