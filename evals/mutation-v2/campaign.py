"""Resumable paired mutation evaluation using the existing Simple CLI EvalRunnerMain."""

import argparse
from concurrent.futures import ThreadPoolExecutor, wait, FIRST_COMPLETED
from contextlib import contextmanager
import csv
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import subprocess
import sys

from scoring import (
    ROOT, CONSOLE_NAME, CONSOLE_SHA256, Suite, calibrate, console, digest, executable,
    read, save, score, subprocess_env,
)
from claude_driver import call_claude

PROVIDER = "opencode-go"
MODEL = "deepseek-v4.1-flash"
STACKS = {"simplecli-deepseek": ("simplecli", MODEL), "claude-glm53": ("claude", "glm-5.3")}
KEY = "OPENCODE_GO_API_KEY"
ARMS = {"A": "off", "B": "on"}
FAIL_STATES = {"missed", "no_usable_test"}


def now():
    return datetime.now(timezone.utc).isoformat()


@contextmanager
def exclusive(state):
    state.mkdir(parents=True, exist_ok=True)
    with (state / "campaign.lock").open("a+b") as handle:
        if os.name == "nt":
            import msvcrt
            handle.seek(0)
            if not handle.read(1):
                handle.write(b"0")
                handle.flush()
            handle.seek(0)
            msvcrt.locking(handle.fileno(), msvcrt.LK_NBLCK, 1)
        else:
            import fcntl
            fcntl.flock(handle, fcntl.LOCK_EX | fcntl.LOCK_NB)
        yield


def provenance(release, jar):
    def git(*args):
        return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()
    if release:
        data = read(release)
        if data["jar_sha256"] != digest(jar):
            raise ValueError("Release manifest does not match the deployed JAR")
        return {k:data[k] for k in ("agent_commit","eval_rules_commit","jar_sha256","agent_worktree_dirty")}
    return {"agent_commit":git("rev-parse","HEAD"), "jar_sha256":digest(jar),
            "eval_rules_commit":git("log","-1","--format=%H","--","EVAL_RULES.md"),
            "agent_worktree_dirty":bool(git("status","--porcelain","--","simple-coding-agent",
                                             "simple-agent-core","simple-ai","simple-eval"))}


def frozen_manifest(args, suite, jar):
    sources = [Path(__file__), Path(__file__).with_name("scoring.py"),
               Path(__file__).with_name("claude_driver.py"), *suite.paths()]
    driver,model=STACKS[args.stack]
    runtime={}
    if driver=="claude":
        runtime["claude_sha256"]=digest(args.claude_bin)
        runtime["claude_version"]=subprocess.check_output([str(args.claude_bin),"--version"],
                                                           text=True,timeout=15).strip()
    return {**provenance(args.release_manifest,jar), "suite":suite.config["name"],
            "provider":PROVIDER, "model":model, "repeats":args.repeats, "stack":args.stack,
            "driver":driver, "runtime":runtime,
            "request_measure":"agent_turns" if driver=="claude" else "model_requests",
            "order":"development first, then holdout, A/B order alternates",
            "junit_sha256":CONSOLE_SHA256, "requests_retried":False,
            "inputs":{f.relative_to(ROOT).as_posix():digest(f) for f in sources}}


def build_plan(suite, repeats):
    ordered = sorted(suite.tasks,key=lambda t:t["split"]=="holdout")
    for split in ("development","holdout"):
        subset = [t for t in ordered if t["split"]==split]
        for repeat in range(1,repeats+1):
            for index,task in enumerate(subset):
                arms = ("A","B") if (index+repeat)%2 else ("B","A")
                for arm in arms:
                    yield (task,repeat,arm)


def cell_path(state, task, repeat, arm):
    return state/"cells"/task["id"]/f"r{repeat}"/arm


def environment(arm):
    key=os.environ.get(KEY)
    if not key:
        raise RuntimeError(f"Set {KEY} for live campaign work")
    review="true" if arm=="B" else "false"
    return {**subprocess_env(), KEY:key, "SIMPLECLI_LANGFUSE_ENABLED":"false",
            "JAVA_TOOL_OPTIONS":f"-Xmx256m -Dsimplecli.llm.retry.max-attempts=1 -Dsimplecli.react.test-review={review}"}


def blocked(row):
    message=" ".join(str(row.get(k) or "") for k in ("error","failureReason"))
    limited = re.search(r"\b(?:401|402|403|429)\b",message)
    if row.get("valid") is False and (limited or "GoUsageLimitError" in message):
        status=limited.group(0) if limited else "429"
        end=re.search(r"resets in\s+(\d+\s*[dhms](?:\s+\d+\s*[dhms]){0,3})",message,re.I)
        return {"http_status":status,"reset_in":end.group(1) if end else None,"at":now()}
    return None


def call_agent(directory, task, repeat, arm, task_file, jar, manifest):
    tmp=directory/"work"
    tmp.mkdir()
    results=directory/"runs.json"
    cmd=[executable("java"),f"-Djava.io.tmpdir={tmp}","-Dfile.encoding=UTF-8",
         "-cp",str(jar),"com.simplecli.eval.runner.EvalRunnerMain",
         "--tasks",str(task_file),"--jar",str(jar),"--out",str(results),
         "--agent-commit",manifest["agent_commit"],"--eval-rules-commit",manifest["eval_rules_commit"],
         "--only-task",task["id"],"--only-run",str(repeat),"--max-retries","0","--timeout-retries","0",
         "--keep-temp","--telemetry-detail","--progress","--provider",PROVIDER,"--model",MODEL]
    with (directory/"runner.log").open("wb") as log:
        subprocess.run(cmd,cwd=ROOT,env=environment(arm),stdout=log,stderr=subprocess.STDOUT,
                       timeout=340,check=False)


def get_result(path, task, repeat):
    data=read(path)["runs"]
    if len(data)!=1 or data[0]["taskId"]!=task["id"] or data[0]["run"]!=repeat or data[0]["attempt"]!=1:
        raise ValueError("Runner record did not match the scheduled task, arm and repetition")
    return data[0]


def execute_cell(item, state, suite, junit, jar, task_file, manifest, claude=None):
    task,rep,arm=item
    cell=cell_path(state,task,rep,arm)
    terminal=cell/"result.json"
    if terminal.is_file():
        return read(terminal),None
    cell.mkdir(parents=True,exist_ok=True)
    attempts=sorted(cell.glob("attempt-*"))
    attempt=attempts[-1] if attempts else None
    if attempt is None or (attempt/"provider-block.json").is_file():
        attempt=cell/f"attempt-{len(attempts)+1:04d}"
        attempt.mkdir()
        save(attempt/"started.json",{"at":now(),"task":task["id"],"repeat":rep,"arm":arm})
        try:
            if manifest.get("driver")=="claude":
                call_claude(attempt,task,rep,arm,task_file,claude,manifest["model"])
            else:
                call_agent(attempt,task,rep,arm,task_file,jar,manifest)
        except (OSError,subprocess.TimeoutExpired) as exc:
            save(attempt/"process-error.json",{"type":type(exc).__name__})
    runner=attempt/"runs.json"
    if runner.is_file():
        row=get_result(runner,task,rep)
        if row["exitReason"]=="unexpected_model":
            raise RuntimeError("Claude used a different or unreported model. The batch stopped before further requests.")
        pause=blocked(row)
        if pause:
            save(attempt/"provider-block.json",pause)
            return None,pause
        count,outcomes=score(suite,task,attempt,state,junit,row)
    else:
        # The request may already have reached the provider. An interrupted call
        # is kept as unscored rather than dispatching that sample a second time.
        row={"valid":False,"exitReason":"interrupted_before_final_record"}
        count,outcomes=0,{m["id"]:{"state":"unscored"} for m in suite.by_task[task["id"]]}
    entry={"task":task["id"],"domain":task["domain"],"split":task["split"],"repeat":rep,"arm":arm,
           "finished_at":now(),"tests":count,"mutants":outcomes,
           **{key:row.get(key) for key in ("exitReason","valid","requests","inputTokens",
                                             "outputTokens","elapsedSeconds")}}
    save(terminal,entry)
    print(f"DONE {task['id']} r{rep} {arm}: {sum(x['state']=='detected' for x in outcomes.values())}/{len(outcomes)}",
          flush=True)
    return entry,None


def build_report(state,suite,manifest,phase,pause=None):
    plan=list(build_plan(suite,manifest["repeats"]))
    cells=[]
    by_cell={}
    cost={arm:{"requests":0,"input_tokens":0,"output_tokens":0,"provider_rejections":0,
               "attempts_without_usage":0} for arm in ARMS}
    for t,rep,arm in plan:
        path=cell_path(state,t,rep,arm)
        if (path/"result.json").is_file():
            cell=read(path/"result.json")
            cells.append(cell)
            by_cell[(t["id"],rep,arm)]=cell
        for attempt in path.glob("attempt-*"):
            if (attempt/"provider-block.json").is_file():
                cost[arm]["provider_rejections"]+=1
            if not (attempt/"runs.json").is_file():
                cost[arm]["attempts_without_usage"]+=1
                continue
            row=get_result(attempt/"runs.json",t,rep)
            if row.get("inputTokens") is None or row.get("outputTokens") is None:
                cost[arm]["attempts_without_usage"]+=1
            for target, source in (("requests","requests"),("input_tokens","inputTokens"),
                                   ("output_tokens","outputTokens")):
                cost[arm][target]+=row.get(source) or 0
    counts={}
    for split in ("all","development","holdout"):
        counts[split]={}
        for arm in ARMS:
            selected=[c for c in cells if c["arm"]==arm and (split=="all" or c["split"]==split)]
            states=[x["state"] for c in selected for x in c["mutants"].values()]
            planned=sum(len(suite.by_task[t["id"]]) for t,_,a in plan
                        if a==arm and (split=="all" or t["split"]==split))
            assessable=sum(x!="unscored" for x in states)
            detected=states.count("detected")
            counts[split][arm]={"planned":planned,"assessed":assessable,"detected":detected,
                "missed_or_unusable":sum(x in FAIL_STATES for x in states),
                "unscored":states.count("unscored"),"pending":planned-len(states),
                "rate_pct":round(100*detected/assessable,2) if assessable else None,
                "tasks_with_passing_tests":sum(c["tests"]>0 for c in selected)}
    repeated=[]
    paired={"comparable":0,"only_A":0,"only_B":0,"both":0,"neither":0}
    for t in suite.tasks:
        for m in suite.by_task[t["id"]]:
            for i in range(1,manifest["repeats"]+1):
                record={k:m[k] for k in ("id","description")}
                record.update(task=t["id"],split=t["split"],domain=t["domain"],repeat=i)
                for arm in ARMS:
                    sample=by_cell.get((t["id"],i,arm))
                    record[arm]=sample["mutants"][m["id"]]["state"] if sample else "pending"
                repeated.append(record)
                a,b=record["A"],record["B"]
                if a in {"pending","unscored"} or b in {"pending","unscored"}:
                    continue
                paired["comparable"]+=1
                if a==b=="detected": paired["both"]+=1
                elif a=="detected": paired["only_A"]+=1
                elif b=="detected": paired["only_B"]+=1
                else: paired["neither"]+=1
    output={
        "status":phase,"updated_at":now(),"provider_pause":pause,"planned_samples":len(plan),
        "completed_samples":len(cells),"manifest":manifest,"counts":counts,"cost":cost,"paired":paired,
        "cells":cells,
    }
    save(state/"report.json",output)
    fields=list(repeated[0])
    csv_path=state/"per-defect.csv"
    temp=csv_path.with_suffix(".part")
    with temp.open("w",encoding="utf-8-sig",newline="") as stream:
        writer=csv.DictWriter(stream,fieldnames=fields)
        writer.writeheader()
        writer.writerows(repeated)
    os.replace(temp,csv_path)
    measure="Claude 会话轮次" if manifest["request_measure"]=="agent_turns" else "模型请求"
    lines=["# 缺陷检出 A/B", "",
           f"{manifest['driver']} Harness，OpenCode Go {manifest['model']}，"
           f"A 关闭复核，B 开启复核，每题每组 {manifest['repeats']} 次。",
           f"状态为 {phase}，已保存 {len(cells)}/{len(plan)} 份任务结果。","",
           "| 题集 | 组别 | 检出/可评分 | 检出率 | 漏检或无可用测试 | 无法评分 | 待运行 |",
           "| --- | --- | ---: | ---: | ---: | ---: | ---: |"]
    for split, label in (("all","全量"),("development","开发集"),("holdout","留出集")):
        for arm,c in counts[split].items():
            rate=f"{c['rate_pct']}%" if c["rate_pct"] is not None else "—"
            lines.append(f"| {label} | {arm} | {c['detected']}/{c['assessed']} | {rate} | "
                         f"{c['missed_or_unusable']} | {c['unscored']} | {c['pending']} |")
    lines+=["",f"| 组别 | {measure} | 输入 Token | 输出 Token | 合计 Token | 无用量记录的尝试 |",
            "| --- | ---: | ---: | ---: | ---: | ---: |"]
    for arm,c in cost.items():
        lines.append(f"| {arm} | {c['requests']} | {c['input_tokens']} | {c['output_tokens']} | "
                     f"{c['input_tokens']+c['output_tokens']} | {c['attempts_without_usage']} |")
    lines+=["",f"成对可评分 {paired['comparable']} 个缺陷机会，B 独有检出 {paired['only_B']}，"
               f"A 独有检出 {paired['only_A']}，两组均漏 {paired['neither']}。",
            "逐缺陷逐轮记录见 per-defect.csv。用量包含有记录的实际模型请求。",""]
    if pause:
        lines.append(f"模型接口暂停，HTTP {pause['http_status']}，服务端报告的重置时间为 {pause['reset_in'] or '未知'}。")
    md=state/"report.md"
    mt=md.with_suffix(".part")
    mt.write_text("\n".join(lines)+"\n",encoding="utf-8")
    os.replace(mt,md)
    return output


def campaign(args):
    suite=Suite(args.suite)
    state=args.state.resolve()
    jar=args.jar.resolve()
    with exclusive(state):
        candidate=frozen_manifest(args,suite,jar)
        mf=state/"manifest.json"
        if mf.is_file():
            manifest=read(mf)
            if candidate!={k:v for k,v in manifest.items() if k!="created_at"}:
                raise RuntimeError("Resume refused because the suite, JAR or experiment settings changed")
        else:
            manifest={**candidate,"created_at":now()}
            save(mf,manifest)
        junit=console(args.junit.resolve() if args.junit else state/"deps"/CONSOLE_NAME)
        calibrate(suite,state,junit,args.calibration_jobs)
        if args.check_only:
            build_report(state,suite,manifest,"preflight")
            return 0
        environment("A")
        tf=suite.task_file(state,args.repeats)
        plan=list(build_plan(suite,args.repeats))
        previous=read(state/"report.json") if (state/"report.json").is_file() else {}
        if previous.get("status")=="provider-paused" and not args.resume_provider:
            raise RuntimeError("The provider rejected a request. Use --resume-provider after quota or credentials recover.")
        build_report(state,suite,manifest,"running")
        pause=None
        for split in ("development","holdout"):
            items=iter(i for i in plan if i[0]["split"]==split
                       and not (cell_path(state,*i)/"result.json").is_file())
            with ThreadPoolExecutor(max_workers=args.workers) as pool:
                active={}
                def submit():
                    for _ in range(args.workers-len(active)):
                        item=next(items,None)
                        if item is None:
                            return
                        future=pool.submit(execute_cell,item,state,suite,junit,jar,tf,manifest,args.claude_bin)
                        active[future]=item
                submit()
                while active:
                    done,_=wait(active,return_when=FIRST_COMPLETED)
                    for future in done:
                        del active[future]
                        _,limit=future.result()
                        pause=pause or limit
                    build_report(state,suite,manifest,"provider-paused" if pause else "running",pause)
                    if not pause:
                        submit()
            if pause:
                print(f"PROVIDER_PAUSED HTTP {pause['http_status']} reset={pause['reset_in']}",flush=True)
                return 75
        result=build_report(state,suite,manifest,"complete")
        print(f"COMPLETE {result['completed_samples']}/{result['planned_samples']}",flush=True)
        return 0


if __name__=="__main__":
    parser=argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--suite",required=True,type=Path)
    parser.add_argument("--state",required=True,type=Path)
    parser.add_argument("--stack",choices=STACKS,default="simplecli-deepseek")
    parser.add_argument("--claude-bin",type=Path,
                        default=Path("/opt/simplecli-eval/tools/claude-code/claude"))
    parser.add_argument("--jar",type=Path,default=ROOT/"target/simplecli-eval-1.0-SNAPSHOT.jar")
    parser.add_argument("--junit",type=Path)
    parser.add_argument("--release-manifest",type=Path)
    parser.add_argument("--repeats",type=int,choices=range(1,6),default=3)
    parser.add_argument("--workers",type=int,choices=range(1,5),default=2)
    parser.add_argument("--calibration-jobs",type=int,choices=range(1,9),default=2)
    parser.add_argument("--check-only",action="store_true")
    parser.add_argument("--resume-provider",action="store_true")
    try:
        raise SystemExit(campaign(parser.parse_args()))
    except (OSError,ValueError,RuntimeError,subprocess.SubprocessError) as error:
        print(str(error),file=sys.stderr)
        raise SystemExit(2)
