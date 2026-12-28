"""判定一次失败后，模型是否在后续轮次收到正确的恢复结果。"""


def recovered(events, first_feedback, final_feedback, expected_path, marker):
    if len(events) != 2 or len(first_feedback) != 1 or len(final_feedback) != 2:
        return False
    failed, success = events
    return (
        failed["tool"] == success["tool"] == "read_file"
        and failed["success"] is False
        and success["success"] is True
        and success["path"] == expected_path
        and first_feedback[0][0] == "call_0_0"
        and bool(first_feedback[0][1].strip())
        and final_feedback[0] == first_feedback[0]
        and final_feedback[1][0] == "call_1_0"
        and marker in final_feedback[1][1]
    )
