#!/usr/bin/env bash
# Read-only exact-state predicate. Sourcing this file never calls Docker.
# The complete bootstrap harness still requires separately admitted runtime use.
platform_assert_compose_ready() {
    local command_exit=$1 snapshot=$2
    shift 2
    local -a required=(postgres clickhouse kafka valkey core ui sensor-net)
    (( $# == 0 )) || required=("$@")
    [[ $command_exit == 0 && -n $snapshot ]] || return 1
    local -A seen=()
    local line separators service state health exit_code extra
    while IFS= read -r line; do
        separators=${line//[^|]/}
        [[ ${#separators} == 3 ]] || return 1
        IFS='|' read -r service state health exit_code extra <<< "$line"
        [[ $service =~ ^[a-z0-9][a-z0-9_-]*$ && $exit_code =~ ^[0-9]+$ ]] || return 1
        [[ ! ${seen[$service]+present} ]] || return 1
        seen[$service]="$state|$health|$exit_code"
        # Every present running service must be healthy; successful one-shots
        # may exit. Missing required services are checked separately below.
        if [[ $state == running ]]; then
            [[ $health == healthy && $exit_code == 0 ]] || return 1
        else
            [[ $state == exited && -z $health && $exit_code == 0 ]] || return 1
        fi
    done <<< "$snapshot"
    for service in "${required[@]}"; do
        [[ ${seen[$service]-} == 'running|healthy|0' ]] || return 1
    done
    [[ ${seen[clickhouse-migrate]-} == 'exited||0' ]]
}

platform_compose_readiness() {
    local snapshot command_exit
    if snapshot=$(docker compose ps --all --format '{{.Service}}|{{.State}}|{{.Health}}|{{.ExitCode}}'); then
        command_exit=0
    else
        command_exit=$?
    fi
    platform_assert_compose_ready "$command_exit" "$snapshot" "$@"
}
