"""Bridge existing Java specialist assertions into the Python regression report."""
import json
import os
import shutil
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
CASES = json.loads(Path(__file__).with_name("specialty_cases.json").read_text(encoding="utf8"))


@pytest.fixture(scope="session")
def native_results(tmp_path_factory):
    mvn = shutil.which("mvn")
    if not mvn:
        pytest.fail("Maven is required for the Java specialist suite")
    cases = CASES
    group = os.getenv("SIMPLECLI_NATIVE_GROUP")
    if group:
        cases = [c for c in cases if c["group"] == group]
    names = sorted({c["class"].rsplit(".", 1)[-1] for c in cases})
    output = tmp_path_factory.mktemp("native") / "maven.log"
    started = time.time_ns()
    env = {k: v for k, v in os.environ.items() if not k.upper().endswith(("API_KEY", "_TOKEN", "_SECRET"))}
    command = [mvn, "-B", "-pl", "simple-coding-agent", "-am", "test",
               "-Dtest=" + ",".join(names), "-DskipTests=false",
               "-Dsurefire.failIfNoSpecifiedTests=false"]
    with output.open("wb") as stream:
        proc = subprocess.run(command, cwd=ROOT, env=env, stdout=stream,
                              stderr=subprocess.STDOUT, timeout=240)
    results = {}
    evidence = Path(os.getenv("SIMPLECLI_REPORT_DIR", output.parent)) / "native-junit"
    evidence.mkdir(exist_ok=True)
    shutil.copyfile(output, evidence / "maven.log")
    seen = set()
    for c in cases:
        if c["class"] in seen:
            continue
        seen.add(c["class"])
        report = ROOT / c["module"] / "target/surefire-reports" / ("TEST-" + c["class"] + ".xml")
        if not report.exists() or report.stat().st_mtime_ns < started:
            continue
        shutil.copyfile(report, evidence / report.name)
        for node in ET.parse(report).iter("testcase"):
            # Surefire includes the Java parameter signature for @TempDir injection.
            key = (node.get("classname"), node.get("name").split("(", 1)[0])
            if key in results:
                # The manifest is one entry per non-parameterized JUnit method.
                if results[key].get("name") != node.get("name"):
                    pytest.fail(f"Ambiguous JUnit result: {key}")
            results[key] = node
    if proc.returncode and all(
        node.find("failure") is None and node.find("error") is None
        for node in results.values()
    ):
        pytest.fail(f"Maven exited {proc.returncode} without a failed JUnit result: {output}")
    return results, proc.returncode, output


@pytest.mark.parametrize("case", CASES, ids=[f'{c["group"]}-{c["class"].split(".")[-1]}-{c["method"]}' for c in CASES])
def test_native_specialty(case, native_results, record_property):
    results, code, output = native_results
    node = results.get((case["class"], case["method"]))
    record_property("group", case["group"])
    record_property("junit_case", case["class"] + "#" + case["method"])
    assert node is not None, f"Fresh JUnit result missing, Maven exit={code}, log={output}"
    record_property("seconds", node.get("time"))
    for name in ("failure", "error", "skipped"):
        detail = node.find(name)
        assert detail is None, f"Java {name}: {detail.get('message') if detail is not None else ''}"
