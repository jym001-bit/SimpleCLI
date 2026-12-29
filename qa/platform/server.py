"""Local single-worker quality console. Run with the project's QA virtualenv."""

import argparse
import hashlib
import json
import os
import sqlite3
import subprocess
import sys
import threading
import time
import uuid
from datetime import datetime, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[2]
STATIC = Path(__file__).resolve().parent
SUITES = {"all", "core", "coding", "judge", "pipeline", "react", "context", "tree"}
MODELS = {"glm": "glm-5.3-flash", "deepseek": "deepseek-flash"}
TERMINAL = {"passed", "failed", "error", "interrupted", "cancelled"}


def now():
    return datetime.now(timezone.utc).isoformat(timespec="seconds")


def read(path):
    return json.loads(path.read_text(encoding="utf-8-sig"))


def fingerprint(path):
    with path.open("rb") as stream:
        return hashlib.file_digest(stream, "sha256").hexdigest()


def offline_result(path):
    data = read(path)
    cases = data["cases"]
    flaky = data.get(
        "flaky", sum(c.get("status") == "flaky" for c in cases.values())
    )
    return {
        "cases": cases,
        "counts": data["counts"],
        "planned": len(cases),
        "valid": sum(c["status"] in ("passed", "failure", "flaky") for c in cases.values()),
        "passed": data["counts"].get("passed", 0) + data["counts"].get("flaky", 0),
        "flaky": flaky,
    }


def live_result(path, audit=None, expanded=False):
    cases = {}
    for n in range(4, 24 if expanded else 10):
        key = f"t{n:02d}"
        source = path / key / "batch/result.json"
        if not source.exists():
            cases[key] = {"status": "missing"}
            continue
        r, = read(source)["runs"]
        status = "invalid" if not r["valid"] else "passed" if r["passed"] else "failure"
        item = {
            "status": status, "task": r["taskId"], "reason": r["exitReason"],
            "requests": r["requests"], "tools": r["toolCalls"],
            "tokens": r["inputTokens"] + r["outputTokens"], "seconds": r["elapsedSeconds"],
            "diagnostic": r.get("failureReason") or r.get("error") or "",
            "answer": r.get("answer") or "",
        }
        trace = next((source.parent / "tool-calls").glob("*.jsonl"), None)
        if trace:
            item["trace"] = [json.loads(line) for line in trace.read_text(encoding="utf-8").splitlines()]
        if audit and (audit / f"{key}.json").is_file():
            a = read(audit / f"{key}.json")
            item.update(reviewed=a["reviewed"], functional=a["functional"],
                        checks=a.get("checks", 0), modified=a["modified"], extra=a["extra"])
        cases[key] = item
    counts = {s: sum(c["status"] == s for c in cases.values())
              for s in ("passed", "failure", "invalid", "missing")}
    result = {"cases": cases, "counts": counts, "planned": len(cases),
              "valid": counts["passed"] + counts["failure"], "passed": counts["passed"],
              "requests": sum(c.get("requests", 0) for c in cases.values()),
              "tokens": sum(c.get("tokens", 0) for c in cases.values()),
              "tools": sum(c.get("tools", 0) for c in cases.values())}
    if audit:
        result.update(reviewed=sum(c.get("reviewed", False) for c in cases.values()),
                      functional=sum(c.get("functional", False) for c in cases.values()),
                      checks=sum(c.get("checks", 0) for c in cases.values()))
    return result


class Store:
    def __init__(self, root):
        self.root = root.resolve()
        self.root.mkdir(parents=True, exist_ok=True)
        with self.connect() as db:
            db.executescript("""
            CREATE TABLE IF NOT EXISTS runs(
              id TEXT PRIMARY KEY, name TEXT NOT NULL, kind TEXT NOT NULL, suite TEXT NOT NULL,
              model TEXT NOT NULL, status TEXT NOT NULL, created TEXT NOT NULL, started TEXT,
              ended TEXT, version TEXT, jar TEXT, result TEXT, source TEXT UNIQUE, exit_code INTEGER);
            CREATE TABLE IF NOT EXISTS events(id INTEGER PRIMARY KEY, run_id TEXT NOT NULL,
              at TEXT NOT NULL, message TEXT NOT NULL);
            CREATE TABLE IF NOT EXISTS reviews(run_id TEXT NOT NULL, case_id TEXT NOT NULL,
              category TEXT NOT NULL, note TEXT NOT NULL, at TEXT NOT NULL,
              PRIMARY KEY(run_id,case_id));
            CREATE TABLE IF NOT EXISTS baselines(
              group_key TEXT PRIMARY KEY, run_id TEXT NOT NULL, flaky INTEGER NOT NULL DEFAULT 0);
            CREATE TABLE IF NOT EXISTS schedules(
              id TEXT PRIMARY KEY, suite TEXT NOT NULL UNIQUE, interval_minutes INTEGER NOT NULL,
              enabled INTEGER NOT NULL, next_due INTEGER NOT NULL, last_state TEXT, last_run_id TEXT);
            CREATE TABLE IF NOT EXISTS alerts(
              run_id TEXT PRIMARY KEY, at TEXT NOT NULL, status TEXT NOT NULL,
              message TEXT NOT NULL, acknowledged_at TEXT);

            """)
            columns = {row["name"] for row in db.execute("PRAGMA table_info(baselines)")}
            if "flaky" not in columns:
                db.execute("ALTER TABLE baselines ADD COLUMN flaky INTEGER NOT NULL DEFAULT 0")
            interrupted = db.execute("SELECT id FROM runs WHERE status='running'").fetchall()
            db.execute("UPDATE runs SET status='interrupted',ended=? WHERE status='running'", (now(),))
            for row in interrupted:
                self.event(db, row["id"], "服务重启，原执行状态中断")
                self.alert(db, row["id"], "interrupted", "服务重启，原批次未正常结束")

    def connect(self):
        db = sqlite3.connect(self.root / "platform.sqlite3", timeout=15)
        db.row_factory = sqlite3.Row
        db.execute("PRAGMA journal_mode=WAL")
        return db

    def event(self, db, run_id, message):
        db.execute("INSERT INTO events(run_id,at,message) VALUES(?,?,?)", (run_id, now(), message))

    def create(self, name, kind, suite, model="", result=None, source=None, version=None, jar=None):
        run_id = uuid.uuid4().hex[:12]
        status = "queued" if result is None else ("passed" if result["passed"] == result["planned"] else "failed")
        with self.connect() as db:
            if source:
                existing = db.execute("SELECT id FROM runs WHERE source=?", (source,)).fetchone()
                if existing:
                    return existing["id"]
            db.execute("""INSERT INTO runs(id,name,kind,suite,model,status,created,ended,
                       version,jar,result,source) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)""",
                       (run_id, name, kind, suite, model, status, now(), now() if result else None,
                        version, jar, json.dumps(result, ensure_ascii=False) if result else None, source))
            self.event(db, run_id, "导入历史证据" if result else "任务已进入队列")
        return run_id

    def list(self):
        with self.connect() as db:
            rows = [dict(r) for r in db.execute("SELECT * FROM runs ORDER BY created DESC,rowid DESC")]
        for r in rows:
            result = json.loads(r.pop("result") or "{}")
            r["metrics"] = {k: v for k, v in result.items() if k != "cases"}
        return rows

    def artifact(self, run_id, filename):
        self.detail(run_id)
        if filename not in {"report.html", "junit.xml", "summary.json", "run.log"}:
            raise ValueError("Unsupported artifact")
        folder = self.root / run_id
        if filename == "run.log":
            candidate = folder / filename
        else:
            candidates = sorted((folder / "reports").glob("*/" + filename))
            candidate = candidates[-1] if candidates else folder / "missing"
        if not candidate.is_file():
            raise ValueError("Artifact not available for this batch")
        return candidate

    def detail(self, run_id):
        with self.connect() as db:
            row = db.execute("SELECT * FROM runs WHERE id=?", (run_id,)).fetchone()
            if row is None:
                raise ValueError("任务不存在")
            out = dict(row)
            out["result"] = json.loads(out["result"] or "{}")
            out["events"] = [dict(r) for r in db.execute("SELECT at,message FROM events WHERE run_id=? ORDER BY id", (run_id,))]
            out["reviews"] = {r["case_id"]: dict(r) for r in db.execute("SELECT * FROM reviews WHERE run_id=?", (run_id,))}
            base = db.execute("SELECT r.id,r.name,r.result,b.flaky FROM baselines b JOIN runs r ON r.id=b.run_id WHERE b.group_key=?",
                              (self.group(out),)).fetchone()
        current = out["result"].get("cases", {})
        current_flaky = out["result"].get("flaky")
        if current_flaky is None:
            current_flaky = sum(c.get("status") == "flaky" for c in current.values())
        out["result"]["flaky"] = current_flaky
        out["baseline"] = None
        if base:
            previous = json.loads(base["result"])["cases"]
            out["baseline"] = {"id": base["id"], "name": base["name"],
                               "flaky": base["flaky"], "current_flaky": current_flaky, "changes": [
                {"case": k, "before": previous.get(k, {}).get("status"), "after": current.get(k, {}).get("status")}
                for k in sorted(previous.keys() | current.keys())
                if previous.get(k, {}).get("status") != current.get(k, {}).get("status")
            ]}
        log = self.root / run_id / "run.log"
        if log.is_file():
            with log.open("rb") as stream:
                stream.seek(max(0, log.stat().st_size - 16000))
                out["log"] = stream.read().decode("utf8", errors="replace")
        return out

    @staticmethod
    def group(row):
        return ":".join((row["kind"], row["suite"], row["model"]))

    def baseline(self, run_id):
        row = self.detail(run_id)
        if not row["result"].get("cases") or row["status"] not in ("passed", "failed"):
            raise ValueError("仅已完成的有结果批次可设为基线")
        flaky = row["result"].get("flaky", 0)
        with self.connect() as db:
            db.execute("INSERT OR REPLACE INTO baselines(group_key,run_id,flaky) VALUES(?,?,?)",
                       (self.group(row), run_id, int(flaky)))
            self.event(db, run_id, "已设为同类型基线")

    def review(self, run_id, case_id, category, note):
        row = self.detail(run_id)
        if case_id not in row["result"].get("cases", {}) or category not in (
            "环境", "模型理解", "规划", "工具", "代码实现", "判分器", "预算", "待确认"
        ) or len(note) > 4000:
            raise ValueError("归因内容无效")
        with self.connect() as db:
            db.execute("INSERT OR REPLACE INTO reviews VALUES(?,?,?,?,?)", (run_id, case_id, category, note, now()))
            self.event(db, run_id, f"更新 {case_id} 归因")

    def cancel(self, run_id):
        with self.connect() as db:
            changed = db.execute("UPDATE runs SET status='cancelled',ended=? WHERE id=? AND status='queued'", (now(), run_id))
            if not changed.rowcount:
                raise ValueError("仅等待执行的任务可取消")
            self.event(db, run_id, "已取消等待任务")

    def alert(self, db, run_id, status, message):
        if status in ("failed", "error", "interrupted"):
            db.execute("INSERT OR IGNORE INTO alerts(run_id,at,status,message) VALUES(?,?,?,?)",
                       (run_id, now(), status, message))

    def automation(self):
        with self.connect() as db:
            plans = [dict(r) for r in db.execute("SELECT * FROM schedules ORDER BY suite")]
            alerts = [dict(r) for r in db.execute(
                """SELECT a.*,r.name FROM alerts a JOIN runs r ON r.id=a.run_id
                   ORDER BY a.acknowledged_at IS NOT NULL,a.at DESC,a.rowid DESC""")]
        return {"schedules": plans, "alerts": alerts}

    def save_schedule(self, suite, minutes, enabled, at=None):
        if suite not in SUITES or type(minutes) is not int or not 1 <= minutes <= 10080 or type(enabled) is not bool:
            raise ValueError("选择离线套件，间隔为 1–10080 分钟的整数")
        at = int(time.time() if at is None else at)
        with self.connect() as db:
            db.execute("""INSERT INTO schedules(id,suite,interval_minutes,enabled,next_due,last_state)
                       VALUES(?,?,?,?,?,?) ON CONFLICT(suite) DO UPDATE SET
                       interval_minutes=excluded.interval_minutes,enabled=excluded.enabled,
                       next_due=excluded.next_due,last_state=excluded.last_state""",
                       (uuid.uuid4().hex[:12], suite, minutes, int(enabled),
                        at + minutes * 60, "waiting" if enabled else "paused"))
            return db.execute("SELECT id FROM schedules WHERE suite=?", (suite,)).fetchone()["id"]

    def toggle_schedule(self, schedule_id, enabled, at=None):
        if type(enabled) is not bool:
            raise ValueError("启停状态必须为布尔值")
        at = int(time.time() if at is None else at)
        with self.connect() as db:
            changed = db.execute("""UPDATE schedules SET enabled=?,next_due=?+interval_minutes*60,
                                 last_state=? WHERE id=?""",
                                 (int(enabled), at, "waiting" if enabled else "paused", schedule_id))
            if not changed.rowcount:
                raise ValueError("计划不存在")

    def acknowledge(self, run_id):
        with self.connect() as db:
            changed = db.execute("UPDATE alerts SET acknowledged_at=COALESCE(acknowledged_at,?) WHERE run_id=?",
                                 (now(), run_id))
            if not changed.rowcount:
                raise ValueError("告警不存在")

    def tick(self, at=None):
        """Coalesce missed periods; atomically enqueue once or skip an overlapping suite."""
        at = int(time.time() if at is None else at)
        created = []
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            due = db.execute("SELECT * FROM schedules WHERE enabled=1 AND next_due<=? ORDER BY next_due,id", (at,)).fetchall()
            for plan in due:
                active = db.execute("""SELECT id FROM runs WHERE kind='offline' AND suite=?
                                    AND status IN ('queued','running') LIMIT 1""", (plan["suite"],)).fetchone()
                next_due = at + plan["interval_minutes"] * 60
                if active:
                    db.execute("UPDATE schedules SET next_due=?,last_state='skipped' WHERE id=?",
                               (next_due, plan["id"]))
                    continue
                rid = uuid.uuid4().hex[:12]
                db.execute("""INSERT INTO runs(id,name,kind,suite,model,status,created)
                           VALUES(?,?,?,?,?,?,?)""",
                           (rid, "定时回归 · " + plan["suite"], "offline", plan["suite"], "", "queued", now()))
                self.event(db, rid, "定时计划触发")
                db.execute("UPDATE schedules SET next_due=?,last_state='queued',last_run_id=? WHERE id=?",
                           (next_due, rid, plan["id"]))
                created.append(rid)
        return created

    def claim(self):
        with self.connect() as db:
            db.execute("BEGIN IMMEDIATE")
            row = db.execute("SELECT * FROM runs WHERE status='queued' ORDER BY created,rowid LIMIT 1").fetchone()
            if not row:
                return None
            db.execute("UPDATE runs SET status='running',started=? WHERE id=?", (now(), row["id"]))
            self.event(db, row["id"], "执行器开始运行")
            return dict(row)

    def finish(self, run_id, status, result, code, version, jar, message):
        with self.connect() as db:
            db.execute("UPDATE runs SET status=?,ended=?,result=?,exit_code=?,version=?,jar=? WHERE id=?",
                       (status, now(), json.dumps(result, ensure_ascii=False) if result else None,
                        code, version, jar, run_id))
            self.event(db, run_id, message)
            self.alert(db, run_id, status, "执行未通过，退出码 " + str(code))

def scheduler(store):
    while True:
        try:
            store.tick()
        except sqlite3.Error as exc:
            print("Scheduler database error:", exc, file=sys.stderr, flush=True)
        time.sleep(1)


def worker(store, enable_live):
    while True:
        row = store.claim()
        if not row:
            time.sleep(.5)
            continue
        run_id = row["id"]
        folder = store.root / run_id
        folder.mkdir(exist_ok=True)
        result = None
        code = None
        version = jar = None
        try:
            version = subprocess.check_output(["git", "rev-parse", "HEAD"], cwd=ROOT, text=True).strip()
            jar = fingerprint(ROOT / "target/simplecli-eval-1.0-SNAPSHOT.jar")
            env = {k: v for k, v in os.environ.items() if not k.upper().endswith(("API_KEY", "_TOKEN", "_SECRET"))}
            env.pop("SIMPLECLI_EVAL_JAR", None)
            env["PYTHONIOENCODING"] = "utf-8"
            if row["kind"] == "offline":
                env["SIMPLECLI_QA_OUTPUT"] = str(folder / "reports")
                command = [sys.executable, "qa/run.py", "--suite", row["suite"]]
            else:
                provider = row["suite"].removesuffix("-20")
                expanded = row["suite"].endswith("-20")
                key = provider.upper() + "_API_KEY"
                if not enable_live or not os.getenv(key):
                    raise ValueError("真实模型执行未启用或缺少密钥")
                env[key] = os.environ[key]
                command = [sys.executable, "-u", "qa/live_six.py", str(folder / "live"),
                           "--provider", provider, "--model", row["model"], "--dataset", "expanded" if expanded else "six", "--execute"]
            with (folder / "run.log").open("wb") as log:
                code = subprocess.run(command, cwd=ROOT, env=env, stdout=log, stderr=subprocess.STDOUT).returncode
            if row["kind"] == "offline":
                files = sorted((folder / "reports").glob("*/summary.json"))
                if files:
                    result = offline_result(files[-1])
            else:
                result = live_result(folder / "live", expanded=expanded)
            status = "passed" if code == 0 and result and result["passed"] == result["planned"] else "failed" if result else "error"
            store.finish(run_id, status, result, code, version, jar, f"执行结束，退出码 {code}")
        except Exception as exc:
            store.finish(run_id, "error", result, code, version, jar, str(exc))


def import_history(store, evidence, reports):
    for path in sorted(reports.glob("*/summary.json")) if reports else []:
        data = read(path)
        if data.get("mode") != "scripted-offline":
            continue
        store.create("离线回归 · " + path.parent.name, "offline", data["suite"],
                     result=offline_result(path), source="offline:" + fingerprint(path),
                     jar=next((c.get("jar_sha256") for c in data["cases"].values() if c.get("jar_sha256")), None))
    if evidence and (evidence / "glm").is_dir():
        data = live_result(evidence / "glm", evidence / "audit")
        manifest = read(evidence / "glm/t04/batch/manifest.json")
        rid = store.create("GLM 六题首轮实测", "live", "glm", manifest["model"], data,
                           "live:" + fingerprint(evidence / "glm/summary.json"),
                           manifest["commit"], manifest["jar_sha256"])
        notes = {"t04": ("环境", "Windows 缓存误判，独立源码复验通过"), "t05": ("预算", "旧报告与 Maven 输出异常，重复执行耗尽预算"),
                 "t06": ("预算", "Maven 管道调用异常，重复检查报告"), "t07": ("预算", "命令超时后反复检查"),
                 "t08": ("预算", "命令输出缺失，反复验证"), "t09": ("环境", "仅环境缓存越界，独立复验通过")}
        for key, (category, note) in notes.items():
            if key not in store.detail(rid)["reviews"]:
                store.review(rid, key, category, note)


def handler(store, enable_live):
    class Handler(BaseHTTPRequestHandler):
        def send(self, code, payload, content_type="application/json; charset=utf-8"):
            body = json.dumps(payload, ensure_ascii=False).encode() if isinstance(payload, (dict, list)) else payload
            self.send_response(code)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.send_header("X-Content-Type-Options", "nosniff")
            self.send_header("Content-Security-Policy", "default-src 'self'; style-src 'self'; script-src 'self'; frame-ancestors 'none'")
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self):
            path = urlsplit(self.path).path
            try:
                if path in ("/", "/app.js", "/style.css"):
                    file = STATIC / ({"/": "index.html", "/app.js": "app.js", "/style.css": "style.css"}[path])
                    self.send(200, file.read_bytes(), {"/": "text/html; charset=utf-8", "/app.js": "text/javascript; charset=utf-8", "/style.css": "text/css; charset=utf-8"}[path])
                elif path == "/api/automation":
                    self.send(200, store.automation())
                elif path == "/api/runs":
                    self.send(200, {"runs": store.list(), "live_enabled": enable_live})
                elif path.startswith("/api/runs/") and "/artifact/" in path:
                    parts = path.split("/")
                    if len(parts) != 6:
                        raise ValueError("Invalid artifact route")
                    file = store.artifact(parts[3], parts[5])
                    body = file.read_bytes()
                    self.send_response(200)
                    self.send_header("Content-Type", "application/octet-stream")
                    self.send_header("Content-Disposition", f'attachment; filename="{file.name}"')
                    self.send_header("Content-Length", str(len(body)))
                    self.send_header("X-Content-Type-Options", "nosniff")
                    self.end_headers()
                    self.wfile.write(body)
                elif path.startswith("/api/runs/"):
                    self.send(200, store.detail(path.rsplit("/", 1)[1]))
                else:
                    self.send(404, {"error": "Not found"})
            except (ValueError, OSError) as exc:
                self.send(400, {"error": str(exc)})

        def do_POST(self):
            try:
                if self.headers.get("X-QA-Request") != "console":
                    raise ValueError("Invalid request header")
                size = int(self.headers.get("Content-Length", "0"))
                if not 0 < size <= 20000:
                    raise ValueError("Invalid request size")
                data = json.loads(self.rfile.read(size))
                path = urlsplit(self.path).path
                if path == "/api/schedules":
                    rid = store.save_schedule(data["suite"], data["minutes"], data["enabled"])
                    self.send(201, {"id": rid})
                    return
                parts = path.split("/")
                if len(parts) == 5 and parts[1:3] == ["api", "schedules"] and parts[4] == "toggle":
                    store.toggle_schedule(parts[3], data["enabled"])
                    self.send(200, {"ok": True})
                    return
                if len(parts) == 5 and parts[1:3] == ["api", "alerts"] and parts[4] == "ack":
                    store.acknowledge(parts[3])
                    self.send(200, {"ok": True})
                    return
                if path == "/api/runs":
                    kind, suite = data.get("kind"), data.get("suite")
                    if kind == "offline" and suite in SUITES:
                        rid = store.create("离线回归 · " + suite, kind, suite)
                    elif kind == "live" and suite in {"glm-20", "deepseek-20"} and enable_live and data.get("confirm") is True and os.getenv(suite.removesuffix("-20").upper() + "_API_KEY"):
                        model = MODELS[suite.removesuffix("-20")]
                        rid = store.create("真实20题 · " + model, kind, suite, model)
                    else:
                        raise ValueError("执行参数不可用")
                    self.send(201, {"id": rid})
                    return
                parts = path.split("/")
                if len(parts) != 5 or parts[1:3] != ["api", "runs"]:
                    raise ValueError("Invalid route")
                rid, action = parts[3:]
                if action == "baseline":
                    store.baseline(rid)
                elif action == "cancel":
                    store.cancel(rid)
                elif action == "review":
                    store.review(rid, data["case"], data["category"], data["note"])
                else:
                    raise ValueError("Invalid action")
                self.send(200, {"ok": True})
            except (ValueError, KeyError, TypeError) as exc:
                self.send(400, {"error": str(exc)})

    return Handler


def main():
    p = argparse.ArgumentParser()
    p.add_argument("--port", type=int, default=8765)
    p.add_argument("--data", type=Path, default=ROOT / "target/qa-platform")
    p.add_argument("--evidence", type=Path)
    p.add_argument("--reports", type=Path)
    p.add_argument("--enable-live", action="store_true")
    args = p.parse_args()
    server = ThreadingHTTPServer(("127.0.0.1", args.port), BaseHTTPRequestHandler)
    store = Store(args.data)
    import_history(store, args.evidence, args.reports)
    server.RequestHandlerClass = handler(store, args.enable_live)
    threading.Thread(target=worker, args=(store, args.enable_live), daemon=True).start()
    threading.Thread(target=scheduler, args=(store,), daemon=True).start()
    print(f"SimpleCLI QA Console http://127.0.0.1:{args.port}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
