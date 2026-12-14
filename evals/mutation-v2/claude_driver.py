"""Run Claude Code in a fresh workspace through the OpenCode Go Anthropic route."""

import json
import os
from pathlib import Path
import shlex
import shutil
import signal
import subprocess
from tempfile import TemporaryDirectory
from time import monotonic

from scoring import digest, read, save, subprocess_env

ENDPOINT = "https://opencode.ai/inference/go/anthropic"
REVIEW = ("交付测试前检查涉及写入或更新的失败路径。按被测功能的实际行为，考虑目标记录不存在"
          "与已存在时是否应分别测试。已有数据的场景先准备原记录，再触发失败，并检查关键记录和"
          "相关计数是否按预期保留。沿用用户指定的测试范围和验证命令。")


def snapshot(work):
    result = {}
    for file in work.rglob("*"):
        key = file.relative_to(work)
        if key.parts[0] == "target":
            continue
        if file.is_symlink():
            result[key.as_posix()] = "symlink"
        elif file.is_file():
            result[key.as_posix()] = digest(file)
    return result


def launcher(binary, extras, model, candidate, arm, turns):
    cache = extras / "claude-config"
    cache.mkdir()
    maven = shutil.which("mvn")
    if not maven:
        raise RuntimeError("Maven missing for the offline test command")
    wrapper = extras / "tool-bin"
    wrapper.mkdir()
    mvn = wrapper / "mvn"
    test_name = Path(candidate).stem
    log = shlex.quote(str(extras/"maven-exit-codes.log"))
    mvn.write_text("#!/bin/sh\nunset ANTHROPIC_AUTH_TOKEN ANTHROPIC_API_KEY OPENCODE_GO_API_KEY GLM_API_KEY\n"
                   f"[ \"$*\" = '-o -q test -Dtest={test_name}' ] || exit 126\n"
                   f"{shlex.quote(maven)} \"$@\"\nstatus=$?\n"
                   f"printf '%s\\n' \"$status\" >> {log}\nexit \"$status\"\n", encoding="utf-8")
    mvn.chmod(0o755)
    env = {**subprocess_env(), "CLAUDE_CONFIG_DIR":str(cache),
           "PATH":str(wrapper)+os.pathsep+os.environ["PATH"],
           "ANTHROPIC_BASE_URL":ENDPOINT, "ANTHROPIC_AUTH_TOKEN":os.environ["OPENCODE_GO_API_KEY"],
           "ANTHROPIC_MODEL":model, "ANTHROPIC_DEFAULT_HAIKU_MODEL":model,
           "ANTHROPIC_DEFAULT_OPUS_MODEL":model, "ANTHROPIC_DEFAULT_SONNET_MODEL":model,
           "CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC":"1", "DISABLE_AUTOUPDATER":"1",
           "CLAUDE_CODE_MAX_RETRIES":"0", "MAVEN_OPTS":"-Xmx192m"}
    rules = {"permissions":{
        "allow":[f"Edit(./{candidate})",f"Bash(mvn -o -q test -Dtest={test_name})"],
        "deny":["Read(//opt/simplecli-eval/**)", "Read(//root/**)", "Read(//proc/**)", "Read(~/.ssh/**)"],
        "blockReadsOutsideWorkingDirectories":True}}
    settings = extras/"permissions.json"
    save(settings,rules)
    cmd=[str(binary),"--bare","--print","--output-format","json","--no-session-persistence",
         "--permission-mode","dontAsk","--model",model,"--max-turns",str(turns),
         "--settings",str(settings),"--tools","Read,Write,Edit,Bash"]
    if arm=="B":
        cmd += ["--append-system-prompt", REVIEW]
    return cmd,env


def normalize(payload, code, model, changed, candidate, elapsed, task_id, repeat):
    usage = payload.get("usage") or {}
    names = set((payload.get("modelUsage") or {}).keys())
    subtype = payload.get("subtype") or "claude_error"
    model_mismatch = bool(names and names != {model}) or (subtype=="success" and names != {model})
    error_text = " ".join([str(payload.get("result") or ""), *map(str,payload.get("errors") or [])])
    valid = not model_mismatch and ((code==0 and not payload.get("is_error", True))
                                    or subtype=="error_max_turns")
    return {"taskId":task_id,"run":repeat,"attempt":1,"valid":valid,
            "passed": valid and changed == {candidate},
            "exitReason": "unexpected_model" if model_mismatch else subtype,
            "error": error_text[:4000] if not valid else None,
            "requests":payload.get("num_turns"),
            "inputTokens":sum(usage.get(k) or 0 for k in ("input_tokens","cache_creation_input_tokens",
                                                          "cache_read_input_tokens")) if usage else None,
            "outputTokens":usage.get("output_tokens"),
            "elapsedSeconds":round(elapsed,3),"models":sorted(names),
            "returncode":code,"changed_files":sorted(changed)}


def call_claude(directory, task, repeat, arm, task_file, binary, model):
    source = next(x for x in read(task_file)["tasks"] if x["id"]==task["id"])
    candidate,=source["verify"]["allowedChangedFiles"]
    with TemporaryDirectory(prefix="claude-junit-") as temp:
        work=Path(temp)/"project"
        shutil.copytree(source["fixture"],work)
        initial=snapshot(work)
        cmd,env=launcher(binary,directory,model,candidate,arm,task["max_requests"])
        begin=monotonic()
        with (directory/"claude.json").open("wb") as stdout, (directory/"claude.stderr.log").open("wb") as stderr:
            with subprocess.Popen(cmd,cwd=work,env=env,stdin=subprocess.PIPE,
                                  stdout=stdout,stderr=stderr,start_new_session=True) as proc:
                try:
                    proc.communicate(source["prompt"].encode("utf-8"),timeout=task["timeout_seconds"])
                    code=proc.returncode
                except subprocess.TimeoutExpired:
                    os.killpg(proc.pid,signal.SIGKILL)
                    proc.wait(timeout=15)
                    raise
        payload=read(directory/"claude.json")
        current=snapshot(work)
        changed={k for k in initial.keys()|current.keys() if initial.get(k)!=current.get(k)}
        row=normalize(payload,code,model,changed,candidate,monotonic()-begin,task["id"],repeat)
        check_log=directory/"maven-exit-codes.log"
        row["self_test_exit_codes"]=[int(x) for x in check_log.read_text().splitlines()] if check_log.is_file() else []
        if row["passed"]:
            archive=directory/"work/simplecli-eval-claude"/candidate
            archive.parent.mkdir(parents=True,exist_ok=True)
            file=work/candidate
            if not file.is_file() or file.is_symlink():
                row["passed"]=False
            else:
                shutil.copyfile(file,archive)
        save(directory/"runs.json",{"runs":[row]})
