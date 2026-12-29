"""Platform acceptance checks without model calls or external services."""
import importlib.util
import json
from pathlib import Path

import pytest

spec = importlib.util.spec_from_file_location("qa_console", Path(__file__).with_name("server.py"))
console = importlib.util.module_from_spec(spec)
spec.loader.exec_module(console)


def result(status="passed"):
    return {"cases": {"case-a": {"status": status}}, "planned": 1, "valid": 1,
            "passed": int(status == "passed"), "counts": {status: 1}, "flaky": 0}


def test_fifo_and_persistence(tmp_path):
    store = console.Store(tmp_path)
    a = store.create("a", "offline", "judge")
    b = store.create("b", "offline", "judge")
    assert store.claim()["id"] == a
    store.finish(a, "passed", result(), 0, "rev", "jar", "done")
    assert store.claim()["id"] == b
    restarted = console.Store(tmp_path)
    assert restarted.detail(a)["result"] == result()
    assert restarted.detail(b)["status"] == "interrupted"
    assert restarted.claim() is None


def test_baseline_review_and_cancel(tmp_path):
    store = console.Store(tmp_path)
    a = store.create("a", "offline", "judge", result=result(), source="a")
    assert store.create("a", "offline", "judge", result=result(), source="a") == a
    b = store.create("b", "offline", "judge", result=result("failure"), source="b")
    store.baseline(a)
    assert store.detail(b)["baseline"]["changes"] == [
        {"case": "case-a", "before": "passed", "after": "failure"}]
    store.review(b, "case-a", "工具", "evidence")
    assert store.detail(b)["reviews"]["case-a"]["note"] == "evidence"
    c = store.create("c", "offline", "all")
    store.cancel(c)
    assert store.claim() is None
    with pytest.raises(ValueError):
        store.review(b, "unknown", "工具", "invalid")
    assert store.detail(b)["result"] == result("failure")


def test_live_missing_and_invalid(tmp_path):
    path = tmp_path / "t04/batch"
    path.mkdir(parents=True)
    (path / "result.json").write_text(json.dumps({"runs": [{
        "valid": False, "passed": False, "taskId": "t04", "exitReason": "error",
        "requests": 1, "toolCalls": 0, "inputTokens": 0, "outputTokens": 0,
        "elapsedSeconds": 2.0}]}))
    data = console.live_result(tmp_path)
    assert data["counts"] == {"passed": 0, "failure": 0, "invalid": 1, "missing": 5}
    assert data["valid"] == 0 and data["planned"] == 6


def test_offline_report(tmp_path):
    path = tmp_path / "summary.json"
    path.write_text(json.dumps({"suite":"judge","counts":{"passed":1,"failure":1},
                                "cases":{"a":{"status":"passed"},"b":{"status":"failure"}}}))
    data = console.offline_result(path)
    assert data["planned"] == 2 and data["valid"] == 2 and data["passed"] == 1


def test_offline_flaky_count_and_baseline(tmp_path):
    summary = tmp_path / "summary.json"
    summary.write_text(json.dumps({
        "suite": "all", "counts": {"passed": 1, "flaky": 1}, "flaky": 1,
        "cases": {"a": {"status": "passed"}, "b": {"status": "flaky"}}}))
    data = console.offline_result(summary)
    assert data["flaky"] == 1 and data["passed"] == 2 and data["valid"] == 2
    store = console.Store(tmp_path / "db")
    base = store.create("base", "offline", "all", result=data, source="base")
    store.baseline(base)
    row = store.detail(base)
    assert row["baseline"]["flaky"] == 1
    assert row["baseline"]["current_flaky"] == 1
