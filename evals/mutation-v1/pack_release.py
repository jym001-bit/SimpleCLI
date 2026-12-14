"""Package the validated JAR and the public fixture in a deployable evaluation bundle."""

import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import sys
from zipfile import ZIP_DEFLATED, ZipFile

ROOT = Path(__file__).resolve().parents[2]
PACK = ROOT / "evals/mutation-v1"
FIXTURE = ROOT / "evals/fixtures/fixture-shop"
JAR = ROOT / "target/simplecli-eval-1.0-SNAPSHOT.jar"


def git(*args):
    return subprocess.check_output(["git", *args], cwd=ROOT, text=True).strip()


def package(out, suite_path=None):
    with JAR.open("rb") as jar:
        jar_hash = hashlib.file_digest(jar, "sha256").hexdigest()
    manifest = {
        "agent_commit": git("rev-parse", "HEAD"),
        "agent_worktree_dirty": bool(git("status", "--porcelain", "--", "simple-coding-agent",
                                         "simple-agent-core", "simple-ai", "simple-eval")),
        "eval_rules_commit": git("log", "-1", "--format=%H", "--", "EVAL_RULES.md"),
        "jar_sha256": jar_hash,
    }
    files = [JAR, ROOT / "evals/tasks/shop-mutation.v1.json",
             *(PACK / name for name in ("run.py", "grader.py", "pipeline_metrics.py",
                                        "MutationOracleTest.java", "mutants.json")),
             FIXTURE / "pom.xml", FIXTURE / "README.md", FIXTURE / ".gitignore",
             *sorted((FIXTURE / "src").rglob("*.java"))]
    agent_dir = ROOT / "simple-coding-agent/src/main/java/com/simplecli/agent"
    files.extend(agent_dir / name for name in ("Agent.java", "TestReviewPrompt.java")
                 if (agent_dir / name).is_file())
    if suite_path:
        pack = ROOT / "evals/mutation-v2"
        sys.path.insert(0, str(pack))
        from scoring import Suite

        suite = Suite(suite_path)
        manifest["suite_path"] = suite.path.relative_to(ROOT).as_posix()
        files.extend([*suite.paths(), pack/"campaign.py", pack/"scoring.py", pack/"claude_driver.py"])
    out.parent.mkdir(parents=True, exist_ok=True)
    with ZipFile(out, "x", ZIP_DEFLATED) as bundle:
        bundle.writestr("release-manifest.json", json.dumps(manifest, indent=2) + "\n")
        for path in files:
            bundle.write(path, path.relative_to(ROOT).as_posix())
    with out.open("rb") as bundle:
        digest = hashlib.file_digest(bundle, "sha256").hexdigest()
    out.with_suffix(".sha256").write_text(digest + "\n", encoding="ascii")
    print(f"Packaged {out}")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--suite", type=Path, help="Also package the selected mutation suite")
    args = parser.parse_args()
    package(args.out, args.suite)
