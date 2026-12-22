#!/usr/bin/env bash
# POC / NOT_CERTIFIED. API metadata receipt, not a test or acceptance authority.
set -euo pipefail
die() { printf 'poc-receipt: %s\n' "$*" >&2; exit 1; }
valid_binding() {
  jq -en --argjson run "$1" --argjson pr "$2" --arg repo "$3" --argjson number "$4" --argjson id "$5" --argjson attempt "$6" '
    $run.id == $id and $run.run_attempt == $attempt and
    $run.name == "Platform CI" and $run.event == "pull_request" and
    $run.status == "completed" and $run.head_repository.full_name == $repo and
    ($run.head_branch | startswith("poc/")) and
    ($run.head_sha | test("^[0-9a-f]{40}$")) and
    ($run.pull_requests | length == 1) and $run.pull_requests[0].number == $number and
    $pr.number == $number and $pr.state == "open" and $pr.head.repo.full_name == $repo and
    $pr.head.ref == $run.head_branch and $pr.head.sha == $run.head_sha' >/dev/null
}
receipt() {
  jq -cn --argjson run "$1" --argjson jobs "$2" --arg repo "$3" --argjson number "$4" '
    {classification:"POC / NOT_CERTIFIED", repository:$repo, pr:$number,
     run_id:$run.id, attempt:$run.run_attempt, head_sha:$run.head_sha,
     workflow:$run.name, conclusion:$run.conclusion,
     run_url:("https://github.com/"+$repo+"/actions/runs/"+($run.id|tostring)+"/attempts/"+($run.run_attempt|tostring)),
     jobs:($jobs | map({id,name,conclusion,started_at,completed_at})),
     provenance:"GitHub API run metadata only; actual job checkout and assertions require separate evidence",
     independent_acceptance:"PENDING"}'
}
if [[ $# -eq 1 && $1 == --self-test ]]; then
  repo=gagandsm-max/platform
  sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
  run=$(jq -cn --arg repo "$repo" --arg sha "$sha" '{id:7,run_attempt:2,name:"Platform CI",event:"pull_request",status:"completed",conclusion:"failure",head_repository:{full_name:$repo},head_branch:"poc/sample",head_sha:$sha,pull_requests:[{number:9}]}')
  pr=$(jq -cn --arg repo "$repo" --arg sha "$sha" '{number:9,state:"open",head:{repo:{full_name:$repo},ref:"poc/sample",sha:$sha}}')
  jobs='[{"id":11,"name":"Unit tests","conclusion":"failure","started_at":"2026-12-12T00:00:00Z","completed_at":"2026-12-12T00:01:00Z"}]'
  valid_binding "$run" "$pr" "$repo" 9 7 2 || die 'valid binding rejected'
  if valid_binding "$run" "$(jq '.head.sha="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"' <<<"$pr")" "$repo" 9 7 2; then die 'stale head accepted'; fi
  if valid_binding "$run" "$pr" "$repo" 9 7 1; then die 'wrong attempt accepted'; fi
  receipt "$run" "$jobs" "$repo" 9 | jq -e --arg sha "$sha" '.run_id==7 and .attempt==2 and .head_sha==$sha and .jobs[0].conclusion=="failure" and .independent_acceptance=="PENDING"' >/dev/null
  echo 'PASS: receipt formatting, failure preservation, stale-head and attempt controls'
  exit 0
fi
[[ $# -eq 3 || $# -eq 4 ]] || die 'usage: poc_receipt.sh REPO RUN_ID ATTEMPT [--post] or --self-test'
repo=$1; run_id=$2; attempt=$3
post=false
if [[ $# -eq 4 ]]; then
  [[ $4 == --post ]] || die 'unknown option'
  post=true
fi
[[ $repo == gagandsm-max/platform && $run_id =~ ^[1-9][0-9]*$ && $attempt =~ ^[1-9][0-9]*$ ]] || die 'invalid repository or run identity'
command -v gh >/dev/null || die 'gh CLI required'
run=$(gh api "repos/$repo/actions/runs/$run_id/attempts/$attempt")
number=$(jq -er 'if (.pull_requests|length)==1 then .pull_requests[0].number else error("ambiguous PR association") end' <<<"$run")
[[ $number =~ ^[1-9][0-9]*$ ]] || die 'invalid PR association'
pr=$(gh api "repos/$repo/pulls/$number")
valid_binding "$run" "$pr" "$repo" "$number" "$run_id" "$attempt" || die 'run/PR binding invalid or superseded'
jobs=$(gh api --paginate "repos/$repo/actions/runs/$run_id/attempts/$attempt/jobs?per_page=100" | jq -cs '[.[].jobs[] | {id,name,status,conclusion,started_at,completed_at}]')
jq -e 'length>0 and all(.[]; .status=="completed" and .conclusion!=null)' <<<"$jobs" >/dev/null || die 'jobs incomplete or missing'
json=$(receipt "$run" "$jobs" "$repo" "$number")
printf '%s\n' "$json"
[[ $post == true ]] || exit 0
[[ "${GITHUB_ACTIONS:-}" == true && "${GITHUB_EVENT_NAME:-}" == workflow_run ]] || die 'posting restricted to trusted workflow_run; manual mode is read-only'
marker='<!-- amrudai-poc-receipt:v1 -->'
body=$(printf '%s\n<!-- poc-run:%s:%s -->\n\n    %s\n\n%s\n' "$marker" "$run_id" "$attempt" "$json" 'POC / NOT_CERTIFIED receipt; execution by GitHub-hosted runner.')
matches=$(gh api --paginate "repos/$repo/issues/$number/comments?per_page=100" | jq -cs --arg marker "$marker" '[.[][] | select(.user.login=="github-actions[bot]" and (.body|startswith($marker)))]')
count=$(jq -r 'length' <<<"$matches")
[[ $count -le 1 ]] || die 'multiple existing bot receipts; manual reconciliation required'
# Re-read current PR immediately before comment mutation; stale receipts are not published.
pr=$(gh api "repos/$repo/pulls/$number")
valid_binding "$run" "$pr" "$repo" "$number" "$run_id" "$attempt" || die 'PR advanced during receipt generation'
if [[ $count -eq 1 ]]; then
  comment_id=$(jq -er '.[0].id' <<<"$matches")
  old=$(jq -er '.[0].body | capture("<!-- poc-run:(?<id>[0-9]+):(?<attempt>[0-9]+) -->") | [.id,.attempt] | @tsv' <<<"$matches")
  IFS=$'\t' read -r old_id old_attempt <<<"$old"
  [[ $old_id =~ ^[1-9][0-9]*$ && $old_attempt =~ ^[1-9][0-9]*$ && $comment_id =~ ^[1-9][0-9]*$ ]] || die 'malformed prior receipt'
  if (( old_id > run_id || (old_id == run_id && old_attempt > attempt) )); then die 'refuse to overwrite newer receipt'; fi
  if jq -e --arg body "$body" '.[0].body==$body' <<<"$matches" >/dev/null; then exit 0; fi
  jq -cn --arg body "$body" '{body:$body}' | gh api --silent -X PATCH "repos/$repo/issues/comments/$comment_id" --input -
else
  jq -cn --arg body "$body" '{body:$body}' | gh api --silent -X POST "repos/$repo/issues/$number/comments" --input -
fi
