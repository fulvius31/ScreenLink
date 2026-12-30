# Known limits

Part of the [ScreenLink](../README.md) docs. What the app does not do - and why.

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
- Agent output is capped at 120k characters per event. The live `AgentTimeline` window keeps
  4000 entries / 1M characters; pending approvals are exempt from the entry cap and every
  approval row (resolved or not) is exempt from the text budget, so the character bound is not
  strict while approval cards are present. Older rows are paged in on demand from the JSONL log;
  paging can recover only the last two rotated log generations (8 MB each - a second rotation
  discards older history), and loaded older pages are capped by the same 4000-entry / 1M-character
  budget. Those bounds are deliberate: a runaway tool must not be able to OOM the phone. An error
  that the harness reports as non-terminal (for example a denied tool call that the turn continues
  past) is shown in the transcript without leaving the live session permanently marked ERROR.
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
  on demand (hundreds of MB), one app at a time, inference only in the foreground. Missing/busy
  AICore falls through to the device recognizer; disk-full and outdated-AICore failures show their
  own error rather than pretending the fallback answers them.
- Recognition of shell punctuation is inherently fuzzy - say "slash", "pipe", "space" out loud,
  or finish the command with the keyboard. Dictated text is never auto-executed.
