# ScreenLink

> A real, multi-tab **GNU Screen terminal over SSH**, right on your Android phone.

ScreenLink connects straight into a GNU Screen session on any Linux box over SSH and gives
you a genuine VT terminal emulator to work in - with none of the usual mobile compromises:
touch scrolling never sends arrow keys, the keyboard is fully in-app, and your sessions keep
running while you background the app.

**Built with - and for - my local LLMs.** ScreenLink was built using my local models together
with Codex, Claude and opencode, and it doubles as my phone's window into them: instead of
opening the laptop every time, I fire up ScreenLink to check in on those agents from anywhere
- the sessions keep running, and so do the agents.

![CI](https://github.com/fulvius31/ScreenLink/actions/workflows/ci.yml/badge.svg) ![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84) ![Kotlin](https://img.shields.io/badge/Kotlin-2.1.20-7F52FF) ![Compose](https://img.shields.io/badge/Compose-Material%203-4285F4) ![minSdk](https://img.shields.io/badge/minSdk-26-blue) ![Lint](https://img.shields.io/badge/Lint-0%20errors-brightgreen) ![Tests](https://img.shields.io/badge/Tests-1046%20JVM-25C2A0)

---

## What it does

- **Home** - saved connections with search and swipe-to-delete plus **Undo**, and recent
  sessions pinned on top for one-tap starts.
- **Overview** - connects over SSH, verifies the host-key fingerprint
  (trust-on-first-use, loud warning on change), then **create / attach / detach / delete**
  GNU Screen sessions. **Detach** asks first: it is a quiet pause icon whose only visible
  effect here is a row changing badge, yet it can drop a terminal on **another device**.
  Measured on screen 4.09.01: one `screen -X detach` lets go of exactly one display and
  does not say which, so a session also open on a laptop can lose that terminal while this
  row still reads Attached - which is why the confirmation never promises the change is
  local to this phone. (Two displays at once needs the other side to have used
  `screen -x`: the app itself attaches with `-dr`, dropping other clients on the way in.)
- **A server that moves** - editing the host or port of a saved connection drops its pinned
  host key, because a key is a statement about an endpoint, not about a row: the next connection
  probes the new address and asks you to confirm **that** fingerprint rather than silently
  trusting it or falsely crying man-in-the-middle. Everything already running follows the edit -
  a copy queue re-dials on its next handshake, the Files browser and the Overview session list
  drop a tunnel that points at the old address - so the app never keeps talking to the machine
  the host used to mean. A genuinely changed key still fails the handshake before any password
  or key leaves the phone, and `Forget saved host key` on the connection is the explicit way
  back when the address string stayed the same but the machine behind it did not.
- **Terminal** - a true VT emulator on an SSH pty with **multiple sessions as tabs**. Each tab
  survives backgrounding and even Activity teardown via a foreground service, the notification
  deep-links back into the live terminal, and leaving the terminal never kills a session.
- **In-app keyboard** - the system IME is off on the terminal screen: one-tap **^C ^D ^Z ^\**,
  ESC, TAB, sticky CTRL/ALT latches, one-shot SHIFT, CAPS, Ctrl+A, **Detach** in Screen tabs
  (the only key that ends the terminal you are looking at, so it asks for confirmation first,
  and it is absent in a plain shell tab where `C-a d` would just type a stray `d`), arrows,
  PgUp/PgDn, Del, Copy, Paste, font A-/A+, opt-in number and symbol rows, spoken key labels
  for TalkBack, and a keyboard that is part of the layout so it can never cover the text.
- **Dictation on that keyboard** - tap the mic key, speak, and a strip over the terminal shows
  the **live transcript**; tap again and the sentence is typed **at the cursor**. Enter stays
  your decision, and X throws the attempt away before a character lands. ScreenLink never
  reads the microphone: it asks for the **best recognizer the phone actually has** - ML Kit
  `MODE_ADVANCED` (Gemini Nano, on-device), the platform recognizer, then ML Kit `MODE_BASIC` -
  steps down on its own when an engine is missing or busy, and the strip **names the engine
  that is listening**, because the privacy story is not the same between them.
- **AI agents, natively** - **Codex** (`codex app-server`, JSON-RPC/JSONL), **Claude Code**
  (`claude -p --input-format stream-json --output-format stream-json`, with the SDK's stdio
  permission-prompt channel) and **OpenCode** (`opencode serve` on the remote loopback, reached
  through an SSH local port forward) stream into a native Compose transcript: messages,
  reasoning, tool calls with their output, file diffs, usage, **approval cards** and
  **structured forms** for Codex, Claude Code and OpenCode, with options, multi-select,
  "Other" free text, masked secret answers, conditional fields, booleans, numbers and
  external auth links. The composer sends follow-ups over the same structured protocol, and
  approvals are explicit - allow once, allow for session, or deny. **The agent runs detached
  in its own GNU Screen session on the server**, so a dropped SSH tunnel, a phone that sleeps
  or closing the app never kills it or the turn in flight: reconnecting re-attaches to the
  same process and the transcript keeps going (deleting the session is what ends it). The
  composer completes **slash commands** - `/help`, `/status`, `/usage`, `/models`, `/model`,
  `/compact`, `/permissions`, `/review`, `/diff`, `/share`, `/init`, `/exit` - and each one
  maps to what that harness's protocol really offers: Codex `model/list` and
  `thread/compact/start`, Claude `list_models`, `set_model` and `set_permission_mode`,
  OpenCode `GET /api/model` and `/session/:id/summarize` plus share toggles. A command the protocol cannot
  express says so plainly instead of inventing an answer, and an unknown `/…` is refused
  rather than sent to the model as a guess. `/models` comes back as a **tappable picker** -
  each row sends `/model <id>` for you, so no model id has to be copied out of a paragraph -
  a **Codex config profile** (`~/.codex/<name>.config.toml`) can be selected when starting a
  Codex session and is applied as the `-c` overrides `codex app-server` accepts, and answers
  render as **Markdown** - headings, lists,
  fenced code blocks, pipe tables, inline `code` and tappable links - while the copy action still gives you
  the original text, and anything that is not Markdown is shown exactly as written. A
  streaming turn shows a live **≈ tok/s** reading, and the turn's own row carries the exact
  **tok/s** computed from the token counts the harness reports when it finishes. Each
  session is **named after the folder it works in** - `screen-on-android`, not `Codex (3)` -
  with the **model that ran last** beside it (`screen-on-android · gpt-5`), and the model
  field opens with the model you used last on that server; you can type your own name or
  rename it later; the **workspace folder is browsed on the
  server** with breadcrumbs, using the same file browser as the Files screen. Reconnecting a session
  reloads approvals and forms that were already pending on the server, so a dropped tunnel
  does not silently park a turn. Claude interactive tools or dialogs this app cannot render
  are declined fail-closed instead of parking the turn, and OpenCode v2 forms the app cannot
  render are cancelled automatically with a transcript notice. The app never opens a PTY or
  scrapes a terminal for an agent. A foreground service owns the live transport, so the
  transcript survives navigation and rotation; session metadata and append-only JSONL
  transcripts stay on the phone (8 MB rotation, 1M-character ordinary-transcript text budget;
  pending approvals are preserved), and deleting a session stops
  the remote process if it is still live and removes both the metadata and the local
  transcript. Harness binaries are resolved through the account's real login shell (`$SHELL
  -l -i -c`, so a zsh `.zshrc` PATH is honored); the sanitized PATH is captured once per SSH
  session and common npm/nvm/Volta/Bun/pnpm/Homebrew/OpenCode locations are appended. Each
  harness then runs in its own isolated `/bin/sh -c` session, so zsh aliases, glob rules and
  startup output cannot reinterpret the machine protocol, and the resolved absolute path is
  launched directly. Disconnecting an OpenCode session terminates the private
  loopback server as well as the SSH forward.
- **File copies (SFTP)** - any file type, both directions, over the same pinned connection:
  share a file in from any app or pick files, browse the server, send; or tick remote files and
  choose one device folder. Progress rows with bytes, live speed and time left that can be
  **cancelled** and **retried**, a **Transfers** screen with a badge, copies that keep running
  when you navigate away, and no copy intentionally overwrites an existing file (a taken
  name becomes `name (1)`, and a cancelled copy leaves no half-written file on either side).
  On servers with the OpenSSH hardlink extension the final commit is atomic; without it, the
  app does a last-moment existence check before rename, leaving a narrow server-side race. A copy that
  **landed on the phone** can be **opened from its row** - straight into whatever app the
  phone has for that file type, so the file is usable without going to look for it.
- **SSH keys** - import ed25519/RSA/EC private keys (PEM, passphrase-aware) for password-less
  login, **or generate an Ed25519 pair on the phone** and copy its public line into
  `~/.ssh/authorized_keys`. Either way the private half is encrypted at rest with the Android
  Keystore, and a generated one is never written to a file: the app never copies the private
  half anywhere, and the only copy button in the key form copies the public line.
- **Tablet, landscape, three languages** - every screen adapts with the Material 3 window-size classes,
  the keyboard switches to a compact one-pad layout on a landscape phone, and the whole UI ships
  in **English, Spanish and Italian** (in-app picker, plus the per-app system setting on Android 13+).

## Screenshots

| Home | Connection / sessions | Terminal + keyboard |
|---|---|---|
| <img src="screenshots/01-home-connections.png" width="232" alt="Home: saved connections with the Open terminal card"><br>Saved connections, recent sessions pinned on top, and **Open terminal** for every live tab. | <img src="screenshots/02-connection-overview-screen-sessions.png" width="232" alt="Connection overview: host, pinned fingerprint, GNU Screen sessions"><br>The pinned fingerprint, shown **before** any credential, and the Screen sessions found on the server. | <img src="screenshots/03-terminal-in-app-keyboard-with-mic.png" width="232" alt="Terminal with the in-app keyboard, whose utility row ends in the microphone key"><br>A coding agent on a **local model**, the **History** / **Live** strip, and the in-app keyboard with its **mic key**. |

| File copies (SFTP) | Add SSH key |
|---|---|
| <img src="screenshots/04-files-send-to-server.png" width="232" alt="File copies: Send to server with the remote folder listing"><br>Direction in one tap, the destination browsed by breadcrumb, nothing sent until **Send files**. | <img src="screenshots/05-add-ssh-key.png" width="232" alt="Add SSH key: PEM paste field with an optional passphrase"><br>A PEM pasted in with an optional passphrase; Keystore-encrypted and kept out of backups. |

## Privacy, honestly

- Passwords and key passphrases are encrypted **at rest with the Android Keystore**
  (AES-256/GCM), and keys and passwords are excluded from backups and device transfer.
  A key generated in-app exists only as text in memory and then encrypted in Room: no PEM file
  is ever written on the phone, and the app never puts the private half on the clipboard - the
  form's single copy button copies the public line. (The private key field is an ordinary
  editable field, so a user can always select and copy their own key out of it; what the app
  guarantees is that IT never does.)
- Host keys are **trusted on first use**: the key exchange completes *without authenticating*,
  the real `ssh-keygen -lf` SHA-256 fingerprint is shown before any credential is sent, and a
  changed key is a **hard failure during the handshake**. One code path (`ssh/SshConnector`)
  owns that decision for the terminal, the overview and file transfer alike.
- **Dictation keeps the audio out of this app.** `RECORD_AUDIO` is declared for the mic key, but
  the microphone is opened by the **recognizer**: ScreenLink never reads an audio buffer, records
  nothing, stores nothing and uploads nothing. ML Kit Advanced/Basic and the platform on-device
  recognizer run on the phone. If no on-device recognizer exists, Android's generic platform
  recognizer may send audio to its speech service; the dictation strip names that fallback as
  **platform recognizer (may use network)**. What you dictated is then typed into the terminal, so
  it travels to **the SSH host you are connected to**, exactly like keystrokes.
- Google's own SDK does use the network around dictation: the **one-time model download** and
  **ML Kit's diagnostics** (device/app info, identifiers, latency, error codes and the *size* of
  the input and output - never their content). There is no documented opt-out for that traffic in
  the version in use, so it is declared in the Play Data Safety form rather than promised away.
- Persisted SAF grants are treated as temporary: a picked file keeps read access while a
  queue row needs it, and a device folder keeps access while it is selected or a row needs
  it. Folder changes and leaving the screen release grants no longer needed, and every
  grant left over from a previous process is cleared at startup.
- Agent sessions are **not terminal sessions**: authentication happens on the remote host,
  ScreenLink never asks for Codex/Claude/OpenCode credentials, and the app never reads agent
  output through a terminal emulator. ANSI/OSC/DCS/APC control sequences are stripped before
  Compose sees the text. The OpenCode server password is generated per session, written to a
  `0600` remote file inside a `0700` directory over stdin (never the command line), sourced
  into the server process, and **kept for the life of the session** so a reconnect can
  re-attach to the same server instead of starting a second one; deleting the session removes
  it with the directory. Cleartext HTTP is permitted only for `127.0.0.1`/`localhost`
  because the server is reached through an SSH forward. Agent transcripts are app-private
  files, deleted with the session; unlike SSH credentials they are not encrypted at rest.
- Sessions belong to you: `forceStop` and system back on the terminal **never disconnect**.

## Requirements

- **Device** - Android 8.0+ (API 26). Dictation needs a speech recognizer; **advanced mode**
  (Gemini Nano through the AICore system service) means a **Pixel 10 or Pixel 11 with a locked
  bootloader** today, and ML Kit's Basic model needs Android 12+ (API 31) plus Google's Speech
  Recognition & Synthesis. Everything else falls back to the device's own recognizer
  automatically, and the strip says which engine is in use.
- **Server** - a reachable OpenSSH server and a user account.
  - For the **terminal**: GNU Screen installed (`screen -ls` must work).
  - For **AI agents**, install and sign in to whichever harnesses you want on that host:
    Codex with `app-server` support, Claude Code with print/stream-json and stdio permission
    prompts, or OpenCode with `serve` support. Sign-in and provider configuration happen **on
    the server**, not in ScreenLink. Agent sessions also need **GNU Screen**: the harness runs
    in a detached Screen session, so losing the SSH connection pauses the app's view of it
    instead of killing a turn that is already running.

## Build

Needs the Android SDK (`sdk.dir` in `local.properties`) and **JDK 17**. The Gradle/Kotlin
build scripts currently fail on JDK 25 (`IllegalArgumentException: 25.0.5.1`); CI pins
Temurin 17.

```bash
./gradlew :app:assembleDebug                # debug APK -> app/build/outputs/apk/debug/
./gradlew :app:assembleRelease              # unsigned unless release signing is supplied

# Private release signing (never commit the key):
./gradlew :app:assembleRelease \
  -Pscreenlink.releaseKeystore=/path/to/release.p12 \
  -Pscreenlink.releaseStorePassword=... \
  -Pscreenlink.releaseKeyAlias=... \
  -Pscreenlink.releaseKeyPassword=...
./gradlew :app:testDebugUnitTest            # 1046 JVM tests (7 E2E tests skip unless configured)
./gradlew :app:lint                         # 0 errors / 0 warnings, all variants
./gradlew :app:connectedDebugAndroidTest    # on-device SSH + SFTP + screen lifecycle
```

CI ([`ci.yml`](.github/workflows/ci.yml)) runs that same gate on every push and pull request;
the emulator suite stays a local step. Pushing a `v*` tag that matches `versionName` publishes
the **debug APK** to a [release](https://github.com/fulvius31/ScreenLink/releases). That asset
is intentionally debuggable and signed with the checked-in public sideload key, so it is for
sideloading/community distribution only: a Play upload needs a private release key and a
release build.

([`release.yml`](.github/workflows/release.yml)) - debuggable on purpose for sideload testing,
because an unsigned release APK cannot be installed. It is signed with a throwaway key checked
into `keystore/`, so a new release installs over the one already on the phone and keeps your
pinned host keys. **That debug key is public and is not a production identity.** For real
distribution, build a release APK signed with the private keystore described above.

### Local end-to-end test (SSH + mock harnesses)

The three native harness transports have an opt-in JVM end-to-end suite that runs against a
real loopback SSH server and the mock harness binaries in `tools/e2e`:

```bash
./tools/e2e/run-local-e2e.sh
./tools/e2e/run-local-e2e.sh --real   # smoke-test installed Codex/Claude/OpenCode
```

The script creates temporary host/client keys, starts a loopback-only `sshd`, exports the test
environment, runs the E2E tests with `--rerun-tasks`, and cleans up on exit. The mock suite
covers Codex JSON-RPC approvals and streaming, Claude stream-json permissions and structured
questions, and OpenCode v2 HTTP/SSE hydration, typed forms, form cancellation, permissions,
streaming and reconnect behavior. The `--real` smoke tests verify the real Codex and Claude
wire paths and, when an OpenCode binary is installed, real OpenCode server startup, session
creation and SSE readiness. Expired credentials are accepted as long as the harness reaches a
terminal result. The `--real` sshd deliberately exposes a minimal `PATH` and runs the account's
real login shell (zsh included), so the suite exercises the same login-PATH resolution the app
uses on a normal server. See [`tools/e2e/README.md`](tools/e2e/README.md) for details. The E2E
tests are skipped by the normal CI gate unless their environment variables are set.

Kotlin 2.1.20 and Jetpack Compose (Material 3), Room plus the Android Keystore,
`com.github.mwiede:jsch:2.28.8` with `org.bouncycastle:bcprov-jdk18on:1.86`, compile/target
SDK 36, and the terminal emulator and rendering view **vendored into this app's own package** -
rewritten in Kotlin from [termux/termux-app](https://github.com/termux/termux-app) `v0.118.0`
(Apache-2.0), with the attribution in [`NOTICE`](NOTICE) and, as Apache-2.0 requires of the
distributed artifact, inside the APK as `app/src/main/assets/NOTICE.txt`.

JSch's modern defaults are used, but its default MAC list still advertises HMAC-SHA1.
ScreenLink pins the SSH policy in `ssh/SshAlgorithmPolicy.kt`: SHA-2 MACs only, AEAD/CTR
ciphers only, and modern host-key/public-key algorithms only. A server that cannot
negotiate that policy is refused rather than silently downgraded; `ssh-rsa`, SHA-1
key exchange, AES-CBC and 3DES are not offered.

Host keys are pinned per connection. Editing a connection's host or port clears the pin
automatically, and the connection form has an explicit **Forget saved host key** action for
the case where the address stayed the same but the machine behind it changed (a different
host at the same IP, a rebuilt sshd). Forgetting re-runs first contact, so the next connect
shows the fingerprint and waits for your confirmation before any password or key is sent.
A timeout names the address the app actually dialed, so an edited profile that does not
connect tells you whether the new address is being tried or is simply unreachable.

## Use it

1. Download the debug APK from the [latest release](https://github.com/fulvius31/ScreenLink/releases) and install it (`adb install -r screenlink-*.apk` also works).
2. **Add connection** - name, user, host, port, password; optionally a key (imported or
   generated under **SSH keys**) and a default screen session to auto-attach.
3. Tap the connection - it connects, verifies the fingerprint, lists screen sessions.
4. **Create** a session, **attach** for a live terminal, **detach**, **delete**. Inside the
   terminal just **drag** to read Screen's real server-side history: a status row carries the
   **History** chip and, on the right, **Live** at the prompt or a **Live** pill that drops you
   back to it.
5. **AI agents** - Home -> **AI agents** (or a connection -> **Open AI agents**). Pick the
   server, tap **Check server**, choose the workspace (absolute path or `~/project`), an
   optional model and a permission mode, then **Start session** on Codex, Claude Code or
   OpenCode. Approval cards show the exact command, input, reason and suggested rules; answer
   with **Allow once**, **Allow for session** or **Deny**. Codex and Claude questions render as a
   native form (options, multi-select, "Other" free text, masked secrets); OpenCode v2 forms
   add conditional fields, booleans, numbers, multi-selects and external auth links. Claude
   MCP elicitation is declined fail-closed, Codex MCP elicitation is declined rather than
   parking the turn, and other Claude interactive tools the app cannot render are denied
   fail-closed.
   The transcript and its session row survive leaving the screen. **Reconnect** resumes the
   harness session where it supports it; **Delete** stops a live remote process and removes the
   local transcript.

## Known limits

- Android 14/15 cap `dataSync` foreground services (roughly 6 h/day on 15), so a killed process
  ends the tunnels; GNU Screen itself keeps running server-side and is re-attachable at any time.
  The same cap applies to native agent sessions: if Android reclaims the service, the remote
  harness may keep running server-side, and the transcript can be reconnected (Codex thread,
  Claude session, or OpenCode session) from the saved row.
- Approval cards cover command, file-change, permission and structured user-input requests,
  including Claude's `AskUserQuestion` tool. "Allow for session" is only offered when the
  harness supplied a concrete session-scoped rule or a saveable OpenCode resource; Claude
  suggestions are re-scoped to `destination: "session"` and are never written to user or project
  settings. Codex MCP elicitation is declined, and Claude MCP elicitation is declined
  fail-closed. Other Claude interactive tools are denied fail-closed, and Claude dialogs that
  ScreenLink cannot render are not declared, so newer CLIs degrade to their no-dialog behavior
  instead of parking a dialog the app cannot answer.
- OpenCode's v2 API supports the read-only **plan** agent, session edit permissions and
  **interactive forms** (conditional fields, booleans, numbers, multi-selects and external
  auth links). On the older v1 API those session-level choices are not available, and v1 has
  no form API, so ScreenLink supports its permission cards only and says so in the
  transcript. On v2, a form the app cannot render safely (unknown field type, unsafe external
  link, duplicate/invalid keys, or an oversized form) is cancelled automatically with a
  localized notice instead of leaving the turn parked. Reconnecting a live v2 session
  reloads pending permissions and forms. OpenCode model selection expects `provider/model`;
  other harnesses use their own model id.
- Agent output is capped at 120k characters per event, the rendered timeline at 4000 entries
  with a 1M-character ordinary-transcript text budget (pending approvals are preserved), and
  each JSONL transcript rotates at 8 MB. Those bounds
  are deliberate: a runaway tool must not be able to OOM the phone. An error that the harness
  reports as non-terminal (for example a denied tool call that the turn continues past) is
  shown in the transcript without leaving the live session permanently marked ERROR.
- The **tokens-per-second** reading is honest about what it can measure: while a turn streams the
  harness has only sent characters, so the live number is an estimate (characters ÷ 4) and is
  shown as `≈ N tok/s`. The exact figure appears on the finished turn's row, computed from the
  token counts that harness reports, over the window the model was actually writing - prompt
  handling, approval waits and tool calls are not counted as generation. A turn that generated no
  text, or a window shorter than two seconds, reports nothing rather than a made-up number, and
  harnesses that send no usage data (an interrupted Claude turn) simply show no rate.
- The model the agent form **remembers** is the one that ran last on that server, not a live
  catalogue check. If the harness no longer offers it, clear the field for the harness default or
  pick a current one from the `/models` picker inside a session.
- **Advanced dictation is alpha software on a short list of devices** (`1.0.0-alpha1`, no
  compatibility promise): Pixel 10/11 only, never with an unlocked bootloader, model downloaded
  on demand (hundreds of MB), one app at a time, inference only in the foreground. Any of those
  falls through to the device's own recognizer, so the feature survives.
- Recognition of shell punctuation is inherently fuzzy - say "slash", "pipe", "space" out loud,
  or finish the command with the keyboard. Dictated text is never auto-executed.

## License

[Apache-2.0](LICENSE) - see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). The vendored terminal
code originates from [termux/termux-app](https://github.com/termux/termux-app) (Apache-2.0), was
rewritten in Kotlin, and now lives in this app's own package; each vendored package repeats the
credit in its `package-info.java` and it ships inside the APK as `assets/NOTICE.txt`. Third-party
dependencies keep their own licenses. ML Kit's GenAI APIs are additionally governed by Google's
[ML Kit GenAI APIs Additional Terms of Service](https://developers.google.com/ml-kit/terms),
accepted on first use of the API on device.
