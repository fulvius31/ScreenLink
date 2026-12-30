#!/bin/sh
# Test-only sshd ForceCommand. Keep the mock harnesses ahead of any real
# Codex/Claude/OpenCode install and run every app command through a plain POSIX
# shell. The app itself now launches through `exec /bin/sh -c`, so this shim must
# not source the developer's interactive rc files: the mock suite is about the
# protocol, while `--real` runs a second sshd with the account's real login shell
# and exercises PATH resolution for real.
set -eu

if [ -z "${SCREENLINK_E2E_MOCK_BIN:-}" ]; then
    echo "SCREENLINK_E2E_MOCK_BIN is not set" >&2
    exit 127
fi

export PATH="${SCREENLINK_E2E_MOCK_BIN}:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin"
# The app asks `$SHELL -l -i -c` for the login PATH. Point that at the stand-in
# login shell so the mock bin stays first and the mock run does not depend on
# the developer's zsh configuration.
export SHELL="$(dirname "$SCREENLINK_E2E_MOCK_BIN")/mock-login-shell"
exec sh -c "${SSH_ORIGINAL_COMMAND:-}"
