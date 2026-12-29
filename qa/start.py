"""Bootstrap a local Python environment, build SimpleCLI and run the offline suite."""

import os
import subprocess
import sys
import venv
from pathlib import Path


def main():
    if sys.version_info < (3, 11):  # noqa: UP036 - standalone preflight before installing dependencies
        raise SystemExit("Python 3.11 or newer is required")
    root = Path(__file__).resolve().parents[1]
    env = root / "target" / "qa-env"
    python = env / ("Scripts/python.exe" if os.name == "nt" else "bin/python")
    if not python.exists():
        venv.create(env, with_pip=True)
    subprocess.run(
        [
            str(python),
            "-m",
            "pip",
            "install",
            "--disable-pip-version-check",
            "--no-cache-dir",
            "-r",
            "qa/requirements.txt",
        ],
        cwd=root,
        check=True,
    )
    return subprocess.call(
        [str(python), "qa/run.py", "--build", *sys.argv[1:]], cwd=root
    )


if __name__ == "__main__":
    sys.exit(main())
