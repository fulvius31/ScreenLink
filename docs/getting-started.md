# Getting started

Part of the [ScreenLink](../README.md) docs; the full index is in the
[README](../README.md).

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

## Install and first connection

1. Download the debug APK from the [latest
   release](https://github.com/fulvius31/ScreenLink/releases) and install it
   (`adb install -r screenlink-*.apk` also works). Building it yourself:
   [building.md](building.md).
2. **Add connection** - name, user, host, port, password; optionally a key (imported or
   generated under **SSH keys**) and a default screen session to auto-attach.
3. Tap the connection - it connects, verifies the fingerprint, lists screen sessions.
4. **Create** a session, **attach** for a live terminal, **detach**, **delete**. Inside the
   terminal just **drag** to read Screen's real server-side history: a status row carries the
   **History** chip and, on the right, **Live** at the prompt or a **Live** pill that drops you
   back to it.

For the AI agents tab - starting sessions, approvals, forms and reconnecting - see
[ai-agents.md](ai-agents.md).

## Installing over an existing build

The release APKs are signed with a throwaway debug key generated fresh on each CI run, and a
local debug build is signed with your machine's own key. No two of those signatures match, so
installing one over a differently signed install (an earlier release, or a locally built APK)
needs an **uninstall first** - which discards the saved connections, pinned host keys and
Keystore-encrypted SSH keys. See [building.md](building.md) for the signing details.
