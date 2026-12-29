#!/usr/bin/env bash
# Read-only live progress watcher for isolated poc-lab runs (macOS & Linux compatible, no watch dependency).
set -euo pipefail

PROJECT_NAME="poc-lab"
LOG_DIR="${POC_LAB_LOG_DIR:-${HOME}/poc-lab-logs}"
POLL_SECONDS="${POC_LAB_WATCH_INTERVAL:-5}"
ONCE=0

while (( $# > 0 )); do
  case "$1" in
    --once) ONCE=1; shift ;;
    --help|-h)
      cat <<'EOF'
Usage: tests/poc_lab_isolated/watch_lab.sh [--once] [--help]

Read-only live monitor for isolated poc-lab runs (compatible with macOS & Linux).
Every 5 seconds: clears screen and prints poc-lab container statuses, last 20 lines
of the newest ~/poc-lab-logs/smoke-*.log (redacted), and elapsed time.
Exits with "LAB RUN FINISHED" once the log records the final SMOKE DONE banner.
EOF
      exit 0
      ;;
    *)
      echo "ERROR: unknown argument: $1" >&2
      exit 2
      ;;
  esac
done

redact_stream() {
  if command -v python3 >/dev/null 2>&1; then
    python3 -B -c '
import os, re, socket, sys

text = sys.stdin.read()
home = os.environ.get("HOME", "")
host = ""
try:
    host = socket.gethostname().split(".")[0]
except Exception:
    pass
user = os.environ.get("USER", "")

if home and home not in ("/", "/root"):
    text = text.replace(home, "~")
text = re.sub(r"/(?:home|Users)/[A-Za-z0-9._-]+", lambda m: "/home/[REDACTED_USER]" if m.group(0).startswith("/home/") else "/Users/[REDACTED_USER]", text)
if host and host not in ("localhost", "poc-lab"):
    text = re.sub(r"\b" + re.escape(host) + r"\b", "[REDACTED_HOST]", text)
if user and user not in ("root", "platform"):
    text = re.sub(r"\b" + re.escape(user) + r"\b", "[REDACTED_USER]", text)

text = re.sub(r"(?i)(Authorization:[ \t]*(?:Bearer|Basic)[ \t]+)[^\s]+", r"\1[REDACTED]", text)
text = re.sub(r"eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}", "[REDACTED_JWT]", text)
text = re.sub(
    r"(?i)((?:password|passwd|secret|token|auth_key|privacy_key|community|POC_LAB_[A-Z_]*PASSWORD)[ \t]*[:=][ \t]*[\"\x27]?)[^\s\"\x27,}]+",
    r"\1[REDACTED]",
    text,
)
text = re.sub(
    r"-----BEGIN [A-Z ]*PRIVATE KEY-----.*?-----END [A-Z ]*PRIVATE KEY-----",
    "[REDACTED_PRIVATE_KEY]",
    text,
    flags=re.DOTALL,
)
text = re.sub(r"\b(?:[0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}\b", "[REDACTED_MAC]", text)
text = re.sub(r"\b(?:10\.\d{1,3}|172\.(?:1[6-9]|2\d|3[01])|192\.168)\.\d{1,3}\.\d{1,3}\b", "[REDACTED_IP]", text)
sys.stdout.write(text)
'
  else
    sed -E \
      -e 's/eyJ[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}\.[A-Za-z0-9_-]{8,}/[REDACTED_JWT]/g' \
      -e 's/([Pp][Aa][Ss][Ss][Ww][Oo][Rr][Dd]|[Ss][Ee][Cc][Rr][Ee][Tt]|[Tt][Oo][Kk][Ee][Nn]|[Cc][Oo][Mm][Mm][Uu][Nn][Ii][Tt][Yy])[[:space:]]*[:=][[:space:]]*[^[:space:]]+/\1=[REDACTED]/g' \
      -e 's/\/home\/[^/[:space:]]+/\/home\/[REDACTED_USER]/g' \
      -e 's/\/Users\/[^/[:space:]]+/\/Users\/[REDACTED_USER]/g' \
      -e 's/([0-9a-fA-F]{2}[:-]){5}[0-9a-fA-F]{2}/[REDACTED_MAC]/g' \
      -e 's/10\.[0-9]{1,3}\.[0-9]{1,3}\.[0-9]{1,3}/[REDACTED_IP]/g' \
      -e 's/172\.(1[6-9]|2[0-9]|3[01])\.[0-9]{1,3}\.[0-9]{1,3}/[REDACTED_IP]/g' \
      -e 's/192\.168\.[0-9]{1,3}\.[0-9]{1,3}/[REDACTED_IP]/g'
  fi
}

find_newest_log() {
  # ls -1t works identically on macOS BSD ls and Linux GNU ls.
  ls -1t "${LOG_DIR}"/smoke-*.log 2>/dev/null | head -n 1 || true
}

clear_screen() {
  if [[ "${POC_LAB_WATCH_NO_CLEAR:-0}" == "1" ]]; then
    return 0
  fi
  if command -v clear >/dev/null 2>&1 && [[ -t 1 ]]; then
    clear 2>/dev/null || printf '\033[2J\033[H'
  else
    printf '\033[2J\033[H'
  fi
}

start_epoch="$(date +%s)"

while true; do
  now_epoch="$(date +%s)"
  elapsed=$(( now_epoch - start_epoch ))
  elapsed_fmt="$(printf '%02d:%02d:%02d' $((elapsed / 3600)) $(((elapsed % 3600) / 60)) $((elapsed % 60)))"
  newest_log="$(find_newest_log)"

  clear_screen
  printf '=== POC-LAB WATCH (project=%s | elapsed=%s | interval=%ss) ===\n' "$PROJECT_NAME" "$elapsed_fmt" "$POLL_SECONDS"
  printf '\n[a] poc-lab containers (name | status):\n'
  if command -v docker >/dev/null 2>&1; then
    containers="$(docker ps -a --filter "label=com.docker.compose.project=${PROJECT_NAME}" --format '{{.Names}}\t{{.Status}}' 2>/dev/null | redact_stream || true)"
    if [[ -n "$containers" ]]; then
      printf '%s\n' "$containers"
    else
      printf '(no poc-lab containers found)\n'
    fi
  else
    printf '(docker CLI unavailable)\n'
  fi

  printf '\n[b] Newest smoke log tail (last 20 lines, redacted):\n'
  finished=0
  if [[ -n "$newest_log" && -f "$newest_log" ]]; then
    printf 'Log file: %s\n' "$(basename "$newest_log")"
    tail -n 20 "$newest_log" 2>/dev/null | redact_stream || true
    if grep -qE '^SMOKE DONE pass=[0-9]+ fail=[0-9]+ log=' "$newest_log" 2>/dev/null; then
      finished=1
    fi
  else
    printf '(waiting for %s/smoke-*.log)\n' "~/poc-lab-logs"
  fi

  if (( finished == 1 )); then
    printf '\n========================================\n'
    printf 'LAB RUN FINISHED\n'
    printf '========================================\n'
    exit 0
  fi

  if (( ONCE == 1 )); then
    exit 0
  fi
  sleep "$POLL_SECONDS"
done
