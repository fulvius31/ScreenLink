#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
E2E_DIR="$ROOT/tools/e2e"
RUN_REAL=0

usage() {
    cat <<'USAGE'
Usage: tools/e2e/run-local-e2e.sh [--real]

Starts a loopback-only OpenSSH server with mock Codex, Claude Code and OpenCode
harnesses, then runs the JVM E2E tests against it. --real additionally starts a
second sshd that uses the real harness binaries installed on this machine; the
real smoke tests tolerate expired credentials and verify the transport/protocol
wire path rather than a model answer.
USAGE
}

case "${1:-}" in
    --real) RUN_REAL=1 ;;
    -h|--help) usage; exit 0 ;;
    "") ;;
    *) usage >&2; exit 2 ;;
esac

for command in ssh-keygen python3; do
    command -v "$command" >/dev/null 2>&1 || {
        echo "missing required command: $command" >&2
        exit 1
    }
done

SSHD_BIN="${SSHD_BIN:-/usr/sbin/sshd}"
if [ ! -x "$SSHD_BIN" ]; then
    SSHD_BIN="$(command -v sshd || true)"
fi
[ -n "$SSHD_BIN" ] && [ -x "$SSHD_BIN" ] || {
    echo "OpenSSH sshd is required (set SSHD_BIN if it is not /usr/sbin/sshd)" >&2
    exit 1
}

JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-amd64}"
[ -x "$JAVA_HOME/bin/java" ] || {
    echo "JDK 17 is required; set JAVA_HOME (tried $JAVA_HOME)" >&2
    exit 1
}

TMP_ROOT="${TMPDIR:-/tmp}"
E="$(mktemp -d "$TMP_ROOT/screenlink-e2e.XXXXXX")"
SSHD_PID=""
REAL_SSHD_PID=""

cleanup() {
    set +e
    if [ -n "$REAL_SSHD_PID" ]; then
        kill "$REAL_SSHD_PID" 2>/dev/null
        wait "$REAL_SSHD_PID" 2>/dev/null
    fi
    if [ -n "$SSHD_PID" ]; then
        kill "$SSHD_PID" 2>/dev/null
        wait "$SSHD_PID" 2>/dev/null
    fi
    python3 - "$E" <<'PY'
import shutil
import sys
shutil.rmtree(sys.argv[1], ignore_errors=True)
PY
}
trap cleanup EXIT
trap 'exit 130' INT TERM

ssh-keygen -q -t ed25519 -N '' -f "$E/host_ed25519"
ssh-keygen -q -t ed25519 -N '' -f "$E/client_ed25519"
cp "$E/client_ed25519.pub" "$E/authorized_keys"
chmod 600 "$E/authorized_keys"

free_port() {
    python3 - <<'PY'
import socket
with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
    sock.bind(("127.0.0.1", 0))
    print(sock.getsockname()[1])
PY
}

MOCK_PORT="${SCREENLINK_E2E_SSH_PORT:-$(free_port)}"
REAL_PORT="${SCREENLINK_E2E_REAL_SSH_PORT:-$(free_port)}"
USER_NAME="$(id -un)"
HOME_DIR="$(getent passwd "$USER_NAME" 2>/dev/null | cut -d: -f6 || true)"
[ -n "$HOME_DIR" ] || HOME_DIR="${HOME:-/home/$USER_NAME}"
OPENCODE_BIN_DIR="${SCREENLINK_E2E_OPENCODE_BIN_DIR:-}"
if [ -z "$OPENCODE_BIN_DIR" ]; then
    if command -v opencode >/dev/null 2>&1; then
        OPENCODE_BIN_DIR="$(dirname "$(command -v opencode)")"
    elif [ -x "$HOME_DIR/.opencode/bin/opencode" ]; then
        OPENCODE_BIN_DIR="$HOME_DIR/.opencode/bin"
    elif [ -x "/tmp/opencode-install/node_modules/.bin/opencode" ]; then
        OPENCODE_BIN_DIR="/tmp/opencode-install/node_modules/.bin"
    fi
fi
# Keep the real sshd PATH deliberately minimal. The app must find the harnesses
# through the account's own login-shell PATH plus its common install locations;
# injecting .npm-global/.local/.opencode here would hide the zsh bug this suite
# is meant to catch.
REAL_PATH="/usr/local/bin:/usr/bin:/bin"
if [ -n "$OPENCODE_BIN_DIR" ] && [ -x "$OPENCODE_BIN_DIR/opencode" ]; then
    export SCREENLINK_E2E_REAL_OPENCODE=1
    OPENCODE_SMOKE="enabled ($OPENCODE_BIN_DIR)"
else
    export SCREENLINK_E2E_REAL_OPENCODE=0
    OPENCODE_SMOKE="skipped (opencode binary not found)"
fi

cat > "$E/sshd_mock_config" <<EOF
Port $MOCK_PORT
ListenAddress 127.0.0.1
HostKey $E/host_ed25519
PidFile $E/sshd_mock.pid
AuthorizedKeysFile $E/authorized_keys
PubkeyAuthentication yes
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin no
UsePAM no
StrictModes no
AllowUsers $USER_NAME
ForceCommand $E2E_DIR/force-command.sh
PermitTTY no
LogLevel VERBOSE
SetEnv SCREENLINK_E2E_MOCK_BIN=$E2E_DIR/mock-bin SCREENLINK_E2E_STATE_DIR=$E
Subsystem sftp internal-sftp
EOF

cat > "$E/sshd_real_config" <<EOF
Port $REAL_PORT
ListenAddress 127.0.0.1
HostKey $E/host_ed25519
PidFile $E/sshd_real.pid
AuthorizedKeysFile $E/authorized_keys
PubkeyAuthentication yes
PasswordAuthentication no
KbdInteractiveAuthentication no
PermitRootLogin no
UsePAM no
StrictModes no
AllowUsers $USER_NAME
SetEnv PATH=$REAL_PATH
LogLevel VERBOSE
Subsystem sftp internal-sftp
EOF

wait_for_port() {
    python3 - "$1" <<'PY'
import socket
import sys
with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
    sock.settimeout(0.2)
    try:
        sock.connect(("127.0.0.1", int(sys.argv[1])))
    except OSError:
        sys.exit(1)
PY
}

wait_for_sshd() {
    local port="$1"
    local log="$2"
    local i
    for i in $(seq 1 100); do
        if wait_for_port "$port"; then
            return 0
        fi
        sleep 0.1
    done
    echo "sshd did not listen on 127.0.0.1:$port; log follows:" >&2
    cat "$log" >&2 || true
    return 1
}

"$SSHD_BIN" -D -f "$E/sshd_mock_config" -E "$E/sshd_mock.log" &
SSHD_PID=$!
wait_for_sshd "$MOCK_PORT" "$E/sshd_mock.log"

if [ "$RUN_REAL" -eq 1 ]; then
    "$SSHD_BIN" -D -f "$E/sshd_real_config" -E "$E/sshd_real.log" &
    REAL_SSHD_PID=$!
    wait_for_sshd "$REAL_PORT" "$E/sshd_real.log"
fi

export JAVA_HOME
export SCREENLINK_E2E_SSH_KEY="$E/client_ed25519"
export SCREENLINK_E2E_SSH_HOST=127.0.0.1
export SCREENLINK_E2E_SSH_PORT="$MOCK_PORT"
export SCREENLINK_E2E_SSH_USER="$USER_NAME"
export SCREENLINK_E2E_STATE_DIR="$E"
export SCREENLINK_E2E_WORKSPACE="$ROOT"

FILTERS=(--tests 'com.sangiorgisrl.screenlink.agent.AgentHarnessEndToEndTest')
if [ "$RUN_REAL" -eq 1 ]; then
    export SCREENLINK_E2E_REAL_SSH_PORT="$REAL_PORT"
    FILTERS+=(--tests 'com.sangiorgisrl.screenlink.agent.AgentHarnessRealSmokeTest')
fi

echo "Mock harness SSH: 127.0.0.1:$MOCK_PORT"
if [ "$RUN_REAL" -eq 1 ]; then
    echo "Real harness SSH: 127.0.0.1:$REAL_PORT"
    echo "Real OpenCode smoke: $OPENCODE_SMOKE"
fi
echo "Running JVM end-to-end tests..."

cd "$ROOT"
./gradlew :app:testDebugUnitTest \
    "${FILTERS[@]}" \
    --rerun-tasks \
    --console=plain

echo "Local end-to-end tests passed."
