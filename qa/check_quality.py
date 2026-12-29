"""Additional offline checks for the post-live20 quality improvements."""
import importlib.util
import json
import os
from pathlib import Path

import pytest

from coding import CODING
from conftest import read

spec = importlib.util.spec_from_file_location("qa_console", Path(__file__).parent / "platform/server.py")
console = importlib.util.module_from_spec(spec)
spec.loader.exec_module(console)


def test_explicit_exception_contract():
    for task in ("t21", "t23"):
        assert "IllegalArgumentException" in CODING[task]["prompt"]
        assert CODING[task]["verify"]["hiddenFiles"]


def test_budget_hint_keeps_protocol(agent):
    result = agent.execute("Verify the file before answering", [
        [read("alpha.txt")], [read("alpha.txt")], "verified"
    ], budget=3)
    history = agent.server.history
    systems = [next(m["content"] for m in msgs if m["role"] == "system") for msgs in history]
    assert "[评测请求预算]" not in systems[0]
    assert "含当前请求仅剩 2 次" in systems[1]
    assert "含当前请求仅剩 1 次" in systems[2]
    assert "最后一次请求" in systems[2]
    assert systems[2].count("[评测请求预算]") == 1
    assert agent.feedback(1)[0][0] == "call_0_0"
    assert agent.feedback(2)[-1][0] == "call_1_0"
    assert result["completed"] and result["requests"] == 3


@pytest.mark.skipif(os.name == "nt", reason="POSIX Bash pipeline semantics")
@pytest.mark.parametrize("command,success", [
    ("false | tail -1", False), ("printf 'ok\\n' | tail -1", True)])
def test_pipefail_preserves_exit(agent, command, success):
    agent.execute("Run command", [[("execute_command", {"command": command})], "done"])
    assert agent.events[0]["success"] is success
    assert ("exit code: 0" if success else "exit code: 1") in agent.feedback(1)[0][1]


def completed_result(passed):
    return {"cases": {"case": {"status": "passed" if passed else "failure"}},
            "planned": 1, "valid": 1, "passed": int(passed)}


def test_scheduler_dedup_overlap_and_pause(tmp_path):
    store = console.Store(tmp_path)
    sid = store.save_schedule("judge", 1, True, at=0)
    assert store.tick(at=59) == []
    first, = store.tick(at=60)
    assert store.tick(at=60) == []
    assert store.tick(at=120) == []
    assert store.automation()["schedules"][0]["last_state"] == "skipped"
    store.cancel(first)
    second, = store.tick(at=300)
    assert store.tick(at=300) == []
    store.toggle_schedule(sid, False, at=301)
    store.cancel(second)
    assert store.tick(at=900) == []
    store.toggle_schedule(sid, True, at=900)
    assert store.tick(at=959) == []
    assert len(store.tick(at=960)) == 1


def test_schedule_input_and_restart(tmp_path):
    store = console.Store(tmp_path)
    for suite, minutes, enabled in [("glm-20", 1, True), ("all", 0, True), ("all", True, True), ("all", 1, "yes")]:
        with pytest.raises(ValueError):
            store.save_schedule(suite, minutes, enabled, at=0)
    sid = store.save_schedule("all", 60, True, at=0)
    assert console.Store(tmp_path).automation()["schedules"][0]["id"] == sid
    # Multiple missed periods coalesce to a single run.
    assert len(store.tick(at=36000)) == 1
    assert store.tick(at=36000) == []


def test_alert_lifecycle(tmp_path):
    store = console.Store(tmp_path)
    historical = store.create("history", "offline", "judge", result=completed_result(False))
    assert store.automation()["alerts"] == []
    failed = store.create("failure", "offline", "judge")
    assert store.claim()["id"] == failed
    store.finish(failed, "failed", completed_result(False), 1, "rev", "jar", "failed")
    store.finish(failed, "failed", completed_result(False), 1, "rev", "jar", "failed")
    alerts = store.automation()["alerts"]
    assert len(alerts) == 1 and alerts[0]["run_id"] == failed
    store.acknowledge(failed)
    assert console.Store(tmp_path).automation()["alerts"][0]["acknowledged_at"]
    success = store.create("ok", "offline", "judge")
    store.claim()
    store.finish(success, "passed", completed_result(True), 0, "rev", "jar", "ok")
    interrupted = store.create("interrupt", "offline", "judge")
    store.claim()
    restarted = console.Store(tmp_path)
    alerts = restarted.automation()["alerts"]
    assert len(alerts) == 2
    assert {a["run_id"] for a in alerts} == {failed, interrupted}
    assert historical not in {a["run_id"] for a in alerts}
