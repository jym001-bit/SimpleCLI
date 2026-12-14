#!/usr/bin/env bash
# Receive a checksummed evaluation bundle over SSH as the dedicated account.
set -euo pipefail
umask 077

if [[ "$(id -un)" != "simplecli-eval" || "$HOME" != "/opt/simplecli-eval" ]]; then
  printf '%s\n' "Use the dedicated Simple CLI deployment account." >&2
  exit 2
fi

case "${SSH_ORIGINAL_COMMAND:-}" in
  probe)
    printf '%s\n' "Simple CLI SSH deployment receiver is ready."
    exit 0
    ;;
  campaign-status\ *|campaign-resume\ *)
    read -r command id extra <<< "$SSH_ORIGINAL_COMMAND"
    [[ "$id" =~ ^[a-z0-9][a-z0-9-]{0,63}$ && -z "$extra" ]]
    exec bash "$HOME/bin/campaign-server" "$command" "$id"
    ;;
  ''|receive-release) ;;
  *) exit 2 ;;
esac

read -r digest mode review campaign repetitions stack extra
[[ "$digest" =~ ^[[:xdigit:]]{64}$ && -z "$extra" ]]
[[ "$review" == off || "$review" == on ]]
case "$mode" in
  preflight|evaluate) [[ -z "$campaign" && -z "$repetitions" && -z "$stack" ]] ;;
  campaign)
    [[ "$campaign" =~ ^[a-z0-9][a-z0-9-]{0,63}$ && "$repetitions" =~ ^[1-5]$ ]]
    [[ -z "$stack" || "$stack" == simplecli-deepseek || "$stack" == claude-glm53 ]]
    ;;
  *) exit 2 ;;
esac

source "$HOME/tools/env.sh"
export PYTHONDONTWRITEBYTECODE=1
run_dir="$(mktemp -d "$HOME/releases/run-$(date -u +%Y%m%dT%H%M%SZ).XXXXXX")"
bundle="$run_dir/release.zip"
workspace="$run_dir/workspace"
results="$run_dir/results"
measurements="$run_dir/measurements"
archive_limit=100000000
head -c "$((archive_limit + 1))" > "$bundle"
test "$(wc -c < "$bundle")" -le "$archive_limit"
printf '%s  %s\n' "$digest" "$bundle" | sha256sum -c - >&2

python3 - "$bundle" "$workspace" <<'PY'
import sys
from pathlib import PurePosixPath
from zipfile import ZipFile

with ZipFile(sys.argv[1]) as archive:
    entries = archive.infolist()
    names = set()
    if len(entries) > 1500 or sum(entry.file_size for entry in entries) > 250_000_000:
        raise ValueError("Release exceeds unpacked limits")
    for entry in entries:
        name = entry.filename
        path = PurePosixPath(name)
        if (path.is_absolute() or ".." in path.parts or "\\" in name or path.as_posix() != name
                or name in names or name.endswith("/") or ".env" in path.parts):
            raise ValueError("Unexpected path in release")
        if path.parts[0] not in {"release-manifest.json", "evals", "target", "simple-coding-agent"}:
            raise ValueError("Unexpected directory in release")
        names.add(name)
    if not {"release-manifest.json", "target/simplecli-eval-1.0-SNAPSHOT.jar",
            "evals/mutation-v1/run.py"}.issubset(names):
        raise ValueError("Release is missing required files")
    archive.extractall(sys.argv[2])
PY

printf 'Release directory: %s\n' "$run_dir" >&2
if [[ "$mode" == campaign ]]; then
  exec bash "$HOME/bin/campaign-server" start "$campaign" "$workspace" "$repetitions" "${stack:-simplecli-deepseek}"
fi
cd "$workspace"
mkdir "$run_dir/fixture-warmup"
cp evals/fixtures/fixture-shop/pom.xml "$run_dir/fixture-warmup/"
cp -R evals/fixtures/fixture-shop/src "$run_dir/fixture-warmup/"
score_status=0
mvn -B -f "$run_dir/fixture-warmup/pom.xml" test >&2 || score_status=$?
if [[ "$score_status" == 0 ]]; then
  args=(--out "$results" --release-manifest release-manifest.json --jobs 2 --test-review "$review")
  if [[ "$mode" == preflight ]]; then
    args+=(--check-only)
  else
    key_path="$HOME/.config/simplecli/GLM_API_KEY"
    if [[ -s "$key_path" ]]; then
      export GLM_API_KEY
      GLM_API_KEY="$(< "$key_path")"
    else
      printf '%s\n' "Live evaluation requires a GLM key configured for the server account." >&2
      score_status=2
    fi
    args+=(--provider glm)
  fi
  if [[ "$score_status" == 0 ]]; then
    timeout 30m python3 evals/mutation-v1/run.py "${args[@]}" >&2 || score_status=$?
  fi
fi
gate_status=0
python3 evals/mutation-v1/pipeline_metrics.py --mode "$mode" --results "$results" --out "$measurements" >&2 || gate_status=$?

# Standard output carries only the report ZIP. Process and Maven logs stay on standard error.
python3 - "$run_dir" <<'PY'
import io
from pathlib import Path
import sys
from zipfile import ZIP_DEFLATED, ZipFile

root = Path(sys.argv[1])
response = io.BytesIO()
names = ("measurements/metrics.json", "measurements/metrics.md", "results/report.json",
         "results/report.md", "results/manifest.json", "results/calibration/calibration.json")
with ZipFile(response, "w", ZIP_DEFLATED) as archive:
    for name in names:
        file = root / name
        if file.is_file():
            archive.write(file, file.name)
sys.stdout.buffer.write(response.getvalue())
PY

if [[ "$score_status" != 0 ]]; then
  exit "$score_status"
fi
exit "$gate_status"
