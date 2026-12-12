#!/usr/bin/env bash
# ==============================================================================
# Platform Control CLI Wrapper
# ==============================================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
ROOT_DIR="$(cd "${SCRIPT_DIR}/.." && pwd)"

cd "${ROOT_DIR}"

COMMAND="${1:-help}"
shift || true

# Runtime commands participate in an already supervised campaign, never a nested lock.
# Ordinary read-only commands retain their original behavior.
if [[ $COMMAND == runtime ]]; then
    exec python3 "$SCRIPT_DIR/runtime_owner.py" "$@"
fi
case "$COMMAND" in
    certs|dev-build|dev-up|dev-down|dev-restart|test-unit|test-integration|test|dev-reset)
        python3 "$SCRIPT_DIR/runtime_owner.py" --check-context --root "$ROOT_DIR"
        # Keep Make/.env overrides from changing the admitted project/Compose binding.
        set -- "$@" "COMPOSE_PROJECT_NAME=$COMPOSE_PROJECT_NAME" "COMPOSE_FILE=$COMPOSE_FILE"
        ;;
esac

case "${COMMAND}" in
    help)
        make help
        ;;
    doctor)
        make doctor
        ;;
    certs)
        make certs
        ;;
    dev-build)
        make dev-build "$@"
        ;;
    dev-up)
        make dev-up "$@"
        ;;
    dev-down)
        make dev-down "$@"
        ;;
    dev-restart)
        make dev-restart "$@"
        ;;
    dev-status)
        make dev-status "$@"
        ;;
    dev-logs)
        make dev-logs "$@"
        ;;
    test-unit)
        make test-unit "$@"
        ;;
    test-integration)
        make test-integration "$@"
        ;;
    test)
        make test "$@"
        ;;
    clean)
        make clean "$@"
        ;;
    dev-reset)
        make dev-reset "$@"
        ;;
    *)
        echo "Unknown command: ${COMMAND}"
        echo "Run './scripts/platform.sh help' for available commands."
        exit 1
        ;;
esac
