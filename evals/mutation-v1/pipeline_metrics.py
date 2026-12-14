"""Publish pass/fail checks and observed metrics for the shop evaluation pipeline."""

import argparse
import hashlib
import json
from pathlib import Path
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
SUITES = (
    "com.simplecli.agent.AgentTaskContractContextTest",
    "com.simplecli.prompt.PromptAssemblerTest",
)
DEFECTS = 20
MIN_DETECTED = 19
EXPECTED_TASKS = 5


def read_json(path):
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
        return data if isinstance(data, dict) else {}
    except (OSError, ValueError):
        return {}


def junit(junit_dir):
    suites = {}
    for name in SUITES:
        try:
            suite = ET.parse(junit_dir / f"TEST-{name}.xml").getroot()
            suites[name] = {field: int(suite.attrib[field])
                            for field in ("tests", "failures", "errors", "skipped")}
        except (OSError, ET.ParseError, KeyError, ValueError):
            continue
    return suites


def metrics(mode, results, junit_dir, artifact):
    calibration = read_json(results / "calibration/calibration.json")
    checked = calibration.get("reference_detections", [])
    expected_ids = {m["id"] for m in read_json_list(Path(__file__).with_name("mutants.json"))}
    checks = []

    def check(label, value, expected, passed):
        checks.append({"name": label, "observed": value, "expected": expected, "passed": passed})

    observed_ids = set(checked) if isinstance(checked, list) else set()
    check("参考测试逐一检出的缺陷", len(observed_ids), f"{DEFECTS}/{DEFECTS}",
          len(expected_ids) == DEFECTS and observed_ids == expected_ids and len(checked) == DEFECTS)
    public_detections = calibration.get("public_detections")
    check("已有测试检出的植入缺陷", public_detections, "0", public_detections == 0)

    if mode == "ci":
        suites = junit(junit_dir)
        for name in SUITES:
            s = suites.get(name)
            observed = None if s is None else s["tests"] - s["skipped"]
            ok = s is not None and s["tests"] > 0 and not (s["failures"] or s["errors"] or s["skipped"])
            check(name.rsplit(".", 1)[-1], observed, "至少运行 1 个，全部通过且无跳过", ok)

    fingerprint = None
    if artifact.is_file() and artifact.stat().st_size:
        with artifact.open("rb") as jar:
            fingerprint = hashlib.file_digest(jar, "sha256").hexdigest()
    check("评测 JAR", "已生成" if fingerprint else None, "存在且非空", bool(fingerprint))

    observed = {"jar_sha256": fingerprint, "original_tests": calibration.get("original_tests")}
    if mode == "evaluate":
        report = read_json(results / "report.json")
        total = report.get("total", {})
        rows = report.get("tasks", [])
        observed["agent_seconds"] = round(sum(row["elapsedSeconds"] for row in rows), 3)
        for key in ("detected", "assessed", "unscored", "pending", "original_passing_tasks",
                    "requests", "input_tokens", "output_tokens"):
            observed[key] = total.get(key)
        if total.get("input_tokens") is not None and total.get("output_tokens") is not None:
            observed["total_tokens"] = total["input_tokens"] + total["output_tokens"]
        check("已评分缺陷", total.get("assessed"), f"{DEFECTS}/{DEFECTS}",
              total.get("planned") == DEFECTS and total.get("assessed") == DEFECTS)
        check("无法评分或待运行", [total.get("unscored"), total.get("pending")], "均为 0",
              total.get("unscored") == 0 and total.get("pending") == 0)
        check("正确版本通过题数", total.get("original_passing_tasks"), f"{EXPECTED_TASKS}/{EXPECTED_TASKS}",
              total.get("original_passing_tasks") == EXPECTED_TASKS)
        detected = total.get("detected")
        check("检出缺陷", detected, f"至少 {MIN_DETECTED}/{DEFECTS}",
              isinstance(detected, int) and MIN_DETECTED <= detected <= DEFECTS)
        complete = total.get("assessed") == DEFECTS and total.get("unscored") == 0 and total.get("pending") == 0
        if complete and isinstance(detected, int):
            observed["detection_rate_percent"] = 100 * detected / DEFECTS
        manifest = report.get("manifest", {})
        observed["model"] = manifest.get("model")
        observed["test_review"] = manifest.get("test_review")
        check("评测实际使用的 JAR", "一致" if fingerprint and fingerprint == manifest.get("jar_sha256") else None,
              "与交付工件一致", bool(fingerprint) and fingerprint == manifest.get("jar_sha256"))
    return {"mode": mode, "passed": all(c["passed"] for c in checks), "checks": checks, "metrics": observed}


def read_json_list(path):
    return json.loads(path.read_text(encoding="utf-8"))


def markdown(result):
    lines = [f"# Simple CLI 流水线指标（{result['mode']}）", "",
             f"校验结果为{'通过' if result['passed'] else '未通过'}。", "",
             "| 检查项 | 实测 | 要求 | 结果 |", "| --- | --- | --- | --- |"]
    for c in result["checks"]:
        value = c["observed"] if c["observed"] is not None else "缺少报告"
        lines.append(f"| {c['name']} | {value} | {c['expected']} | {'通过' if c['passed'] else '未通过'} |")
    observed = result["metrics"]
    if result["mode"] == "evaluate":
        lines += ["", "| 观测指标 | 数值 |", "| --- | ---: |"]
        for label, key in (("缺陷检出率（%）", "detection_rate_percent"), ("模型请求次数", "requests"),
                           ("输入 Token", "input_tokens"), ("输出 Token", "output_tokens"),
                           ("合计 Token", "total_tokens"), ("Agent 累计耗时（秒）", "agent_seconds")):
            lines.append(f"| {label} | {observed.get(key, '—')} |")
        lines += ["", "请求次数、Token 和耗时供对照观察。"]
    if observed["jar_sha256"]:
        lines += ["", "评测 JAR 的 SHA-256 为 `" + observed["jar_sha256"] + "`。"]
    return "\n".join(lines) + "\n"


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=("ci", "preflight", "evaluate"), required=True)
    parser.add_argument("--results", type=Path, required=True)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--junit-dir", type=Path,
                        default=ROOT / "simple-coding-agent/target/surefire-reports")
    parser.add_argument("--artifact", type=Path, default=ROOT / "target/simplecli-eval-1.0-SNAPSHOT.jar")
    args = parser.parse_args()
    result = metrics(args.mode, args.results, args.junit_dir, args.artifact)
    args.out.mkdir(parents=True, exist_ok=True)
    (args.out / "metrics.json").write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    (args.out / "metrics.md").write_text(markdown(result), encoding="utf-8")
    print(f"Pipeline metrics: {args.out / 'metrics.md'}")
    return int(not result["passed"])


if __name__ == "__main__":
    raise SystemExit(main())
