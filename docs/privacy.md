# Privacy, honestly

Part of the [ScreenLink](../README.md) docs.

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
