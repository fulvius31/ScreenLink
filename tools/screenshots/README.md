# README screenshots

The images under `screenshots/` are captured from the current app on a
phone-sized emulator, against a throwaway demo server. Nothing in them is a
real machine: every connection, host, key and file is mock data.

## The mock data

Saved connections (the first is the only live one):

| Name | User@host |
|---|---|
| demo-vps | demo@localhost:2222 |
| dgx-spark | dev@192.0.2.15 |
| home-nas | admin@192.0.2.10 |
| media-box | media@192.0.2.30 |
| pi-lab | pi@192.0.2.21 |

`192.0.2.0/24` is the RFC 5737 documentation range, so the three fake servers
can never be dialled by accident.

The live server is a throwaway `debian:bookworm-slim` container with a `demo`
account (home `/home/demo`), GNU Screen, Python 3 and the E2E mock harnesses
from `tools/e2e/mock-bin`. Its sshd runs with `ForceCommand
/opt/e2e/force-command.sh` and `SetEnv SCREENLINK_E2E_MOCK_BIN=...` so the
app's harness detection and agent sessions speak the real Codex, Claude Code
and OpenCode protocols against the mocks:

- `codex app-server` — one message and one command approval.
- `claude -p --input-format stream-json ...` — a message, a permission card,
  and an `AskUserQuestion` form when the prompt mentions a question.
- `opencode serve` — the v2 HTTP/SSE server with forms and permissions.

The mock binaries answer `--version`, `login status`/`auth status` and
`serve --help` too, which is what the app's **Check server** probe runs.

The SFTP start folder is `/home/demo/workspace`, with `api-server/`, `docs/`,
`backups/`, `logs/`, `deploy.sh` and `notes.md`. The agent sessions used for
the screenshots run in `~/workspace/api-server` (Codex) and `~/workspace/docs`
(Claude Code), and are named after those folders.

Screen 5.x (Alpine 3.24's package) closes a detached window whose stdin is a
FIFO, so the demo server deliberately uses Debian's Screen 4.09.

## Capturing

1. A phone AVD at 1080×2404 / 390 dpi (`adb shell wm size` / `wm density`),
   dark mode (`adb shell cmd uimode night yes`), and SystemUI demo mode for a
   clean status bar (a fixed clock, full Wi-Fi, 100% battery, notifications
   hidden).
2. `adb reverse tcp:2222 tcp:2222` so the app's `demo@localhost:2222` reaches
   the container.
3. Capture at 1080×2404, then scale to 864×1923 (`-resize 80%`). The
   full-size captures live in `screenshots/raw/` (git-ignored); the committed
   images are flattened to RGB.

## The screens

- `01-home-connections.png` — Home with the five saved connections and the
  live-tab **Open terminal** card.
- `02-connection-overview-screen-sessions.png` — the overview after the
  first-contact host-key confirmation: the pinned fingerprint,
  `SSH · port 2222`, and two GNU Screen sessions.
- `03-terminal-in-app-keyboard-with-mic.png` — the attached `api-server`
  session scrolled into server-side history (the History/Live strip), with the
  in-app keyboard and its **Dictate** key.
- `04-files-send-to-server.png` — Files in Send-to-server mode, the remote
  folder `/home/demo/workspace` browsed by breadcrumb, nothing selected yet.
- `05-add-ssh-key.png` — Add SSH key with the throwaway PEM and a masked
  passphrase.
- `06-agents-history.png` — the AI agents history with one Codex session
  (`api-server`) and one Claude Code session (`docs`), both waiting for an
  answer.
- `07-new-agent-session.png` — New session with the server checked: Codex,
  Claude Code and OpenCode all report **Installed** with their version and
  sign-in state.
- `08-agent-approval-card.png` — the Codex transcript: the mock's message and
  a command approval card (Allow once / Allow for session / Deny).
- `09-agent-structured-form.png` — the Claude transcript: an `AskUserQuestion`
  form with staging/prod options, an Other answer and Send answers.
