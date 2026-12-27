#!/usr/bin/env bash
# READ-ONLY host/Docker procedure. Preparation is not the actual Stage B gate-d record.
set -euo pipefail
[[ $# == 0 ]] || { printf 'REFUSED: no arguments accepted\n' >&2; exit 2; }
[[ -z ${DOCKER_HOST:-} ]] || { printf 'REFUSED: Docker host override\n' >&2; exit 2; }
poc_context=$(docker context show)
poc_endpoint=$(docker context inspect "$poc_context" --format '{{(index .Endpoints "docker").Host}}')
[[ "$poc_endpoint" == unix:///* ]] || { printf 'REFUSED: nonlocal Docker context\n' >&2; exit 2; }
printf 'record_kind=STAGE_B_RESOURCE_SNAPSHOT\nstarted_utc=%s\nhostname=%s\n' "$(date -u +%FT%TZ)" "$(hostname)"
printf 'online_logical_cpus=%s\n' "$(getconf _NPROCESSORS_ONLN)"
printf 'MEMINFO_BEGIN\n'
awk '/^(MemTotal|MemAvailable|SwapTotal|SwapFree):/ {print}' /proc/meminfo
printf 'MEMINFO_END\nLOADAVG_BEGIN\n'
cat /proc/loadavg
printf 'LOADAVG_END\nCPU_TICKS_BEGIN\n'
for poc_sample in 1 2 3 4 5 6 7; do
  printf '%s ' "$(date -u +%FT%TZ)"
  awk '/^cpu / {print}' /proc/stat
  (( poc_sample == 7 )) || sleep 5
done
printf 'CPU_TICKS_END\nDISK_BEGIN\n'
df -B1 -- /home/gagan/amrudai-poc
poc_docker_root=$(docker info --format '{{.DockerRootDir}}')
if [[ -d "$poc_docker_root" ]]; then df -B1 -- "$poc_docker_root"; else printf 'docker_root_disk=NOT_RUN_NOT_HOST_VISIBLE\n'; fi
printf 'DISK_END\nDOCKER_SYSTEM_DF_BEGIN\n'
docker system df
printf 'DOCKER_SYSTEM_DF_END\n'
poc_all=$(docker ps --all --quiet --filter label=com.docker.compose.project=amrudai-dev-20261201-lr02)
poc_running=$(docker ps --quiet --filter label=com.docker.compose.project=amrudai-dev-20261201-lr02)
printf 'dev_container_count=%s\n' "$(printf '%s\n' "$poc_all" | awk 'NF{n++}END{print n+0}')"
printf 'dev_running_container_count=%s\n' "$(printf '%s\n' "$poc_running" | awk 'NF{n++}END{print n+0}')"
printf 'PROCESS_NAMES_ONLY_BEGIN\n'
ps -eo pid,comm,pcpu,pmem --sort=-pcpu | sed -n '1,16p'
printf 'PROCESS_NAMES_ONLY_END\nIO_PRESSURE_BEGIN\n'
if [[ -r /proc/pressure/io ]]; then cat /proc/pressure/io; else printf 'NOT_RUN_UNAVAILABLE\n'; fi
printf 'IO_PRESSURE_END\nended_utc=%s\n' "$(date -u +%FT%TZ)"
printf 'admission_decision=NOT_GRANTED_BY_SNAPSHOT\n'
