# Features, in detail

Part of the [ScreenLink](../README.md) docs. The short version is on the README; this is every
screen and behavior, in detail.

## Home

- **Home** - saved connections with search and swipe-to-delete plus **Undo**. Recent
  sessions live in the Terminal launcher, not on Home.

## The bottom bar

- **Bottom bar** - the four app-level places (Connections, Terminal, Transfers, AI agents) are
  one tap away from each other on a **floating Material 3 pill** - rounded, raised, lifted off the
  bottom edge with the window showing around it - each item carrying a live badge: the
  terminal tabs with a transport up, the copy queue (the same badge rule the Files screen uses,
  red when copies failed) and the agent sessions **doing work** (an attached harness sitting idle
  is not counted: a badge that says "running" when nothing runs is a badge that gets ignored) -
  red when one is waiting on an approval. The bar has its own short labels, one line each, and it
  stops at the same 720 dp column the screens use instead of stretching across a tablet. What a
  badge means is **spoken**: material3 deletes whatever the icon slot claims as soon as an item has
  a label, so the count rides on the label and TalkBack hears "Copies: 2 failed" rather than
  "Copies". **The Transfers screen starts copies too**: its **Copy files** button offers *Send to
  server* and *Copy to device*, opening the browser **on the server that queue last used** rather
  than asking for the machine again. The bar follows the route rather than a stored
  selection, so a screen it does not own (a transcript, a form, the share browser) never shows it,
  and on the terminal it gives its slot to the in-app keyboard rather than costing the terminal rows
  to read. Those four destinations carry **no Up arrow**: they have no parent to go up to, and an
  arrow there duplicated the bar and promised a hierarchy that does not exist.

## Connection overview and Screen sessions

- **Overview** - connects over SSH, verifies the host-key fingerprint
  (trust-on-first-use, loud warning on change), then **create / attach / detach / delete**
  GNU Screen sessions. **Detach** asks first: it is a quiet pause icon whose only visible
  effect here is a row changing badge, yet it can drop a terminal on **another device**.
  Measured on screen 4.09.01: one `screen -X detach` lets go of exactly one display and
  does not say which, so a session also open on a laptop can lose that terminal while this
  row still reads Attached - which is why the confirmation never promises the change is
  local to this phone. (Two displays at once needs the other side to have used
  `screen -x`: the app itself attaches with `-dr`, dropping other clients on the way in.)

## Terminal

- **Terminal** - a true VT emulator on an SSH pty with **multiple sessions as tabs**. Each tab
  survives backgrounding and even Activity teardown via a foreground service, the notification
  deep-links back into the live terminal, and leaving the terminal never kills a session.

## The in-app keyboard

- **In-app keyboard** - the system IME is off on the terminal screen: one-tap **^C ^D ^Z ^\**,
  ESC, TAB, sticky CTRL/ALT latches, one-shot SHIFT, CAPS, Ctrl+A, **Detach** in Screen tabs
  (the only key that ends the terminal you are looking at, so it asks for confirmation first,
  and it is absent in a plain shell tab where `C-a d` would just type a stray `d`), arrows,
  PgUp/PgDn, Del, Copy, Paste, font A-/A+, opt-in number and symbol rows, spoken key labels
  for TalkBack, and a keyboard that is part of the layout so it can never cover the text.

## Dictation

- **Dictation on that keyboard** - tap the mic key, speak, and a strip over the terminal shows
  the **live transcript**; tap again and the sentence is typed **at the cursor**. Enter stays
  your decision, and X throws the attempt away before a character lands. ScreenLink never
  reads the microphone: it asks for the **best recognizer the phone actually has** - ML Kit
  `MODE_ADVANCED` (Gemini Nano, on-device), the platform recognizer, then ML Kit `MODE_BASIC` -
  steps down on its own when an engine is missing or busy, and the strip **names the engine
  that is listening**, because the privacy story is not the same between them.

## AI agents

- **AI agents, natively** - **Codex**, **Claude Code** and **OpenCode** stream into a native
  Compose transcript: messages, reasoning, tool calls with their output, file diffs, usage,
  **approval cards** and **structured forms**. The agent runs detached in its own GNU Screen
  session on the server, so a dropped tunnel, a sleeping phone or a closed app never kills it
  or the turn in flight. Full detail: [ai-agents.md](ai-agents.md).

## File copies (SFTP)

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

## SSH keys

- **SSH keys** - import ed25519/RSA/EC private keys (PEM, passphrase-aware) for password-less
  login, **or generate an Ed25519 pair on the phone** and copy its public line into
  `~/.ssh/authorized_keys`. Either way the private half is encrypted at rest with the Android
  Keystore, and a generated one is never written to a file: the app never copies the private
  half anywhere, and the only copy button in the key form copies the public line.

## Tablet, landscape, three languages

- **Tablet, landscape, three languages** - every screen adapts with the Material 3 window-size classes,
  the keyboard switches to a compact one-pad layout on a landscape phone, and the whole UI ships
  in **English, Spanish and Italian** (in-app picker, plus the per-app system setting on Android 13+).
