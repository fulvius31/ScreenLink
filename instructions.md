# ScreenLink development instructions

This file is the working agreement for changes to ScreenLink. Read it before touching the
agent transports, SSH layer, transfer code, or release configuration.

## Start here

Read, in order:

1. `README.md` - the product front door; `docs/` - behavior, architecture, privacy promises,
   build and verification, in detail.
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

The normal gate runs 1516 JVM tests and skips 10 opt-in E2E tests unless the E2E environment is
configured. Keep the README badge and the test-count line in `docs/building.md` in sync if the
count changes.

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
- OpenCode's SSE stream is live-only: it does not replay what was produced while the app was
  disconnected. On attach, `OpenCodeAdapter.hydrateHistory` reads the session's message page
  (`GET /api/session/:id/message?limit=20&order=desc` on v2, `GET /session/:id/message?limit=20`
  on v1) before opening the stream and again after the stream handshake, so a turn that
  completed in between is caught. `AgentChatViewModel.init` also calls the same read when a
  transcript opens on an already-live session, so no disconnect is needed to repair it. It
  takes the newest assistant text **after the newest user message** (a previous turn's answer
  is already in the local transcript), and offers it as `AgentEvent.AssistantMessage` with
  `streaming` set from `time.completed`. A duplicate history read that changes nothing is not
  appended to the log and does not rewrite the status of a running turn. `AgentTimeline` merges it into a streaming partial
  (prefix match) or extends a settled row; a terminal `Error` settles streaming rows so the
  screen stops saying "Streaming…". The read is best-effort: a missing route, HTML, or empty
  page is logged and ignored, never a failed reconnect.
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
- **A route this server does not have is measured, not version-guessed.** When
  `OpenCodeAdapter.requestWithFallback` finds that *both* spellings of a command's route answer 404,
  it records the command in `routeMisses` (exposed as `AgentAdapter.unavailableSlashCommands`,
  forwarded through `AgentLiveHandle` / `AgentSessionStore` to the chat view model). The composer
  stops offering it - by name **and** by alias - while a typed command still resolves and answers
  with the measured sentence instead of paying for the same pair of round trips again. This is why
  `/share` and `/unshare` disappear on a v2 build whose share routes are gone: the first failure is
  the evidence, and nothing is hidden on a guess about a version number.
- The autocomplete list is bounded by **height, not row count**: the registry's own cap (16) is
  deliberately above a harness's whole supported set, and cutting the popup at six rows hid the tail
  of the alphabet. The composer gives the list a capped, scrollable height so the text field stays
  above the keyboard and every offered command stays reachable.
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
- `/jobs` (OpenCode) reads the harness's own background-job list and `/background` (OpenCode)
  moves the session's blocking tools into background observation. Both are `REMOTE`: a v1 server
  has neither route and says so. Claude Code does know `/background`, but its own command "frees
  the terminal" - a headless ScreenLink session has no terminal to free - so it is `UNSUPPORTED`
  rather than forwarded to something that cannot act on it. Codex knows neither word, so it is
  not offered either.
- `/clear` is a real call on all three: Codex `thread/start` with `sessionStartSource: "clear"`
  (a replacement thread, refused while a turn is in flight because that turn belongs to the old
  one), OpenCode `POST /api/session` (v2) or `/session` (v1) - the TUI's `/clear` is an alias of
  `/new` - and Claude `FORWARD`, because its SDK dispatches `/clear` as a prompt line and answers
  with a `conversation_reset` frame that rotates the session id. The store resolves approval cards
  that belonged to the retired conversation; only Codex/OpenCode get a ScreenLink "cleared" notice
  because only they answer synchronously - Claude's own reset frame is the confirmation.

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
- A refusal is mapped before it reaches the user (`OpenCodeErrors`). A bare status is not an
  explanation: `OpenCode HTTP 405:` with an empty body, or two kilobytes of HTML from the server's
  own web app, both leave a red row nobody can act on. So the sentence names the call
  (`POST /session/<id>/message`), what the status means for this transport (a 404/405 is an API
  version mismatch; a 401 is the session password), and the server's own text only when it is a
  readable, bounded sentence. The SSE reader checks the status too: without that check a refused
  event stream reached the transcript as the JDK's `Server returned HTTP response code: 405 for
  URL: http://127.0.0.1:<ephemeral>/event`. Capability probes keep the status code
  (`probeStatus`), so "this server speaks another API" and "nothing is listening" are reported
  differently instead of both becoming "no answer".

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
- **OpenCode `v2.4.2`**: see the HTTP rules above. Its route table was read out of the
  installed binary, and it decides three commands:
  - compaction is `POST /api/session/:sessionID/compact` ("Queue a summary of the session's
    history"), and **the v2 API has no `/summarize` route at all**. ScreenLink used to call the
    v1 spelling on a v2 server, which answers `HTTP 405`, so `/compact` died with a route error.
    v2 also asks for no model, so requiring one made a working command fail earlier still.
  - **the route and the payload are separate facts.** Measured against the live server
    (`POST /api/session/<id>/compact`): a body-less POST answers
    `400 {"_tag":"InvalidRequestError","message":"Expected object","kind":"Payload"}` even though
    every field (`id`, `delivery`) is optional - unlike `interrupt`, which really takes no body
    (its SDK client sends a query param). So "no arguments" must still send `{}`. Probed statuses:
    `{}` -> 200 with the queued compaction; `{"id":"probe-1"}` -> 400 (`id` must start with `msg_`).
  - `/btw` is a **client-side** command in the harness: its client sends
    `POST /api/session/:sessionID/generate` ("Generate transient text from the current session
    context without modifying the session", payload `{prompt}`, answer at `data.text`) behind the
    instruction "Do not call any tools and do not take any actions." ScreenLink reproduces that and
    renders the answer as an aside: an aside is not a turn, does not move the session status, and is
    not sent to the model as conversation content.
  - **there is no share route on v2** (no `share` tool in its own table), so `/share` and
    `/unshare` can only work on v1 servers; on v2 both spellings miss and the failure says so.
  - **a status code is not an API version.** Measured on v2.4.2, every v1 path answers
    `200 text/html` - the server's own web app: `/session`, `/session/:id`, `/config/providers`
    and `/event` all serve markup, **for any credentials**. So a 2xx on a v1 path proves only
    that a socket answered. `OpenCodeProbeAnswer` carries the JSON flag, `OpenCodeProtocol.readApiVersion`
    is the ordered rule (v2 = JSON on `/api/info`; refused password next; v1 = **JSON** on
    `/session`; two deliberate 4xx = no usable API; anything else = keep polling), and it is
    pinned by `OpenCodeVersionDetectionTest` against a fake server that behaves like the real one.
  - a wrong password must be reported as a wrong password: `/api/info` answers
    `401 {"_tag":"UnauthorizedError"}` while `/session` still answers `200` markup, so reading
    the 200 first classifies a v2 server as v1, every later call 405s, and the user is told their
    server's version is wrong. The refusal branch is therefore checked **before** the v1 branch,
    and `probe()` requires JSON as well as 2xx.
  - per harness, `/btw` is `FORWARD` for Claude Code (`/btw` is built in there: "Ask a quick side
    question without interrupting the main conversation") and `UNSUPPORTED` for
    **codex-cli 0.173.0**, which has no such command at all - sending the word to the model would
    only make it guess.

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
- **The history repair is OpenCode-only and identity-based.** The SSE stream is live-only, so
  `hydrateHistory` reads the projected message page (before the stream opens, again after the
  handshake, and again when a transcript opens on an already-live session) and publishes the newest
  answer as an `AgentEvent.AssistantMessage` with `history = true`. Two rules keep that safe:
  - **never compare the two clocks.** The snapshot's `at` is the *server's* clock and the local rows
    carry the *device's*. Comparing them silently dropped a genuine answer whenever the host ran a
    few seconds behind the phone, and appended an old answer after a prompt the server never saw
    when it ran ahead. `AgentTimeline` matches the snapshot by the server's message id and repairs
    that row where it stands; a settled answer whose text already equals the newest assistant row is
    a turn this device saw to its end, and is skipped.
  - **one snapshot per run.** `OpenCodeAdapter.lastHistorySnapshot` remembers what was published, so
    the repeated reads neither grow the JSONL log nor - for a session whose transcript is not loaded
    in memory - let a settled snapshot rewrite the row's status while a turn is running.
  Ordering inside the page is `OpenCodeHistory.currentAnswer`, which compares only server
  timestamps and is therefore clock-safe.
- `AgentSessionService` cannot answer a start intent, so a branch that returns without acting is a
  Reconnect button that visibly does nothing. The decision is `AgentStartDecision`, which is tested
  as a table: duplicate start on a live row is ignored; a row that says the session ended while the
  runner's transport is still open gets its **status** restated (replacing the runner would break a
  working session); a runner that is finished or stopping is replaced.
- An error event is `terminal` only when the transport stopped existing. `AgentChatViewModel` asks
  `AgentSessionStore.transportIsLive` before flagging a failed send or slash command. A refused
  request flagged as terminal parks the row in ERROR over a live transport, and from there the
  screen refuses prompts (row not live) and the service refuses the replacement (runner alive): the
  session is unreachable until the app is restarted.
- A start that fails before the harness speaks produces no harness events, so `AgentRunner` writes
  the failure into the transcript itself: without that row the chat is empty and the only trace is
  one line under the status chip.
- Transcripts rotate at 8 MB, cap events at 120k characters, cap the live rendered timeline
  at 4000 entries and keep a 1M-character ordinary-transcript budget. Pending approvals are
  preserved within those bounds. Older rows are not lost: they stay in the JSONL log and are
  paged back in on demand through `AgentTimelinePager.pageBefore` / `AgentSessionStore.olderTimelinePage`.
- Do not reduce these caps without a deliberate memory-safety rationale and tests.

### Finished-turn notifications

- The alert is decided from the **event stream** (`AgentTurnAlertPolicy`), never from
  `AgentSessionStore.timeline()`: the store keeps a timeline in memory only for sessions whose chat
  screen has been opened, so a turn that finished with nobody watching has no timeline to read -
  the notification would be silent in exactly the case it exists for. The answer it quotes is the
  last `AssistantMessage` of the running turn, held in `AgentSessionStore` (tail only, 600 chars)
  and cleared by `startTurnForAlert` on every prompt send, so a notification can never quote an
  older turn's answer.
- One notification per **turn**, not per protocol event: OpenCode reports
  `session.execution.succeeded` and the legacy `session.idle` for the same turn and Codex can repeat,
  so the runner remembers the last `TurnFinished.eventId` it alerted for.
- Suppression is per session and follows the **lifecycle**, not composition: `AgentChatScreen`
  watches `ON_RESUME`/`ON_PAUSE`/`ON_STOP` and calls `AgentChatViewModel.setViewed`, which marks the
  session in the store. Backgrounding the app over an open chat must resume notifying, so a
  `DisposableEffect` alone is not enough. During a chat-to-chat handover the outgoing screen is
  paused **after** the incoming one claimed the marker: `AgentSessionStore.nextViewedAfterClear`
  ignores a clear from a session that no longer owns it.
- The finished-turn alert is **not** the ongoing service notification: it is a separate
  `IMPORTANCE_DEFAULT` channel (`screenlink_agent_turns`) that may sound, is `setAutoCancel`, is not
  `ongoing`, and is dismissed by opening that session's chat. The service notification stays
  `IMPORTANCE_LOW` and silent.
- One notification per session (`TURN_ALERT_ID_BASE + index`), so two agents finishing at once do not
  replace each other; their `PendingIntent`s share one request code and are kept distinct by the
  `screenlink://agent/<id>` **data** URI, because `Intent.filterEquals` compares data but ignores
  extras (see `NotificationIntents`).

### Unanswered-question notifications

An agent that stops for a question or an approval is the one state where nothing it does next can
happen, so it is announced apart from finished turns (`AgentAskAlertPolicy` + `AgentSessionService`):

- A **third channel** (`screenlink_agent_asks`, `IMPORTANCE_HIGH`), not the finished-turn one: a
  finished turn can wait to be read, an unanswered request holds the harness, and the two must be
  silenceable independently. The ongoing service notification stays `IMPORTANCE_LOW` and silent.
- Decided from the **event stream**, for the same reason as finished turns: the store keeps a
  timeline only for opened chats. Per-runner state (`pendingAsks`, `alertedAsks`) rather than
  process-global, so a reconnect's snapshot of an still-unanswered request re-announces it (it is a
  question the user still owes) while one re-sent inside the same transport does not buzz twice.
- Silent while that session's chat is on screen (`store.viewedSession`), the same lifecycle-driven
  marker the turn alert uses - a `DisposableEffect` alone would keep notifying while the user is
  reading the question.
- The **headline names what the agent is waiting for**, because the field that carries it differs
  per request kind: `PERMISSION` → the command (`Approval requested` alone hides an `rm -rf`),
  `USER_INPUT` → the question text, `FORM` → the form's message. Text goes through
  `AgentSanitizer` before it reaches the lock screen. Unlike a finished turn's quote, the **start**
  is kept when cutting: the first words of a question are the ones that say what is being asked.
- One notification per session (`ASK_ALERT_ID_BASE`), separate from the turn ids so a finished turn
  and a question never replace each other, and withdrawn when the request is resolved (`byUser` or
  by the server), when that chat is opened, and when the owning runner stops watching.
- **No inline answers.** Approving a command, granting a session-wide permission or filling a form
  are decisions this app renders deliberately - the exact command, what the grant covers, the form's
  validation - and a button in the shade would be a second path to the same wire call without any of
  that. Tapping opens that session's transcript.

### Background work (OpenCode)

The harness keeps running things after the turn that started them. Nothing here is guessed: the
routes, payloads and event schemas below were read out of the installed `opencode` binary and the
job list plus the background POST were probed against the live v2.4.2 server.

- **Attribution comes first.** Every v2 event carries a `sessionID`, and a subagent's work is
  emitted under its **child** session's id. `OpenCodeProtocol.eventSessionId` + the adapter's
  filter decide whose event it is; without that filter another session's sentences are appended to
  the answer the user is reading. The E2E mock emits a child session's `session.text.delta` and the
  test asserts it never reaches the parent transcript.
- **Background shells are their own rows.** `session.shell.started` carries
  `shell:{id,command,cwd,shell,pid,status}` and `session.shell.ended` adds `output` and `exit`.
  They are reported outside the tool call, so a shell gets a namespaced tool id (`shell:<id>`) that
  cannot collide with a tool call's id. A non-zero `exit` becomes a failed row carrying the code.
- **`session.tool.progress` is not dropped.** It carries the tool's live `metadata`; the readable
  candidates (`message`, `text`, `title`, `output`, `detail`, `status`) are probed by name and
  anything else is ignored - a row that shows raw JSON is worse than a row that stays quiet.
- **The inbox is how background results report back**: `session.inbox.enqueued/delivered/cancelled`
  become localized status rows (`AgentStatusKind.OPENCODE_INBOX_*`). They also trigger a job-list
  re-read, so the panel says what is still running without the user asking.
- **The job list**: `GET /api/experimental/job?sessionID=<id>&descendants=true` answers
  `{data:[{id,sessionID,status:running|completed|error|cancelled,title?,time:{started,completed?},
  kind:shell|subagent|image|video|codemode, shellID+command | childSessionID+agent+description}]}`.
  `descendants=true` is what makes a subagent's job visible from the session the user is looking at.
  Unknown kinds are **kept**, not dropped: hiding work that is running is worse than an unfamiliar
  word. The route is labelled experimental by the server, so the first 404/405 records
  `jobsRouteMissing`, says so once and stops asking - it never fails the session.
- **Cancelling**: `POST /api/experimental/job/:id/cancel` (204, 404 for an unknown id). The row
  changes because the refreshed snapshot says the job is cancelled, not because the tap assumed it.
- **One snapshot row.** `AgentEvent.BackgroundJobs` replaces the existing
  `AgentTimelineEntry.BackgroundJobs` in place (keeping its position) instead of appending a copy of
  a list that only ever changes; it counts as *informational*, so it must not split a streaming
  answer, and `AgentStatusPolicy` leaves the session status alone - what is running on the server is
  not whether this session is busy. The list is bounded (`MAX_BACKGROUND_JOBS`) and its display text
  (`title`, `detail`) goes through `AgentSanitizer`; `kind`/`status` stay raw because the row's own
  logic compares them.
- **The card is bounded and says when it is working.** Up to `MAX_BACKGROUND_JOBS` rows live inside a
  single `LazyColumn` item, so the list gets its own capped, scrollable height - otherwise one big job
  list makes one enormous row and the transcript's auto-scroll to the last item lands inside it. The
  refresh button carries the request: `AgentChatViewModel.jobsRefreshing` is set while `/jobs` is
  outstanding, so the tap has a visible answer instead of looking dead. Each row's Cancel button is
  described as "Cancel the background job <command/agent>", because a list of identical "Cancel"
  buttons is unusable with TalkBack.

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
- A harness event stream ending while its SSH session still CLAIMS to be connected is a ZOMBIE:
  over a handover a stale socket accepts writes (even the keepalive probe answers) but answers no
  reads, and the stream is the only reader in the stack. `AgentStreamDeath.decideReattach` turns
  that into `endedByNetworkPath = true` so the re-attach pump takes over - do NOT let a stream
  death end the runner silently (the row then answers every prompt with the JDK's loopback
  `Failed to connect to /127.0.0.1:<port>`, and "the terminal reconnects but the agent does not"
  is what users report). Only a user stop vetoes the mark. `transportBroke` is EVIDENCE for the
  re-attach and must never be fed back as "this end was already explained" - that inversion left
  the break signal cancelling its own re-attach. The loopback text itself must never reach the
  UI: it is translated AT THE SOURCE at every point the lazy HTTP connect can surface it -
  `OpenCodeHttpClient.requestText()`, `open()` and `probeAnswer()` (prompt/command/approval all
  go through them) - and again in the stream callback, because it names a port nobody chose.
  Any dead transport on the app's own loopback port is the same event: translate it, set
  `transportLost`, and end the transport so the runner re-attaches.
- A failed keepalive probe must END the runner's run (`runJob?.cancel()`), not merely mark
  `endedByNetworkPath`: a stale handover socket can keep accepting writes, so the event collect
  never ends on its own and the row sits "connected" while every prompt answers with the JDK's
  loopback refusal. The same rule applies when a request proves the forward is gone
  (`OpenCodeHttpClient.transportLost` -> adapter closes the sink) and when a connect fails on a
  local-forward death (the runner holds it for the pump instead of parking it in ERROR).
- Network-aware SSH is a per-connection decision, never a global one:
  `settings/VpnSafePolicy` maps `Connectivity.hasWifi`/`hasCellular` + `SettingsStore`
  (`VpnSafeMode` AUTO/ALWAYS/NEVER, `postQuantumOnWifi`) to `smallMss` and
  `postQuantum`. AUTO clamps only outside Wi-Fi; ALWAYS clamps everywhere; NEVER is
  the opt-out. Post-quantum is offered only on Wi-Fi (its ~1.4 KB handshake does not
  fit mobile paths) and can be turned off in Settings. `SshClient.connect` applies the
  KEX per session with `session.setConfig("kex", SshAlgorithmPolicy.kex(postQuantum))`;
  do NOT flip the global `JSch.setConfig` based on the current network (other dials
  race it). The OpenCode forward takes a `vpnSafe` flag: false on Wi-Fi (JSch defaults,
  full speed), true on mobile (448/896 packets/window).
- SSH channel packets are a TRANSPORT property: a 1400-MTU VPN path silently drops the server's
  1.4 KiB TCP segments. Advertise `SshClient.VPN_SAFE_PACKET_SIZE` (768) on every long-lived
  channel (exec, shell, SFTP, agent forward) BEFORE `connect()`. Do NOT use JSch's
  `setPortForwardingL` for the agent: its `ChannelDirectTCPIP` advertises 16 KiB, so the server
  sends 1.4 KiB segments and the OpenCode response/history dies mid-transfer. `LocalPortForward`
  exists to advertise the small max packet size AND a small channel window (448-byte packets,
  896-byte window): without the window cap the server can queue several 768-byte packets and
  TCP coalesces them into a 1.4 KiB segment anyway. Re-adding `setPortForwardingL` re-opens the
  blackhole. The definitive guard is `VpnSafeSocketFactory` on the agent's SSH socket: it sets
  `TCP_MAXSEG`/`TCP_WINDOW_CLAMP` to 1024 before connect, so the client advertises an MSS the
  server respects (~984 in practice) and no 1.4 KiB segment can be generated. `SshConnector`
  forwards `smallMss`; the agent service passes `smallMss = true`. Do not apply it to the
  terminal/SFTP paths unless their large transfers are also failing - it trades throughput for
  reliability.
- Keep `SshAlgorithmPolicy` modern AND small: `mlkem768x25519-sha256` stays out of the KEX
  OFFER (its 1088-byte ML-KEM pieces push handshake packets over the ~1.3 KB a 1400-MTU VPN path
  silently drops - the exact post-banner stall `BannerProbe` diagnoses; OpenSSH picks by ITS own
  order, so ranking it low does not help). Re-adding it needs a path proven to carry 1.5 KB
  handshake packets.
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

### Following the phone's network path

Android binds a socket to the network that was default when the socket was created, and that
mark never moves. A Wi-Fi-to-cellular handover, or a VPN re-establishing its tunnel over the
new radio, therefore kills every SSH tunnel the app holds - most visibly a saved server whose
address only answers through the VPN. A tunnel cannot be repaired; it can only be dialled
again. The rules that keep that honest:

- `net/ConnectivityMonitor` is the ONLY reader of `ConnectivityManager` (pinned by
  `TerminalNetworkFollowGuardTest`); it publishes one process-wide `net/Connectivity` reading.
  The routing rules are pure and JVM-tested in `net/NetworkPath` (`moved`, `cameBack`,
  `dialDelayMs`, `MAX_AUTO_DIALS`). Ask those, never `activeNetworkInfo` or host strings.
- A path change is a question, not a verdict. Each live transport is probed with one
  `Session.sendKeepAliveMsg()`: a tunnel that answers (two access points on the same network,
  a cellular handoff that kept the interface) is left exactly as it was. A socket that is
  black-holed accepts the ping into its buffer and stays on the session's own keepalive budget
  (15 s window, 4 tolerated misses); the re-dial then comes from the transport ending.
- The terminal decides in ONE place: `session/TerminalFollow.decide`. It re-dials a dead link,
  a stalled link and a failed dial; it never re-dials a remote command that finished, a tab the
  user closed, or a refusal (`ssh/TransportEnds.needsAHuman`: refused host key, rejected
  credentials, undecryptable Keystore secret). With no network the tab is HELD
  (`SessionState.AwaitingNetwork`) and dialled when a path returns, rather than spending its
  attempts on nothing. The first wait is the VPN settle window (`NetworkPath.SETTLE_MS`),
  later waits back off, and a connect that reaches the server resets the budget.
- `ssh/TransportEnd` and `TransportEnds.remoteCloseOrDied` are what separate "the command
  finished" from "the wire died", read out of the shipped `com.github.mwiede:jsch` 2.28.8
  class file: `Channel.exitstatus` is initialised to -1 and written only by the RFC 4254 6.10
  `exit-status` request (or `exit-signal`), which OpenSSH sends only when the command ended.
  Do not re-read `exitStatus` by hand at a call site.
- `AgentSessionService` follows the same path: probe, disconnect a tunnel that did not answer,
  and re-attach through the existing `ACTION_START` guard (`AgentStartDecision`) with a bounded
  per-session count. Do not open a second way into a session.
- `OverviewViewModel` compares the path its tunnel was dialled over against the current one on
  refresh, beside the endpoint check: `Session.isConnected` keeps reporting true for the whole
  keepalive budget over a route that no longer exists.
- A path change is a FRESH budget for a transport that died of the path, not another attempt at
  the old failure: `ssh/TransportEnd.endedByPath` (dead link, stalled link, failed dial) marks the
  terminal tab in `networkFailedTabs` and the agent rows in `owedANewPath`, and the next path
  change dials them again. Never widen that to an end that was ANSWERED - `Refused`,
  `RemoteClosed`, `ClosedByApp` stay closed.
- A timeout names the path it died on: `net/DialDiagnosis.phaseOf` separates an unanswered TCP
  connect from a stalled SSH handshake, and `timeoutRes` picks the sentence from
  `Connectivity.viaVpn` / `hasVpnPath` - no tunnel, a tunnel not carrying this app, a tunnel that
  is carrying it. `capsKnown` false means the app could not tell, and then it says NOTHING. Do not
  add wording that guesses; every holder of a dial passes its path reading into
  `friendlySshError(error, endpoint, path)` - from `ConnectivityMonitor.snapshot()`, which RE-READS
  rather than returning the flow value, because the per-app data rule below changes with a Settings
  switch that fires no network callback.
- `Connectivity.backgroundDataRestricted` (`ConnectivityManager.restrictBackgroundStatus`) is checked
  BEFORE the VPN cases and is diagnosis only: the app keeps re-dialling, because the same app may
  well connect in the foreground. It is the one cause that explains "Wi-Fi works, another SSH client
  works, ping works, this app times out" - a restricted app's packets are dropped, not refused,
  while it is off screen.
- A stalled handshake is **asked about**, never assumed, for TERMINAL AND AGENT dials alike.
  `ssh/BannerProbe` reads the host's SSH identification line (it sends nothing, uses no
  credentials); `net/DialDiagnosis.bannerVerdict` reads the NUMBER three ways - silence (a path
  that eats sessions), a banner UNDER `FAST_BANNER_MS` (the stall is AFTER the banner: key
  exchange/auth on a path that carries small packets and not the bigger one - never call that a
  slow server), or a genuinely late banner (a slow server, and the ONLY answer that widens the
  next window via `HandshakeWindow.learnedFrom`). `ssh/BannerRecord` asks FRESH PER FAILED ATTEMPT:
  caching the answer across an outage once let one early measurement rewrite every later message
  with words that no longer fit - do not reintroduce that cache. A fast banner or silence must NOT
  stretch the next window. Logcat tag `TerminalService` carries each measured answer. Never let a
  wider handshake window leak into the idle keepalive: `SshClient` re-arms `IDLE_READ_TIMEOUT_MS`
  after the handshake for that reason.
- An AUTOMATIC re-dial of a VPN address waits for the tunnel: `awaitVpnCarriesThisApp` (both
  services) holds the dial while a VPN path EXISTS but does not carry this app, because over a
  handover the radio changes first and the tunnel follows seconds later - a dial inside that window
  leaves over the plain network, stalls in silence AFTER possibly being answered by something on
  the way, and burns a re-dial on a route the user never meant. User-initiated dials never wait
  (an immediate honest answer beats a silent pause), and a connection with no tunnel at all is not
  held (that is a public address, not a race). Wait out `SETTLE_MS * 3`, then dial anyway: a
  split-tunnel choice is the user's, and the failure wording names it. A post-banner stall must
  ALSO quote `DialDiagnosis.pathStateRes` from the reading taken BEFORE the dial (tunnel / plain /
  tunnel-up-but-not-carrying-this-app / nothing): a probe seconds later may sail through while that
  attempt's socket died, so only the at-dial reading says which network the failed attempt actually
  used. `capsKnown` false adds NO network clause - the no-argument sentence is the honest fallback.
- A tab the service still owns work for is closed THROUGH the service: `LiveTerminalStore
  .needsServiceClose` is true for `Active`, `Connecting`, `Reconnecting` AND
  `AwaitingNetwork`, and `TerminalViewModel.closeTab`/`disconnectAll` ask it. Dropping the tab
  alone leaves a planned re-dial behind that would resurrect a tab the user deleted.
- `SessionState.Reconnecting` and `SessionState.AwaitingNetwork` are drawn like every other
  state - spinner panel and cloud-off status panel in `TerminalScreen`, amber/idle tab dots -
  with strings in all three locales.

## Security invariants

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
- Mock fidelity includes what a route **rejects**, not only what it accepts. `tools/e2e/mock-bin/opencode`
  answers `400 Expected object` to a body-less `POST …/compact` and `…/generate` because the live
  v2.4.2 server does: while the mock answered 200 to anything, a body-less `/compact` passed the JVM
  suite and failed on the real server. When measuring a route, probe it with the body missing as well
  as present.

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
  The current parity is 650 strings and 24 plurals per locale. `TranslationParityTest` enforces this.
- Keep accessibility labels, TalkBack semantics and touch targets intact.
- **The bottom bar** (`ui/AppBottomBar.kt`) exists once, in an outer `Scaffold` in `MainActivity`,
  and is shown only while the current route is one of its four destinations - decided from
  `destinationForRoute(backStackEntry.destination.route)`, never from a stored selection. A screen
  it does not own (transcript, form, share browser, keys) never shows it, which also keeps those
  screens' insets exactly as they were.
  - **It is a floating pill, and that pill is hand-built on purpose.** Stable Material 3 has no
    floating navigation bar: checked against the published `material3-android` artifacts, 1.4.0 and
    1.5.0 both expose only the full-width, inset-painted `NavigationBar` (1.5.0 adds
    `HorizontalFloatingToolbar` / `VerticalFloatingToolbar`, which are action toolbars with a FAB
    slot, and the docked/floating bars are Navigation 3 - still `1.3.0-alpha`). So the container is
    assembled from the same pieces `NavigationBar` itself is: a `Surface(shape = CircleShape)` around a
    `Row` with `windowInsetsPadding(NavigationBarDefaults.windowInsets)`, `selectableGroup()` and the
    library's `NavigationBarItem`s. **Do not replace the items with custom rows**: the expressive
    indicator, its width/label animation, the 80dp touch target and the tab semantics all come from
    `NavigationBarItem`, and the indicator geometry is computed from the item's measured width.
  - **Insets**: measured in `Scaffold.kt` (1.3.2), the content slot is padded by the *measured height
    of the bottom bar* instead of the window's bottom inset - never both. The gap under the pill and
    the system-bar strip therefore enter the layout exactly once. The content also
    `consumeWindowInsets(ScaffoldDefaults.contentWindowInsets)` at the NavHost boundary, so every
    inner `Scaffold` sees only what the outer layer has not handled (the hazard `FilesScreen`
    documents for the IME inset: the IME inset already contains the navigation bar). Terminal zeroes
    its own insets and adds `navigationBarsPadding()` by hand; after the consume those calls read 0,
    which is correct because the outer layer already padded.
  - **Width**: the pill is capped at 720.dp, the same column `AdaptiveContent` measures screens into,
    so on a tablet or in landscape it lines up with the content instead of the window. The item
    height is the library's 80dp - shrinking the pill means giving up the library's items.
    **Modifier order is the whole rule here**: `Modifier.widthIn(max = 720.dp).fillMaxWidth()`. A size
    modifier resolves as `incomingConstraints.constrain(target)`, whose new maximum is
    `min(max(target.max, incoming.min), incoming.max)` - the incoming maximum always caps the target.
    Written the other way round (`fillMaxWidth().widthIn(…)`) the fill raises that maximum to the whole
    window first and the cap can never bind: the pill spanned the screen on a tablet, and the same
    mistake in `AdaptiveContent` meant the centered wide-screen column had never actually applied.
  - **Terminal keeps its keyboard slot**: while the in-app keyboard is up, the bar is hidden
    (`TerminalScreen.onKeyboardVisibility`). The bar would otherwise cost the pty rows the user is
    reading, and the keyboard is up by default, so the viewport math is unchanged in the common case.
  - **Labels** are the bar's own short strings (`nav_home`, `nav_terminal`, `nav_transfers`,
    `nav_agents`), not the screen titles: the four cells are weight-distributed (~76dp on a 360dp
    phone), so a title like *Agentes de IA* wraps and makes the pill uneven for that one item. They
    are drawn with `maxLines = 1` for the same reason.
  - **Badges** are pure functions of the app's own stores (`liveTerminalCount`, `workingAgentCount`,
    `agentsAwaitingApproval`, and the queue's own `TransferQueueView.badge`), so the bar and the Home
    cards cannot disagree. The transfers badge reuses `files_open_transfers_desc` + the two
    `files_badge_*` plurals, so one queue is described one way; the others use `nav_badge_running` -
    which is why the agent count is `workingAgentCount` (RUNNING / WAITING_APPROVAL / CONNECTING) and
    not `isLive`: an attached harness sitting in IDLE is not running work, and a badge that lies about
    work gets ignored.
  - **How a badge reaches TalkBack** (measured in material3 1.3.2): `NavigationBarItem.styledIcon`
    wraps the **icon slot** in `Modifier.clearAndSetSemantics {}` as soon as the item has a label, so
    an `Icon(contentDescription = …)` there - and the badge digit itself - is deleted before the
    accessibility service sees it. The counted sentence therefore goes on the **label slot**
    (`clearAndSetSemantics { contentDescription = spoken }` on the `Text`): that node is a descendant
    of the item's own selectable node, so it merges into the item and the item is announced as
    "Copies: 2 failed". Putting the description back on the icon is a silent no-op.
  - **No Up arrow on the four destinations.** Agents, Transfers and Terminal used to draw one in their
    `TopAppBar` while Home did not; a top-level destination has no parent to go up to, and Terminal's
    arrow was labelled "close terminal" over sessions that outlive the screen. `onBack` stays on
    `TerminalScreen` (its empty-state actions use it) but left the other two signatures.
  - Switching tabs uses `popUpTo(startDestination){saveState=true}` + `restoreState=true`, so the bar
    never stacks a second copy of a screen.
  - The route rule also excludes **sub-screens of a destination**: the agent hub is the bare
    `agents`, while `agents/new?connectionId=…` and `agents/session/{sessionId}` hang off the same
    base. Matching on the first segment alone would light the tab up under a setup form or a
    transcript, where tapping the item should not pretend to go back - so a route with a second path
    segment is never a bar destination.
- **The AI agents tab is the history; starting a session is a separate screen.** `AgentsScreen`
  lists every persisted session on every server, newest first (`AgentsViewModel.sessions` sorts on
  `updatedAt`), each row naming its machine in a chip (**capped at 150.dp**: the
  `weight(1f, fill = false)` inside the chip only bounds the chip's own text, while the chip itself is
  unweighted in the row, so a long host name takes the row and the harness/date text loses) - a
  cross-server list that does not say where
  the session ran reads as belonging to the server the user is already looking at, and **Reconnect**
  reaches that other server. **New session** navigates to `Routes.agentNew(connectionId)`
  (`NewAgentSessionScreen`), which holds the server picker, the availability check, the setup fields
  and the three harness cards. That split is not cosmetic: the old hub put the list *below* the setup
  block and hid it entirely until a server was picked.
  - The new-session route always spells its optional argument (same rule as `Routes.files`), and its
    view model key includes the connection so a stale form cannot be reused for another server.
  - A connection's **Start a new AI session** (`R.string.overview_agents`) goes to the new-session
    screen with that server pre-filled and the availability check already running; the tab itself takes
    no connection argument. The button is named for what it opens - the earlier "Open AI agents"
    promised the list and opened a form.
  - Starting a session navigates to the transcript with `popUpTo(Routes.AGENTS)`: leaving the setup
    screen on the stack would put an empty form behind the transcript's Back button.
  - `Delete` is destructive twice over and stays confirmed: `AgentSessionStore.delete` terminates the
    detached harness on the server (falling back to the application's terminator when no live handle
    is registered, which is the case that would otherwise orphan a remote process), removes the row
    and deletes the JSONL transcript.
  - **Transfers is a destination, so it has to be able to start work**: its FAB offers
    *Send to server* / *Copy to device* and navigates `Routes.files(id = …, mode = …)`. The id comes
    from `TransferQueueView.preferredConnection(jobs, direction)` - the server of the newest row for
    that direction, falling back to the newest row of any direction, and -1 for an empty queue: the
    queue already names the machine on every row, so its own button must not ask for it again. The
    direction reaches the browser, which is why `FilesViewModel`'s key includes it. The queue screen never
    starts a copy itself - the document picker, the persistable read/write grant, the device folder and
    the queue-start rules all live in `FilesScreen`, and a second path that skipped the grant would
    produce copies that die on process restart. The direction travels as a route argument:
    `Routes.files` writes `mode=upload|download` and `transferDirectionOf` reads it back, the pair is
    pinned by `FilesRouteTest`, an unknown value means "no preference" rather than a guess, and the
    view model's key includes the mode so arriving with a different direction cannot reuse an already
    alive view model sitting on the other half of the screen.
  - **That FAB must not carry `Modifier.menuAnchor`.** Measured in the resolved material3 1.3.2
    artifact: `ExposedDropdownMenuBox`'s `menuAnchor(type)` hands the modifier chain `expandable()`,
    which adds a `pointerInput` that awaits the down AND the up on `PointerEventPass.Initial` and then
    calls the box's `onExpandedChange` - the anchor type is consulted only to decide whether the down is
    consumed (`SecondaryEditable`), never whether that handler is installed - plus a
    `semantics { onClick = … }`. A button answers the same tap itself, later, on the Main pass, so an
    anchored FAB writes `expanded` twice inside one gesture: open, then closed. The control draws
    normally and does nothing at all, with no message, because from the app's point of view both
    handlers did their job - that is how the queue's *Copy files* button went dead. Only a widget with
    no click handler of its own survives the pattern, which is why the pickers anchored on read-only
    `OutlinedTextField`s work. The FAB therefore owns a plain `DropdownMenu` inside a `Box` (the box
    holds nothing else, so it is the anchor, and the library's own position provider flips the menu
    above a button that sits near the bottom bar), and `MenuAnchorGuardTest` checks every
    `menuAnchor(` in the app against the composable that carries it.
  - Home keeps the **live** cards (running sessions, copy queue) and lost its permanent
    "AI agents" card: the bar is that entry point now, with the count on its badge.
- Do not introduce terminal-emulator rendering for agent output. The agent screen is a native
  semantic transcript with approval/form cards.

## Release and repository rules

- Debug builds use AGP's auto-generated per-machine debug key; no signing key is checked in.
  Release builds are unsigned unless private signing properties are supplied. Never commit a
  private release keystore.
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
- Some mobile-network failures are not the app's to fix, and are diagnosed rather than repaired:
  a per-app VPN list or split tunnel that routes this app around the tunnel, a tunnel whose allowed
  addresses do not include the host, a carrier or firewall dropping the port, and a tunnel MTU too
  large for the mobile link (ICMP works, the SSH handshake does not). Binding a socket to the VPN
  network by hand would override a split-tunnel choice the user made on purpose, so the app names
  the case in the message instead.
- Real Codex/Claude credentials may be expired on a development machine. That does not
  invalidate the transport smoke test; it must surface a terminal auth failure rather than hang.
- OpenCode provider authentication is machine-specific. The real smoke test validates server
  startup, session creation and SSE readiness; a model turn requires a configured provider.

## Last verified gate

On 2026-12-10:

- 1516 JVM tests, 0 failures, 10 skipped opt-in E2E tests.
- Lint: 0 errors, 3 pre-existing `PluralsCandidate` advisories in `strings.xml` (no new advisories).
- Debug and release APKs built.
- The network-follow fix (Wi-Fi/5G and VPN handovers) is covered by `NetworkPathTest`,
  `DialDiagnosisTest`, `TerminalFollowTest`, `TransportEndTest` and `TerminalNetworkFollowGuardTest`;
  the handover itself (Android re-binding a socket, a VPN re-establishing its route, a per-app VPN
  list excluding this app) is only observable on a device, so a phone walk is the remaining manual
  check.
- Local E2E with mocks: green in this pass (7/7), now including `/compact`, `/btw` and `/clear`
  against the OpenCode mock, `/clear` against the Codex mock, and a forwarded `/clear` answered
  with `conversation_reset` by the Claude mock. The Codex disconnect/re-attach test had failed
  roughly a third of the time before the leftover pipe reader was fixed (`attachPipes` generation
  handshake); it passed 8/8 in the 2026-12-02 pass. The `--real` harness smoke suite was not
  re-run in this pass.
- Added in this pass: a finished-turn notification naming the agent (`AgentTurnAlertPolicy`,
  `screenlink_agent_turns` channel). JVM coverage: alert/silence rules, one-alert-per-turn,
  failure wording, snippet tail, and the viewed-marker handover.
- Re-measured against the **live** v2.4.2 server after a user report: `/compact` needed a JSON
  body (`{}`), and API detection had to become content-aware. JVM coverage:
  `OpenCodeVersionDetectionTest` (six readings, plus a loopback server that answers like the
  real one) and the mock now answers `400 Expected object` to a body-less `compact`/`generate`
  and serves markup on `/session`. Re-introducing either bug turns the suite red.
- EN/ES/IT string parity: 812 strings and 28 plurals each.
- Added in this pass, second half: **background work made visible and controllable** for OpenCode
  (see *Background work (OpenCode)*) - child-session event attribution, background shells as live
  rows, `session.tool.progress`, inbox status rows, the `/jobs` and `/background` commands, a
  cancel action, and the `BackgroundJobs` snapshot row. The mock now serves
  `GET /api/experimental/job` (`{data:[…]}`), `POST /api/experimental/job/:id/cancel` (204, 404 for
  an unknown id), `POST /api/session/:id/background` (204) and emits the shell/progress/inbox events
  plus a child session's text that must not leak. JVM coverage: `OpenCodeBackgroundTest`, timeline
  snapshot/sanitisation, codec round-trip, status-policy neutrality, the command matrix, and four
  new assertions inside the OpenCode E2E test (which ran 4/4, not skipped).
- Added in this pass: **`/clear` is available on all three harnesses**, mapped to what each
  machine protocol can express: Codex `thread/start` with `sessionStartSource: "clear"` (refused
  while a turn is in flight, because that turn belongs to the retired thread), OpenCode
  `POST /api/session` (v2) / `/session` (v1) as the TUI's `/clear` = `/new`, and Claude
  `FORWARD` as a prompt line whose `conversation_reset` frame rotates the session id. The store
  resolves approvals that belonged to the cleared conversation; Codex/OpenCode answer
  synchronously and get a localized notice, while Claude's own reset frame is the confirmation.
  JVM coverage: the command matrix, autocomplete visibility, `threadStartRequest`'s optional
  `sessionStartSource`, the `conversation_reset` parser (notice + rotated id), and three new
  mock E2E tests (7/7 green locally, none skipped).
- Added in this pass, first half: a **Material 3 bottom navigation bar** for the four app-level
  screens with live badges, and Home's permanent "AI agents" card removed in favour of it.
  JVM coverage: `AppBottomBarTest` (route-to-item mapping including the transcript sharing the
  hub's prefix, item routes resolving against their own rule, badge counts) and `FilesRouteTest`
  (the copy direction argument: writer/reader agreement, argument names against the pattern).
  Because Transfers is now a top-level destination it also has to start work, not just report it:
  its FAB offers *Send to server* / *Copy to device* and the direction is carried to `FilesScreen`.
  The bar is then drawn as a **floating pill**; no test covers the geometry (it is layout, and the
  JVM suite has no Compose renderer), so the inset reasoning is written down in *UI and
  localization* with the `Scaffold` source it was read from.
- Added in this pass, third part: the **AI agents tab became the session history** (all servers,
  newest first, machine chip per row) and the creation flow moved to `NewAgentSessionScreen` behind
  a **New session** button; `Routes.AGENTS` lost its connection argument, `Routes.AGENT_NEW` gained
  one. `agent_sessions` (the redundant in-list header) was removed with its 3 translations.
  JVM coverage: the bar's route rule now pins `agents` as the tab and `agents/new?connectionId=…`
  as **not** the tab, plus the spelled-argument rule for the new route.
- Added in this pass, fourth part: the **reconnect history fix** plus a **UI/UX review of everything
  added in this pass and the one before it**.
  - Reconnect/transcript history: see the two rules under *Reconnect and persistence* (identity, not
    clocks; one snapshot per run). JVM coverage in `AgentTimelineTest`: a host clock running behind the
    phone still repairs the partial row; a snapshot of a row this device already has is repaired where
    that row stands instead of being appended; a settled answer already in the transcript is skipped.
  - Two **layout caps that had never bound** were found and fixed, both from the same modifier order
    (`SizeNode.measure` -> `Constraints.constrain`, where the incoming maximum caps the target):
    `AppBottomBar`'s 720 dp pill and `AdaptiveContent`'s centered wide-screen column. `AdaptiveContent`
    is used by most screens, so the wide-window behaviour changes on purpose: content now stops at
    720 dp instead of running full-bleed.
  - Bar badges are now **spoken** (label slot, for the reason recorded above), the agent badge counts
    `workingAgentCount` instead of `isLive`, and the bar got its own short one-line labels.
  - Slash commands are gated on what the server actually answered (`routeMisses`), and the composer's
    suggestion list is height-bounded and scrollable instead of truncated at six rows.
  - Smaller UI fixes: no Up arrow on the bar's destinations, the machine chip width capped, the
    transfers FAB preselects the queue's server, the jobs card is bounded with a refresh state and
    per-row cancel descriptions, and a connection's agents button is named for the screen it opens.
  - Not measurable on this machine: no emulator or attached device (and no Robolectric in the suite), so
    the geometry and TalkBack claims above are read off the shipped library artifacts, not observed.
    Device checks still owed: pill geometry and label fit at 360 dp in ES/IT, FAB/pill stacking, chip
    truncation, composer with the suggestion list open, the bounded jobs card, and a real SSH drop with
    a deliberately skewed host clock.
- Added in this pass, fifth part: **importing saved connections** in Settings, the counterpart to
  export. `ConnectionImportFormat` inspects and parses an export document (plain or sealed) and
  reports one rejection per user-facing meaning (not a ScreenLink file / unsupported version /
  malformed); `ConnectionImporter` inserts keys first and remaps the document's local key ids to
  fresh row ids, skips connections whose endpoint (host, port, username) is already saved, and
  reuses keys by public half, so importing the same file twice is a no-op and a half-failed import
  recovers by re-importing. A plain export carries no secrets, so a plain import restores metadata
  only; the sealed path decrypts through `ExportCrypto` and restores passwords and key material.
  `ConnectionRepository.saveKey` gained an optional algorithm override so a plain import keeps the
  exporting device's captured tag. Settings opens the document picker, asks for the passphrase when
  the file is sealed (a wrong passphrase keeps the dialog open with an inline error), and reports
  the imported/skipped summary from plurals. JVM coverage: `ConnectionImporterTest` (16 tests:
  plain and encrypted round trips, id remapping onto a populated database, duplicate endpoints and
  duplicate public keys, the no-public-key trade-off, idempotent re-import, and every rejection
  rule).
