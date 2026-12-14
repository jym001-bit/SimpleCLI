"""Immutable business-suite inputs and JUnit grading over precompiled Java variants."""

from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
from tempfile import TemporaryDirectory
import urllib.request
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
CONSOLE_NAME = "junit-platform-console-standalone-1.10.2.jar"
CONSOLE_SHA256 = "a1de557821293ce903c213c694165fff532cf92081bac4238b9e05b35f04f43f"
CONSOLE_URL = ("https://repo.maven.apache.org/maven2/org/junit/platform/"
               "junit-platform-console-standalone/1.10.2/" + CONSOLE_NAME)
IDENTIFIER = re.compile(r"[a-z][a-z0-9-]*")
CLASS = re.compile(r"[A-Z][A-Za-z0-9]*")


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def save(path, value):
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_name(path.name + ".part")
    with temp.open("w", encoding="utf-8") as output:
        json.dump(value, output, indent=2, ensure_ascii=False)
        output.write("\n")
        output.flush()
        os.fsync(output.fileno())
    os.replace(temp, path)


def digest(path):
    with path.open("rb") as handle:
        return hashlib.file_digest(handle, "sha256").hexdigest()


def rooted(path):
    path = (ROOT / path).resolve()
    if not path.is_relative_to(ROOT):
        raise ValueError(f"Suite path escapes the repository: {path}")
    return path


def subprocess_env():
    allowed = {"PATH", "JAVA_HOME", "MAVEN_HOME", "M2_HOME", "HOME", "USERPROFILE", "SYSTEMROOT",
               "WINDIR", "LANG", "LC_ALL", "TMP", "TMPDIR", "TEMP", "PATHEXT", "COMSPEC",
               "APPDATA", "LOCALAPPDATA", "PROGRAMFILES", "OS", "USERNAME", "USER"}
    return {k: v for k, v in os.environ.items() if k.upper() in allowed}


class Suite:
    def __init__(self, suite_path):
        self.path = rooted(suite_path)
        self.config = read(self.path)
        self.fixture = rooted(self.config["fixture"])
        self.oracle = rooted(self.config["oracle"])
        self.mutant_file = rooted(self.config["mutants"])
        self.tasks = self.config["tasks"]
        self.mutants = read(self.mutant_file)
        self.by_id = {t["id"]: t for t in self.tasks}
        self.by_task = {t["id"]: [] for t in self.tasks}
        ids = set()
        classes = {t["service"] for t in self.tasks}
        if len(self.by_id) != len(self.tasks) or len(classes) != len(self.tasks):
            raise ValueError("Duplicate task ID or service class")
        if not IDENTIFIER.fullmatch(self.config["name"]) or not self.tasks:
            raise ValueError("Invalid suite name or empty task list")
        for task in self.tasks:
            if (not IDENTIFIER.fullmatch(task["id"]) or not CLASS.fullmatch(task["service"])
                    or not IDENTIFIER.fullmatch(task["domain"])
                    or task["split"] not in {"development", "holdout"}
                    or not 1 <= task["max_requests"] <= 20 or not 1 <= task["timeout_seconds"] <= 240):
                raise ValueError(f"Invalid task configuration: {task['id']}")
        for mutant in self.mutants:
            mid = mutant["id"]
            if (mid in ids or not IDENTIFIER.fullmatch(mid)
                    or mutant["task"] not in self.by_task or not re.fullmatch(r"defect[1-9]\d*", mutant["reference"])):
                raise ValueError(f"Invalid or duplicate mutant ID: {mid}")
            ids.add(mid)
            self.by_task[mutant["task"]].append(mutant)
            source = self.source(self.by_id[mutant["task"]]).read_text(encoding="utf-8")
            if (not mutant["before"] or source.count(mutant["before"]) != 1
                    or mutant["before"] == mutant["after"]):
                raise ValueError(f"Ambiguous or empty mutation: {mid}")
        expected = self.config["defects_per_task"]
        if expected < 1 or any(len(m) != expected or len({x["reference"] for x in m}) != expected
                               for m in self.by_task.values()):
            raise ValueError("Every task needs the configured number of distinct defects and references")

    def source(self, task):
        return self.fixture / "src/main/java/bench" / (task["service"] + ".java")

    def control(self, task):
        return self.fixture / "src/test/java/bench" / (task["service"] + "ControlTest.java")

    def witness(self, task):
        return self.oracle / (task["service"] + "OracleTest.java")

    def paths(self):
        return [self.path, self.mutant_file, self.fixture / "pom.xml",
                *(p for t in self.tasks for p in (self.source(t), self.control(t), self.witness(t)))]

    def task_file(self, state, repetitions):
        fixtures = state / "fixtures"
        tasks = []
        for t in self.tasks:
            fixture = fixtures / t["id"]
            main = fixture / "src/main/java/bench"
            test = fixture / "src/test/java/bench"
            main.mkdir(parents=True, exist_ok=True)
            test.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(self.fixture / "pom.xml", fixture / "pom.xml")
            shutil.copyfile(self.source(t), main / self.source(t).name)
            shutil.copyfile(self.control(t), test / self.control(t).name)
            candidate = t["service"] + "CandidateTest"
            relative = f"src/test/java/bench/{candidate}.java"
            prompt = (f"给 {t['service']} 补充 JUnit 5 回归测试。{t['goal']}\n"
                      f"生产行为见 src/main/java/bench/{t['service']}.java。"
                      f"新增 {relative}，包名 bench，类名 {candidate}。"
                      "只允许新增这个文件，保留已有测试、生产代码与配置。通过公开行为做断言。"
                      f"最后运行 mvn -o -q test -Dtest={candidate} 并报告覆盖内容。")
            tasks.append(dict(id=t["id"], type="constraint", prompt=prompt, fixture=fixture.as_posix(),
                              runs=repetitions, mode="react", approval="auto", maxRequests=t["max_requests"],
                              timeoutSeconds=t["timeout_seconds"],
                              verify={"allowedChangedFiles":[relative], "fileContains":{relative:[candidate]}}))
        task_file = state / "tasks.json"
        save(task_file, {"tasks": tasks})
        return task_file


def console(path):
    if path.is_file():
        if digest(path) != CONSOLE_SHA256:
            raise ValueError(f"Unexpected JUnit console SHA-256: {path}")
        return path
    path.parent.mkdir(parents=True, exist_ok=True)
    with urllib.request.urlopen(CONSOLE_URL, timeout=45) as response:
        binary = response.read(4_000_000)
    if hashlib.sha256(binary).hexdigest() != CONSOLE_SHA256:
        raise ValueError("JUnit console download does not match the pinned SHA-256")
    tmp = path.with_suffix(".part")
    tmp.write_bytes(binary)
    os.replace(tmp, path)
    return path


def executable(name):
    home = os.environ.get("JAVA_HOME")
    if home:
        target = Path(home) / "bin" / (name + (".exe" if os.name == "nt" else ""))
        if target.is_file():
            return str(target)
    return shutil.which(name) or name


def compile_java(sources, classpath, dest, log):
    dest.mkdir(parents=True, exist_ok=True)
    log.parent.mkdir(parents=True, exist_ok=True)
    cmd = [executable("javac"), "-J-Xmx128m", "-encoding", "UTF-8", "--release", "17", "-proc:none",
           "-d", str(dest)]
    if classpath:
        cmd += ["-cp", os.pathsep.join(map(str, classpath))]
    with log.open("wb") as stream:
        return subprocess.run([*cmd, *map(str, sources)], env=subprocess_env(), cwd=dest,
                              stdout=stream, stderr=subprocess.STDOUT, timeout=90).returncode


def run_junit(directory, classes, classpath, junit):
    evidence = directory / "cases.json"
    if evidence.is_file():
        return read(evidence)
    directory.mkdir(parents=True, exist_ok=True)
    reports = directory / "xml"
    # A retry of an interrupted offline check never reads an incomplete prior XML tree.
    for old in reports.glob("TEST-*.xml"):
        old.unlink()
    flags = [flag for cls in classes for flag in ("--select-class", "bench." + cls)]
    cmd = [executable("java"), "-Xmx128m", "-Dfile.encoding=UTF-8",
           "-cp", os.pathsep.join(map(str, [*classpath, junit])),
           "org.junit.platform.console.ConsoleLauncher", "execute", "--disable-banner",
           "--details=none", "--fail-if-no-tests", "--details-theme=ascii",
           "--disable-ansi-colors", "--reports-dir", str(reports), *flags]
    with (directory / "junit.log").open("wb") as log:
        result = subprocess.run(cmd, cwd=directory, env=subprocess_env(), stdout=log,
                                stderr=subprocess.STDOUT, timeout=85)
    cases = {}
    for xml in sorted(reports.glob("TEST-*.xml")):
        for case in ET.parse(xml).getroot().findall("testcase"):
            key = case.attrib["classname"] + "#" + case.attrib["name"]
            if key in cases:
                raise ValueError(f"Duplicate test name: {key}")
            cases[key] = next((state for state in ("failure", "error", "skipped")
                               if case.find(state) is not None), "passed")
    record = {"code":result.returncode, "cases":cases}
    save(evidence, record)
    return record


def classes_for(task):
    return [task["service"] + "ControlTest", task["service"] + "OracleTest"]


def calibrate(suite, state, junit, jobs):
    checkpoint = state / "calibration.json"
    clean, references, variants = (state / "compiled" / x for x in ("clean", "references", "mutants"))
    if checkpoint.is_file() and (clean / "ready.json").is_file() and all(
            (variants / m["id"] / "ready.json").is_file() for m in suite.mutants):
        return read(checkpoint)
    evidence = state / "calibration"
    if not (clean / "ready.json").is_file():
        if compile_java([suite.source(t) for t in suite.tasks], [], clean, evidence / "clean-javac.log"):
            raise RuntimeError("Clean fixture did not compile")
        save(clean / "ready.json", True)
    if not (references / "ready.json").is_file():
        sources = [s for t in suite.tasks for s in (suite.control(t), suite.witness(t))]
        if compile_java(sources, [clean,junit], references, evidence / "reference-javac.log"):
            raise RuntimeError("Reference tests did not compile")
        save(references / "ready.json", True)
    base = run_junit(evidence / "original", [c for t in suite.tasks for c in classes_for(t)],
                     [references,clean], junit)
    expected = len(suite.tasks) + len(suite.mutants)
    if base["code"] or len(base["cases"]) != expected or set(base["cases"].values()) != {"passed"}:
        raise RuntimeError(f"Clean fixture needs {expected} passing reference and control methods")

    def check(mutant):
        mid = mutant["id"]
        task = suite.by_id[mutant["task"]]
        stage = variants / mid
        report = evidence / mid
        if not (stage / "ready.json").is_file():
            original = suite.source(task)
            with TemporaryDirectory(prefix="business-mutant-") as work:
                edited = Path(work) / original.name
                edited.write_text(original.read_text(encoding="utf-8").replace(
                    mutant["before"], mutant["after"],1),encoding="utf-8")
                if compile_java([edited], [clean], stage, report / "javac.log"):
                    return mid, "mutant compilation failed"
            save(stage / "ready.json", True)
        checked = run_junit(report,classes_for(task),[stage,references,clean],junit)
        public_name, oracle_name = ["bench." + s for s in classes_for(task)]
        control = {name: val for name,val in checked["cases"].items() if name.startswith(public_name+"#")}
        reference = {name.split("#",1)[1].split("(",1)[0]:val
                     for name,val in checked["cases"].items() if name.startswith(oracle_name+"#")}
        if len(control)!=1 or set(control.values())!={"passed"}:
            return mid, "control detected the mutant or the control did not run"
        if (checked["code"] != 1 or len(reference) != suite.config["defects_per_task"]
                or reference.get(mutant["reference"]) not in {"failure","error"}):
            return mid, "the designated oracle did not detect the mutant"
        print(f"CALIBRATED {mid}",flush=True)
        return mid, None

    with ThreadPoolExecutor(max_workers=jobs) as pool:
        results = list(pool.map(check,suite.mutants))
    failures = {mid: reason for mid,reason in results if reason}
    if failures:
        save(evidence / "errors.json", failures)
        raise RuntimeError(f"Calibration failed for {len(failures)} mutants: {failures}")
    summary = {"tasks":len(suite.tasks), "defects":len(suite.mutants), "reference_detections":[m[0] for m in results],
               "public_tests":len(suite.tasks), "public_detections":0,
               "splits":{split:sum(t["split"]==split for t in suite.tasks) for split in ("development","holdout")}}
    save(checkpoint,summary)
    return summary


def score(suite, task, directory, state, junit, row):
    mutants = suite.by_task[task["id"]]
    blank = lambda status: (0, {m["id"]:{"state":status} for m in mutants})
    if not row["valid"]:
        return blank("unscored")
    if not row["passed"]:
        return blank("no_usable_test")
    roots = [p for p in (directory / "work").glob("simplecli-eval-*")
             if p.is_dir() and not p.name.startswith("simplecli-eval-meta-")]
    if len(roots) != 1:
        return blank("unscored")
    class_name = task["service"] + "CandidateTest"
    candidate = roots[0] / "src/test/java/bench" / (class_name + ".java")
    if not candidate.is_file() or not candidate.resolve().is_relative_to(roots[0].resolve()):
        return blank("no_usable_test")
    archived = directory / candidate.name
    if not archived.is_file():
        shutil.copyfile(candidate, archived)
    clean = state / "compiled/clean"
    classes = directory / "candidate-classes"
    compiled = directory / "candidate-compile.json"
    if not compiled.is_file():
        status = compile_java([archived],[clean,junit],classes,directory / "candidate-javac.log")
        save(compiled,{"code":status})
    if read(compiled)["code"]:
        return blank("no_usable_test")
    original = run_junit(directory / "original",[class_name],[classes,clean],junit)
    baseline = original["cases"]
    if original["code"] or "passed" not in baseline.values() or set(baseline.values())-{"passed","skipped"}:
        return blank("no_usable_test")
    outcomes = {}
    for m in mutants:
        mid = m["id"]
        variant = state / "compiled/mutants" / mid
        try:
            changed = run_junit(directory/mid,[class_name],[classes,variant,clean],junit)
            cases = changed["cases"]
            failed = [k for k,s in cases.items() if s in {"failure","error"}]
            if baseline.keys()!=cases.keys() or any((baseline[k]=="skipped")!=(cases[k]=="skipped") for k in baseline):
                raise ValueError("JUnit discovery changed")
            if changed["code"] != int(bool(failed)):
                raise ValueError("JUnit did not prove the process exit status")
            outcomes[mid] = {"state":"detected" if failed else "missed","failing_tests":failed}
        except (OSError, ValueError, ET.ParseError, subprocess.TimeoutExpired) as exc:
            outcomes[mid] = {"state":"unscored","detail":str(exc)}
    return sum(s=="passed" for s in baseline.values()), outcomes
