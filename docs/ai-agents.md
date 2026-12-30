# AI agents, natively

Part of the [ScreenLink](../README.md) docs. ScreenLink drives coding agents through their
machine protocols: **Codex** (`codex app-server`, JSON-RPC/JSONL), **Claude Code**
(`claude -p --input-format stream-json --output-format stream-json`, with the SDK's stdio
permission-prompt channel) and **OpenCode** (`opencode serve` on the remote loopback, reached
through an SSH local port forward). The app never opens a PTY or scrapes a terminal for an
agent.

## Discovering OpenCode servers

The New session screen scans the host over SSH for every running `opencode serve`/`web`
process (its port from `ss`, its workspace from `/proc/<pid>/cwd`) and probes each one
through a temporary forward for its API version and session list. ScreenLink's own
detached servers are recognised by their recorded port/password files and attach with
those; a user-started server attaches when it answers without a password, and is
marked password-protected when it answers 401. Attaching forwards the existing server
instead of starting a private one — terminating the local session only detaches,
never kills an external server.

## How it works

The harnesses stream into a native Compose transcript: messages,
reasoning, tool calls with their output, file diffs, usage, **approval cards** and
**structured forms** for Codex, Claude Code and OpenCode, with options, multi-select,
"Other" free text, masked secret answers, conditional fields, booleans, numbers and
external auth links. The composer sends follow-ups over the same structured protocol, and
approvals are explicit - allow once, allow for session, or deny. **The agent runs detached
in its own GNU Screen session on the server**, so a dropped SSH tunnel, a phone that sleeps
or closing the app never kills it or the turn in flight: reconnecting re-attaches to the
same process and the transcript keeps going (deleting the session is what ends it). The
composer completes **slash commands** - `/help`, `/status`, `/usage`, `/models`, `/model`,
`/compact`, `/clear`, `/permissions`, `/review`, `/diff`, `/share`, `/jobs`, `/background`,
`/init`, `/exit` - and each one maps to what that harness's protocol really offers: Codex
`model/list`, `thread/compact/start` and `thread/start` with `sessionStartSource: "clear"`,
Claude `list_models`, `set_model` and `set_permission_mode` (its own processor runs `/clear`
and answers with `conversation_reset`), OpenCode `GET /api/model`, `/session/:id/summarize`,
share toggles and a replacement `POST /api/session` for `/clear`. A command the protocol cannot
express says so plainly instead of inventing an answer, and an unknown `/…` is refused
rather than sent to the model as a guess. **What a particular server does not have is measured, not
version-guessed**: when both spellings of one command's route answer 404, that server stops offering it
in the composer (typed, it still explains itself) - so a v2 build whose share routes moved does not go
on advertising `/share`. `/models` comes back as a **tappable picker** -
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
does not silently park a turn; on OpenCode it also re-reads the session's newest assistant
message, so the part of the answer produced while the app was disconnected is merged back
into the transcript instead of leaving a partial row marked as still streaming. Opening the
transcript on an already-live session performs the same read, so a turn that finished while
the screen was away is repaired without disconnecting first.
**Work the harness runs in the background is visible too**:
OpenCode keeps shells, subagents and code-mode jobs running after the turn that started them,
and ScreenLink shows them - a **Background work** card listing each job with its kind, state
and command, background shells appearing as their own live rows (they are reported outside
the tool call, on `session.shell.started/ended`), a running tool's `tool.progress` metadata
instead of silence, and the inbox events by which a background result reaches the agent.
`/jobs` re-reads the list, `/subagents` shows only the child sessions the parent
spawned, read from the session list by `parentID` rather than the experimental job list
(each openable as its own session), `/background` moves the blocking tools into background observation. On Codex, `/subagents` lists descendant threads and opening one resumes it as a live session with its persisted history loaded; on Claude Code it enumerates the sub-agent transcripts under the parent session on the host, and opening one shows a read-only transcript, since a Claude sub-agent has no resumable live process.
and a running job can be cancelled from the card. A child session's text is never merged into
the answer you are reading: every event is attributed to the session that owns it. The job
list route is marked *experimental* by OpenCode, so a server that has no such route says so
once and hides the card rather than failing the session. Claude interactive tools or dialogs this app cannot render
are declined fail-closed instead of parking the turn, and OpenCode v2 forms the app cannot
render are cancelled automatically with a transcript notice. A foreground service owns the live transport, so the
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

## Starting and keeping a session

The **AI agents** item in the bottom bar is the **history**: every
session this device has run, on **every server**, newest first, each row carrying a chip naming
the machine it ran on, with **Open** (or **Reconnect** when the transport is down), rename and
**Delete**. **New session** opens the setup on a screen of its own: pick the
server, tap **Check server**, choose the workspace (absolute path or `~/project`), an
optional model and a permission mode, then **Start session** on Codex, Claude Code or
OpenCode. A connection's **Start a new AI session** lands there with that server already chosen. Approval cards show the exact command, input, reason and suggested rules; answer
with **Allow once**, **Allow for session** or **Deny**. Codex and Claude questions render as a
native form (options, multi-select, "Other" free text, masked secrets); OpenCode v2 forms
add conditional fields, booleans, numbers, multi-selects and external auth links. Claude
MCP elicitation is declined fail-closed, Codex MCP elicitation is declined rather than
parking the turn, and other Claude interactive tools the app cannot render are denied
fail-closed.

The transcript and its session row survive leaving the screen. **Reconnect** resumes the
harness session where it supports it; on OpenCode it also re-reads the session's newest assistant
message, so an answer that completed while the app was disconnected reappears instead of staying a
partial row - matched by the **server's own message id**, never by comparing the host's clock with
the phone's, which is what used to lose that tail on a machine running a few seconds behind. The
same read runs when a transcript is opened on a session that never dropped. **Delete** stops a live
remote process and removes the local transcript.
