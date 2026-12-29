"""Run the existing Java evaluation runner with a bounded, versioned task selection."""

import argparse
import hashlib
import json
import os
import shutil
import statistics
import subprocess
from datetime import datetime
from pathlib import Path

from coding import CODING, ROOT


def summarize(rows, planned):
    valid = [row for row in rows if row["valid"]]
    passed = sum(row["passed"] for row in valid)
    return {
        "planned": planned,
        "completed_runs": len(rows),
        "missing": planned - len(rows),
        "invalid": len(rows) - len(valid),
        "valid": len(valid),
        "passed": passed,
        "failed": len(valid) - passed,
        "pass_rate": passed / len(valid) if valid else None,
        "median_seconds": statistics.median(x["elapsedSeconds"] for x in valid)
        if valid
        else None,
        "requests": sum(x["requests"] for x in rows),
        "tokens": sum(x["inputTokens"] + x["outputTokens"] for x in rows),
    }


def launch(directory, numbers, provider, model, runs, budget, env, jar, *, keep_temp=False):
    directory.mkdir(parents=True, exist_ok=False)
    tasks = [dict(CODING[n], maxRequests=budget, runs=runs) for n in numbers]
    # Always start from source, even if Maven has warmed up the fixture.
    for task in tasks:
        clean = directory / "fixtures" / task["id"]
        shutil.copytree(
            ROOT / task["fixture"], clean, ignore=shutil.ignore_patterns(".git", "target")
        )
        task["fixture"] = str(clean.resolve())
    digest = subprocess.check_output(
        ["git", "rev-parse", "HEAD"], cwd=ROOT, text=True
    ).strip()
    selection = directory / "tasks.json"
    selection.write_text(
        json.dumps({"tasks": tasks}, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    with jar.open("rb") as file:
        fingerprint = hashlib.file_digest(file, "sha256").hexdigest()
    manifest = {
        "provider": provider,
        "model": model,
        "jar_sha256": fingerprint,
        "commit": digest,
        "tasks_sha256": hashlib.sha256(selection.read_bytes()).hexdigest(),
        "requests_per_task": budget,
        "runs_per_task": runs,
    }
    (directory / "manifest.json").write_text(
        json.dumps(manifest, indent=2), encoding="utf-8"
    )
    output = directory / "result.json"
    cmd = [
        "java",
        "-cp",
        str(jar),
        "com.simplecli.eval.runner.EvalRunnerMain",
        "--jar",
        str(jar),
        "--tasks",
        str(selection),
        "--out",
        str(output),
        "--csv",
        str(directory / "results.csv"),
        "--eval-rules-commit",
        digest,
        "--provider",
        provider,
        "--model",
        model,
        "--max-retries",
        "0",
        "--timeout-retries",
        "0",
        "--progress",
        "--telemetry-detail",
    ]
    if keep_temp:
        cmd.append("--keep-temp")
    result = subprocess.run(cmd, check=False, cwd=ROOT, env=env)
    if not output.exists():
        raise RuntimeError(f"Missing runner result, see {directory}")
    rows = json.loads(output.read_text(encoding="utf-8"))["runs"]
    metrics = summarize(rows, len(tasks) * runs)
    (directory / "metrics.json").write_text(
        json.dumps(metrics, indent=2), encoding="utf-8"
    )
    print(metrics)
    return result.returncode or int(metrics["missing"] != 0), rows


def runtime_env(key):
    return {
        k: v
        for k, v in os.environ.items()
        if k.upper()
        in {
            "JAVA_HOME",
            "PATH",
            "HOME",
            "USERPROFILE",
            "LANG",
            "TMP",
            "TEMP",
            "SYSTEMDRIVE",
            "PATHEXT",
            "COMSPEC",
            "SYSTEMROOT",
            "WINDIR",
            key,
        }
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--tasks", nargs="+", choices=sorted(CODING), default=["t08"])
    parser.add_argument("--runs", type=int, default=1)
    parser.add_argument("--budget", type=int, default=12)
    parser.add_argument("--model", required=True)
    parser.add_argument(
        "--provider", choices=["deepseek", "opencode-go", "glm"], required=True
    )
    parser.add_argument(
        "--execute",
        action="store_true",
        help="Call the provider in a dedicated test environment",
    )
    args = parser.parse_args()
    if args.runs < 1 or args.budget < 1 or len(set(args.tasks)) != len(args.tasks):
        parser.error("Choose unique tasks and positive limits")
    print(
        "Tasks:",
        args.tasks,
        "Maximum logical requests:",
        len(args.tasks) * args.runs * args.budget,
    )
    if not args.execute:
        print("Preview only. No provider requests.")
        return 0
    key = args.provider.upper().replace("-", "_") + "_API_KEY"
    if not os.getenv(key):
        parser.error(f"Missing {key}")
    directory = (
        ROOT / "target" / "qa-model" / datetime.now().strftime("%Y%m%d-%H%M%S-%f")
    )
    print("Local results:", directory, flush=True)
    env = runtime_env(key)
    jar = Path(
        os.getenv("SIMPLECLI_EVAL_JAR", ROOT / "target/simplecli-eval-1.0-SNAPSHOT.jar")
    ).resolve()
    code, _ = launch(
        directory,
        args.tasks,
        args.provider,
        args.model,
        args.runs,
        args.budget,
        env,
        jar,
    )
    return code


if __name__ == "__main__":
    raise SystemExit(main())
