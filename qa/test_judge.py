import pytest
from judge import recovered


@pytest.mark.parametrize(
    "fault", ["reversed", "same_batch", "missing_feedback", "wrong_file"]
)
def test_reject_false_recovery(fault):
    events = [
        {"tool": "read_file", "success": False, "path": "missing.txt"},
        {"tool": "read_file", "success": True, "path": "alpha.txt"},
    ]
    first = [("call_0_0", "file missing")]
    final = first + [("call_1_0", "ALPHA=17")]
    assert recovered(events, first, final, "alpha.txt", "ALPHA=17")
    if fault == "reversed":
        events.reverse()
    elif fault == "same_batch":
        final[-1] = ("call_0_1", "ALPHA=17")
    elif fault == "missing_feedback":
        first.clear()
    else:
        events[1]["path"] = "other.txt"
    assert not recovered(events, first, final, "alpha.txt", "ALPHA=17")
