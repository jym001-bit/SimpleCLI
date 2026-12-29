"""Run the six Java tasks once per directory. Never retry an attempted task."""

import argparse
import hashlib
import json
import os
import sys
from pathlib import Path

from coding import CODING, ROOT
from model_batch import launch, runtime_env, summarize


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def diagnose(row):
    if not row["valid"]:
        error = row.get("error") or ""
        if "insufficient_balance" in error:
            return "服务余额不足"
        if "401" in error or "403" in error:
            return "鉴权或访问被拒，核对服务日志"
        return "无效，检查模型接口、网络与执行器"
    if row["passed"]:
        return "原验收通过"
    if row["exitReason"] != "completed":
        return row["exitReason"]
    detail = row.get("verifyDetail") or ""
    if "%SystemDrive%" in detail:
        return "含 Windows 缓存，须复查其余改动与测试"
    if "改动超出" in detail:
        return "修改范围异常"
    return "验收未通过，核对编译和测试报告"


def selected_tasks(dataset):
    return sorted(CODING) if dataset == "expanded" else sorted(CODING)[:6]


def report(root, dataset="six"):
    numbers = selected_tasks(dataset)
    rows = []
    lines = [f"# {len(numbers)} 题首轮原始结果", "", "|题目|初判|请求|工具|输入 Token|输出 Token|秒|",
             "|---|---|---:|---:|---:|---:|---:|"]
    identities = set()
    for n in numbers:
        batch = root / n / "batch"
        path = batch / "result.json"
        if not path.exists():
            lines.append(f"|{n}|缺失或中断|—|—|—|—|—|")
            continue
        manifest = read(batch / "manifest.json")
        identities.add(tuple(manifest[k] for k in (
            "provider", "model", "commit", "jar_sha256", "requests_per_task"
        )))
        row, = read(path)["runs"]
        if row["taskId"] != CODING[n]["id"] or row["attempt"] != 1 or row["run"] != 1:
            raise ValueError(f"Unexpected task or attempt for {n}")
        rows.append(row)
        lines.append(f"|{n}|{diagnose(row)}|{row['requests']}|{row['toolCalls']}|"
                     f"{row['inputTokens']}|{row['outputTokens']}|{row['elapsedSeconds']:.2f}|")
    if len(identities) > 1:
        raise ValueError("Inconsistent model, version or request budget")
    metrics = summarize(rows, len(numbers))
    metrics["tools"] = sum(r["toolCalls"] for r in rows)
    if identities:
        provider, model, commit, jar, budget = identities.pop()
        lines.extend(["", f"{provider} / {model} · {commit[:7]} · 每题上限 {budget} 次请求"])
    rate = metrics["pass_rate"]
    lines.extend(["", f"有效 {metrics['valid']}，无效 {metrics['invalid']}，缺失 {metrics['missing']}，"
                  f"通过 {metrics['passed']}，有效失败 {metrics['failed']}。",
                  "有效样本通过率" + ("无法计算。" if rate is None else f"为 {rate:.1%}。"),
                  "此处保留执行器原判。统计只适用于本轮，逐题复核另行记录。"])
    (root / "summary.md").write_text("\n".join(lines) + "\n", encoding="utf-8")
    (root / "summary.json").write_text(json.dumps(metrics, indent=2), encoding="utf-8")
    print(metrics, flush=True)
    return metrics


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("directory", type=Path)
    parser.add_argument("--dataset", choices=["six", "expanded"], default="six")
    parser.add_argument("--provider", choices=["glm", "deepseek", "opencode-go"], default="glm")
    parser.add_argument("--model", default="glm-5.3-flash")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--execute", action="store_true")
    mode.add_argument("--report", action="store_true")
    args = parser.parse_args()
    root = args.directory.resolve()
    numbers = selected_tasks(args.dataset)
    if args.report:
        report(root, args.dataset)
        return 0
    print(args.provider, args.model, numbers, f"{len(numbers)} x 12 logical requests maximum")
    if not args.execute:
        return 0
    key = args.provider.upper().replace("-", "_") + "_API_KEY"
    if not os.getenv(key):
        parser.error(f"Missing {key}")
    jar = ROOT / "target/simplecli-eval-1.0-SNAPSHOT.jar"
    if not jar.is_file():
        parser.error("Run qa/start.py first")
    root.mkdir(parents=True, exist_ok=True)
    selection = root / "dataset.json"
    if selection.is_file() and read(selection)["tasks"] != numbers:
        parser.error("Use a different directory for another dataset")
    if not selection.exists() and any(root.glob("t*/batch/manifest.json")) and args.dataset != "six":
        parser.error("Use a fresh directory for the expanded dataset")
    selection.write_text(json.dumps({"tasks": numbers}), encoding="utf8")
    with jar.open("rb") as stream:
        fingerprint = hashlib.file_digest(stream, "sha256").hexdigest()
    for file in root.glob("t*/batch/manifest.json"):
        prior = read(file)
        if (prior["model"], prior["provider"], prior["jar_sha256"]) != (
            args.model, args.provider, fingerprint
        ):
            parser.error("Use a new directory for a different model or JAR")
    env = runtime_env(key)
    for n in numbers:
        folder = root / n
        if folder.exists():
            print("Preserving prior attempt", n)
            continue
        work = folder / "work"
        work.mkdir(parents=True)
        env.update(TMP=str(work), TEMP=str(work), TMPDIR=str(work),
                   JAVA_TOOL_OPTIONS=f'-Djava.io.tmpdir="{work}"')
        _, rows = launch(folder / "batch", [n], args.provider, args.model, 1, 12,
                         env, jar, keep_temp=True)
        report(root, args.dataset)
        if not rows or not rows[0]["valid"]:
            break
    metrics = report(root, args.dataset)
    return int(metrics["passed"] != len(numbers))


if __name__ == "__main__":
    sys.exit(main())
