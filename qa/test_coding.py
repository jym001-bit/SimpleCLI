import pytest
from coding import CODING, prepare, snapshot, verify
from conftest import read, write


@pytest.mark.parametrize("number", sorted(CODING))
def test_coding(agent, number):
    task = CODING[number]
    agent.properties["task"] = task["prompt"]
    work = agent.work
    reference = agent.base / "reference"
    changed = prepare(task, work, reference)
    before = snapshot(work)
    script = [
        [read(name) for name in changed],
        [
            write(name, (reference / name).read_text(encoding="utf-8"))
            for name in changed
        ],
        "done",
    ]
    agent.execute(task["prompt"], script, timeout=30)
    assert all(event["success"] for event in agent.events), agent.events
    agent.properties.update(verify(task, work, before, agent.base / "verify"))


@pytest.mark.parametrize("fault", ["no_edit", "forbidden_edit", "wrong_behavior"])
def test_reject_false_fix(agent, fault):
    task = CODING["t08"]
    agent.properties["task"] = task["prompt"]
    work = agent.work
    prepare(task, work, agent.base / "reference")
    before = snapshot(work)
    name = task["verify"]["allowedChangedFiles"][0]
    script = ["done"]
    expected = "No production change"
    if fault == "forbidden_edit":
        script = [[write("README.md", "done")], "done"]
        expected = "Unexpected changes"
    if fault == "wrong_behavior":
        broken = (
            (work / name)
            .read_text(encoding="utf-8")
            .replace("return stock.get(sku);", "return 0;")
        )
        script = [[write(name, broken)], "done"]
        expected = r"JUnit rejected .*InventoryTest"
    agent.execute(task["prompt"], script)
    with pytest.raises(AssertionError, match=expected):
        verify(task, work, before, agent.base / "verify")
