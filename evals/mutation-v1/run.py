"""Run the five-task mutation pack through the existing EvalRunnerMain."""
import argparse
from concurrent.futures import ThreadPoolExecutor
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import shutil
import subprocess
from xml.etree.ElementTree import ParseError

from grader import (ROOT, HERE, FIXTURE, TASK_FILE, MUTANT_FILE, ORACLE, TASKS, MUTANTS,
                    base_env, check_pack, execute, grade, save)

JAR = ROOT / "target/simplecli-eval-1.0-SNAPSHOT.jar"
PROVIDERS = {
    "deepseek": ("deepseek-flash", "DEEPSEEK_API_KEY"),
    "opencode-go": ("deepseek-v4.1-flash", "OPENCODE_GO_API_KEY"),
    "glm": ("glm-5.3-flash", "GLM_API_KEY"),
}


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()


def eval_env(provider, test_review):
    _, key_name = PROVIDERS[provider]
    key = os.environ.get(key_name)
    if not key and (ROOT / ".env").is_file():
        for line in (ROOT / ".env").read_text(encoding="utf-8-sig").splitlines():
            name, _, value = line.partition("=")
            if name.strip() == key_name:
                key = value.strip().strip("'\"")
                break
    if not key:
        raise RuntimeError(f"Set {key_name} in the environment or the repository .env")
    review_enabled = "true" if test_review == "on" else "false"
    return {**base_env(), key_name: key, "SIMPLECLI_LANGFUSE_ENABLED": "false",
            "JAVA_TOOL_OPTIONS": "-Dsimplecli.llm.retry.max-attempts=1 "
                                 f"-Dsimplecli.react.test-review={review_enabled}"}


def run_task(task, directory, manifest, environment):
    tmp = directory / "work"
    tmp.mkdir(parents=True)
    results = directory / "runs.json"
    cmd = [shutil.which("java") or "java", f"-Djava.io.tmpdir={tmp}", "-Dfile.encoding=UTF-8",
           "-cp", str(JAR), "com.simplecli.eval.runner.EvalRunnerMain",
           "--tasks", str(TASK_FILE), "--out", str(results), "--csv", str(directory / "runs.csv"),
           "--agent-commit", manifest["agent_commit"],
           "--eval-rules-commit", manifest["eval_rules_commit"],
           "--only-task", task["id"], "--max-retries", "0", "--timeout-retries", "0",
           "--keep-temp", "--telemetry-detail", "--progress",
           "--provider", manifest["provider"], "--model", manifest["model"]]
    with (directory / "runner.log").open("wb") as log:
        proc = subprocess.run(cmd, cwd=ROOT, env=environment, stdout=log,
                              stderr=subprocess.STDOUT, timeout=330)
    if proc.returncode not in {0, 1} or not results.is_file():
        raise RuntimeError(f"Runner exit {proc.returncode}, see {directory / 'runner.log'}")
    rows = json.loads(results.read_text(encoding="utf-8"))["runs"]
    if len(rows) != 1 or rows[0]["taskId"] != task["id"] or rows[0]["attempt"] != 1:
        raise RuntimeError(f"Expected one attempt, see {results}")
    return rows[0]


def score_task(task, directory, row, jobs):
    mutants = [m for m in MUTANTS if m["task"] == task["id"]]
    keys = ("passed", "valid", "exitReason", "requests", "toolCalls",
            "elapsedSeconds", "inputTokens", "outputTokens")
    summary = {"task": task["id"], **{k: row[k] for k in keys}, "tests": 0}

    def skip(state):
        return {**summary, "mutants": {m["id"]: {"state": state} for m in mutants}}

    if not row["valid"]:
        return skip("unscored")
    if not row["passed"]:
        return skip("no_usable_test")
    relative, = task["verify"]["allowedChangedFiles"]
    workspaces = [p for p in (directory / "work").glob("simplecli-eval-*")
                  if p.is_dir() and not p.name.startswith("simplecli-eval-meta-")]
    if len(workspaces) != 1:
        raise RuntimeError(f"Expected one candidate workspace under {directory}")
    workspace = workspaces[0].resolve()
    candidate = workspace / relative
    if not candidate.is_file() or not candidate.resolve().is_relative_to(workspace):
        return skip("no_usable_test")
    archived = directory / candidate.name
    shutil.copyfile(candidate, archived)
    clean = execute(directory / "original", archived)
    case_class = "shop." + archived.stem
    if (clean["code"] or "passed" not in clean["cases"].values() or
            any(k.split("#")[0].split("$")[0] != case_class for k in clean["cases"])):
        if clean["code"] and not clean["cases"]:
            log = (directory / "original/maven.log").read_text(encoding="utf-8", errors="replace")
            if "COMPILATION ERROR" not in log and "No tests matching pattern" not in log:
                return skip("unscored")
        return skip("no_usable_test")
    summary["tests"] = sum(s == "passed" for s in clean["cases"].values())

    def compare(m):
        try:
            failures = grade(clean, execute(directory / m["id"], archived, m))
        except (ValueError, ParseError, subprocess.TimeoutExpired) as exc:
            return m["id"], {"state": "unscored", "detail": str(exc)}
        return m["id"], {"state": "detected" if failures else "missed", "failing_tests": failures}

    with ThreadPoolExecutor(max_workers=jobs) as pool:
        summary["mutants"] = dict(pool.map(compare, mutants))
    return summary


def report(out, manifest, calibration, rows):
    states = [s["state"] for row in rows for s in row["mutants"].values()]
    detected = states.count("detected")
    unscored = states.count("unscored")
    pending = len(MUTANTS) - len(states)
    assessed = len(states) - unscored
    total = {"detected": detected, "assessed": assessed, "unscored": unscored,
             "pending": pending, "planned": len(MUTANTS),
             "original_passing_tasks": sum(row["tests"] > 0 for row in rows),
             "requests": sum(row["requests"] for row in rows),
             "input_tokens": sum(row["inputTokens"] for row in rows),
             "output_tokens": sum(row["outputTokens"] for row in rows)}
    save(out / "report.json", {"manifest": manifest, "calibration": calibration,
                               "total": total, "tasks": rows})
    rate = f"{detected}/{assessed} ({100 * detected / assessed:.1f}%)" if assessed else "暂无"
    sections = ["# Simple CLI 缺陷检出率", "",
                f"模型为 {manifest['provider']}/{manifest['model']}，Agent 版本为 {manifest['agent_commit']}。",
                f"测试复核开关为 {manifest['test_review']}。",
                f"已核实检出 {rate}。共预设 {len(MUTANTS)} 个缺陷，无法评分 {unscored} 个，"
                f"待运行 {pending} 个。",
                f"原有 {calibration['original_tests']} 个测试在 20 个变异版本上全部通过，"
                f"参考测试检出 {len(calibration['reference_detections'])} 个缺陷。", "",
                "| 题目 | 在正确版本通过的测试数 | 检出 | 漏检或未交付可用测试 | 无法评分 |",
                "| --- | ---: | ---: | --- | --- |"]
    for row in rows:
        groups = {state: [mid for mid, s in row["mutants"].items() if s["state"] == state]
                  for state in ("detected", "missed", "no_usable_test", "unscored")}
        count = len(groups["detected"])
        missed = ", ".join(sorted(groups["missed"] + groups["no_usable_test"])) or "—"
        unknown = ", ".join(groups["unscored"]) or "—"
        sections.append(f"| {row['task']} | {row['tests']} | {count}/4 | {missed} | {unknown} |")
    misses = {mid for row in rows for mid, s in row["mutants"].items() if s["state"] == "missed"}
    if misses:
        sections += ["", "## 漏检详情", ""]
        sections += [f"- {m['id']} {m['description']}。" for m in MUTANTS if m["id"] in misses]
    sections += ["", "每题只运行一次。JUnit 测试先在正确版本执行，再在逐个植入缺陷的版本执行。",
                 "编译失败、测试发现变化或执行环境异常无法作为检出证据。",
                 "本轮使用同一个商城示例工程。", ""]
    (out / "report.md").write_text("\n".join(sections), encoding="utf-8")
    print(f"Scored {assessed}/20, detected {rate}, unscored {unscored}", flush=True)
    return total


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, default=ROOT / "evals/out/mutation-v1" /
                        datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%SZ"))
    parser.add_argument("--jobs", type=int, default=4, choices=range(1, 9))
    parser.add_argument("--provider", choices=PROVIDERS, default="deepseek")
    parser.add_argument("--test-review", choices=("off", "on"), default="off")
    parser.add_argument("--release-manifest", type=Path, help="Provenance of a deployed evaluation bundle")
    parser.add_argument("--check-only", action="store_true", help="Calibrate the pack without an API key")
    args = parser.parse_args()
    out = args.out.resolve()
    env = None if args.check_only else eval_env(args.provider, args.test_review)
    if (not args.check_only or args.release_manifest) and not JAR.is_file():
        parser.error(f"Build {JAR.name} with mvn -B -DskipTests package")
    files = [TASK_FILE, MUTANT_FILE, ORACLE, HERE / "grader.py", Path(__file__).resolve(),
             FIXTURE / "pom.xml", *sorted((FIXTURE / "src").rglob("*.java"))]
    agent_dir = ROOT / "simple-coding-agent/src/main/java/com/simplecli/agent"
    files.extend(agent_dir / name for name in ("Agent.java", "TestReviewPrompt.java")
                 if (agent_dir / name).is_file())
    jar_sha256 = None
    if not args.check_only or args.release_manifest:
        with JAR.open("rb") as jar:
            jar_sha256 = hashlib.file_digest(jar, "sha256").hexdigest()
    if args.release_manifest:
        release = json.loads(args.release_manifest.read_text(encoding="utf-8"))
        if release["jar_sha256"] != jar_sha256:
            parser.error("Deployed JAR does not match the release manifest")
        provenance = {key: release[key] for key in
                      ("agent_commit", "agent_worktree_dirty", "eval_rules_commit")}
    else:
        provenance = dict(agent_commit=git("rev-parse", "HEAD"),
                          agent_worktree_dirty=bool(git("status", "--porcelain", "--", "simple-coding-agent",
                                                        "simple-agent-core", "simple-ai", "simple-eval")),
                          eval_rules_commit=git("log", "-1", "--format=%H", "--", "EVAL_RULES.md"))
    manifest = dict(**provenance, model=PROVIDERS[args.provider][0],
                    provider=args.provider, llm_max_attempts=1,
                    test_review=args.test_review,
                    jar_sha256=jar_sha256,
                    sha256={p.relative_to(ROOT).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
                            for p in files},
                    started_at=datetime.now(timezone.utc).isoformat())
    out.mkdir(parents=True, exist_ok=False)
    save(out / "manifest.json", manifest)
    calibration = check_pack(out / "calibration", args.jobs)
    if args.check_only:
        return 0
    rows = []
    for task in TASKS:
        print(f"Running {task['id']}", flush=True)
        directory = out / task["id"]
        row = {}
        try:
            row = run_task(task, directory, manifest, env)
            rows.append(score_task(task, directory, row, args.jobs))
        except (RuntimeError, ValueError, OSError, subprocess.TimeoutExpired, ParseError) as exc:
            rows.append(dict(task=task["id"], tests=0, passed=False, valid=False,
                             exitReason=row.get("exitReason", "pipeline_error"), error=str(exc),
                             requests=row.get("requests", 0), toolCalls=row.get("toolCalls", 0),
                             elapsedSeconds=row.get("elapsedSeconds", 0),
                             inputTokens=row.get("inputTokens", 0), outputTokens=row.get("outputTokens", 0),
                             mutants={m["id"]: {"state": "unscored"}
                                      for m in MUTANTS if m["task"] == task["id"]}))
        total = report(out, manifest, calibration, rows)
    return int(total["unscored"] > 0)


if __name__ == "__main__":
    raise SystemExit(main())
