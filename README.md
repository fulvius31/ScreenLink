# ScreenLink

**Your Linux machines in your pocket.** A real GNU Screen terminal over SSH for Android —
and the native home for **Codex, Claude Code and OpenCode** on your own servers: agents that
keep running when the app, the network or the phone does not.

![CI](https://github.com/fulvius31/ScreenLink/actions/workflows/ci.yml/badge.svg) ![Android](https://img.shields.io/badge/Android-8.0%2B-3DDC84) ![Kotlin](https://img.shields.io/badge/Kotlin-2.1.20-7F52FF) ![Compose](https://img.shields.io/badge/Compose-Material%203-4285F4) ![minSdk](https://img.shields.io/badge/minSdk-26-blue) ![Lint](https://img.shields.io/badge/Lint-0%20errors-brightgreen) ![Tests](https://img.shields.io/badge/Tests-1391%20JVM-25C2A0)

| Home | Connection / sessions | Terminal + keyboard |
|---|---|---|
| <img src="screenshots/01-home-connections.png" width="232" alt="Home: saved connections with the Open terminal card"><br>Saved connections with their mock user@host, and **Open terminal** for the live tab. | <img src="screenshots/02-connection-overview-screen-sessions.png" width="232" alt="Connection overview: host, pinned fingerprint, GNU Screen sessions"><br>The pinned fingerprint, shown **before** any credential, and the Screen sessions found on the server. | <img src="screenshots/03-terminal-in-app-keyboard-with-mic.png" width="232" alt="Terminal with the in-app keyboard, whose utility row ends in the microphone key"><br>A live GNU Screen tab with its server-side history, the **History** / **Live** strip, and the in-app keyboard with its **mic key**. |

| File copies (SFTP) | Add SSH key |
|---|---|
| <img src="screenshots/04-files-send-to-server.png" width="232" alt="File copies: Send to server with the remote folder listing"><br>Direction in one tap, the destination browsed by breadcrumb, nothing sent until **Send files**. | <img src="screenshots/05-add-ssh-key.png" width="232" alt="Add SSH key: PEM paste field with an optional passphrase"><br>A PEM pasted in with an optional passphrase; Keystore-encrypted and kept out of backups. |

| AI agents | New agent session |
|---|---|
| <img src="screenshots/06-agents-history.png" width="232" alt="AI agents: session history with per-server chips"><br>Every session this device has run, newest first, each row naming its server and harness. | <img src="screenshots/07-new-agent-session.png" width="232" alt="New agent session: server checked, Codex, Claude Code and OpenCode detected"><br>The server checked: each harness reports **Installed** with its version and sign-in state. |

| Approval card | Structured form |
|---|---|
| <img src="screenshots/08-agent-approval-card.png" width="232" alt="Agent transcript with an approval card"><br>The agent streams into the transcript; a command waits in an **approval card** — allow once, for the session, or deny. | <img src="screenshots/09-agent-structured-form.png" width="232" alt="Agent transcript with a structured question form"><br>A structured question renders natively: options, an **Other answer**, and Send answers. |

> **Built with — and for — local LLMs.** ScreenLink was built using my local models together
> with Codex, Claude and opencode, and it doubles as my phone's window into them: instead of
> opening the laptop every time, I fire up ScreenLink to check in on those agents from anywhere
> — the sessions keep running, and so do the agents.

## Why ScreenLink

- **A real terminal, not a chat box.** True VT emulation on an SSH pty, multi-tab GNU Screen
  sessions, and a full in-app keyboard with Ctrl/Alt latches — touch scrolling never fires
  arrow keys at your shell, and the keyboard is part of the layout, so it can never cover
  your text. Dictation types at the cursor and never auto-executes.
- **Nothing dies when you leave.** Terminal tabs survive backgrounding and Activity teardown
  via a foreground service. AI agents run detached in their own server-side Screen session:
  a dropped tunnel pauses the view, never the turn in flight — reconnect and you are back in
  the same process, transcript intact.
- **AI agents, natively.** Codex, Claude Code and OpenCode stream into a Compose transcript
  with approval cards, structured forms, file diffs, usage and slash commands. No terminal
  scraping, no PTY guesswork. → [docs/ai-agents.md](docs/ai-agents.md)
- **It survives messy networks.** Wi-Fi→5G handovers and VPN tunnels re-dial into the *same*
  session; a timeout names the path that died; packet sizes stay under what mobile tunnels
  silently drop. → [docs/network.md](docs/network.md)
- **Private by default.** Credentials encrypted at rest with the Android Keystore and kept
  out of backups; host keys pinned, with the fingerprint shown before any credential leaves
  the phone; dictation audio is never read by the app. → [docs/privacy.md](docs/privacy.md)
- **Yours.** Material 3 from phone to tablet, English / Spanish / Italian, Apache-2.0.

## Quick start

1. Install the debug APK from the [latest
   release](https://github.com/fulvius31/ScreenLink/releases) — or build it yourself
   ([docs/building.md](docs/building.md)).
2. **Add connection**: name, host, user, password — or an SSH key, imported or generated on
   the phone.
3. Tap it: fingerprint check, then **create / attach / detach / delete** GNU Screen sessions.
4. Or open **AI agents** and start Codex, Claude Code or OpenCode on that server — the
   workspace is browsed on the server, and approvals land as cards you answer.

Needs **Android 8.0+** and an OpenSSH server with **GNU Screen**. For agents, install and sign
in to your harness *on the server*. Full walkthrough:
[docs/getting-started.md](docs/getting-started.md).

## Docs

| Doc | What's inside |
|---|---|
| [Getting started](docs/getting-started.md) | Requirements, install, the full walkthrough |
| [Features](docs/features.md) | Every screen and behavior, in detail |
| [AI agents](docs/ai-agents.md) | Codex / Claude Code / OpenCode: transports, approvals, forms, slash commands, background work |
| [Network & security](docs/network.md) | Host-key pinning, VPN handovers, path-aware failures, tunnel-safe packets, the SSH algorithm policy |
| [Privacy](docs/privacy.md) | The full privacy story, honestly |
| [Known limits](docs/known-limits.md) | What the app does not do — and why |
| [Building](docs/building.md) | Build, test, E2E, CI, releases and signing |

## Privacy, in one paragraph

Passwords and key passphrases are encrypted at rest with the Android Keystore (AES-256/GCM)
and excluded from backups and device transfer. Host keys are trusted on first use, the real
`ssh-keygen -lf` fingerprint is shown before any credential is sent, and a changed key is a
hard failure during the handshake. The mic is opened by the platform recognizer, never by
ScreenLink: the app reads no audio, records nothing and uploads nothing. What Google's own SDK
does send around dictation is declared, not promised away — the full version is in
[docs/privacy.md](docs/privacy.md).

## License

[Apache-2.0](LICENSE) — see [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE). The vendored terminal
code originates from [termux/termux-app](https://github.com/termux/termux-app) (Apache-2.0),
was rewritten in Kotlin, and lives in this app's own package; each vendored package repeats
the credit in its `package-info.java` and it ships inside the APK as `assets/NOTICE.txt`.
Third-party dependencies keep their own licenses. ML Kit's GenAI APIs are additionally
governed by Google's [ML Kit GenAI APIs Additional Terms of
Service](https://developers.google.com/ml-kit/terms), accepted on first use of the API on
device.
