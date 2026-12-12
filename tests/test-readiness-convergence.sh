#!/usr/bin/env bash
# WP-A0b regression (POC / NOT_CERTIFIED; author family: Claude). Pure shell, no Docker, no network.
# Sources tests/run-all-tests.sh (which returns before any side effect when sourced) and drives
# compose_unhealthy_services with a fake `docker`.
set -u
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
# shellcheck disable=SC1091
source "${ROOT}/tests/run-all-tests.sh" || { echo "FAIL: could not source run-all-tests.sh"; exit 1; }
type compose_unhealthy_services >/dev/null 2>&1 || { echo "FAIL: compose_unhealthy_services missing"; exit 1; }
FAKE_OUT=""; FAKE_RC=0
docker() { [ "$1 $2" = "compose ps" ] || return 99; printf '%s' "${FAKE_OUT}"; return "${FAKE_RC}"; }
fail=0
check() { # name, expected-substring-or-EMPTY, actual
  if [ "$2" = "EMPTY" ]; then [ -z "$3" ] && echo "PASS: $1" || { echo "FAIL: $1 -> '$3'"; fail=1; }
  else case "$3" in *"$2"*) echo "PASS: $1";; *) echo "FAIL: $1 -> '$3' (want $2)"; fail=1;; esac; fi; }
HEALTHY=$'postgres:healthy\nclickhouse:healthy\nkafka:healthy\nvalkey:healthy\ncore:healthy\nui:healthy\nsensor-net:healthy\nsensor-infra:healthy\nanalytics:healthy'
FAKE_RC=0; FAKE_OUT="$HEALTHY"; check "all required services healthy -> empty" EMPTY "$(compose_unhealthy_services)"
FAKE_OUT=$(printf '%s\n' "$HEALTHY" | grep -v '^sensor-infra:'); check "missing required service is reported" MISSING_OR_UNHEALTHY:sensor-infra "$(compose_unhealthy_services)"
FAKE_RC=0; FAKE_OUT=$'core:healthy\nkafka:unhealthy';          check "unhealthy is reported"           kafka:unhealthy "$(compose_unhealthy_services)"
FAKE_RC=0; FAKE_OUT=$'core:healthy\nui:starting';              check "starting is reported"            ui:starting "$(compose_unhealthy_services)"
FAKE_RC=0; FAKE_OUT=$'core:healthy\nsensor:';                  check "no healthcheck is reported"      sensor: "$(compose_unhealthy_services)"
FAKE_RC=0; FAKE_OUT=""; check "empty output exit0 is NOT healthy" MISSING_OR_UNHEALTHY:core "$(compose_unhealthy_services)"
FAKE_RC=1; FAKE_OUT=$'core:healthy';                           check "failed ps is NOT healthy"        COMPOSE_STATUS_UNAVAILABLE "$(compose_unhealthy_services)"
exit "${fail}"
