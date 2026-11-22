#!/bin/sh
# Test-only sshd ForceCommand. Keep the mock harnesses ahead of any real
# Codex/Claude/OpenCode install and avoid sourcing the login profile for the
# app's `sh -lc` binary probes.
set -eu

if [ -z "${SCREENLINK_E2E_MOCK_BIN:-}" ]; then
    echo "SCREENLINK_E2E_MOCK_BIN is not set" >&2
    exit 127
fi

export PATH="${SCREENLINK_E2E_MOCK_BIN}:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
cmd="${SSH_ORIGINAL_COMMAND:-}"
case "$cmd" in
    "sh -lc "*)
        inner="${cmd#sh -lc }"
        case "$inner" in
            \'*\')
                inner="${inner#\'}"
                inner="${inner%\'}"
                ;;
        esac
        exec sh -c "$inner"
        ;;
    *)
        exec sh -c "$cmd"
        ;;
esac
