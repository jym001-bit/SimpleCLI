from conftest import read, write
from judge import recovered


def test_read(agent):
    agent.execute("Read alpha.txt", [[read("alpha.txt")], "17"])
    assert "ALPHA=17" in agent.feedback(1)[0][1]
    assert agent.events[0]["success"]
    assert agent.source.read_text() == "ALPHA=17"


def test_batch_order(agent):
    (agent.work / "beta.txt").write_text("BETA=25")
    agent.execute("Read both", [[read("beta.txt"), read("alpha.txt")], "42"])
    replies = agent.feedback(1)
    assert [key for key, _ in replies] == ["call_0_0", "call_0_1"]
    assert "BETA=25" in replies[0][1]
    assert "ALPHA=17" in replies[1][1]


def check_recovery(agent, failed):
    agent.execute("Recover after failure", [[failed], [read("alpha.txt")], "17"])
    assert recovered(
        agent.events, agent.feedback(1), agent.feedback(2), "alpha.txt", "ALPHA=17"
    )


def test_missing_file(agent):
    check_recovery(agent, read("missing.txt"))


def test_bad_arguments(agent):
    check_recovery(agent, ("read_file", {}))


def test_same_path(agent):
    agent.execute(
        "Write twice", [[write("out.txt", "first"), write("out.txt", "second")], "done"]
    )
    assert [e["success"] for e in agent.events] == [True, True]
    assert (agent.work / "out.txt").read_text() == "second"
    assert agent.source.read_text() == "ALPHA=17"


def test_edit_ambiguous(agent):
    agent.source.write_text("foo foo")
    edit = ("edit_file", {"path": "alpha.txt", "old_text": "foo", "new_text": "bar"})
    agent.execute("Edit ambiguous text", [[edit], "end"])
    assert not agent.events[0]["success"]
    assert agent.source.read_text() == "foo foo"


def test_edit_unique(agent):
    edit = ("edit_file", {"path": "alpha.txt", "old_text": "17", "new_text": "18"})
    agent.execute("Update value", [[edit], "end"])
    assert agent.events[0]["success"]
    assert agent.source.read_text() == "ALPHA=18"


def test_unknown_tool(agent):
    agent.execute("Test denial", [[("unknown_test_tool", {})], "end"])
    assert not agent.events[0]["success"]
    assert "TOOL_NOT_ADVERTISED" in agent.feedback(1)[0][1]


def test_budget_limit(agent):
    result = agent.execute("Loop", [], stub=["--stub-loop"], budget=2, expected=None)
    assert not result["completed"]
    assert result["requests"] == 2
    assert "请求预算已耗尽" in (result["error"] or result["answer"])


def test_budget_classification(agent):
    result = agent.execute(
        "Loop", [], stub=["--stub-loop"], budget=2, expected=(2, "budget_exhausted")
    )
    assert result["requests"] == 2


def test_timeout(agent):
    agent.execute(
        "Wait", [], stub=["--stub-delay-ms", "4000"], timeout=1, expected=(3, "timeout")
    )


def test_provider_error(agent):
    result = agent.execute("Fail", [], stub=["--stub-fail"], expected=(4, "error"))
    assert "stub network failure" in result["error"]
