"""Offline checks for fixture-shop. Only JUnit outcomes count as defect evidence."""
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory
import xml.etree.ElementTree as ET

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[1]
TASK_FILE = ROOT / "evals/tasks/shop-mutation.v1.json"
FIXTURE = ROOT / "evals/fixtures/fixture-shop"
MUTANT_FILE = HERE / "mutants.json"
ORACLE = HERE / "MutationOracleTest.java"
TESTS = Path("src/test/java/shop")
TASKS = json.loads(TASK_FILE.read_text(encoding="utf-8"))["tasks"]
MUTANTS = json.loads(MUTANT_FILE.read_text(encoding="utf-8"))
PUBLIC = {p.stem for p in (FIXTURE / TESTS).glob("*Test.java")}


def save(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def base_env():
    allowed = {"PATH", "JAVA_HOME", "MAVEN_HOME", "M2_HOME", "HOME", "USERPROFILE",
               "SYSTEMROOT", "WINDIR", "LANG", "LC_ALL", "TMP", "TMPDIR", "TEMP",
               "PATHEXT", "COMSPEC", "APPDATA", "LOCALAPPDATA", "PROGRAMFILES", "OS",
               "PROCESSOR_ARCHITECTURE", "NUMBER_OF_PROCESSORS", "USERNAME", "USER"}
    return {k: v for k, v in os.environ.items() if k.upper() in allowed}


def read_cases(directory):
    cases = {}
    for xml in sorted(directory.glob("TEST-*.xml")):
        root = ET.parse(xml).getroot()
        for case in root.findall("testcase"):
            name = case.attrib["classname"] + "#" + case.attrib["name"]
            if name in cases:
                raise ValueError(f"Ambiguous JUnit case: {name}")
            cases[name] = next((s for s in ("failure", "error", "skipped")
                                if case.find(s) is not None), "passed")
    return cases


def execute(directory, test, mutant=None):
    """Start from clean sources even if the candidate wrote into target/."""
    directory.mkdir(parents=True, exist_ok=False)
    with TemporaryDirectory(prefix="shop-") as tmp:
        work = Path(tmp)
        shutil.copy2(FIXTURE / "pom.xml", work)
        shutil.copytree(FIXTURE / "src", work / "src")
        shutil.copyfile(test, work / TESTS / test.name)
        if mutant:
            src = work / "src/main/java/shop" / (mutant["service"] + ".java")
            text = src.read_text(encoding="utf-8")
            if text.count(mutant["before"]) != 1:
                raise ValueError(f"Ambiguous mutation: {mutant['id']}")
            src.write_text(text.replace(mutant["before"], mutant["after"]), encoding="utf-8")
        cmd = [shutil.which("mvn") or "mvn", "-o", "-q", "test"]
        if test != ORACLE:
            cmd.append("-Dtest=" + test.stem)
        with (directory / "maven.log").open("wb") as log:
            result = subprocess.run(cmd, cwd=work, env=base_env(), stdout=log,
                                    stderr=subprocess.STDOUT, timeout=120)
        reports = work / "target/surefire-reports"
        if reports.is_dir():
            for xml in reports.glob("TEST-*.xml"):
                shutil.copyfile(xml, directory / xml.name)
        cases = read_cases(directory)
        report = dict(code=result.returncode, cases=cases)
        save(directory / "cases.json", report)
        return report


def check_pack(out, jobs):
    ids = {m["id"] for m in MUTANTS}
    if (len(TASKS) != 5 or len({t["id"] for t in TASKS}) != 5 or
            len(ids) != len(MUTANTS) or len(ids) != 20 or
            any(sum(m["task"] == t["id"] for m in MUTANTS) != 4 for t in TASKS)):
        raise ValueError("Require five tasks with four distinct mutants each")
    clean = execute(out / "original", ORACLE)
    cases = clean["cases"]
    checks = {"shop.MutationOracleTest#" + mid for mid in ids}
    public = {k.split("#")[0] for k in cases if k not in checks}
    if (clean["code"] or not checks.issubset(cases) or public != {"shop." + c for c in PUBLIC}
            or set(cases.values()) != {"passed"}):
        raise RuntimeError(f"Invalid clean reference run: {out / 'original'}")

    def check(m):
        report = execute(out / m["id"], ORACLE, m)
        expected = {**cases, "shop.MutationOracleTest#" + m["id"]: "failure"}
        if report["code"] != 1 or report["cases"] != expected:
            raise RuntimeError(f"Expected only {m['id']} to fail, see {out / m['id']}")
        print(f"{m['id']} OK", flush=True)
        return m["id"]

    with ThreadPoolExecutor(max_workers=jobs) as pool:
        checked = list(pool.map(check, MUTANTS))
    summary = dict(original_tests=len(cases) - len(checks), reference_tests=len(checks),
                   public_detections=0, reference_detections=checked)
    save(out / "calibration.json", summary)
    return summary


def grade(clean, changed):
    """Missing/changed discovery or contradictory exit codes invalidate the comparison."""
    original = clean["cases"]
    observed = changed["cases"]
    if (clean["code"] or "passed" not in original.values()
            or set(original.values()) - {"passed", "skipped"}):
        raise ValueError("Generated tests did not pass on the original")
    if (original.keys() != observed.keys() or
            any((original[k] == "skipped") != (observed[k] == "skipped") for k in original)):
        raise ValueError("Test discovery or skip state changed")
    failed = [k for k, v in observed.items() if v in {"failure", "error"}]
    if changed["code"] != int(bool(failed)):
        raise ValueError("JUnit cases do not explain Maven exit status")
    return failed
