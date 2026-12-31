#!/usr/bin/env bash
# Bounded unauthenticated Docker pull. Three attempts, sleeps 5s then 10s.
# A local image is used as-is so a later registry check cannot fail a present image.
platform_docker_pull_retry() {
    local image="$1"
    local attempt=1
    local delay=5
    if docker image inspect "$image" >/dev/null 2>&1; then
        return 0
    fi
    while :; do
        if docker pull "$image"; then
            return 0
        fi
        if (( attempt >= 3 )); then
            echo "docker pull ${image} failed after 3 attempts" >&2
            return 1
        fi
        echo "docker pull ${image} attempt ${attempt} failed; retrying in ${delay}s" >&2
        sleep "$delay"
        delay=$((delay * 2))
        attempt=$((attempt + 1))
    done
}
