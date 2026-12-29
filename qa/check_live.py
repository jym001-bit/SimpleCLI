"""Separate preflight for the live runner. All model calls go to the test stub."""

import json

from coding import CODING, prepare
from conftest import JAR, write
from live_six import diagnose, report
from model_batch import launch, runtime_env


def test_command_and_review(agent):
    ref = agent.base / "reference"
    name = prepare(CODING["t08"], agent.work, ref)[0]
    agent.server.history = []
    agent.server.script = [
        [write(name, (ref / name).read_text(encoding="utf8"))],
        [("execute_command", {"command": "mvn -o -v"})],
        "done",
    ]
    env = runtime_env("FREELLMAPI_API_KEY")
    assert "DEEPSEEK_API_KEY" not in env
    work = agent.base / "scratch"
    work.mkdir()
    env.update(
        TEMP=str(work), TMP=str(work), TMPDIR=str(work),
        JAVA_TOOL_OPTIONS=f'-Djava.io.tmpdir="{work}"',
        FREELLMAPI_API_KEY="local-test",
        FREELLMAPI_BASE_URL=f"http://127.0.0.1:{agent.server.server_port}/v1",
    )
    folder = agent.base / "t08/batch"
    code, rows = launch(folder, ["t08"], "freellmapi", "offline-test", 1, 12,
                        env, JAR, keep_temp=True)
    assert code == 0 and rows[0]["passed"]
    assert not list(work.rglob("%SystemDrive%"))
    assert not list((folder / "fixtures").rglob("target"))
    log, = (folder / "tool-calls").glob("*.jsonl")
    events = [json.loads(s) for s in log.read_text(encoding="utf8").splitlines()]
    assert "Apache Maven" in events[-1]["result_preview"]
    summary = report(agent.base)
    assert summary["missing"] == 5 and summary["passed"] == 1


def test_invalid_and_missing(tmp_path):
    assert "余额" in diagnose({"valid": False, "error": "insufficient_balance_error"})
    assert report(tmp_path)["pass_rate"] is None
