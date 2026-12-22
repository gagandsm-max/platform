#!/usr/bin/env bash
# POC / NOT_CERTIFIED: source-bound regression of the two readiness filters.
# No Docker, no eval. The same test must fail on the old production filter.
set -u
root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
target="$root/tests/run-all-tests.sh"
sample=$'core:healthy\nkafka:unhealthy\nui:starting\nsensor:'
fail=0
# WP-A0b factored both call sites into a helper. Exercise the actual helper
# when present; retain the original filter regression for earlier revisions.
if grep -q '^compose_unhealthy_services() {' "$target"; then
  source "$target" || exit 1
  type compose_unhealthy_services >/dev/null 2>&1 || exit 1
  count=$(grep -Fc 'UNHEALTHY=$(compose_unhealthy_services)' "$target" || true)
  if [ "$count" -ne 2 ]; then
    echo "FAIL: expected exactly two production helper call sites, got $count"
    exit 1
  fi
  docker() { [ "$1 $2" = "compose ps" ] || return 99; printf '%s\n' "$sample"; }
  out=$(compose_unhealthy_services)
  for want in 'kafka:unhealthy' 'ui:starting' 'sensor:'; do
    printf '%s\n' "$out" | grep -Fxq "$want" || { echo "FAIL: helper lost $want"; fail=1; }
  done
  if printf '%s\n' "$out" | grep -Fxq 'core:healthy'; then
    echo "FAIL: helper kept core:healthy"
    fail=1
  fi
  if [ "$fail" -eq 0 ]; then
    echo 'PASS: both readiness call sites use the exercised helper'
  else
    exit 1
  fi
  exit 0
fi
count=0
while IFS= read -r line; do
  count=$((count + 1))
  case "$line" in
    *"grep -v 'healthy' || true)"*)
      out=$(printf '%s\n' "$sample" | grep -v 'healthy' || true)
      ;;
    *"grep -Ev ':healthy$' || true)"*)
      out=$(printf '%s\n' "$sample" | grep -Ev ':healthy$' || true)
      ;;
    *)
      echo "FAIL: unrecognized readiness filter; review this regression"
      fail=1
      continue
      ;;
  esac
  for want in 'kafka:unhealthy' 'ui:starting' 'sensor:'; do
    printf '%s\n' "$out" | grep -Fxq "$want" || { echo "FAIL: filter $count lost $want"; fail=1; }
  done
  if printf '%s\n' "$out" | grep -Fxq 'core:healthy'; then
    echo "FAIL: filter $count kept core:healthy"
    fail=1
  fi
done < <(grep -E '^[[:space:]]*UNHEALTHY=\$\(docker compose ps ' "$target")
if [ "$count" -ne 2 ]; then
  echo "FAIL: expected exactly two production readiness filter call sites, got $count"
  fail=1
fi
if [ "$fail" -eq 0 ]; then
  echo 'PASS: both readiness filters distinguish healthy from unhealthy'
else
  exit 1
fi
