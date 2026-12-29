"""Prove that the original source of every new task fails its hidden JUnit check."""
import argparse
import json
import shutil
import subprocess
import xml.etree.ElementTree as ET
from pathlib import Path

from coding import CODING, ROOT


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path)
    directory = parser.parse_args().output.resolve()
    directory.mkdir(parents=True, exist_ok=False)
    mvn = shutil.which("mvn")
    if not mvn:
        raise SystemExit("Maven is required")
    rows = {}
    for n in sorted(CODING)[6:]:
        task = CODING[n]
        dest = directory / n
        shutil.copytree(ROOT / task["fixture"], dest, ignore=shutil.ignore_patterns("target", ".git"))
        for name, source in task["verify"]["hiddenFiles"].items():
            path = dest / name
            path.parent.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / source, path)
        with (dest / "negative.log").open("wb") as stream:
            proc = subprocess.run([mvn, "-o", "-q", "test"], cwd=dest, stdout=stream,
                                  stderr=subprocess.STDOUT, timeout=90)
        suites = [ET.parse(f).getroot() for f in (dest / "target/surefire-reports").glob("TEST-*.xml")]
        hidden = [x for x in suites if "Hidden" in x.get("name", "")]
        failures = sum(int(x.get("failures", 0)) + int(x.get("errors", 0)) for x in hidden)
        rows[n] = {"rejected": proc.returncode != 0 and failures > 0, "hidden_failures": failures}
    (directory / "summary.json").write_text(json.dumps(rows, indent=2), encoding="utf8")
    return int(not all(r["rejected"] for r in rows.values()))


if __name__ == "__main__":
    raise SystemExit(main())
