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

The normal gate runs 1046 JVM tests and skips 7 opt-in E2E tests unless the E2E environment is
configured. Keep the README badge and test-count line in sync if the count changes.

## Native agent harnesses

ScreenLink drives coding agents through their machine protocols. It does **not** open a PTY or
scrape terminal output. Each harness runs **detached inside a GNU Screen session** on the
server (see "Detached harness sessions"), so the SSH channel is only the app's view of a
process that keeps running on its own.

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

### Detached harness sessions

A harness must outlive the SSH connection: losing signal on the phone cannot throw away a turn
that has been running for twenty minutes. The rules that keep that honest:

- The process runs in a detached GNU Screen session named `screenlink-<agent session id>`,
  launched through `AgentCommandBuilder.startScreenSession` / `startScreenProcess`. Screen must
  be installed; the app refuses to start a harness that would die on disconnect rather than
  silently running it unscreened.
- Stdio crosses two named pipes in `$HOME/.screenlink/agents/<id>` (mode 0700, pipes 0600).
  Two holder processes keep both ends open while the app is away: the input holder never writes
  (no EOF for the harness), the output holder never reads (the harness blocks on a full pipe
  instead of dying on SIGPIPE or losing output). Reconnecting re-attaches `cat` to the same
  pipes and the turn continues.
- Closing the app's channel is a **detach**. Only `terminateRemote()` - reached when the user
  deletes the session - quits the Screen session and removes the directory. Deleting a session
  that is already disconnected still ends the harness: the store falls back to the application's
  `remoteTerminator`, which opens a short-lived SSH connection and runs the same kill script.
- The attach channel ends when the **harness** ends, not only when the app closes it. A harness
  that dies while attached otherwise leaves the UI "connected" and the next prompt is written
  into a pipe nobody reads. A harness that died while the app was away leaves its last output
  in the pipe buffer; that branch opens the pipe read-write (a blocking open would wait forever
  for a writer that never comes), drains it, and reports the death.
- **One reader per output pipe, always.** A `cat` from a dead channel is not harmless: it sits in
  `read()`, wakes on the harness's next write, takes the lines the *next* attach is waiting for
  and writes them into a channel nobody reads - which is how a re-attached session ends up
  starting a turn with no text, or a reconnect never getting its handshake answered. So the
  attach script runs a watchdog (its writer dying, or a newer generation number, retires its
  reader) and a new attach waits for the previous generation to report `stood` before reading.
- Holders are stopped **only when the harness is really gone**, re-checked with `screen -ls`.
  Killing them on a plain detach closes the last writer on the input pipe: the harness reads EOF,
  exits, and the detach has destroyed the session it was meant to protect.
- A backgrounded command's stdin is `/dev/null` by POSIX, so the attach script saves the
  channel's stdin on fd 4 and restores it explicitly (`cat > "$d/in" <&4 &`). Without that the
  harness never receives a byte.
- These scripts are assembled from fragments and run on someone else's machine, so
  `AgentCommandBuilderTest` syntax-checks the generated attach/launch/kill commands with
  `sh -n`. Keep that test covering every new script builder.
- `isAlive()` answers `ALIVE` or `DEAD`; a probe that times out answers neither and is reported
  as unknown. Reading a timeout as `DEAD` used to start a second harness after wiping the live
  one's pipes.
- Re-attaching to a live harness must not repeat the protocol handshake: the adapter skips
  `initialize`/thread start (Codex) and the SDK handshake (Claude), reports a re-attach notice,
  and keeps the existing remote identity. Requests that were in flight when the connection
  dropped are gone; the turn itself is not. Pending approvals are **not** cleared on re-attach
  (`remoteIsAlive()` gates that): the running harness is still waiting on them, and resolving
  the card in the UI would deadlock the turn.
- The OpenCode server is detached the same way and records its port and secret file in the
  session directory, so a reconnect forwards to the **same** server instead of starting a
  second one.
- Measured against screen 4.09.01: `screen -dmS name /bin/sh -c 'exec prog < fifo > fifo2'`
  dies the instant the window starts. The harness must therefore be a **child** of the window
  shell, not an `exec` of it. `codexAppServerScript`/`claudeStreamJsonScript` encode this.

### Slash commands

`SlashCommands` is a pure registry mapping each command to an action per harness: `LOCAL`
(answered from session state), `REMOTE` (a real protocol call), `FORWARD` (the harness's own
command processor) or `UNSUPPORTED` (the CLI has the command, its machine protocol cannot
express it). The autocomplete list, `/help` and the dispatcher all read the same table, so
they cannot disagree.

- A `/...` line that is not in the registry is refused as unknown; it is never sent to a model
  as a guess. A path-like first token (`/home/x`) is treated as an ordinary prompt.
- `UNSUPPORTED` commands are hidden from autocomplete but still resolve to an explicit
  "not available here" notice when typed, so the transcript explains the refusal.
- Model ids, permission modes and similar machine values pass `isSafeMachineValue` before they
  may enter a JSON-RPC or HTTP payload.
- `/exit` is always `LOCAL`: it returns `SlashOutcome.DISCONNECT_REQUESTED` and the view model
  stops the session. No harness ever receives the word.
- `/models` never renders as text. All three harnesses answer with `AgentEvent.ModelChoices`,
  which becomes a picker card: one row per model, tap sends `/model <id>` through the same
  dispatcher a typed command uses, so there is exactly one code path that changes a model and
  no id ever has to be copied out of a paragraph. The check mark follows the live session model
  (the catalogue is a snapshot, the selection is not), a filter box appears past six rows, and
  the list is capped at `AgentTimeline.MAX_MODEL_CHOICES`. Rows are disabled, with an explicit
  "reconnect to switch models" hint, when the session is not live.

### OpenCode HTTP rules

The OpenCode server answers under two API lines, and the wrong route does not always fail
loudly, so the rules here are measured, not assumed (verified against `opencode v2.4.2`):

- v2 model catalogue: `GET /api/model?types=chat` -> `{data:[{id,modelID,providerID,name}]}`.
  The `types` filter is sent explicitly: some servers answer the unfiltered route with an
  **empty page**, which reads to the user exactly like "you have no models".
- The catalogue route is **cold at startup**. Measured: the server binds the port, then
  answers `200 {"data":[]}` for roughly the first two seconds and the real 13 models after
  that. One read therefore reports a false "you have no models". `modelsWithRetry` re-reads
  an empty answer up to three times, 700 ms apart; a failed re-read never replaces an answer
  already held, and the first read is still allowed to fail so a transport error is reported
  as one.
- v1 has no model route; its `/config/providers` carries providers with inline models. v2
  falls back to that route **only on 404**.
- `/api/config/providers` does not exist on v2, and a v2 server answers an unknown path with
  its **web app HTML under a 200**. `OpenCodeHttpClient.request` therefore rejects a body that
  is not JSON instead of returning an empty object: a 200 with HTML is an error, not an empty
  answer. (This is what made `/models` claim "no models" on a real server.)
- `Model.Ref` is `{id, providerID}`, so a catalogue ref is shown and sent as `providerID/id`.

### Measured command surfaces (all three harnesses)

The slash matrix is only trustworthy if each entry is a real protocol call, so the routes
below were probed against the installed CLIs, not inferred from docs:

- **Codex `codex-cli 0.172.0`** (`codex app-server`): `model/list`, `thread/compact/start` and
  `review/start` all exist. `model/list` answers `{data:[{id,model,displayName,description}]}` -
  the human name is **`displayName`**, so `name`/`label` alone would render a nameless list.
  A bogus method answers `-32600 unknown variant …`, which is how the method list was read.
- **Codex profiles (measured on `codex-cli 0.173.0`)**: `codex --profile <name>` layers
  `$CODEX_HOME/<name>.config.toml`, but it only applies to **runtime commands** — `codex
  app-server` rejects it ("--profile only applies to runtime commands"), and so does `doctor`.
  The app-server equivalent is `-c key=value` (its value is parsed as TOML), which really
  takes effect: a thread started with `-c model="x"` reports `x`. So a ScreenLink Codex
  profile is applied by reading the profile file on the host and forwarding each single-line
  assignment as `-c`; `[table]` headers become dotted paths, comments are stripped, and a
  multi-line value (multiline string, array) is skipped and reported instead of guessed.
  The `codex app-server daemon start` path does accept `--profile`, but ScreenLink runs the
  plain stdio app-server.
- **Claude Code `2.1.289`** (print-mode stream-json): the model catalogue IS reachable -
  control subtype **`list_models`** (`get_models` is rejected) answers
  `{response:{models:[{value,resolvedModel,displayName,description}]}}`. `value` is what
  `set_model` takes, so it is the id `/model` must be given. `set_model` and
  `set_permission_mode` are confirmed working; `--verbose` is required for
  `--output-format=stream-json` in print mode, which the launch already passes.
- **OpenCode `v2.4.2`**: see the HTTP rules above.

### Session naming and the workspace folder

`AgentSessionTitles` names a session after the folder it works in (`/srv/api` -> `api`,
`~/` -> `home`), because that is what distinguishes three open Codex sessions in the list.
A typed name always wins and is what gets stored, so a rename survives a reconnect.

- The setup form pre-fills the name from the workspace and keeps following it **until the
  user types their own** (`nameEdited`); the first keystroke ends the follow so the next
  folder tap cannot overwrite a chosen name.
- `AgentSessionStore.rename` normalizes (trim, collapse whitespace, cap at 48) and refuses a
  blank name. It deliberately does **not** bump `updatedAt`: renaming is not using a session,
  and the list is sorted by last use.
- The workspace field has a folder browser. It reuses the transfer layer's browse stack
  (`BrowseSession` over a pinned-host SFTP channel, `RemotePaths` for breadcrumbs and sort),
  so it behaves exactly like the Files screen and needs no second implementation. The channel
  is closed on `onCleared()` and when the connection changes, via `app.appScope` - not
  `viewModelScope`, which is already cancelled by then.
- The list row and the transcript header also show **the model that ran last**
  (`AgentSessionTitles.withModel`, joined with ` · `). That is display only: the stored title is
  what a rename edits and what a reconnect restores, so switching models can never rewrite a
  session's name. The model is the part that gets shortened, never the name.
- The model field opens with the model last used on the selected connection
  (`AgentModelMemory.lastUsed`). There is no second store: the memory is a read over the
  persisted sessions, so it cannot drift out of step with them. Like the name, it stops being
  filled in as soon as the user types (`modelEdited`), and a remembered model belongs to the
  connection - switching connections replaces an untouched field instead of carrying it over.

### Turn throughput

`AgentThroughput` produces the tokens-per-second reading, and it keeps two numbers separate:

- **while streaming** the harness has only sent characters, so the rate is an estimate
  (`CHARS_PER_TOKEN`, shown as `≈ N tok/s` next to the streaming indicator);
- **when the turn closes** the harness has reported output tokens, and the exact rate is shown on
  that turn's boundary row (`generationMs`, derived in the timeline reducer from event
  timestamps, so replaying the persisted log rebuilds the same number).

Both divide by the window in which the model was **writing** - the first generated row to the
turn end - not by the whole turn: prompt handling, approval waits and tool calls are not
generation, and folding them in would call a slow harness fast. Below `MIN_WINDOW_MS` nothing is
reported at all, and the result is always a whole number: a reading, not false precision.

### Transcript rendering

Harnesses answer in Markdown, so `ui/markdown` renders it. `Markdown.blocks`/`Markdown.inline`
are pure Kotlin (no Compose) and are tested on the JVM; `MarkdownContent.kt` only maps the
result onto text styles.

- The subset is what agents emit: headings, paragraphs, fenced code, bullet/ordered lists,
  block quotes, rules, pipe tables, and inline bold/italic/strike/code/links plus bare URLs.
- A table is a first-class block (`MarkdownBlock.Table`), not text with the pipes stripped:
  `Markdown.tableAt` recognises a header row plus its `---` separator, `Markdown.columnWeights`
  gives each column a share of the width (wide columns get more, every column keeps a floor), and
  `MarkdownContent` maps those weights onto `Modifier.weight`. Column widths are computed in the
  pure layer so the rule is JVM-testable; Compose only applies them.
- A line that looks like a table but is not one (a missing separator row, a short body row, a
  `~~~` fence mis-alignment) falls back to paragraphs, so the **nothing is dropped** rule still
  holds and pipes survive verbatim.
- **Nothing is dropped.** Text that is not a recognised construct renders verbatim, including
  an unbalanced `**`, a stray `#`, or `snake_case`. Losing characters makes an agent answer
  untrustworthy.
- Streaming is expected: an unterminated fence becomes a code block of what has arrived, so a
  turn being written does not flash markers and then re-lay itself.
- Links become `LinkAnnotation.Url`, so they open through the ambient `UriHandler`. The copy
  action still copies the **original Markdown**, not the rendered form.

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
- A pin belongs to an endpoint. The rule lives in one place, `pinSurvives`, and
  `ConnectionRepository.save` applies it: host or port moves, the pin is dropped and the next
  connection is first contact again. `forgetFingerprint` is the explicit way out when the address
  string did not change but the machine behind it did (a different host at the same IP, a rebuilt
  sshd, a hostname now pointing elsewhere). A genuine mismatch is never accepted silently:
  `PinnedHostKeyRepository` still answers `CHANGED` and the handshake fails before any
  credential is sent.
- A saved profile can move **while something is already connected to it**, and a holder of a live
  transport has to notice: the copy queue re-reads the row at every handshake (a batch can run
  for minutes, and a snapshot taken at the start would dial the old address while enforcing a pin
  the row no longer carries), the Overview screen compares its tunnel's endpoint against the
  saved one on refresh instead of trusting `isConnected`, and `BrowseSession` takes an
  `isCurrent` predicate so a Files listing or folder picker cannot keep browsing the machine the
  host USED to point at. Ask the same question with `SshConnection.endpoint()` / `SshEndpoint`;
  do not compare host strings ad hoc.
- The first-contact dialog is one question at a time, because two dialogs could confirm the key
  of a connection the user is not looking at. The **same** server asking twice - two taps on
  Connect, or a terminal tab and a copy queue starting together - joins the open question and
  gets the same answer instead of being refused. Identity here includes the fingerprint: one host
  presenting a different key is the man-in-the-middle shape, and those questions never merge.
- A timeout names the address the app dialed (`err_timeout_endpoint`). That is what lets a user
  see whether a profile edit (VPN vs LAN, DHCP) took effect or the new address is unreachable.
- Keep `SshAlgorithmPolicy` modern: SHA-2 MACs only, AEAD/CTR ciphers only, modern host-key
  and public-key algorithms only. Do not add `ssh-rsa`, SHA-1 KEX, CBC or 3DES.
- Android Keystore encryption protects passwords and private keys at rest. Never write private
  keys to disk, logs or the clipboard.
- OpenCode uses a random per-session password. Write it to a remote `0600` file inside the
  session's `0700` directory over stdin, source it into the server process, and keep it for the
  life of the session so a reconnect can re-attach to the same server; deleting the session
  removes it with the directory. Never put the password on the command line or in logs.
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
- Harness binary resolution asks the account's real login shell (`$SHELL -l -i -c`) for its
  PATH, once per SSH session (`AgentRemoteEnvironment`), sanitizes and bounds it, and appends
  common npm/nvm/Volta/Bun/pnpm/Homebrew/OpenCode and user-local paths. Do not go back to a
  bare `sh -lc`: it does not read `.zshrc`, so a zsh account's installs look missing.
  Appended paths must not shadow the test mock bin.
- Harness launches are wrapped in `exec /bin/sh -c` (`AgentCommandBuilder.isolatedShell`) so
  the machine protocol is not interpreted by the login shell (zsh aliases, glob rules,
  interactive rc noise). Launch the resolved absolute path; do not assume a bare binary name
  is on PATH.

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

On 2026-12-02:

- 1046 JVM tests, 0 failures, 7 skipped opt-in E2E tests.
- Lint: 0 issues.
- Debug and release APKs built.
- Local E2E with mocks, run six times in a row: 4/4 tests passed every time. The Codex
  disconnect/re-attach test had failed roughly a third of the time before the leftover
  pipe reader was fixed (`attachPipes` generation handshake). The `--real` harness smoke
  suite was not re-run in this pass.
- EN/ES/IT string parity: 618 each.
