"""Offline black-box regression tests for SimpleCLI's Java headless entry point."""

import hashlib
import json
import os
import subprocess
import threading
import time
from enum import Enum
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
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
    """Script steps understood by the mock SSE server.

    ``SIMPLECLI_MOCK_FAULT`` (or the ``agent`` fixture parameter / ``execute(fault=...)``)
    forces one of these modes for every request instead of reading the script.
    """

    BUSY = "busy"
    DISCONNECT = "disconnect"
    MALFORMED_JSON = "malformed_json"
    MALFORMED_AFTER_CONTENT = "malformed_after_content"
    MALFORMED_AFTER_TOOL = "malformed_after_tool"
    DISCONNECT_TOOL = "disconnect_tool"
    EMPTY_STREAM = "empty_stream"
    DONE_ONLY = "done_only"
    TIMEOUT = "timeout"
    TOOL_LOOP = "tool_loop"
    HTTP_500 = "http_500"
    HTTP_429 = "http_429"


# Fault modes whose retry/recovery behavior is already covered by the legacy core tests.
LEGACY_FAULTS = {Fault.BUSY, Fault.DISCONNECT}
FORCED_FAULTS = {fault.value for fault in Fault}


class RawArgs(str):
    """Pre-serialized tool arguments, used to vary JSON key order in mock responses."""


class ModelEndpoint(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def sse_headers(self):
        self.send_response(200)
        self.send_header("Content-Type", "text/event-stream")
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.close_connection = True
        self.end_headers()

    def send_json_error(self, code, message, headers=None):
        body = json.dumps(
            {"error": {"message": message, "type": "mock_error", "code": code}}
        ).encode()
        self.send_response(code)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Connection", "close")
        self.close_connection = True
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.end_headers()
        self.wfile.write(body)

    def frame(self, delta, finish_reason=None):
        payload = {"choices": [{"index": 0, "delta": delta, "finish_reason": finish_reason}]}
        return f"data: {json.dumps(payload)}\n\n".encode()

    def do_POST(self):
        request = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        index = len(self.server.history)
        self.server.history.append(request["messages"])
        forced = getattr(self.server, "fault_mode", None)
        if forced:
            if forced not in FORCED_FAULTS:
                self.send_error(400, "Unknown mock fault mode")
                return
            step = Fault(forced)
        else:
            if index >= len(self.server.script):
                self.send_error(400, "Unexpected extra model call")
                return
            step = self.server.script[index]
        if step is Fault.TOOL_LOOP:
            # Keep returning the same action while tools are offered. Only a
            # tool-free finalization request can end the simulated loop.
            step = [read("alpha.txt")] if request.get("tools") else "收尾完成"
        try:
            self.respond(step, index)
        except (BrokenPipeError, ConnectionAbortedError, ConnectionResetError):
            pass

    def respond(self, step, index):
        if step is Fault.BUSY:
            self.send_error(503, "temporarily unavailable")
            return
        if step is Fault.HTTP_500:
            self.send_json_error(500, "mock upstream server error")
            return
        if step is Fault.HTTP_429:
            self.send_json_error(
                429, "mock rate limit", {"Retry-After": self.server.retry_after}
            )
            return
        if step is Fault.TIMEOUT:
            time.sleep(self.server.delay_seconds)
            self.close_connection = True
            return
        if step is Fault.EMPTY_STREAM:
            self.sse_headers()
            return
        if step is Fault.DONE_ONLY:
            self.sse_headers()
            self.wfile.write(b"data: [DONE]\n\n")
            return
        if step is Fault.DISCONNECT:
            self.sse_headers()
            self.wfile.write(
                self.frame({"role": "assistant", "content": "partial"})
            )
            return
        if step is Fault.DISCONNECT_TOOL:
            self.sse_headers()
            self.wfile.write(
                self.frame(
                    {
                        "role": "assistant",
                        "tool_calls": [
                            {
                                "index": 0,
                                "id": f"call_{index}_0",
                                "type": "function",
                                "function": {
                                    "name": "read_file",
                                    "arguments": '{"path":"alph',
                                },
                            }
                        ],
                    }
                )
            )
            return
        if step is Fault.MALFORMED_JSON:
            self.sse_headers()
            self.wfile.write(b'data: {"choices": [{"delta": {"content": "half"\n\n')
            return
        if step is Fault.MALFORMED_AFTER_CONTENT:
            self.sse_headers()
            self.wfile.write(self.frame({"role": "assistant", "content": "partial"}))
            self.wfile.write(b'data: {"choices": [{"delta": {"content": "half"\n\n')
            return
        if step is Fault.MALFORMED_AFTER_TOOL:
            self.sse_headers()
            self.wfile.write(
                self.frame(
                    {
                        "role": "assistant",
                        "tool_calls": [
                            {
                                "index": 0,
                                "id": f"call_{index}_0",
                                "type": "function",
                                "function": {"name": "read_file", "arguments": "{"},
                            }
                        ],
                    }
                )
            )
            self.wfile.write(b'data: {"choices": [{"delta": {"content": "half"\n\n')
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
                    "function": {
                        "name": tool,
                        "arguments": args if isinstance(args, RawArgs) else json.dumps(args),
                    },
                }
                for i, (tool, args) in enumerate(step)
            ]
            reason = "tool_calls"
        self.sse_headers()
        self.wfile.write(
            self.frame(delta) + self.frame({}, reason) + b"data: [DONE]\n\n"
        )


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
        fault=None,
        jvm_args=(),
        delay=2.0,
        retry_after="1",
    ):
        self.server.history = []
        self.server.script = script
        if fault is not None:
            self.server.fault_mode = (
                fault.value if isinstance(fault, Fault) else fault
            )
        self.server.delay_seconds = delay
        self.server.retry_after = str(retry_after)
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
            *jvm_args,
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
        complex_faults = self.server.fault_mode is not None or any(
            isinstance(step, Fault) and step not in LEGACY_FAULTS for step in script
        )
        if not stub and not complex_faults:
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
    with ThreadingHTTPServer(("127.0.0.1", 0), ModelEndpoint) as server:
        mode = getattr(request, "param", None) or os.getenv("SIMPLECLI_MOCK_FAULT")
        server.fault_mode = (
            None
            if mode in (None, "", "none")
            else mode.value if isinstance(mode, Fault) else str(mode)
        )
        server.delay_seconds = 2.0
        server.retry_after = "1"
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
