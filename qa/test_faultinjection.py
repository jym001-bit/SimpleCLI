"""Fault injection for LLM dependencies using the local mock SSE server only."""

import pytest

from conftest import Fault, RawArgs, read


def test_malformed_json_reports_clear_error(agent):
    result = agent.execute("Malformed response", [Fault.MALFORMED_JSON], expected=None)
    assert (result["exitReason"], agent.properties["exit"]) == ("error", 4)
    assert not result["completed"]
    assert "调用 LLM 失败" in result["error"]
    assert result["requests"] == 1
    assert len(agent.server.history) == 1
    assert not agent.events


def test_malformed_json_after_partial_content_does_not_retry_or_crash(agent):
    result = agent.execute(
        "Malformed after content", [Fault.MALFORMED_AFTER_CONTENT], expected=None
    )
    assert (result["exitReason"], agent.properties["exit"]) == ("error", 4)
    assert not result["completed"]
    assert "调用 LLM 失败" in result["error"]
    assert "partial" in result["error"]
    assert result["requests"] == 1
    assert len(agent.server.history) == 1
    assert not agent.events


def test_malformed_json_after_tool_delta_executes_no_tools(agent):
    result = agent.execute(
        "Malformed after tool delta", [Fault.MALFORMED_AFTER_TOOL], expected=None
    )
    assert (result["exitReason"], agent.properties["exit"]) == ("error", 4)
    assert not result["completed"]
    assert "调用 LLM 失败" in result["error"]
    assert result["requests"] == 1
    assert len(agent.server.history) == 1
    assert not agent.events
    assert not (agent.work / "out.txt").exists()
    assert agent.source.read_text(encoding="utf-8") == "ALPHA=17"


def test_disconnect_after_content_errors_without_retry(agent):
    result = agent.execute("Interrupted stream", [Fault.DISCONNECT], expected=None)
    assert (result["exitReason"], agent.properties["exit"]) == ("error", 4)
    assert not result["completed"]
    assert "调用 LLM 失败" in result["error"]
    assert result["requests"] == 1
    assert len(agent.server.history) == 1
    assert not agent.events


def test_disconnect_mid_tool_call_retries_then_recovers(agent):
    result = agent.execute(
        "Read after interrupted tool stream",
        [Fault.DISCONNECT_TOOL, [read("alpha.txt")], "17"],
    )
    assert result["completed"] and result["exitReason"] == "completed"
    assert result["answer"].strip() == "17"
    assert result["requests"] == 2
    assert len(agent.server.history) == 3
    assert agent.server.history[0] == agent.server.history[1]
    assert [event["success"] for event in agent.events] == [True]
    assert "ALPHA=17" in agent.feedback(2)[0][1]


def test_disconnect_repeated_exhausts_retries_cleanly(agent):
    result = agent.execute(
        "Always interrupted", [Fault.DISCONNECT_TOOL] * 3, expected=None
    )
    assert (result["exitReason"], agent.properties["exit"]) == ("error", 4)
    assert not result["completed"]
    assert "调用 LLM 失败" in result["error"]
    assert "中断" in result["error"] or "流式" in result["error"]
    assert result["requests"] == 1
    assert len(agent.server.history) == 3
    assert not agent.events


def test_response_timeout_hits_headless_deadline(agent):
    result = agent.execute(
        "Slow response", [Fault.TIMEOUT], timeout=1, delay=2.0, expected=None
    )
    assert (result["exitReason"], agent.properties["exit"]) == ("timeout", 3)
    assert not result["completed"]
    assert "超过 1" in result["error"]
    assert result["elapsedSeconds"] < 2.0
    assert not agent.events


def test_client_read_timeout_exhausts_retries_with_clear_error(agent):
    result = agent.execute(
        "Always slow response",
        [Fault.TIMEOUT] * 3,
        timeout=20,
        delay=1.5,
        expected=None,
        jvm_args=(
            "-Dsimplecli.llm.read.timeout.seconds=1",
            "-Dsimplecli.llm.call.timeout.seconds=2",
        ),
    )
    assert (result["exitReason"], agent.properties["exit"]) == ("error", 4)
    assert not result["completed"]
    assert "调用 LLM 失败" in result["error"]
    assert any(kind in result["error"].lower() for kind in ("timeout", "timed out", "超时"))
    assert result["requests"] == 1
    assert len(agent.server.history) == 3
    assert not agent.events


def test_timeout_first_attempt_recovers_on_retry(agent):
    result = agent.execute(
        "Slow then fast",
        [Fault.TIMEOUT, "recovered"],
        timeout=20,
        delay=1.5,
        jvm_args=(
            "-Dsimplecli.llm.read.timeout.seconds=1",
            "-Dsimplecli.llm.call.timeout.seconds=2",
        ),
    )
    assert result["completed"] and result["exitReason"] == "completed"
    assert result["answer"].strip() == "recovered"
    assert result["requests"] == 1
    assert len(agent.server.history) == 2
    assert agent.server.history[0] == agent.server.history[1]
    assert result["elapsedSeconds"] >= 1.0


@pytest.mark.parametrize("agent", [Fault.TOOL_LOOP], indirect=True)
def test_repeated_tool_calls_stop_at_default_stagnation_window(agent):
    result = agent.execute(
        "Repeated read loop",
        [],
        budget=7,
        expected=None,
    )
    assert (result["exitReason"], agent.properties["exit"]) == ("stopped", 4)
    assert not result["completed"]
    assert "重复" in result["error"]
    assert result["requests"] == 6
    assert len(agent.server.history) == 6
    assert [event["success"] for event in agent.events] == [True] * 5


def test_repeated_tool_call_stops_at_configured_three_window(agent):
    script = [
        [("read_file", {"path": "alpha.txt"})],
        [("read_file", RawArgs('{"path": "alpha.txt"}'))],
        [("read_file", RawArgs('{"path":"alpha.txt"}'))],
        "收尾完成",
    ]
    result = agent.execute(
        "Repeated read loop with reordered keys",
        script,
        budget=5,
        expected=None,
        jvm_args=("-Dsimplecli.react.stagnation.window=3",),
    )
    assert (result["exitReason"], agent.properties["exit"]) == ("stopped", 4)
    assert not result["completed"]
    assert result["requests"] == 4
    assert len(agent.server.history) == 4
    assert [event["success"] for event in agent.events] == [True] * 3
    finalization = agent.server.history[-1]
    assert any(
        "不要再调用任何工具" in str(message.get("content", ""))
        for message in finalization
    )


def test_progressing_tool_calls_do_not_trigger_stagnation(agent):
    (agent.work / "beta.txt").write_text("BETA=25", encoding="utf-8")
    result = agent.execute(
        "Alternating reads",
        [
            [read("alpha.txt")],
            [read("beta.txt")],
            [read("alpha.txt")],
            [read("beta.txt")],
            "done",
        ],
        budget=6,
        jvm_args=("-Dsimplecli.react.stagnation.window=3",),
    )
    assert result["completed"] and result["exitReason"] == "completed"
    assert result["answer"].strip() == "done"
    assert result["requests"] == 5
    assert [event["success"] for event in agent.events] == [True] * 4


def test_http_500_retries_then_succeeds(agent):
    result = agent.execute("Server error once", [Fault.HTTP_500, "recovered"])
    assert result["completed"] and result["exitReason"] == "completed"
    assert result["answer"].strip() == "recovered"
    assert result["requests"] == 1
    assert len(agent.server.history) == 2
    assert agent.server.history[0] == agent.server.history[1]


def test_http_500_exhausts_retries_with_status_code(agent):
    result = agent.execute(
        "Server error always", [Fault.HTTP_500] * 3, expected=None
    )
    assert (result["exitReason"], agent.properties["exit"]) == ("error", 4)
    assert not result["completed"]
    assert "调用 LLM 失败" in result["error"]
    assert "500" in result["error"]
    assert result["requests"] == 1
    assert len(agent.server.history) == 3
    assert not agent.events


def test_http_429_honors_retry_after_and_recovers(agent):
    result = agent.execute(
        "Rate limited once", [Fault.HTTP_429, "recovered"], retry_after="1"
    )
    assert result["completed"] and result["exitReason"] == "completed"
    assert result["answer"].strip() == "recovered"
    assert result["requests"] == 1
    assert len(agent.server.history) == 2
    assert result["elapsedSeconds"] >= 0.95


def test_empty_sse_stream_retries_then_errors(agent):
    result = agent.execute(
        "Empty SSE stream", [Fault.EMPTY_STREAM] * 3, expected=None
    )
    assert (result["exitReason"], agent.properties["exit"]) == ("error", 4)
    assert not result["completed"]
    assert "调用 LLM 失败" in result["error"]
    assert "中断" in result["error"] or "流式" in result["error"]
    assert result["requests"] == 1
    assert len(agent.server.history) == 3
    assert not agent.events


def test_done_only_empty_stream_fails_without_retry(agent):
    result = agent.execute("Done only stream", [Fault.DONE_ONLY], expected=None)
    assert (result["exitReason"], agent.properties["exit"]) == ("error", 4)
    assert not result["completed"]
    assert "调用 LLM 失败" in result["error"]
    assert "空内容" in result["error"] or "empty" in result["error"].lower()
    assert result["requests"] == 1
    assert len(agent.server.history) == 1
    assert not agent.events


def test_empty_stream_recovers_on_retry(agent):
    result = agent.execute("Empty then ok", [Fault.EMPTY_STREAM, "recovered"])
    assert result["completed"] and result["exitReason"] == "completed"
    assert result["answer"].strip() == "recovered"
    assert result["requests"] == 1
    assert len(agent.server.history) == 2
    assert agent.server.history[0] == agent.server.history[1]
