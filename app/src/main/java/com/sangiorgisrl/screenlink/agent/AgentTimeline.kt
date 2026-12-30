package com.sangiorgisrl.screenlink.agent

/**
 * One rendered item in the native agent conversation. This is deliberately not a
 * terminal row: each item carries the semantics the UI needs (a message, a tool
 * call with its output, a diff, an approval).
 */
sealed interface AgentTimelineEntry {
    val id: String
    val at: Long

    data class UserMessage(
        override val id: String,
        override val at: Long,
        val text: String,
    ) : AgentTimelineEntry

    data class AssistantMessage(
        override val id: String,
        override val at: Long,
        val text: String,
        val streaming: Boolean,
        /**
         * When the most recent delta extended this row, or null when the row
         * arrived complete and no streaming window was ever observed. The span
         * from [at] to here is the time this row spent being written; a turn's
         * generation window is the sum of those spans, so tool runs and approval
         * waits between rows stay out of the rate.
         */
        val lastDeltaAt: Long? = null,
    ) : AgentTimelineEntry

    data class ReasoningMessage(
        override val id: String,
        override val at: Long,
        val text: String,
        val streaming: Boolean,
        /** As [AssistantMessage.lastDeltaAt]: the row's last observed delta. */
        val lastDeltaAt: Long? = null,
    ) : AgentTimelineEntry

    data class ToolCall(
        override val id: String,
        override val at: Long,
        val name: String,
        val input: String? = null,
        val output: String? = null,
        val status: String = "running",
        val exitCode: Int? = null,
    ) : AgentTimelineEntry

    data class Diff(
        override val id: String,
        override val at: Long,
        val path: String?,
        val patch: String,
    ) : AgentTimelineEntry

    data class Approval(
        override val id: String,
        override val at: Long,
        val approval: AgentApproval,
        val decision: ApprovalDecision? = null,
        /** True once the client answered or the server cleared the request. */
        val resolved: Boolean = false,
        /** True only when this app sent the answer. */
        val resolvedByUser: Boolean = false,
        /** True when the user explicitly cancelled a form. */
        val cancelledByUser: Boolean = false,
    ) : AgentTimelineEntry

    data class Notice(
        override val id: String,
        override val at: Long,
        val text: String,
        /** Stable code for localized protocol/status notices. */
        val kind: AgentStatusKind? = null,
        val arg1: String? = null,
        val arg2: String? = null,
    ) : AgentTimelineEntry

    /** A `/models` catalogue the user answers by tapping, not by copying. */
    data class ModelChoices(
        override val id: String,
        override val at: Long,
        val models: List<AgentModelChoice>,
        val current: String? = null,
    ) : AgentTimelineEntry

    /** A `/btw` side answer: asked from context, never part of the conversation. */
    data class Aside(
        override val id: String,
        override val at: Long,
        val question: String,
        val text: String,
    ) : AgentTimelineEntry

    /**
     * The background jobs of this session, as last read from the harness. One row at
     * a time: `/jobs` and every background event refresh it in place instead of
     * appending another copy of a list that only ever changes.
     */
    data class BackgroundJobs(
        override val id: String,
        override val at: Long,
        val jobs: List<AgentBackgroundJob>,
    ) : AgentTimelineEntry

    data class Error(
        override val id: String,
        override val at: Long,
        val message: String,
    ) : AgentTimelineEntry

    data class TurnBoundary(
        override val id: String,
        override val at: Long,
        val status: String,
        val usage: AgentUsage? = null,
        /**
         * Milliseconds this turn spent actually generating: the sum of the spans
         * its generated rows streamed over, each row contributing its first delta
         * to its last. Gaps between rows - tool runs, approval waits, harness
         * overhead - are not the model writing and stay out. Null when the turn
         * produced nothing observable to time. Derived from the event timestamps,
         * so replaying the persisted log rebuilds the same number.
         */
        val generationMs: Long? = null,
    ) : AgentTimelineEntry
}

/**
 * Pure reducer from normalized events to the timeline. Kept separate from the
 * store so the ordering/coalescing rules are JVM-testable and so a replay of the
 * persisted event log produces exactly the same screen.
 */
data class AgentTimeline(
    val entries: List<AgentTimelineEntry> = emptyList(),
    /**
     * True when the live in-memory window has dropped older rows because it hit
     * the entry/text budget. Those rows are still in the append-only JSONL log;
     * the chat can page them back in through AgentSessionStore.olderTimelinePage().
     */
    val hasOlder: Boolean = false,
    /** Monotonic count of ordinary rows dropped from the live window so far. */
    val droppedEntryCount: Int = 0,
) {

    val pendingApprovals: List<AgentTimelineEntry.Approval>
        get() = entries.filterIsInstance<AgentTimelineEntry.Approval>().filter { !it.resolved }

    val isStreaming: Boolean
        get() = entries.any {
            (it is AgentTimelineEntry.AssistantMessage && it.streaming) ||
                (it is AgentTimelineEntry.ReasoningMessage && it.streaming)
        }

    /**
     * The newest turn boundary that reported both the tokens held in context
     * and the model's window - the pair the context indicator shows. Null when
     * no turn reported both: a window the harness never named is never guessed,
     * and no percentage is shown against it.
     *
     * A completed compaction retires the reading: once the conversation has
     * been summarised, the pre-compaction token count no longer describes what
     * the context holds, so the indicator goes quiet from that moment until a
     * newer turn reports fresh numbers. Showing a count that stopped being
     * true is worse than showing none. A compaction still in progress leaves
     * the last reading up - the context has not shrunk yet.
     */
    val latestContextUsage: AgentUsage?
        get() {
            for (i in entries.indices.reversed()) {
                when (val entry = entries[i]) {
                    is AgentTimelineEntry.Notice ->
                        if (entry.kind == AgentStatusKind.CLAUDE_COMPACTED ||
                            entry.kind == AgentStatusKind.OPENCODE_COMPACTED ||
                            entry.kind == AgentStatusKind.CODEX_COMPACTED
                        ) {
                            return null
                        }
                    is AgentTimelineEntry.TurnBoundary -> {
                        val usage = entry.usage
                        if (usage?.contextTokens != null && (usage.contextWindow ?: 0) > 0) {
                            return usage
                        }
                    }
                    else -> Unit
                }
            }
            return null
        }

    /**
     * Characters of assistant/reasoning text the current turn has produced so far.
     * While a turn streams this is the only volume the app can see - the harness
     * reports token counts when the turn closes - so it is what a live tokens-per
     * second estimate is measured from.
     */
    val streamingChars: Int
        get() {
            var total = 0
            for (i in entries.indices.reversed()) {
                if (breaksTurn(entries[i])) break
                when (val entry = entries[i]) {
                    is AgentTimelineEntry.AssistantMessage -> total += entry.text.length
                    is AgentTimelineEntry.ReasoningMessage -> total += entry.text.length
                    else -> Unit
                }
            }
            return total
        }

    /**
     * When the current turn started generating, or null while it has not produced
     * any text yet. The start of generation (not the moment the prompt was sent)
     * is the honest denominator: prompt handling, queueing and tool calls are not
     * the model writing, and folding them in would call a slow harness fast.
     */
    val turnContentStartedAt: Long?
        get() {
            var started: Long? = null
            for (i in entries.indices.reversed()) {
                val entry = entries[i]
                if (breaksTurn(entry)) break
                if (entry is AgentTimelineEntry.AssistantMessage ||
                    entry is AgentTimelineEntry.ReasoningMessage
                ) {
                    started = entry.at
                }
            }
            return started
        }

    /**
     * The timestamp of the newest user message in transcript order, on this
     * device's clock. Null when no prompt has been sent yet. User prompts are
     * stamped when this device sends them, so this reading is always local and
     * never comes from the harness or its host clock.
     */
    val lastUserMessageAt: Long?
        get() = entries.lastOrNull { it is AgentTimelineEntry.UserMessage }?.at

    /**
     * The timestamp of the newest assistant message in transcript order, on this
     * device's clock. Null when the agent has not answered yet. Reasoning rows,
     * `/btw` asides, tool cards and errors are not the agent's answer and are
     * deliberately skipped.
     *
     * Live rows are stamped by this device when they arrive. A reconnect history
     * snapshot is stamped with the moment this device read it, never the server's
     * `created` time, so a recovered answer's timestamp stays local even when the
     * answer was produced while the app was away.
     */
    val lastAssistantMessageAt: Long?
        get() = entries.lastOrNull { it is AgentTimelineEntry.AssistantMessage }?.at

    fun apply(event: AgentEvent): AgentTimeline =
        applyBounded(event, MAX_ENTRIES, MAX_TOTAL_TEXT_CHARS)

    /**
     * Reduce with explicit window bounds. Paging replays prefix events with a
     * smaller window (2 pages) so a page load does not pay the full 4000-row
     * trimming cost for every replayed event.
     */
    internal fun applyBounded(
        event: AgentEvent,
        maxEntries: Int,
        maxChars: Int,
    ): AgentTimeline {
        val next = when (event) {
            is AgentEvent.UserMessage -> {
                val text = AgentSanitizer.clean(event.text)
                val known = if (event.history) {
                    entries.indexOfFirst {
                        it is AgentTimelineEntry.UserMessage && it.id == event.eventId
                    }
                } else {
                    -1
                }
                if (known >= 0) {
                    // Same prompt id re-read: repair changed text (a correction or
                    // a cancelled edit) instead of dropping it, but never duplicate.
                    val old = entries[known] as AgentTimelineEntry.UserMessage
                    if (old.text == text) entries
                    else entries.toMutableList().also { it[known] = old.copy(text = text) }
                } else {
                    entries + AgentTimelineEntry.UserMessage(
                        id = event.eventId,
                        at = event.at,
                        text = text,
                    )
                }
            }

            is AgentEvent.AssistantDelta -> appendAssistantDelta(event)
            is AgentEvent.AssistantMessage -> appendAssistantMessage(event)
            is AgentEvent.ReasoningDelta -> appendReasoningDelta(event)
            is AgentEvent.ReasoningMessage -> appendReasoningMessage(event)
            is AgentEvent.ToolStarted -> upsertTool(event)
            is AgentEvent.ToolInputDelta -> appendToolInput(event)
            is AgentEvent.ToolOutput -> appendToolOutput(event)
            is AgentEvent.ToolFinished -> finishTool(event)
            is AgentEvent.Diff -> {
                val row = AgentTimelineEntry.Diff(
                    id = event.eventId,
                    at = event.at,
                    path = event.path?.let(AgentSanitizer::clean),
                    patch = AgentSanitizer.clean(event.patch),
                )
                val index = entries.indexOfFirst {
                    it is AgentTimelineEntry.Diff && it.id == event.eventId
                }
                if (index >= 0) entries.toMutableList().also { it[index] = row }
                else entries + row
            }
            is AgentEvent.ApprovalRequest -> upsertApproval(event)
            is AgentEvent.ApprovalResolved -> resolveApproval(event)
            is AgentEvent.Status -> entries + AgentTimelineEntry.Notice(
                id = event.eventId,
                at = event.at,
                text = AgentSanitizer.clean(event.text),
                kind = event.kind,
                arg1 = event.arg1?.let(AgentSanitizer::clean),
                arg2 = event.arg2?.let(AgentSanitizer::clean),
            )
            is AgentEvent.Aside -> entries + AgentTimelineEntry.Aside(
                id = event.eventId,
                at = event.at,
                question = AgentSanitizer.clean(event.question),
                text = AgentSanitizer.clean(event.text),
            )
            is AgentEvent.BackgroundJobs -> {
                // A snapshot, not a stream: refresh the existing row where it stands
                // so the transcript does not fill up with copies of one list. A
                // command's answer (replace = false) is the exception: it appends
                // under the command, where the user is looking, instead of
                // rewriting a card from earlier in the transcript.
                val index = if (event.replace) {
                    entries.indexOfLast { it is AgentTimelineEntry.BackgroundJobs }
                } else {
                    -1
                }
                val row = AgentTimelineEntry.BackgroundJobs(
                    // Keep the row's original id so paging/dedup stays stable across refreshes.
                    id = entries.getOrNull(index)?.id ?: event.eventId,
                    at = event.at,
                    // The list is remote-authored: bound it like every other remote list.
                    jobs = event.jobs.take(MAX_BACKGROUND_JOBS).map { job ->
                        // The command line and the description are text the user
                        // reads, so they go through the same filter as every other
                        // piece of harness text. kind/status stay raw: they are
                        // machine values the row's own logic compares.
                        job.copy(
                            title = job.title?.let(AgentSanitizer::clean),
                            detail = job.detail?.let(AgentSanitizer::clean),
                        )
                    },
                )
                if (index < 0) entries + row
                else entries.toMutableList().also { it[index] = row }
            }
            is AgentEvent.ModelChoices -> entries + AgentTimelineEntry.ModelChoices(
                id = event.eventId,
                at = event.at,
                // The id is a machine value the composer re-validates before it is
                // sent, so it is kept verbatim; the human fields are sanitized.
                models = event.models.take(MAX_MODEL_CHOICES).map { choice ->
                    choice.copy(
                        label = choice.label?.let(AgentSanitizer::clean),
                        description = choice.description?.let(AgentSanitizer::clean),
                    )
                },
                current = event.current?.let(AgentSanitizer::clean),
            )
            is AgentEvent.Error -> {
                // A terminal error means the turn will not continue on this
                // transport. Settle any partial answer so the screen stops saying
                // "Streaming…" over text that will never grow; a reconnect can
                // still extend it from the server's message history.
                val settled = if (event.terminal) settleStreaming(entries) else entries
                settled + AgentTimelineEntry.Error(
                    id = event.eventId,
                    at = event.at,
                    message = AgentSanitizer.clean(event.message),
                )
            }
            is AgentEvent.TurnFinished -> finishTurn(event)
            // Session identity is metadata, not a visible chat row.
            is AgentEvent.SessionStarted -> entries
        }
        val trimmed = trimWithOverflow(next, maxEntries, maxChars)
        val droppedNow = trimmed.second
        return AgentTimeline(
            entries = trimmed.first,
            hasOlder = hasOlder || droppedNow > 0,
            droppedEntryCount = droppedEntryCount + droppedNow,
        )
    }

    private fun appendAssistantDelta(event: AgentEvent.AssistantDelta): List<AgentTimelineEntry> {
        val delta = AgentSanitizer.clean(event.text)
        if (delta.isEmpty()) return entries
        // Status notices can interleave with token deltas (for example an API
        // retry). They are informational rows, not turn content, so keep
        // coalescing the text block across them instead of splitting one answer
        // into two cards. A tool call or any other real row still starts a new
        // block.
        val lastIndex = entries.indexOfLast { !isInformational(it) }
        val last = entries.getOrNull(lastIndex)
        if (last is AgentTimelineEntry.AssistantMessage && last.streaming) {
            return entries.toMutableList().also {
                it[lastIndex] = last.copy(
                    text = appendCapped(last.text, delta),
                    lastDeltaAt = event.at,
                )
            }
        }
        return entries + AgentTimelineEntry.AssistantMessage(
            id = event.eventId,
            at = event.at,
            text = delta,
            streaming = true,
            lastDeltaAt = event.at,
        )
    }

    /** Close any still-streaming text rows without adding a turn boundary. */
    private fun settleStreaming(list: List<AgentTimelineEntry>): List<AgentTimelineEntry> =
        list.map {
            when (it) {
                is AgentTimelineEntry.AssistantMessage ->
                    if (it.streaming) it.copy(streaming = false) else it
                is AgentTimelineEntry.ReasoningMessage ->
                    if (it.streaming) it.copy(streaming = false) else it
                else -> it
            }
        }

    private fun appendAssistantMessage(event: AgentEvent.AssistantMessage): List<AgentTimelineEntry> {
        val text = AgentSanitizer.clean(event.text)
        if (text.isEmpty()) return entries
        // A reconnect snapshot is only the current turn's answer when it is newer
        // than the newest prompt this device has. A send that failed while the
        // connection was down leaves its prompt in the transcript but not on the
        // server; the server's latest answer is then from an earlier turn and must
        // not be appended after the failed prompt.
        if (event.history) {
            // A snapshot's `at` is stamped when this device read the server's
            // history, which is always later than any prompt sent while the
            // connection was down: comparing timestamps would therefore make an
            // answer from an earlier turn look like the reply to that failed
            // prompt and append it after it. Order by identity and text instead.
            val known = entries.indexOfFirst {
                it is AgentTimelineEntry.AssistantMessage && it.id == event.eventId
            }
            if (known >= 0) {
                // The server still has a message this device already has a row for:
                // repair that row where it stands, wherever in the transcript it is.
                val old = entries[known] as AgentTimelineEntry.AssistantMessage
                // Full-history replay is authoritative (it can correct text);
                // a partial reconnect snapshot only extends, never shortens.
                val merged = if (event.fullHistory) text
                    else if (text.length >= old.text.length) text else old.text
                if (merged == old.text && old.streaming == event.streaming) return entries
                return entries.toMutableList().also {
                    it[known] = old.copy(text = merged, streaming = event.streaming)
                }
            }
            if (event.fullHistory) {
                // A live stream may have built a streaming row from deltas with a
                // different random delta id; settle that row and adopt the stable
                // server item id so a later re-read matches by id.
                val streamIndex = findStreamingIndex(text, assistant = true)
                if (streamIndex >= 0) {
                    val old = entries[streamIndex] as AgentTimelineEntry.AssistantMessage
                    val merged = if (text.length >= old.text.length) text else old.text
                    return entries.toMutableList().also {
                        it[streamIndex] = old.copy(
                            id = event.eventId,
                            text = merged,
                            streaming = event.streaming,
                        )
                    }
                }
                // A full historical replay has unique ids per message. Equal text
                // from two different messages must stay two rows; only the id
                // lookup above may merge/repair.
                return entries + AgentTimelineEntry.AssistantMessage(
                    id = event.eventId,
                    at = event.at,
                    text = text,
                    streaming = event.streaming,
                )
            }
            // A settled answer that is already the newest one in the CURRENT turn is
            // a turn this device saw to its end. The server's "latest" is then from
            // an earlier turn, which is what a prompt that failed to send leaves behind.
            val lastAssistant = lastInTurn<AgentTimelineEntry.AssistantMessage>()
            if (lastAssistant != null && !lastAssistant.streaming && lastAssistant.text == text) {
                return entries
            }
        }
        // Claude sends a streaming delta per content block, then a final assistant
        // envelope that repeats every block. A tool_use block can sit between the
        // text block and the final envelope, so matching only the last entry would
        // append the same text twice. Match the nearest still-streaming entry in
        // this turn whose text is a prefix of the final text (or vice versa when a
        // hard cap shortened the stream), and settle it in place.
        val mergeIndex = findStreamingIndex(text, assistant = true)
        if (mergeIndex >= 0) {
            val old = entries[mergeIndex] as AgentTimelineEntry.AssistantMessage
            val merged = if (text.length >= old.text.length) text else old.text
            return entries.toMutableList().also {
                // A reconnect history snapshot can still be streaming: keep the
                // flag the server gave it instead of settling a live message.
                it[mergeIndex] = old.copy(text = merged, streaming = event.streaming)
            }
        }
        // Some harnesses also repeat the final text in their result envelope.
        // Skip it when the most recent assistant message in this turn is the
        // same text, even if a tool result arrived after it.
        val lastIndex = lastIndexInTurn<AgentTimelineEntry.AssistantMessage>()
        val lastAssistant = entries.getOrNull(lastIndex) as? AgentTimelineEntry.AssistantMessage
        if (lastAssistant != null && !lastAssistant.streaming) {
            if (lastAssistant.text == text) {
                // A duplicate final envelope is skipped, but a snapshot that says
                // the same message is still being written re-opens the row.
                return if (event.streaming) {
                    entries.toMutableList().also {
                        it[lastIndex] = lastAssistant.copy(streaming = true)
                    }
                } else {
                    entries
                }
            }
            // A reconnect snapshot can be longer than a settled local row if the
            // row was closed before the final text arrived. Extend it in place
            // rather than appending a second card that repeats the same prefix.
            if (text.length > lastAssistant.text.length && text.startsWith(lastAssistant.text)) {
                return entries.toMutableList().also {
                    it[lastIndex] = lastAssistant.copy(text = text, streaming = event.streaming)
                }
            }
        }
        return entries + AgentTimelineEntry.AssistantMessage(
            id = event.eventId,
            at = event.at,
            text = text,
            streaming = event.streaming,
        )
    }

    private fun appendReasoningDelta(event: AgentEvent.ReasoningDelta): List<AgentTimelineEntry> {
        val delta = AgentSanitizer.clean(event.text)
        if (delta.isEmpty()) return entries
        val lastIndex = entries.indexOfLast { !isInformational(it) }
        val last = entries.getOrNull(lastIndex)
        if (last is AgentTimelineEntry.ReasoningMessage && last.streaming) {
            return entries.toMutableList().also {
                it[lastIndex] = last.copy(
                    text = appendCapped(last.text, delta),
                    lastDeltaAt = event.at,
                )
            }
        }
        return entries + AgentTimelineEntry.ReasoningMessage(
            id = event.eventId,
            at = event.at,
            text = delta,
            streaming = true,
            lastDeltaAt = event.at,
        )
    }

    private fun appendReasoningMessage(event: AgentEvent.ReasoningMessage): List<AgentTimelineEntry> {
        val text = AgentSanitizer.clean(event.text)
        if (text.isEmpty()) return entries
        if (event.history) {
            val known = entries.indexOfFirst {
                it is AgentTimelineEntry.ReasoningMessage && it.id == event.eventId
            }
            if (known >= 0) {
                val old = entries[known] as AgentTimelineEntry.ReasoningMessage
                val merged = if (event.fullHistory) text
                    else if (text.length >= old.text.length) text else old.text
                if (merged == old.text && old.streaming == false) return entries
                return entries.toMutableList().also {
                    it[known] = old.copy(text = merged, streaming = false)
                }
            }
            if (event.fullHistory) {
                val streamIndex = findStreamingIndex(text, assistant = false)
                if (streamIndex >= 0) {
                    val old = entries[streamIndex] as AgentTimelineEntry.ReasoningMessage
                    val merged = if (text.length >= old.text.length) text else old.text
                    return entries.toMutableList().also {
                        it[streamIndex] = old.copy(
                            id = event.eventId,
                            text = merged,
                            streaming = false,
                        )
                    }
                }
                return entries + AgentTimelineEntry.ReasoningMessage(
                    id = event.eventId,
                    at = event.at,
                    text = text,
                    streaming = false,
                )
            }
        }
        val mergeIndex = findStreamingIndex(text, assistant = false)
        if (mergeIndex >= 0) {
            val old = entries[mergeIndex] as AgentTimelineEntry.ReasoningMessage
            val merged = if (text.length >= old.text.length) text else old.text
            return entries.toMutableList().also {
                it[mergeIndex] = old.copy(text = merged, streaming = false)
            }
        }
        val lastReasoning = lastInTurn<AgentTimelineEntry.ReasoningMessage>()
        if (lastReasoning != null && !lastReasoning.streaming && lastReasoning.text == text) {
            return entries
        }
        return entries + AgentTimelineEntry.ReasoningMessage(
            id = event.eventId,
            at = event.at,
            text = text,
            streaming = false,
        )
    }

    private fun upsertTool(event: AgentEvent.ToolStarted): List<AgentTimelineEntry> {
        val index = entries.indexOfFirst { it is AgentTimelineEntry.ToolCall && it.id == event.toolId }
        val input = event.input?.let(AgentSanitizer::clean)
        return if (index >= 0) {
            entries.toMutableList().also { list ->
                val old = list[index] as AgentTimelineEntry.ToolCall
                list[index] = old.copy(
                    name = AgentSanitizer.clean(event.name).ifBlank { old.name },
                    input = input ?: old.input,
                )
            }
        } else {
            entries + AgentTimelineEntry.ToolCall(
                id = event.toolId,
                at = event.at,
                name = AgentSanitizer.clean(event.name).ifBlank { "tool" },
                input = input,
            )
        }
    }

    private fun appendToolInput(event: AgentEvent.ToolInputDelta): List<AgentTimelineEntry> {
        val index = entries.indexOfFirst { it is AgentTimelineEntry.ToolCall && it.id == event.toolId }
        if (index < 0) {
            return entries + AgentTimelineEntry.ToolCall(
                id = event.toolId,
                at = event.at,
                name = "tool",
                input = AgentSanitizer.clean(event.text),
            )
        }
        return entries.toMutableList().also { list ->
            val old = list[index] as AgentTimelineEntry.ToolCall
            list[index] = old.copy(
                input = appendCapped(old.input.orEmpty(), AgentSanitizer.clean(event.text)),
            )
        }
    }

    private fun appendToolOutput(event: AgentEvent.ToolOutput): List<AgentTimelineEntry> {
        val index = entries.indexOfFirst { it is AgentTimelineEntry.ToolCall && it.id == event.toolId }
        if (index < 0) {
            return entries + AgentTimelineEntry.ToolCall(
                id = event.toolId,
                at = event.at,
                name = "tool",
                output = AgentSanitizer.clean(event.text),
            )
        }
        return entries.toMutableList().also { list ->
            val old = list[index] as AgentTimelineEntry.ToolCall
            list[index] = old.copy(
                output = if (event.replace) {
                    AgentSanitizer.clean(event.text)
                } else {
                    appendCapped(old.output.orEmpty(), AgentSanitizer.clean(event.text))
                },
            )
        }
    }

    private fun finishTool(event: AgentEvent.ToolFinished): List<AgentTimelineEntry> {
        val index = entries.indexOfFirst { it is AgentTimelineEntry.ToolCall && it.id == event.toolId }
        if (index < 0) {
            return entries + AgentTimelineEntry.ToolCall(
                id = event.toolId,
                at = event.at,
                name = "tool",
                status = event.status,
                exitCode = event.exitCode,
            )
        }
        return entries.toMutableList().also { list ->
            val old = list[index] as AgentTimelineEntry.ToolCall
            list[index] = old.copy(status = event.status, exitCode = event.exitCode)
        }
    }

    private fun upsertApproval(event: AgentEvent.ApprovalRequest): List<AgentTimelineEntry> {
        val index = entries.indexOfFirst { it is AgentTimelineEntry.Approval && it.id == event.approval.id }
        if (index >= 0) {
            val old = entries[index] as AgentTimelineEntry.Approval
            // A request answered by the user must not be resurrected by a stale
            // duplicate. A server-cleared request can be re-armed if the harness
            // re-emits the same id after a reconnect.
            if (old.resolved && (old.decision != null || old.resolvedByUser)) return entries
            return entries.toMutableList().also {
                it[index] = old.copy(
                    approval = sanitizeApproval(event.approval),
                    decision = null,
                    resolved = false,
                    resolvedByUser = false,
                    cancelledByUser = false,
                )
            }
        }
        return entries + AgentTimelineEntry.Approval(
            id = event.approval.id,
            at = event.at,
            approval = sanitizeApproval(event.approval),
        )
    }

    private fun resolveApproval(event: AgentEvent.ApprovalResolved): List<AgentTimelineEntry> {
        val index = entries.indexOfFirst { it is AgentTimelineEntry.Approval && it.id == event.approvalId }
        if (index < 0) {
            return entries + AgentTimelineEntry.Notice(
                id = event.eventId,
                at = event.at,
                text = event.decision?.let { "Approval resolved: ${it.id}" } ?: "Approval cleared",
                kind = if (event.decision == null) {
                    AgentStatusKind.APPROVAL_CLEARED
                } else {
                    AgentStatusKind.APPROVAL_RESOLVED
                },
                arg1 = event.decision?.id,
            )
        }
        return entries.toMutableList().also { list ->
            val old = list[index] as AgentTimelineEntry.Approval
            list[index] = old.copy(
                // A later serverRequest/resolved carries no decision; do not erase
                // the answer this app already sent.
                decision = event.decision ?: old.decision,
                resolved = true,
                resolvedByUser = old.resolvedByUser || event.byUser,
                cancelledByUser = old.cancelledByUser || event.cancelled,
            )
        }
    }

    private fun finishTurn(event: AgentEvent.TurnFinished): List<AgentTimelineEntry> {
        val settled = entries.map {
            when (it) {
                is AgentTimelineEntry.AssistantMessage -> if (it.streaming) it.copy(streaming = false) else it
                is AgentTimelineEntry.ReasoningMessage -> if (it.streaming) it.copy(streaming = false) else it
                // A turn boundary clears any approval the server did not resolve
                // explicitly; leaving a stale card would invite an answer to a
                // request that no longer exists.
                is AgentTimelineEntry.Approval -> if (!it.resolved) it.copy(resolved = true) else it
                else -> it
            }
        }
        // OpenCode can report both session.execution.succeeded and the legacy
        // session.idle for the same turn. Keep one boundary and never let a
        // later idle hide a failure that already ended this turn.
        val last = settled.lastOrNull()
        if (last is AgentTimelineEntry.TurnBoundary) {
            val status = if (last.status.contains("fail", ignoreCase = true) ||
                last.status.contains("error", ignoreCase = true)
            ) {
                last.status
            } else {
                event.status
            }
            val usage = event.usage ?: last.usage
            return settled.dropLast(1) + last.copy(
                status = status,
                usage = usage,
                at = maxOf(last.at, event.at),
                generationMs = last.generationMs ?: turnGenerationMs(),
            )
        }
        return settled + AgentTimelineEntry.TurnBoundary(
            id = event.eventId,
            at = event.at,
            // Harness-authored status strings are rendered directly, so they cross
            // the same sanitizer as other remote text.
            status = AgentSanitizer.clean(event.status, 120),
            usage = event.usage,
            generationMs = turnGenerationMs(),
        )
    }

    /**
     * How long the turn being closed spent generating: the sum of the spans its
     * generated rows streamed over, each row contributing its first delta to its
     * last ([AgentTimelineEntry.AssistantMessage.lastDeltaAt] and the reasoning
     * equivalent). Gaps between rows - a tool run, an approval wait, the harness
     * settling - are not the model writing and stay out of the window. Null when
     * no row was observed streaming (an immediate failure, a turn that only ran
     * tools, or a transcript rebuilt from complete history messages), because a
     * rate for it would be a number with nothing behind it.
     */
    private fun turnGenerationMs(): Long? {
        var total = 0L
        for (i in entries.indices.reversed()) {
            val entry = entries[i]
            if (breaksTurn(entry)) break
            val lastDeltaAt = when (entry) {
                is AgentTimelineEntry.AssistantMessage -> entry.lastDeltaAt
                is AgentTimelineEntry.ReasoningMessage -> entry.lastDeltaAt
                else -> null
            } ?: continue
            total += (lastDeltaAt - entry.at).coerceAtLeast(0L)
        }
        return total.takeIf { it > 0L }
    }

    /**
     * Find a still-streaming entry in the current turn whose text this final
     * envelope settles. Scanning stops at the previous turn boundary or at a
     * user message, so a final message can never merge into an older turn.
     */
    private fun findStreamingIndex(finalText: String, assistant: Boolean): Int {
        var best = -1
        var bestLength = -1
        for (i in entries.indices.reversed()) {
            val entry = entries[i]
            if (breaksTurn(entry)) break
            val streaming = when {
                assistant && entry is AgentTimelineEntry.AssistantMessage -> entry.streaming
                !assistant && entry is AgentTimelineEntry.ReasoningMessage -> entry.streaming
                else -> false
            }
            if (!streaming) continue
            val oldText = when {
                assistant && entry is AgentTimelineEntry.AssistantMessage -> entry.text
                !assistant && entry is AgentTimelineEntry.ReasoningMessage -> entry.text
                else -> ""
            }
            val matches = oldText.isEmpty() ||
                finalText == oldText ||
                finalText.startsWith(oldText) ||
                oldText.startsWith(finalText)
            if (matches && oldText.length > bestLength) {
                best = i
                bestLength = oldText.length
            }
        }
        return best
    }

    /** Whether [entry] belongs to an earlier turn than the one being scanned. */
    private fun breaksTurn(entry: AgentTimelineEntry): Boolean =
        entry is AgentTimelineEntry.TurnBoundary || entry is AgentTimelineEntry.UserMessage

    private inline fun <reified T : AgentTimelineEntry> lastInTurn(): T? {
        for (i in entries.indices.reversed()) {
            val entry = entries[i]
            if (breaksTurn(entry)) return null
            if (entry is T) return entry
        }
        return null
    }

    /** The same scan, keeping the index so the row can be replaced in place. */
    private inline fun <reified T : AgentTimelineEntry> lastIndexInTurn(): Int {
        for (i in entries.indices.reversed()) {
            val entry = entries[i]
            if (breaksTurn(entry)) return -1
            if (entry is T) return i
        }
        return -1
    }

    /**
     * Approval and form text is remote-authored UI. It is sanitized and also
     * capped per field: approvals are deliberately exempt from the timeline's
     * entry budget, so an unbounded description or suggestion would let one
     * request grow the transcript by megabytes.
     */
    private fun sanitizeApproval(approval: AgentApproval): AgentApproval = approval.copy(
        title = AgentSanitizer.clean(approval.title, MAX_APPROVAL_TITLE),
        description = approval.description?.let { AgentSanitizer.clean(it, MAX_APPROVAL_DESCRIPTION) }
            ?.takeIf { it.isNotBlank() },
        toolName = approval.toolName?.let { AgentSanitizer.clean(it, MAX_APPROVAL_TITLE) }
            ?.takeIf { it.isNotBlank() },
        command = approval.command?.let { AgentSanitizer.clean(it, MAX_APPROVAL_INPUT) }
            ?.takeIf { it.isNotBlank() },
        input = approval.input?.let { AgentSanitizer.clean(it, MAX_APPROVAL_INPUT) }
            ?.takeIf { it.isNotBlank() },
        suggestions = approval.suggestions.take(MAX_APPROVAL_SUGGESTIONS)
            .map { AgentSanitizer.clean(it, MAX_SUGGESTION) }
            .filter { it.isNotBlank() },
        questions = approval.questions.take(MAX_APPROVAL_QUESTIONS).map { q ->
            q.copy(
                header = AgentSanitizer.clean(q.header, MAX_QUESTION_TEXT),
                question = AgentSanitizer.clean(q.question, MAX_QUESTION_TEXT),
                options = q.options.take(MAX_QUESTION_OPTIONS).map { option ->
                    option.copy(
                        label = AgentSanitizer.clean(option.label, MAX_OPTION_LABEL),
                        description = option.description?.let {
                            AgentSanitizer.clean(it, MAX_OPTION_DESCRIPTION)
                        }?.takeIf { it.isNotBlank() },
                    )
                },
            )
        },
        form = sanitizeForm(approval.form),
    )

    /**
     * Forms are remote-authored UI. Display strings cross the same sanitizer
     * and caps as other agent output; field keys, option values and typed
     * defaults/conditions are protocol values and must round-trip unchanged,
     * so the adapter rejects control characters in them instead.
     */
    private fun sanitizeForm(form: AgentForm?): AgentForm? {
        if (form == null) return null
        return form.copy(
            title = AgentSanitizer.clean(form.title, MAX_APPROVAL_TITLE),
            message = form.message?.let { AgentSanitizer.clean(it, MAX_APPROVAL_DESCRIPTION) }
                ?.takeIf { it.isNotBlank() },
            fields = form.fields.take(MAX_FORM_FIELDS).map { field ->
                field.copy(
                    title = AgentSanitizer.clean(field.title, MAX_APPROVAL_TITLE),
                    description = field.description?.let {
                        AgentSanitizer.clean(it, MAX_OPTION_DESCRIPTION)
                    }?.takeIf { it.isNotBlank() },
                    options = field.options.take(MAX_FORM_OPTIONS).map { option ->
                        option.copy(
                            // Option values are protocol identifiers, not
                            // display text: sanitizing them would make the
                            // answer fail server-side. The adapter rejects
                            // control characters in machine values.
                            label = AgentSanitizer.clean(option.label, MAX_OPTION_LABEL),
                            description = option.description?.let {
                                AgentSanitizer.clean(it, MAX_OPTION_DESCRIPTION)
                            }?.takeIf { it.isNotBlank() },
                        )
                    },
                    // Defaults, condition keys/values, format, pattern and URL
                    // are sent back verbatim (or used as protocol values), so
                    // they must not be rewritten by the display sanitizer.
                    conditions = field.conditions.take(MAX_FORM_CONDITIONS),
                    placeholder = field.placeholder?.let(AgentSanitizer::clean)
                        ?.takeIf { it.isNotBlank() },
                )
            },
        )
    }

    private fun formValueSize(value: AgentFormValue): Int = when (value) {
        is AgentFormValue.Text -> value.value.length
        is AgentFormValue.NumberValue, is AgentFormValue.BooleanValue -> 0
        is AgentFormValue.Selections -> value.values.sumOf { it.length }
    }

    /**
     * Append a sanitized stream chunk without re-sanitizing the whole accumulated
     * text on every token (which is quadratic on a long answer). The hard cap is
     * applied here so a runaway tool cannot grow an entry past the UI budget.
     */
    private fun appendCapped(base: String, cleanDelta: String): String {
        if (cleanDelta.isEmpty()) return base
        val room = (AgentSanitizer.MAX_TEXT_CHARS - base.length).coerceAtLeast(0)
        if (room == 0) return base
        if (cleanDelta.length <= room) return base + cleanDelta
        var take = room
        if (take > 0 && cleanDelta[take - 1].isHighSurrogate()) take--
        return base + cleanDelta.substring(0, take)
    }

    internal fun trim(list: List<AgentTimelineEntry>): List<AgentTimelineEntry> =
        trimWithOverflow(list, MAX_ENTRIES, MAX_TOTAL_TEXT_CHARS).first

    /**
     * Trim to the live-window budget and report whether any row had to be
     * dropped. Dropped rows remain paged in the JSONL log.
     */
    private fun trimWithOverflow(
        list: List<AgentTimelineEntry>,
        maxEntries: Int,
        maxChars: Int,
    ): Pair<List<AgentTimelineEntry>, Int> {
        var dropped = if (list.size <= maxEntries) 0 else list.size - maxEntries
        var keep = if (list.size <= maxEntries) list else list.takeLast(maxEntries)
        // Never lose an unanswered approval just because the transcript is huge.
        val pending = list.filterIsInstance<AgentTimelineEntry.Approval>()
            .filter { approval ->
                !approval.resolved &&
                    keep.none { it is AgentTimelineEntry.Approval && it.id == approval.id }
            }
        if (pending.isNotEmpty()) {
            // Pending approvals are the one thing that must survive trimming.
            // Keep them first, then fill the remaining room with the newest entries.
            val room = (maxEntries - pending.size).coerceAtLeast(0)
            keep = pending.take(maxEntries) + keep.takeLast(room)
        }

        // Keep the live in-memory window bounded; older rows stay in the JSONL
        // log and are paged back in on demand (see AgentTimelinePager).
        var total = keep.sumOf(::textSize)
        if (total <= maxChars) return keep to dropped
        // Drop oldest non-approvals, scanning forward only: after a removal
        // the next candidate sits at the same index, so this stays O(n)
        // instead of rescanning from the head for every dropped row.
        val mutable = keep.toMutableList()
        var dropIndex = 0
        while (total > maxChars && dropIndex < mutable.size) {
            if (mutable[dropIndex] is AgentTimelineEntry.Approval) {
                dropIndex++
                continue
            }
            dropped++
            total -= textSize(mutable.removeAt(dropIndex))
        }
        return mutable to dropped
    }

    /**
     * Rows that report rather than carry turn content. They must not break a
     * streaming text block in two when a harness interleaves them with deltas.
     */
    private fun isInformational(entry: AgentTimelineEntry): Boolean =
        entry is AgentTimelineEntry.Notice ||
            entry is AgentTimelineEntry.ModelChoices ||
            entry is AgentTimelineEntry.BackgroundJobs ||
            entry is AgentTimelineEntry.Aside

    private fun textSize(entry: AgentTimelineEntry): Int = when (entry) {
        is AgentTimelineEntry.UserMessage -> entry.text.length
        is AgentTimelineEntry.AssistantMessage -> entry.text.length
        is AgentTimelineEntry.ReasoningMessage -> entry.text.length
        is AgentTimelineEntry.Aside -> entry.question.length + entry.text.length
        is AgentTimelineEntry.ToolCall ->
            (entry.name.length + (entry.input?.length ?: 0) + (entry.output?.length ?: 0))
        is AgentTimelineEntry.Diff -> (entry.path?.length ?: 0) + entry.patch.length
        is AgentTimelineEntry.Approval -> {
            val a = entry.approval
            val form = a.form
            a.title.length + (a.description?.length ?: 0) + (a.toolName?.length ?: 0) +
                (a.command?.length ?: 0) + (a.input?.length ?: 0) +
                a.suggestions.sumOf { it.length } +
                a.questions.sumOf { q ->
                    q.header.length + q.question.length +
                        q.options.sumOf { o -> o.label.length + (o.description?.length ?: 0) }
                } +
                (form?.title?.length ?: 0) + (form?.message?.length ?: 0) +
                (form?.fields?.sumOf { field ->
                    field.key.length + field.title.length + (field.description?.length ?: 0) +
                        (field.format?.length ?: 0) + (field.placeholder?.length ?: 0) +
                        (field.pattern?.length ?: 0) + (field.url?.length ?: 0) +
                        field.options.sumOf { option ->
                            option.value.length + option.label.length +
                                (option.description?.length ?: 0)
                        } +
                        (field.defaultValue?.let(::formValueSize) ?: 0) +
                        field.conditions.sumOf { condition ->
                            condition.key.length + formValueSize(condition.value)
                        }
                } ?: 0)
        }
        is AgentTimelineEntry.Notice -> entry.text.length +
            (entry.arg1?.length ?: 0) + (entry.arg2?.length ?: 0)
        is AgentTimelineEntry.ModelChoices -> entry.models.sumOf { model ->
            model.id.length + (model.label?.length ?: 0) + (model.description?.length ?: 0)
        } + (entry.current?.length ?: 0)
        is AgentTimelineEntry.BackgroundJobs -> entry.jobs.sumOf { job ->
            job.id.length + job.kind.length + job.status.length +
                (job.title?.length ?: 0) + (job.detail?.length ?: 0) +
                (job.childSessionId?.length ?: 0)
        }
        is AgentTimelineEntry.Error -> entry.message.length
        is AgentTimelineEntry.TurnBoundary -> entry.status.length
    }

    companion object {
        /** Text-budget contribution of one row, shared by live trim and page caps. */
        internal fun textChars(entry: AgentTimelineEntry): Int = when (entry) {
            is AgentTimelineEntry.UserMessage -> entry.text.length
            is AgentTimelineEntry.AssistantMessage -> entry.text.length
            is AgentTimelineEntry.ReasoningMessage -> entry.text.length
            is AgentTimelineEntry.Aside -> entry.question.length + entry.text.length
            is AgentTimelineEntry.ToolCall ->
                entry.name.length + (entry.input?.length ?: 0) + (entry.output?.length ?: 0)
            is AgentTimelineEntry.Diff -> (entry.path?.length ?: 0) + entry.patch.length
            is AgentTimelineEntry.Approval -> {
                val a = entry.approval
                val form = a.form
                a.title.length + (a.description?.length ?: 0) + (a.toolName?.length ?: 0) +
                    (a.command?.length ?: 0) + (a.input?.length ?: 0) +
                    a.suggestions.sumOf { it.length } +
                    a.questions.sumOf { q ->
                        q.header.length + q.question.length +
                            q.options.sumOf { o -> o.label.length + (o.description?.length ?: 0) }
                    } +
                    (form?.title?.length ?: 0) + (form?.message?.length ?: 0) +
                    (form?.fields?.sumOf { field ->
                        field.key.length + field.title.length + (field.description?.length ?: 0) +
                            (field.format?.length ?: 0) + (field.placeholder?.length ?: 0) +
                            (field.pattern?.length ?: 0) + (field.url?.length ?: 0) +
                            field.options.sumOf { option ->
                                option.value.length + option.label.length +
                                    (option.description?.length ?: 0)
                            } +
                            (field.defaultValue?.let(::formValueSize) ?: 0) +
                            field.conditions.sumOf { condition ->
                                condition.key.length + formValueSize(condition.value)
                            }
                    } ?: 0)
            }
            is AgentTimelineEntry.Notice -> entry.text.length +
                (entry.arg1?.length ?: 0) + (entry.arg2?.length ?: 0)
            is AgentTimelineEntry.ModelChoices -> entry.models.sumOf { model ->
                model.id.length + (model.label?.length ?: 0) + (model.description?.length ?: 0)
            } + (entry.current?.length ?: 0)
            is AgentTimelineEntry.BackgroundJobs -> entry.jobs.sumOf { job ->
                job.id.length + job.kind.length + job.status.length +
                    (job.title?.length ?: 0) + (job.detail?.length ?: 0) +
                    (job.childSessionId?.length ?: 0)
            }
            is AgentTimelineEntry.Error -> entry.message.length
            is AgentTimelineEntry.TurnBoundary -> entry.status.length
        }

        private fun formValueSize(value: AgentFormValue): Int = when (value) {
            is AgentFormValue.Text -> value.value.length
            is AgentFormValue.NumberValue, is AgentFormValue.BooleanValue -> 0
            is AgentFormValue.Selections -> value.values.sumOf { it.length }
        }

        /**
         * Safe live-window cap: older rows are not lost (the JSONL log keeps
         * them) and can be paged back in through AgentTimelinePager.
         */
        const val MAX_ENTRIES: Int = 4_000
        /**
         * Roughly 2 MB of UTF-16 text in the live window. Older rows stay in
         * the on-disk log; a runaway harness still cannot grow live memory
         * without bound.
         */
        const val MAX_TOTAL_TEXT_CHARS: Int = 1_000_000
        /** Bound the number of suggested rules rendered on one approval card. */
        const val MAX_APPROVAL_SUGGESTIONS: Int = 32
        const val MAX_APPROVAL_QUESTIONS: Int = 4
        const val MAX_QUESTION_OPTIONS: Int = 8
        /** Bound the remote-authored OpenCode form rendered on one approval card. */
        const val MAX_FORM_FIELDS: Int = 32
        const val MAX_FORM_OPTIONS: Int = 32
        const val MAX_FORM_CONDITIONS: Int = 16
        /** Bound one `/models` picker: the harnesses already cap their catalogues. */
        const val MAX_MODEL_CHOICES: Int = 200
        /** Bound one background-job list: it is remote-authored like every other. */
        const val MAX_BACKGROUND_JOBS: Int = 100
        /** Display caps for remote-authored approval and form text. */
        const val MAX_APPROVAL_TITLE: Int = 300
        const val MAX_APPROVAL_DESCRIPTION: Int = 4_000
        const val MAX_APPROVAL_INPUT: Int = 8_000
        const val MAX_SUGGESTION: Int = 512
        const val MAX_QUESTION_TEXT: Int = 1_000
        const val MAX_OPTION_LABEL: Int = 300
        const val MAX_OPTION_DESCRIPTION: Int = 1_000
    }
}
