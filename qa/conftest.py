"""Offline black-box regression tests for SimpleCLI's Java headless entry point."""

import hashlib
import json
import os
import subprocess
import threading
from enum import Enum
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

import allure
import pytest
import pytest_html

ROOT = Path(__file__).resolve().parent
JAR = Path(
    os.getenv(
        "SIMPLECLI_EVAL_JAR", ROOT.parent / "target/simplecli-eval-1.0-SNAPSHOT.jar"
    )
).resolve()


class Fault(Enum):
    BUSY = "busy"
    DISCONNECT = "disconnect"


class ModelEndpoint(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        index = len(self.server.history)
        self.server.history.append(request["messages"])
        if index >= len(self.server.script):
            self.send_error(400, "Unexpected extra model call")
            return
        step = self.server.script[index]
        if step is Fault.BUSY:
            self.send_error(503, "temporarily unavailable")
            return
        if step is Fault.DISCONNECT:
            self.send_response(200)
            self.send_header("Content-Type", "text/event-stream")
            self.end_headers()
            partial = {
                "choices": [
                    {"index": 0, "delta": {"role": "assistant", "content": "partial"}}
                ]
            }
            self.wfile.write(f"data: {json.dumps(partial)}\n\n".encode())
            return
        delta = {"role": "assistant"}
        if isinstance(step, str):
            delta["content"] = step
            reason = "stop"
        else:
            delta["tool_calls"] = [
                {
                    "index": i,
                    "id": f"call_{index}_{i}",
                    "type": "function",
                    "function": {"name": tool, "arguments": json.dumps(args)},
                }
                for i, (tool, args) in enumerate(step)
            ]
            reason = "tool_calls"
        choice = {"index": 0, "delta": delta, "finish_reason": None}
        end = {"index": 0, "delta": {}, "finish_reason": reason}
        frames = [json.dumps({"choices": [item]}) for item in (choice, end)]
        body = "".join(f"data: {frame}\n\n" for frame in frames) + "data: [DONE]\n\n"
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.end_headers()
        self.wfile.write(body.encode())


def read(path):
    return ("read_file", {"path": path})


def write(path, text):
    return ("write_file", {"path": path, "content": text})


class AgentRun:
    def __init__(self, base, server, properties):
        self.base = base
        self.server = server
        self.properties = properties
        self.work = base / "work"
        self.work.mkdir()
        self.source = self.work / "alpha.txt"
        self.source.write_text("ALPHA=17", encoding="utf-8")

    def execute(
        self,
        prompt,
        script,
        *,
        stub=None,
        budget=5,
        timeout=12,
        expected=(0, "completed"),
        approval="auto",
    ):
        self.server.history = []
        self.server.script = script
        env = {
            k: v
            for k, v in os.environ.items()
            if k.upper()
            in {"PATH", "SYSTEMROOT", "WINDIR", "TEMP", "TMP", "JAVA_HOME", "LANG"}
        }
        env.update(
            HOME=str(self.base),
            USERPROFILE=str(self.base),
            FREELLMAPI_API_KEY="local-test",
            FREELLMAPI_BASE_URL=f"http://127.0.0.1:{self.server.server_port}/v1",
        )
        output = self.base / "result.json"
        log = self.base / "tools.jsonl"
        args = [
            "java",
            f"-Duser.home={self.base}",
            "-Dsimplecli.eval.telemetry.detail=true",
            "-cp",
            str(JAR),
            "com.simplecli.eval.headless.HeadlessMain",
            "--prompt",
            prompt,
            "--workdir",
            str(self.work),
            "--out",
            str(output),
            "--tool-log",
            str(log),
            "--max-requests",
            str(budget),
            "--timeout",
            str(timeout),
            "--approval",
            approval,
        ]
        args.extend(["--stub", *stub] if stub else ["--provider", "freellmapi"])
        proc = subprocess.run(
            args,
            check=False,
            cwd=self.work,
            env=env,
            capture_output=True,
            timeout=timeout + 12,
        )
        assert output.exists(), proc.stderr.decode(errors="replace")[-600:]
        result = json.loads(output.read_text(encoding="utf-8"))
        self.properties.update(
            {
                "exit": proc.returncode,
                "reason": result["exitReason"],
                "requests": result["requests"],
                "tools": result["toolCalls"],
                "seconds": result["elapsedSeconds"],
            }
        )
        if not stub:
            self.properties["http_attempts"] = len(self.server.history)
        if expected is not None:
            assert (proc.returncode, result["exitReason"]) == expected
        assert result["completed"] == (proc.returncode == 0)
        assert result["requests"] <= budget
        self.events = (
            [json.loads(line) for line in log.read_text(encoding="utf-8").splitlines()]
            if log.exists()
            else []
        )
        self.properties["trace"] = [
            {"tool": event["tool"], "path": event.get("path"), "ok": event["success"]}
            for event in self.events
        ]
        if not stub:
            assert len(self.server.history) == len(script)
            assert result["requests"] == len(script) - script.count(Fault.BUSY)
            if result["completed"]:
                assert result["answer"].strip() == script[-1]
            assert len(self.events) == sum(
                len(batch) for batch in script if isinstance(batch, list)
            )
        return result

    def feedback(self, turn):
        return [
            (m["tool_call_id"], m["content"])
            for m in self.server.history[turn]
            if m["role"] == "tool"
        ]


@pytest.fixture(scope="session")
def jar_digest():
    with JAR.open("rb") as jar:
        return hashlib.file_digest(jar, "sha256").hexdigest()


@pytest.fixture
def agent(tmp_path, request, jar_digest):
    with HTTPServer(("127.0.0.1", 0), ModelEndpoint) as server:
        thread = threading.Thread(
            target=server.serve_forever, args=(0.05,), daemon=True
        )
        thread.start()
        properties = {"jar_sha256": jar_digest}
        request.node.agent_evidence = properties
        try:
            yield AgentRun(tmp_path, server, properties)
        finally:
            server.shutdown()
            thread.join()


def pytest_html_report_title(report):
    report.title = "SimpleCLI 离线自动化回归"


@pytest.hookimpl(hookwrapper=True)
def pytest_runtest_makereport(item, call):
    outcome = yield
    report = outcome.get_result()
    if report.when != "call" and not report.failed:
        return
    evidence = getattr(item, "agent_evidence", {})
    record = {
        "case": item.nodeid,
        "phase": report.when,
        "status": report.outcome,
        **evidence,
    }
    if report.failed:
        record["error"] = report.longreprtext[-1200:]
    directory = os.getenv("SIMPLECLI_REPORT_DIR")
    if directory:
        with (Path(directory) / "cases.jsonl").open("a", encoding="utf-8") as out:
            print(json.dumps(record, ensure_ascii=False), file=out)
    for name, value in evidence.items():
        item.user_properties.append(
            (
                name,
                json.dumps(value, ensure_ascii=False)
                if isinstance(value, (list, dict))
                else value,
            )
        )
    details = json.dumps(record, ensure_ascii=False, indent=2)
    allure.attach(
        details, name="Execution", attachment_type=allure.attachment_type.JSON
    )
    report.extras = [
        *getattr(report, "extras", []),
        pytest_html.extras.text(details, name="Execution"),
    ]
