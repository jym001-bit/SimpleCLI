"""Reuse the repository's coding tasks and run their JUnit checks independently."""

import json
import os
import re
import shutil
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
TASKS = json.loads((ROOT / "evals/tasks/tasks.json").read_text(encoding="utf-8"))[
    "tasks"
]
CODING = {
    task["id"].split("-")[0]: task
    for task in TASKS
    if "patch" in task.get("reference", {})
}


def snapshot(work):
    return {
        file.relative_to(work).as_posix(): file.read_bytes()
        for file in work.rglob("*")
        if file.is_file()
        and file.relative_to(work).parts[0] not in {".simplecli", ".eval-home"}
    }


def prepare(task, work, reference):
    fixture = ROOT / task["fixture"]
    shutil.copytree(
        fixture,
        work,
        dirs_exist_ok=True,
        ignore=shutil.ignore_patterns("target", ".git"),
    )
    shutil.copytree(work, reference)
    patch = (ROOT / task["reference"]["patch"]).read_text(encoding="utf-8")
    for file in reference.rglob("*.java"):
        file.write_text(
            file.read_text(encoding="utf-8"), encoding="utf-8", newline="\n"
        )
    subprocess.run(
        ["git", "apply", "--whitespace=nowarn", "-"],
        input=patch.encode(),
        cwd=reference,
        env=dict(os.environ, GIT_CEILING_DIRECTORIES=str(reference.parent)),
        check=True,
    )
    return sorted(set(re.findall(r"^\+\+\+ b/(.+)$", patch, re.MULTILINE)))


def verify(task, work, before, verification):
    after = snapshot(work)
    changes = {k for k in before.keys() | after.keys() if before.get(k) != after.get(k)}
    spec = task["verify"]
    allowed = set(spec["allowedChangedFiles"])
    assert not changes - allowed, f"Unexpected changes: {changes - allowed}"
    if spec.get("requiredChangedFiles"):
        assert set(spec["requiredChangedFiles"]) <= changes, "Missing required file changes"
    assert any(p.startswith("src/main/") for p in changes), "No production change"
    if task["type"] in {"feature", "add-param"}:
        assert any(p.startswith("src/test/") for p in changes), "Missing test changes"
    shutil.copytree(
        ROOT / task["fixture"],
        verification,
        ignore=shutil.ignore_patterns("target", ".git"),
    )
    for name in changes:
        assert name in after, f"File removed: {name}"
        path = verification / name
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_bytes(after[name])
    hidden = spec.get("hiddenFiles", {})
    for name, source in hidden.items():
        dest = verification / name
        dest.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(ROOT / source, dest)
    mvn = shutil.which("mvn")
    if not mvn:
        raise RuntimeError("Maven missing from PATH")
    command = spec["command"].split()
    assert command[:4] == ["mvn", "-o", "-q", "test"]
    proc = subprocess.run(
        [mvn, *command[1:]],
        check=False,
        cwd=verification,
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        timeout=90,
    )
    suites = [
        ET.parse(x).getroot()
        for x in (verification / "target/surefire-reports").glob("TEST-*.xml")
    ]
    assert suites, proc.stdout.decode(errors="replace")[-1800:]
    if proc.returncode:
        failed = [
            suite.get("name")
            for suite in suites
            if int(suite.get("failures", 0)) + int(suite.get("errors", 0))
        ]
        assert failed, proc.stdout.decode(errors="replace")[-1800:]
        raise AssertionError(f"JUnit rejected {failed}")
    executed = {}
    for suite in suites:
        assert all(int(suite.get(k, 0)) == 0 for k in ("failures", "errors", "skipped"))
        executed[suite.get("name").split(".")[-1]] = int(suite.get("tests"))
    required = {Path(p).stem for p in hidden}
    required.update(arg.split("=")[1] for arg in command if arg.startswith("-Dtest="))
    assert required and all(executed.get(name, 0) > 0 for name in required), executed
    return {
        "changed": sorted(changes),
        "junit": executed,
        "checks": sum(executed.values()),
    }
