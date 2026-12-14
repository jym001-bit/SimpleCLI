"""Compare two complete mutation reports from the same build and evaluation inputs."""

import argparse
import json
from pathlib import Path

CONTROLLED = ("agent_commit", "eval_rules_commit", "jar_sha256", "agent_worktree_dirty",
              "model", "provider", "llm_max_attempts", "sha256")


def load(directory, expected_review):
    data = json.loads((directory / "report.json").read_text(encoding="utf-8"))
    if data["manifest"]["test_review"] != expected_review or data["total"]["pending"]:
        raise ValueError(f"{directory} needs a complete review={expected_review} report")
    return data


def outcomes(report):
    return {(task["task"], mid): result["state"]
            for task in report["tasks"] for mid, result in task["mutants"].items()}


def totals(report):
    return {**report["total"],
            "elapsed": sum(task["elapsedSeconds"] for task in report["tasks"]),
            "tokens": report["total"]["input_tokens"] + report["total"]["output_tokens"],
            "tests": sum(task["tests"] for task in report["tasks"])}


def compare(a, b):
    differences = [key for key in CONTROLLED if a["manifest"][key] != b["manifest"][key]]
    if differences:
        raise ValueError("Non-matching controlled inputs: " + ", ".join(differences))
    if a["calibration"] != b["calibration"]:
        raise ValueError("Calibration results differ")
    left, right = outcomes(a), outcomes(b)
    if left.keys() != right.keys() or len(left) != a["total"]["planned"]:
        raise ValueError("Defect IDs differ or a report is incomplete")
    return [(task, mid, left[task, mid], right[task, mid]) for task, mid in left]


def render(a, b, table, timing):
    left, right = totals(a), totals(b)
    statuses = {"detected": "检出", "missed": "漏检",
                "no_usable_test": "无可用测试", "unscored": "无法评分"}
    comparable = [row for row in table if "unscored" not in row[2:]]
    recovered = [mid for _, mid, old, new in comparable if old != "detected" and new == "detected"]
    regressed = [mid for _, mid, old, new in comparable if old == "detected" and new != "detected"]
    metrics = (("正确版本通过题数", "original_passing_tasks"),
               ("通过的用例数", "tests"), ("可评分缺陷数", "assessed"),
               ("检出数", "detected"), ("无法评分缺陷数", "unscored"),
               ("模型请求数", "requests"), ("输入 Token", "input_tokens"),
               ("输出 Token", "output_tokens"), ("合计 Token", "tokens"),
               ("Agent 累计秒数", "elapsed"))

    def format_metric(value):
        return f"{value:,.1f}" if isinstance(value, float) else f"{value:,}"

    lines = [
        "# Simple CLI 测试复核 A/B 对照", "",
        f"A 关闭复核，B 开启复核。两组均使用 {a['manifest']['model']}，各题执行一次。",
        "两组的 JAR、模型、题集、评分脚本指纹及缺陷校验结果一致。",
        f"可逐项对照的缺陷共有 {len(comparable)}/{len(table)} 个。",
        f"B 新增检出缺陷 {len(recovered)} 个" + (f"（{'、'.join(recovered)}）" if recovered else "") + "。",
        f"B 新增漏检缺陷 {len(regressed)} 个" + (f"（{'、'.join(regressed)}）" if regressed else "") + "。",
        "", "| 指标 | A | B |", "| --- | ---: | ---: |",
        *(f"| {title} | {format_metric(left[key])} | {format_metric(right[key])} |"
          for title, key in metrics),
        "", "| 题目 | 缺陷 | A | B |", "| --- | --- | --- | --- |",
        *(f"| {task} | {mid} | {statuses[old]} | {statuses[new]} |"
          for task, mid, old, new in table),
    ]
    if timing == "overlap":
        lines += ["", "两组在同一台机器上并行。耗时包含共享资源与模型服务波动，仅供参考。"]
    lines += ["", "本次只有一对样本。跨业务迁移效果需要单独验证。", ""]
    return "\n".join(lines)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("a", type=Path, help="Directory containing the review-off report")
    parser.add_argument("b", type=Path, help="Directory containing the review-on report")
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--timing", choices=("serial", "overlap"), default="serial")
    args = parser.parse_args()
    a, b = load(args.a, "off"), load(args.b, "on")
    table = compare(a, b)
    with args.out.open("x", encoding="utf-8") as output:
        output.write(render(a, b, table, args.timing))
    print(args.out)


if __name__ == "__main__":
    main()
