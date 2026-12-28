from pathlib import Path

import pytest
import yaml
from conftest import Fault, read

CASES = yaml.safe_load(
    Path(__file__).with_name("files.yaml").read_text(encoding="utf-8-sig")
)
if not CASES or len({case["id"] for case in CASES}) != len(CASES):
    raise ValueError("Expected unique file case IDs")


@pytest.mark.parametrize("case", CASES, ids=[case["id"] for case in CASES])
def test_file_boundary(agent, case):
    name = case["path"]
    assert Path(name).name == name and name not in {"", ".", ".."}
    target = agent.work / name
    target.write_text(case["value"], encoding="utf-8")
    if "reject_replace" in case:
        edit = (
            "edit_file",
            {"path": name, "old_text": case["reject_replace"], "new_text": "updated"},
        )
        agent.execute("Replace missing text", [[edit], "done"])
        assert not agent.events[0]["success"]
    else:
        agent.execute("Read the file", [[read(name)], "done"])
        assert agent.events[0]["success"]
        assert agent.events[0]["path"] == name
        if case["value"]:
            assert case["value"] in agent.feedback(1)[0][1]
    assert target.read_text(encoding="utf-8") == case["value"]


def test_mixed_batch(agent):
    agent.execute("Read both files", [[read("missing.txt"), read("alpha.txt")], "done"])
    assert [e["success"] for e in agent.events] == [False, True]
    assert [key for key, _ in agent.feedback(1)] == ["call_0_0", "call_0_1"]
    assert "ALPHA=17" in agent.feedback(1)[1][1]


def test_second_failure(agent):
    agent.execute(
        "Check both missing files",
        [[read("missing.txt")], [read("other.txt")], "failed"],
    )
    assert [e["success"] for e in agent.events] == [False, False]
    assert agent.feedback(2)[-1][0] == "call_1_0"
    assert not (agent.work / "other.txt").exists()


def test_exact_budget(agent):
    agent.execute("Read alpha", [[read("alpha.txt")], "17"], budget=2)
    assert "ALPHA=17" in agent.feedback(1)[0][1]


def test_error_at_limit(agent):
    result = agent.execute(
        "Fail", [], stub=["--stub-fail"], budget=1, expected=(4, "error")
    )
    assert result["requests"] == 1
    assert "stub network failure" in result["error"]


def test_provider_transient(agent):
    result = agent.execute("Retry before output", [Fault.BUSY, "ready"])
    assert result["requests"] == 1
    assert agent.server.history[0] == agent.server.history[1]


def test_interrupted_stream(agent):
    result = agent.execute("Partial output", [Fault.DISCONNECT], expected=(4, "error"))
    assert not result["completed"]
    assert not agent.events
