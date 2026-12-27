#!/usr/bin/env bash
# Receipt recorder, NOT runtime authority. Run only an already authorised pinned
# toolchain command. Stage B still requires the guard's GO + continuous flock.
set -u
umask 077
if (( $# < 5 )); then
    echo 'usage: capture.sh EVIDENCE_ROOT JOB_ID CWD STAGE COMMAND [ARGS...]' >&2
    exit 2
fi
poc_root=$1 poc_job=$2 poc_cwd=$3 poc_stage=$4
shift 4
[[ $poc_job =~ ^[a-zA-Z0-9][a-zA-Z0-9._-]{0,95}$ ]] || exit 2
[[ $poc_stage == DEV_TEST || $poc_stage == INTEG_TEST ]] || exit 2
poc_root=$(realpath -m -- "$poc_root") || exit 2
poc_repo=$(git -C "$poc_cwd" rev-parse --show-toplevel) || exit 2
case "$poc_root" in
    "$poc_repo"|"$poc_repo"/*|/home/gagan/nms|/home/gagan/nms/*|/home/gagan/amrudai-evidence/runtime|/home/gagan/amrudai-evidence/runtime/*)
        echo 'Evidence root is inside a protected/source path' >&2; exit 2 ;;
esac
poc_commit=$(git -C "$poc_cwd" rev-parse HEAD) || exit 2
poc_tree=$(git -C "$poc_cwd" rev-parse 'HEAD^{tree}') || exit 2
[[ $poc_commit =~ ^[0-9a-f]{40}$ && $poc_tree =~ ^[0-9a-f]{40}$ ]] || exit 2
poc_parent=$poc_root/$poc_job/$poc_stage
mkdir -p "$poc_parent" || exit 2
poc_capture=$poc_parent/$(date -u +%Y%m%dT%H%M%S%NZ)
mkdir -m 700 "$poc_capture" || exit 2
# NUL-delimited argv preserves spaces and literal newlines in a single argument.
printf '%s\0' "$@" | jq -Rs 'split("\u0000")[:-1]' > "$poc_capture/command.json" || exit 2
poc_started=$(date -u +%Y-%m-%dT%H:%M:%SZ)
(cd "$poc_cwd" && "$@") > "$poc_capture/stdout.txt" 2> "$poc_capture/stderr.txt"
poc_exit=$?
poc_ended=$(date -u +%Y-%m-%dT%H:%M:%SZ)
poc_source_unchanged=false
if [[ $(git -C "$poc_cwd" rev-parse HEAD) == "$poc_commit" && $(git -C "$poc_cwd" rev-parse 'HEAD^{tree}') == "$poc_tree" ]]; then
    poc_source_unchanged=true
fi
poc_digest=$(cat "$poc_capture/stdout.txt" "$poc_capture/stderr.txt" | sha256sum | cut -d ' ' -f 1)
jq -n --slurpfile command "$poc_capture/command.json" --arg job "$poc_job" --arg cwd "$poc_cwd" \
   --arg commit "$poc_commit" --arg tree "$poc_tree" --arg started "$poc_started" --arg ended "$poc_ended" \
   --arg digest "$poc_digest" --arg stage "$poc_stage" --argjson code "$poc_exit" --argjson source_unchanged "$poc_source_unchanged" \
   '{receipt_id:($job+"-"+$started),test_or_job_id:$job,candidate_commit:$commit,candidate_tree:$tree,
     command:$command[0],cwd:$cwd,started_utc:$started,ended_utc:$ended,exit_code:$code,
     product_outcome:(if $source_unchanged==false then "BLOCKED" elif $code==0 then "PASS" elif $code==2 then "BLOCKED" else "FAIL" end),
     source_unchanged:$source_unchanged,
     expected_outcome:"launcher completes; individual assertions need finalization and valid guard custody",
     output_sha256:$digest,executor_family:"codex",code_author_family:"mixed/unestablished",independent:false,stage:$stage}' \
   > "$poc_capture/receipt.json" || exit 2
cp "${BASH_SOURCE[0]}" "$poc_capture/capture-harness.sh"
(cd "$poc_capture" && sha256sum command.json stdout.txt stderr.txt receipt.json capture-harness.sh > SHA256SUMS)
printf 'Launcher evidence: %s\nExit: %s\n' "$poc_capture" "$poc_exit"
exit "$poc_exit"
