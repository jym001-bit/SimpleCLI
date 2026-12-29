import json
import os

import pytest
from coding import CODING, prepare
from conftest import JAR, write
from model_batch import launch, summarize
from run import compare


@pytest.mark.parametrize("fix", [True, False], ids=["correct_patch", "answer_only"])
def test_java_runner(agent, fix):
    task = CODING["t08"]
    reference = agent.base / "reference"
    name = prepare(task, agent.work, reference)[0]
    agent.server.history = []
    agent.server.script = ["done"]
    if fix:
        agent.server.script.insert(
            0, [write(name, (reference / name).read_text(encoding="utf-8"))]
        )
    env = {
        k: v
        for k, v in os.environ.items()
        if k.upper()
        in {
            "PATH",
            "JAVA_HOME",
            "SYSTEMROOT",
            "WINDIR",
            "HOME",
            "USERPROFILE",
            "TEMP",
            "TMP",
            "LANG",
        }
    }
    env.update(
        TMP=str(agent.base),
        TEMP=str(agent.base),
        FREELLMAPI_API_KEY="local-test",
        FREELLMAPI_BASE_URL=f"http://127.0.0.1:{agent.server.server_port}/v1",
    )
    directory = agent.base / "batch"
    code, rows = launch(
        directory, ["t08"], "freellmapi", "offline-test", 1, 5, env, JAR
    )
    assert len(agent.server.history) == len(agent.server.script)
    assert len(rows) == 1
    row = rows[0]
    assert row["valid"] and row["exitReason"] == "completed"
    assert row["verifyOk"] == row["passed"] == fix
    assert code == int(not fix)
    assert (directory / "results.csv").is_file()
    metrics = json.loads((directory / "metrics.json").read_text())
    assert metrics["pass_rate"] == int(fix)
    agent.properties.update(
        verified=fix, requests=row["requests"], tools=row["toolCalls"]
    )


def test_missing_and_invalid():
    row = {
        "valid": False,
        "passed": False,
        "requests": 1,
        "inputTokens": 20,
        "outputTokens": 0,
    }
    report = summarize([row], 2)
    assert report["missing"] == report["invalid"] == 1
    assert report["pass_rate"] is None


def test_baseline_changes():
    previous = {"a": {"status": "passed"}, "b": {"status": "failure"}}
    current = {"a": {"status": "failure"}, "c": {"status": "passed"}}
    assert compare(previous, current) == {
        "a": ["passed", "failure"],
        "b": ["failure", None],
        "c": [None, "passed"],
    }


def test_approval_denied(agent):
    agent.execute(
        "Write a file",
        [[write("alpha.txt", "unexpected")], "done"],
        approval="deny-dangerous",
    )
    assert not agent.events[0]["success"]
    assert agent.source.read_text() == "ALPHA=17"
