#!/usr/bin/env bash
# Prepared command for the Founder only. Codex must NOT execute it against Docker.
# Stops one fixed project; never removes a container, image, volume or network.
set -euo pipefail
umask 077
POC_DEV_PROJECT=amrudai-dev-20261201-lr02
POC_CANONICAL_LOCK=/home/gagan/amrudai-evidence/runtime/platform-dev-runner.lock
poc_mode=${1:---plan}
shift "$(( $# > 0 ? 1 : 0 ))"
poc_root=/home/gagan/amrudai-poc/founder-dev-stop
if [[ ${1:-} == --evidence-root && $# == 2 ]]; then poc_root=$2; shift 2; fi
[[ $# == 0 ]] || { printf 'REFUSED: unknown arguments\n' >&2; exit 2; }
case "$poc_mode" in
  --plan) printf 'PREPARED ONLY: Founder may stop running containers labelled project=%s. No removal. No Stage B permission.\n' "$POC_DEV_PROJECT"; exit 0 ;;
  --founder-stop|--verify-only) ;;
  *) printf 'REFUSED: use --plan, --founder-stop, or --verify-only\n' >&2; exit 2 ;;
esac
fail(){ printf 'REFUSED: %s\n' "$1" >&2; exit 2; }
[[ "$poc_root" == /* && ! -L "$poc_root" ]] || fail 'evidence root must be absolute and not a symlink'
poc_root=$(readlink -m -- "$poc_root")
poc_source=$(readlink -f -- "${BASH_SOURCE[0]}")
poc_repo=$(dirname -- "$(dirname -- "$(dirname -- "$poc_source")")")
case "$poc_root/" in /home/gagan/nms/*|/home/gagan/amrudai-evidence/runtime/*|"$poc_repo/"*) fail 'evidence root is protected or inside source' ;; esac
[[ -f "$POC_CANONICAL_LOCK" && ! -L "$POC_CANONICAL_LOCK" ]] || fail 'canonical existing lock unavailable; do not create it'
exec {poc_fd}<"$POC_CANONICAL_LOCK"
[[ $(stat -Lc '%d:%i:%h' "/proc/$$/fd/$poc_fd") == "$(stat -c '%d:%i:%h' "$POC_CANONICAL_LOCK")" ]] || fail 'lock identity mismatch'
[[ $(stat -Lc '%h' "/proc/$$/fd/$poc_fd") == 1 ]] || fail 'canonical lock is multiply linked'
flock -n "$poc_fd" || fail 'runtime-busy; coordinate with Lead, never replace the lock'
[[ -z ${DOCKER_HOST:-} ]] || fail 'DOCKER_HOST override requires Lead inspection'
poc_context=$(docker context show) || fail 'Docker context unavailable'
poc_endpoint=$(docker context inspect "$poc_context" --format '{{(index .Endpoints "docker").Host}}') || fail 'Docker context inspect failed'
[[ "$poc_endpoint" == unix:///* ]] || fail 'only a local Unix Docker context is permitted'
project_ids(){ docker ps --all --quiet --no-trunc --filter "label=com.docker.compose.project=$POC_DEV_PROJECT" | sort; }
running_ids(){ docker ps --quiet --no-trunc --filter "label=com.docker.compose.project=$POC_DEV_PROJECT" | sort; }
verify_retained(){
  local rec=$1 current kind value template
  current=$(project_ids) || fail 'container inventory unavailable'
  [[ "$current" == "$(cat -- "$rec/containers.before.ids")" ]] || fail 'project container identities changed; preserve evidence'
  current=$(running_ids) || fail 'running-state inventory unavailable'
  [[ -z "$current" ]] || fail 'dev project still has running containers'
  for kind in volume network image; do
    template='{{.Id}}'
    [[ "$kind" != volume ]] || template='{{.Name}}'
    while IFS= read -r value; do
      [[ -n "$value" ]] || continue
      docker "$kind" inspect --format "$template" "$value" >/dev/null || fail 'a previously recorded resource is missing'
    done < "$rec/$kind.before.ids"
  done
  current=$(while IFS= read -r value; do
    [[ -n "$value" ]] || continue
    docker volume inspect --format '{{.Name}}|{{.CreatedAt}}|{{.Driver}}' "$value" || exit 1
  done < "$rec/volume.before.ids") || fail 'volume identity metadata unavailable'
  [[ "$current" == "$(cat -- "$rec/volume.before.meta")" ]] || fail 'volume identity metadata changed'
  [[ $(stat -Lc '%d:%i:%h' "/proc/$$/fd/$poc_fd") == "$(stat -c '%d:%i:%h' "$POC_CANONICAL_LOCK")" ]] || fail 'canonical lock changed'
}
if [[ "$poc_mode" == --verify-only ]]; then
  [[ -d "$poc_root" && ! -L "$poc_root/last-attempt.path" && -f "$poc_root/last-attempt.path" ]] || fail 'no recorded stop attempt'
  IFS= read -r poc_record < "$poc_root/last-attempt.path"
  [[ $(dirname -- "$poc_record") == "$poc_root" && -d "$poc_record" && ! -L "$poc_record" ]] || fail 'record path invalid'
  [[ -f "$poc_record/COMPLETED" ]] || fail 'last attempt did not complete; review its private record'
  verify_retained "$poc_record"
  printf 'OBSERVED: no running dev containers; all recorded project containers and referenced volumes/networks/images still exist.\nEvidence: %s\n' "$poc_record"
  exit 0
fi
mkdir -p -m 700 -- "$poc_root"
[[ $(stat -c '%u' "$poc_root") == "$UID" && $(stat -c '%a' "$poc_root") == 700 ]] || fail 'evidence root must be owner-only0700'
poc_record=$(mktemp -d "$poc_root/$(date -u +%Y%m%dT%H%M%SZ)-XXXXXX")
poc_pointer=$(mktemp "$poc_root/.pointer-XXXXXX")
printf '%s\n' "$poc_record" > "$poc_pointer"
mv -T -- "$poc_pointer" "$poc_root/last-attempt.path"
printf '%s\n' "$(date -u +%FT%TZ)" > "$poc_record/started_utc.txt"
sha256sum -- "$poc_source" > "$poc_record/script.sha256"
project_ids > "$poc_record/containers.before.ids"
[[ -s "$poc_record/containers.before.ids" ]] || fail 'dev project not found; absence is not proof of safe preservation'
running_ids > "$poc_record/running.before.ids"
: > "$poc_record/volume.before.ids"
: > "$poc_record/network.before.ids"
: > "$poc_record/image.before.ids"
while IFS= read -r poc_id; do
  [[ "$poc_id" =~ ^[0-9a-f]{64}$ ]] || fail 'unexpected container identity'
  poc_label=$(docker container inspect --format '{{index .Config.Labels "com.docker.compose.project"}}' "$poc_id") || fail 'container inspect failed'
  [[ "$poc_label" == "$POC_DEV_PROJECT" ]] || fail 'foreign project identity; nothing stopped'
  docker container inspect --format '{{range .Mounts}}{{if eq .Type "volume"}}{{println .Name}}{{end}}{{end}}' "$poc_id" >> "$poc_record/volume.before.ids"
  docker container inspect --format '{{range .NetworkSettings.Networks}}{{println .NetworkID}}{{end}}' "$poc_id" >> "$poc_record/network.before.ids"
  docker container inspect --format '{{.Image}}' "$poc_id" >> "$poc_record/image.before.ids"
done < "$poc_record/containers.before.ids"
for poc_kind in volume network image; do sort -u -o "$poc_record/$poc_kind.before.ids" "$poc_record/$poc_kind.before.ids"; done
while IFS= read -r poc_volume; do
  [[ -n "$poc_volume" ]] || continue
  docker volume inspect --format '{{.Name}}|{{.CreatedAt}}|{{.Driver}}' "$poc_volume"
done < "$poc_record/volume.before.ids" > "$poc_record/volume.before.meta"
poc_running=()
while IFS= read -r poc_id; do
  [[ -n "$poc_id" ]] || continue
  [[ "$poc_id" =~ ^[0-9a-f]{64}$ ]] || fail 'unexpected running container identity'
  grep -Fxq -- "$poc_id" "$poc_record/containers.before.ids" || fail 'running inventory changed'
  poc_label=$(docker container inspect --format '{{index .Config.Labels "com.docker.compose.project"}}' "$poc_id") || fail 'running inspect failed'
  [[ "$poc_label" == "$POC_DEV_PROJECT" ]] || fail 'running target ownership changed'
  poc_running+=("$poc_id")
done < "$poc_record/running.before.ids"
if (( ${#poc_running[@]} )); then
  printf '%s\0' docker stop --time 120 "${poc_running[@]}" > "$poc_record/stop.argv.nul"
  if docker stop --time 120 "${poc_running[@]}" > "$poc_record/stop.stdout.txt" 2> "$poc_record/stop.stderr.txt"; then :
  else poc_code=$?; printf 'REFUSED: STOP failed with exit=%s; preserve record %s\n' "$poc_code" "$poc_record" >&2; exit "$poc_code"; fi
else
  printf 'No running project container needed STOP.\n' > "$poc_record/stop.stdout.txt"
  : > "$poc_record/stop.stderr.txt"
fi
verify_retained "$poc_record"
printf '%s\n' "$(date -u +%FT%TZ)" > "$poc_record/ended_utc.txt"
printf 'FOUNDER_STOP_OBSERVED; NOT A POC TEST PASS; NO STAGE B GO\n' > "$poc_record/COMPLETED"
(cd "$poc_record" && sha256sum ./* > SHA256SUMS)
printf 'OBSERVED: dev project stopped. No recorded container, referenced volume, network or image was removed.\nEvidence: %s\n' "$poc_record"
