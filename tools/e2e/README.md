# Local SSH harness end-to-end tests

This directory contains the opt-in JVM E2E harnesses. They exercise the same
production transports the Android app uses:

- **Codex** over an SSH exec channel speaking `codex app-server` JSON-RPC/JSONL.
- **Claude Code** over an SSH exec channel speaking print-mode stream-json and
  the SDK stdio permission/question channel.
- **OpenCode** over an SSH local port forward to a private loopback server, using
  the v2 HTTP API and SSE stream.

The tests are intentionally not part of the default CI gate. They require a
local OpenSSH server and a private key; when those are absent, JUnit skips them.

## Run it

From the repository root:

```bash
./tools/e2e/run-local-e2e.sh
```

The script:

1. creates an isolated temporary directory,
2. generates a host key, client key and `authorized_keys`,
3. starts a loopback-only `sshd` with a test-only `ForceCommand` that puts the
   mock harness binaries first in `PATH`,
4. exports the E2E environment,
5. runs the JVM tests with `--rerun-tasks`, and
6. kills sshd and removes the temporary directory on exit.

The script never binds sshd to a LAN address and never changes the system sshd
configuration.

To also smoke-test the real harness binaries installed on this machine:

```bash
./tools/e2e/run-local-e2e.sh --real
```

The real smoke tests verify initialization and the exec channel for Codex and
Claude, a full Claude turn wire path, and, when an OpenCode binary is available,
real `opencode serve` startup, session creation and SSE readiness. Expired
credentials are treated as a valid smoke result: the test accepts a
harness-reported auth failure as long as the protocol produced a terminal
result. A real OpenCode model turn is not attempted because provider
authentication is machine-specific.

The script looks for OpenCode in this order: `SCREENLINK_E2E_OPENCODE_BIN_DIR`,
`command -v opencode`, `~/.opencode/bin/opencode`, then
`/tmp/opencode-install/node_modules/.bin/opencode`. A normal OpenCode install in
`~/.opencode/bin` is therefore picked up without extra configuration.

The `--real` sshd deliberately exposes a minimal `PATH` (`/usr/local/bin:/usr/bin:/bin`).
The app must find the harnesses through the account's own login-shell PATH and its
common install locations; injecting `.npm-global`, `.local` or `.opencode` into
sshd would hide the zsh resolution bug this suite exists to catch. The mock sshd
uses a stand-in login shell (`mock-login-shell`) so its mock bin stays first,
while `--real` runs the account's real shell (zsh included).

To install OpenCode under the usual location:

```bash
npm install --prefix /tmp/opencode-install opencode-ai
```

Set `SCREENLINK_E2E_OPENCODE_BIN_DIR` to a directory containing `opencode` if
it is installed elsewhere.

## Environment overrides

| Variable | Default | Purpose |
|---|---|---|
| `SSHD_BIN` | `/usr/sbin/sshd` | Path to the OpenSSH daemon |
| `JAVA_HOME` | `/usr/lib/jvm/java-17-openjdk-amd64` | JDK 17 used by Gradle |
| `SCREENLINK_E2E_SSH_PORT` | free loopback port | Mock harness sshd port |
| `SCREENLINK_E2E_REAL_SSH_PORT` | free loopback port | Real harness sshd port with `--real` |
| `SCREENLINK_E2E_OPENCODE_BIN_DIR` | `/tmp/opencode-install/node_modules/.bin` | Directory containing a real OpenCode binary |

The tests also accept the exported `SCREENLINK_E2E_SSH_KEY`,
`SCREENLINK_E2E_SSH_HOST`, `SCREENLINK_E2E_SSH_USER`,
`SCREENLINK_E2E_STATE_DIR` and `SCREENLINK_E2E_WORKSPACE` variables, so they can
be pointed at an existing test server without this script.

## What the mocks cover

- Codex: session start, streamed assistant delta, command approval, approval
  response and turn completion.
- Claude Code: SDK initialize, permission request with a concrete
  session-scoped rule, structured `AskUserQuestion`, typed answer round-trip and
  turn result.
- OpenCode v2: session start, hydrated pending permission/form, live form,
  unsupported form auto-cancel, typed form answer, form cancel, permission reply,
  streamed text/turn completion and reconnect hydration that must not resurrect
  settled approvals.

The mock state files are written under `SCREENLINK_E2E_STATE_DIR`; the tests
inspect them to prove the exact payloads sent back over SSH.

The mocks also answer the probes the app's **Check server** runs: `--version`,
`login status` / `auth status`, and `opencode serve --help`, so harness
detection can be exercised against them as well as the protocol paths.
