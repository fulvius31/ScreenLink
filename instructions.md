# ScreenLink development instructions

This file is the working agreement for changes to ScreenLink. Read it before touching the
agent transports, SSH layer, transfer code, or release configuration.

## Start here

Read, in order:

1. `README.md` - product behavior, architecture, privacy promises, build and verification.
2. `app/src/main/java/com/sangiorgisrl/screenlink/agent/` - the native harness adapters and
   normalized event/timeline model.
3. `app/src/main/java/com/sangiorgisrl/screenlink/session/AgentSessionService.kt` - the
   foreground service and runner that own live transports.
4. `app/src/main/java/com/sangiorgisrl/screenlink/ui/screens/AgentChatScreen.kt` and
   `ui/viewmodel/AgentChatViewModel.kt` - the native Compose transcript, approvals and forms.
5. `tools/e2e/README.md` - the local SSH end-to-end harness setup.

Do not rewrite `review.md`. It is an external review artifact and is intentionally not part
of the product. Treat `progress.md`, `ADVERSARIAL_REVIEW.md` and `PLAY_STORE_POLICY_REVIEW.md`
as historical review documents unless the task explicitly asks for them to be updated.

## Environment

Use JDK 17. The Gradle/Kotlin build fails on newer JDKs in this repository:

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
```

The Android SDK is configured by `local.properties` (`sdk.dir`). Never commit
`local.properties`, build outputs, keystores, generated APKs, or private credentials.

Useful commands:

```bash
./gradlew :app:testDebugUnitTest
./gradlew :app:lint
./gradlew :app:assembleDebug
./gradlew :app:assembleRelease
```

Full gate before considering work complete:

```bash
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64 ./gradlew \
  :app:testDebugUnitTest :app:lint :app:assembleRelease :app:assembleDebug
```

The normal gate runs 917 JVM tests and skips 6 opt-in E2E tests unless the E2E environment is
configured. Keep the README badge and test-count line in sync if the count changes.

## Native agent harnesses

ScreenLink drives coding agents through their machine protocols. It does **not** open a PTY,
scrape terminal output, or use GNU Screen for agent sessions.

- **Codex**: `codex app-server` over an SSH exec channel. The wire protocol is JSON-RPC 2.0
  over newline-delimited JSON. Streaming deltas, tool output, approvals, structured
  `request_user_input` questions and turn completion are normalized into `AgentEvent`s.
- **Claude Code**: `claude -p --input-format stream-json --output-format stream-json --verbose
  --include-partial-messages --replay-user-messages --permission-prompt-tool=stdio`.
  User messages and control responses are written as JSONL to stdin. Permissions and
  `AskUserQuestion` are handled through the SDK control protocol.
- **OpenCode**: a private `opencode serve` process bound to remote loopback, reached through
  an SSH local port forward. The app talks HTTP v1/v2 and consumes SSE. OpenCode v2 forms
  support strings, numbers, integers, booleans, multiselects, external auth links,
  conditional visibility and typed replies.

The normalized event stream is the contract between transports, persistence and UI. The
timeline reducer (`AgentTimeline`) is pure and JVM-testable. Do not add harness-specific
branches to the Compose transcript; put protocol differences in the adapter or protocol
object and normalize them.

### Approval and input rules

- Approvals are explicit: allow once, allow for session, deny.
- Fail closed when a request cannot be represented safely.
- Claude `AskUserQuestion` answers must preserve the question text mapping expected by the SDK.
- Claude interactive tools or dialogs that cannot be rendered must be denied, not left parked.
- Codex MCP elicitation is declined. Claude MCP elicitation is declined.
- OpenCode forms that cannot be parsed safely must be cancelled asynchronously with a
  localized transcript notice. Do not leave the remote turn parked.
- `allowSession` must be false unless the harness supplied a concrete session-scoped rule or
  saveable OpenCode resource. Never invent a user-wide permission.
- A form answer must be sent before the local UI records it as resolved. A failed write leaves
  the card pending for retry.
- Settled approvals/forms must not be resurrected by reconnect hydration. OpenCode has an
  explicit resolved-id filter for this race.

### Reconnect and persistence

- Session metadata and append-only JSONL transcripts survive process death.
- Live transports are owned by `AgentSessionService`, not by a screen or view model.
- Reconnect uses the persisted remote identity where the harness supports it: Codex thread id,
  Claude session id, OpenCode session id.
- Reconnect hydration must load pending permissions/forms and must not re-open settled cards.
- Transcripts rotate at 8 MB, cap events at 120k characters, cap the rendered timeline at
  4000 entries and keep a 1M-character ordinary-transcript budget. Pending approvals are
  preserved within those bounds.
- Do not reduce these caps without a deliberate memory-safety rationale and tests.

## Security invariants

These are product promises, not optional hardening:

- SSH host keys are trusted on first use and pinned. A changed key fails during the handshake
  before credentials leave the device. Use `SshConnector`/`PinnedHostKeyRepository`; do not
  add another SSH connection path.
- Keep `SshAlgorithmPolicy` modern: SHA-2 MACs only, AEAD/CTR ciphers only, modern host-key
  and public-key algorithms only. Do not add `ssh-rsa`, SHA-1 KEX, CBC or 3DES.
- Android Keystore encryption protects passwords and private keys at rest. Never write private
  keys to disk, logs or the clipboard.
- OpenCode uses a random per-session password. Write it to a remote `0600` file over stdin,
  source it into the server process, and remove it immediately. Never put the password on the
  command line or in logs.
- Cleartext HTTP is allowed only for `127.0.0.1`/`localhost` through the SSH forward.
- Sanitize display text, but preserve machine values (form keys, option values, conditions,
  defaults, session ids) exactly and bound them. Do not run client-side regex for OpenCode
  patterns; the server is authoritative and client-side evaluation is a ReDoS risk.
- Bound remote input and output so a hostile harness cannot OOM the phone.
- Agent output is rendered as text in Compose, never as ANSI/OSC/DCS/APC terminal control.

## SSH and process lifecycle

- `SshClient` creates one `JSch` instance per connection so identities cannot leak between
  connections. Do not share a JSch identity repository across connections.
- Keep the SSH keepalive policy (15 s read timeout, four tolerated misses) unless the task
  explicitly changes it with tests.
- `openExecChannel` for agents must use `pty = false`.
- OpenCode must not be launched with `exec` directly. Use the supervising shell in
  `AgentCommandBuilder.openCodeServer` and the pid-file cleanup in
  `OpenCodeServerProcess.Handle.close()`. OpenSSH does not reliably deliver SIGHUP to a remote
  child when an exec channel closes; relying on channel closure alone leaks the private server.
- Harness binary resolution uses `sh -lc` plus common npm/nvm/Volta/Bun/pnpm/Homebrew and
  user-local paths appended to the inherited PATH. Appended paths must not shadow the test
  mock bin. Launch the resolved absolute path; do not assume a bare binary name is on PATH.

## Testing rules

- JVM unit tests use JUnit 5 only. Do not add JUnit 4 or Robolectric to the JVM suite.
- Pure protocol, timeline, validation, policy and formatting logic must have JVM tests.
- E2E tests are opt-in and must skip cleanly when their environment is absent:
  - `AgentHarnessEndToEndTest` - stateful mocks over real SSH.
  - `AgentHarnessRealSmokeTest` - real Codex, Claude and (when available) OpenCode.
- Test methods returning `Unit` should declare `: Unit` explicitly. A Kotlin test method whose
  inferred JVM return type becomes boxed `kotlin.Unit` is not discovered by JUnit 5.
- SSE/event collectors launched inside a `withTimeout` scope must be cancelled before the
  scope can finish, or the test will wait for the long-lived collector.
- Do not weaken production behavior to make a mock pass. Keep mocks faithful to the documented
  protocol and assert the exact payloads sent back over SSH where practical.

Run local E2E:

```bash
./tools/e2e/run-local-e2e.sh
./tools/e2e/run-local-e2e.sh --real
```

The script creates temporary keys and a loopback-only sshd, then cleans up. `--real` uses the
real Codex/Claude binaries and, if `opencode` is available under
`/tmp/opencode-install/node_modules/.bin` or `SCREENLINK_E2E_OPENCODE_BIN_DIR`, starts a real
OpenCode server. Expired Codex/Claude credentials are acceptable as long as the protocol reaches
a terminal result; the E2E suite does not require successful model authentication.

## UI and localization

- Use Jetpack Compose Material 3 and the existing adaptive window-size patterns.
- Every user-visible string belongs in all three resources:
  `values/strings.xml`, `values-es/strings.xml`, `values-it/strings.xml`.
  The current parity is 553 strings per locale. `TranslationParityTest` enforces this.
- Keep accessibility labels, TalkBack semantics and touch targets intact.
- Do not introduce terminal-emulator rendering for agent output. The agent screen is a native
  semantic transcript with approval/form cards.

## Release and repository rules

- Debug builds use the checked-in sideload key by design. Release builds are unsigned unless
  private signing properties are supplied. Never commit a private release keystore.
- CI must remain green without the opt-in E2E environment. Do not make CI depend on a local
  sshd, a developer's keys or a signed-in harness.
- Commit only when the user explicitly asks. When committing:
  - stage the intended source, tests, docs and tooling;
  - do not stage `review.md`, `local.properties`, build outputs, APKs or secrets;
  - do not rewrite published history;
  - summarize the verification in the commit body.
- The repository may contain historical review documents and a dirty worktree from earlier
  work. Preserve unrelated user changes; do not discard or reset them.

## Known limits

- No Android device/emulator is guaranteed on the development machine. JVM tests, lint,
  debug/release assembly and local SSH E2E are the normal machine-level gate. Run
  `connectedDebugAndroidTest` only when a device is attached.
- Android 14/15 foreground-service `dataSync` caps can end long-running tunnels. The remote
  Screen session or harness may continue server-side and can be reconnected later.
- Real Codex/Claude credentials may be expired on a development machine. That does not
  invalidate the transport smoke test; it must surface a terminal auth failure rather than hang.
- OpenCode provider authentication is machine-specific. The real smoke test validates server
  startup, session creation and SSE readiness; a model turn requires a configured provider.

## Last verified gate

On 2026-11-22:

- 917 JVM tests, 0 failures, 6 skipped opt-in E2E tests.
- Lint: 0 issues.
- Debug and release APKs built.
- Local E2E with mocks and real Codex/Claude/OpenCode smoke: 6/6 passed.
- EN/ES/IT string parity: 553 each.
