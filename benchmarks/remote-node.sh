#!/usr/bin/env bash
# For a dedicated Compose benchmark cluster. Uses the default project name in compose.yaml.
set -euo pipefail
: "${CACHE_SSH_HOST:?Set CACHE_SSH_HOST to the dedicated cache host}"
case ${1:-} in
    stop) operation=stop ;;
    restore) operation=start ;;
    *) exit 2 ;;
esac
ssh -o BatchMode=yes -- "$CACHE_SSH_HOST" "docker $operation replicated-build-cache-node-a-1" >/dev/null
