"""Replay the Worker regression against two copies of the same Java source."""
import os
from pathlib import Path
import re
import subprocess
import tempfile


def measure(folder, source):
    folder.mkdir()
    worker = folder / "DurableTaskManager.java"
    worker.write_text(source, encoding="utf-8")
    subprocess.run(["javac", "-encoding", "UTF-8", "-cp", str(jar), "-d", str(folder),
                    str(worker), str(demo / "IdleCheck.java")], cwd=folder, check=True)
    result = subprocess.run(["java", "-cp", os.pathsep.join([str(folder), str(jar)]),
                             "com.simplecli.runtime.task.IdleCheck"],
                            cwd=folder, capture_output=True, text=True)
    print(folder.name, result.stdout, result.stderr, flush=True)
    claims = re.search(r"empty claims / 5s = (\d+)", result.stdout)
    if not claims or "enqueue -> run : PASS" not in result.stdout:
        raise SystemExit("No valid sample or wake-up check failed")
    count = int(claims.group(1))
    if folder.name == "before":
        if count <= 25 or not result.returncode or "AssertionError: idle worker regression" not in result.stderr:
            raise SystemExit("Could not reproduce busy polling")
    elif result.returncode or not 1 <= count <= 25 or not result.stdout.strip().endswith("PASS"):
        raise SystemExit("Fixed Worker failed the idle check")


demo = Path(__file__).resolve().parent
root = demo.parents[1]
jar = root / "target/simplecli-1.0-SNAPSHOT.jar"
if not jar.is_file():
    raise SystemExit("Build the application JAR first")
source = (root / "simple-coding-agent/src/main/java/com/simplecli/runtime/task/DurableTaskManager.java").read_text(encoding="utf-8")
fixed = "round.idle = true;"
if source.count(fixed) != 1:
    raise SystemExit("Expected exactly one idle assignment. Check the Worker source.")
with tempfile.TemporaryDirectory(prefix="simplecli-idle-") as temp:
    measure(Path(temp) / "before", source.replace(fixed, "continue;"))
    measure(Path(temp) / "after", source)
