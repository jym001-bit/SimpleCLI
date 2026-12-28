"""Offline black-box regression tests for SimpleCLI's Java headless entry point."""

import hashlib
import json
import os
import subprocess
import threading

import pytest
from http.server import BaseHTTPRequestHandler, HTTPServer
from pathlib import Path

ROOT = Path(__file__).resolve().parent
JAR = Path(
    os.getenv(
        "SIMPLECLI_EVAL_JAR", ROOT.parent / "target/simplecli-eval-1.0-SNAPSHOT.jar"
    )
).resolve()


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
            "auto",
        ]
        args.extend(["--stub", *stub] if stub else ["--provider", "freellmapi"])
        proc = subprocess.run(
            args, cwd=self.work, env=env, capture_output=True, timeout=timeout + 12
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
        if expected is not None:
            assert (proc.returncode, result["exitReason"]) == expected
        assert result["completed"] == (proc.returncode == 0)
        assert result["requests"] <= budget
        self.events = (
            [json.loads(line) for line in log.read_text(encoding="utf-8").splitlines()]
            if log.exists()
            else []
        )
        if not stub:
            assert len(self.server.history) == len(script)
            assert result["requests"] == len(script)
            assert result["answer"].strip() == script[-1]
            assert len(self.events) == sum(len(batch) for batch in script[:-1])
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
        try:
            yield AgentRun(tmp_path, server, properties)
        finally:
            server.shutdown()
            thread.join()
            request.node.user_properties.extend(properties.items())
