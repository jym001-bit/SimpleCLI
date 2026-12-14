#!/usr/bin/env bash
# Start or inspect a persistent campaign as the dedicated SSH evaluation account.
set -euo pipefail
umask 077
[[ "$(id -un)" == simplecli-eval && "$HOME" == /opt/simplecli-eval ]]
operation="$1"
id="$2"
[[ "$id" =~ ^[a-z0-9][a-z0-9-]{0,63}$ ]]
directory="$HOME/campaigns/$id"
config="$directory/launch.txt"

start_worker() {
  nohup env -u SSH_ORIGINAL_COMMAND bash "$HOME/bin/campaign-server" worker "$id" "$1" \
    </dev/null >> "$directory/worker.log" 2>&1 &
  printf '%s\n' "$!" > "$directory/pid"
}

action_status() {
  python3 - "$directory" "$id" <<'PY'
import io,json,os
from pathlib import Path
import sys
from zipfile import ZIP_DEFLATED,ZipFile
p=Path(sys.argv[1])
pid=p/'pid'
active=False
if pid.is_file():
    proc=Path('/proc')/pid.read_text().strip()/'cmdline'
    try:
        cmd=proc.read_bytes()
        active=b'campaign-server' in cmd and sys.argv[2].encode() in cmd
    except OSError:
        pass
report=p/'state/report.json'
body=json.loads(report.read_text()) if report.is_file() else {}
status={'campaign':sys.argv[2],'active':active,'status':body.get('status','starting' if active else 'stopped'),
        'completed_samples':body.get('completed_samples',0),'planned_samples':body.get('planned_samples'),
        'provider_pause':body.get('provider_pause')}
out=io.BytesIO()
with ZipFile(out,'w',ZIP_DEFLATED) as archive:
    archive.writestr('campaign-status.json',json.dumps(status,indent=2)+'\n')
    archive.writestr('metrics.md',f"# Campaign {sys.argv[2]}\n\n"
                     f"Status {status['status']}. Completed {status['completed_samples']}"
                     f"/{status['planned_samples'] or 'pending calibration'} samples.\n")
    for name in ('report.json','report.md','per-defect.csv','calibration.json','manifest.json'):
        f=p/'state'/name
        if f.is_file():
            archive.write(f,name)
    if (p/'exit-code').is_file():
        archive.write(p/'exit-code','exit-code')
sys.stdout.buffer.write(out.getvalue())
PY
}

case "$operation" in
  start)
    workspace="$3"
    repetitions="$4"
    stack="${5:-simplecli-deepseek}"
    [[ "$workspace" =~ ^/opt/simplecli-eval/releases/run-[a-zA-Z0-9.]+/workspace$ ]]
    [[ "$repetitions" =~ ^[1-5]$ && -f "$workspace/release-manifest.json" ]]
    [[ "$stack" == simplecli-deepseek || "$stack" == claude-glm53 ]]
    mkdir -p "$HOME/campaigns"
    mkdir "$directory"
    printf '%s\n%s\n%s\n' "$workspace" "$repetitions" "$stack" > "$config"
    start_worker initial
    action_status
    ;;
  campaign-status)
    test -s "$config"
    action_status
    ;;
  campaign-resume)
    test -s "$config"
    exec 8>"$directory/start.lock"
    flock -n 8
    if [[ -f "$directory/state/report.json" ]] && python3 -c \
      'import json,sys;sys.exit(json.load(open(sys.argv[1])).get("status")!="complete")' "$directory/state/report.json"; then
      action_status
      exit 0
    fi
    if flock -n "$directory/worker.lock" true; then
      start_worker resume 8>&-
    fi
    action_status
    ;;
  worker)
    exec 9>"$directory/worker.lock"
    flock -n 9
    rm -f -- "$directory/exit-code"
    mapfile -t launch < "$config"
    workspace="${launch[0]}"
    repetitions="${launch[1]}"
    stack="${launch[2]:-simplecli-deepseek}"
    [[ "$workspace" =~ ^/opt/simplecli-eval/releases/run-[a-zA-Z0-9.]+/workspace$ && "$repetitions" =~ ^[1-5]$ ]]
    cd "$workspace"
    source "$HOME/tools/env.sh"
    export PYTHONDONTWRITEBYTECODE=1
    suite="$(python3 -c 'import json;print(json.load(open("release-manifest.json"))["suite_path"])')"
    fixture="$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["fixture"])' "$suite")"
    [[ "$suite" =~ ^evals/mutation-v2/[a-zA-Z0-9._-]+\.json$ && "$fixture" =~ ^evals/fixtures/[a-zA-Z0-9-]+$ ]]
    export OPENCODE_GO_API_KEY
    OPENCODE_GO_API_KEY="$(< "$HOME/.config/simplecli/OPENCODE_GO_API_KEY")"
    if [[ ! -f "$directory/maven-ready" ]]; then
      warmup="$(mktemp -d "$directory/fixture.XXXXXX")"
      cp "$fixture/pom.xml" "$warmup/"
      cp -R "$fixture/src" "$warmup/"
      mvn -B -f "$warmup/pom.xml" test
      touch "$directory/maven-ready"
    fi
    args=(--suite "$suite" --stack "$stack" --release-manifest release-manifest.json --state "$directory/state"
          --repeats "$repetitions" --workers 2 --calibration-jobs 2)
    if [[ "$3" == resume ]]; then args+=(--resume-provider); fi
    code=0
    python3 evals/mutation-v2/campaign.py "${args[@]}" || code=$?
    printf '%s\n' "$code" > "$directory/exit-code"
    exit "$code"
    ;;
  *) exit 2 ;;
esac
