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
    ) : AgentTimelineEntry

    data class ReasoningMessage(
        override val id: String,
        override val at: Long,
        val text: String,
        val streaming: Boolean,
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
         * Milliseconds between this turn's first generated text and its end, or
         * null when the turn produced nothing to time. Derived from the event
         * timestamps, so replaying the persisted log rebuilds the same number.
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
) {

    val pendingApprovals: List<AgentTimelineEntry.Approval>
        get() = entries.filterIsInstance<AgentTimelineEntry.Approval>().filter { !it.resolved }

    val isStreaming: Boolean
        get() = entries.any {
            (it is AgentTimelineEntry.AssistantMessage && it.streaming) ||
                (it is AgentTimelineEntry.ReasoningMessage && it.streaming)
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

    fun apply(event: AgentEvent): AgentTimeline {
        val next = when (event) {
            is AgentEvent.UserMessage -> entries + AgentTimelineEntry.UserMessage(
                id = event.eventId,
                at = event.at,
                text = AgentSanitizer.clean(event.text),
            )

            is AgentEvent.AssistantDelta -> appendAssistantDelta(event)
            is AgentEvent.AssistantMessage -> appendAssistantMessage(event)
            is AgentEvent.ReasoningDelta -> appendReasoningDelta(event)
            is AgentEvent.ReasoningMessage -> appendReasoningMessage(event)
            is AgentEvent.ToolStarted -> upsertTool(event)
            is AgentEvent.ToolInputDelta -> appendToolInput(event)
            is AgentEvent.ToolOutput -> appendToolOutput(event)
            is AgentEvent.ToolFinished -> finishTool(event)
            is AgentEvent.Diff -> entries + AgentTimelineEntry.Diff(
                id = event.eventId,
                at = event.at,
                path = event.path?.let(AgentSanitizer::clean),
                patch = AgentSanitizer.clean(event.patch),
            )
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
            is AgentEvent.Error -> entries + AgentTimelineEntry.Error(
                id = event.eventId,
                at = event.at,
                message = AgentSanitizer.clean(event.message),
            )
            is AgentEvent.TurnFinished -> finishTurn(event)
            // Session identity is metadata, not a visible chat row.
            is AgentEvent.SessionStarted -> entries
        }
        return AgentTimeline(trim(next))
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
                it[lastIndex] = last.copy(text = appendCapped(last.text, delta))
            }
        }
        return entries + AgentTimelineEntry.AssistantMessage(
            id = event.eventId,
            at = event.at,
            text = delta,
            streaming = true,
        )
    }

    private fun appendAssistantMessage(event: AgentEvent.AssistantMessage): List<AgentTimelineEntry> {
        val text = AgentSanitizer.clean(event.text)
        if (text.isEmpty()) return entries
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
                it[mergeIndex] = old.copy(text = merged, streaming = false)
            }
        }
        // Some harnesses also repeat the final text in their result envelope.
        // Skip it when the most recent assistant message in this turn is the
        // same text, even if a tool result arrived after it.
        val lastAssistant = lastInTurn<AgentTimelineEntry.AssistantMessage>()
        if (lastAssistant != null && !lastAssistant.streaming && lastAssistant.text == text) {
            return entries
        }
        return entries + AgentTimelineEntry.AssistantMessage(
            id = event.eventId,
            at = event.at,
            text = text,
            streaming = false,
        )
    }

    private fun appendReasoningDelta(event: AgentEvent.ReasoningDelta): List<AgentTimelineEntry> {
        val delta = AgentSanitizer.clean(event.text)
        if (delta.isEmpty()) return entries
        val lastIndex = entries.indexOfLast { !isInformational(it) }
        val last = entries.getOrNull(lastIndex)
        if (last is AgentTimelineEntry.ReasoningMessage && last.streaming) {
            return entries.toMutableList().also {
                it[lastIndex] = last.copy(text = appendCapped(last.text, delta))
            }
        }
        return entries + AgentTimelineEntry.ReasoningMessage(
            id = event.eventId,
            at = event.at,
            text = delta,
            streaming = true,
        )
    }

    private fun appendReasoningMessage(event: AgentEvent.ReasoningMessage): List<AgentTimelineEntry> {
        val text = AgentSanitizer.clean(event.text)
        if (text.isEmpty()) return entries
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
                generationMs = last.generationMs ?: turnGenerationMs(maxOf(last.at, event.at)),
            )
        }
        return settled + AgentTimelineEntry.TurnBoundary(
            id = event.eventId,
            at = event.at,
            // Harness-authored status strings are rendered directly, so they cross
            // the same sanitizer as other remote text.
            status = AgentSanitizer.clean(event.status, 120),
            usage = event.usage,
            generationMs = turnGenerationMs(event.at),
        )
    }

    /**
     * How long the turn being closed spent generating: from its first assistant or
     * reasoning row to [endedAt]. Null when the turn generated no text at all (an
     * immediate failure, or a turn that only ran tools), because a rate for it
     * would be a number with nothing behind it.
     */
    private fun turnGenerationMs(endedAt: Long): Long? {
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
        val start = started ?: return null
        return (endedAt - start).takeIf { it > 0 }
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

    private fun trim(list: List<AgentTimelineEntry>): List<AgentTimelineEntry> {
        var keep = if (list.size <= MAX_ENTRIES) list else list.takeLast(MAX_ENTRIES)
        // Never lose an unanswered approval just because the transcript is old.
        val pending = list.filterIsInstance<AgentTimelineEntry.Approval>()
            .filter { approval ->
                !approval.resolved &&
                    keep.none { it is AgentTimelineEntry.Approval && it.id == approval.id }
            }
        if (pending.isNotEmpty()) {
            // Pending approvals are the one thing that must survive truncation.
            // Keep them first, then fill the remaining room with the newest entries.
            val room = (MAX_ENTRIES - pending.size).coerceAtLeast(0)
            keep = pending.take(MAX_ENTRIES) + keep.takeLast(room)
        }

        // A 4000-entry cap alone is not a memory bound: each entry can carry up to
        // 120k characters. Enforce a total text budget as well, dropping the
        // oldest non-approval rows first. This keeps a hostile/runaway tool from
        // growing the in-memory transcript without bound.
        var total = keep.sumOf(::textSize)
        if (total <= MAX_TOTAL_TEXT_CHARS) return keep
        val mutable = keep.toMutableList()
        while (total > MAX_TOTAL_TEXT_CHARS && mutable.isNotEmpty()) {
            val dropIndex = mutable.indexOfFirst { it !is AgentTimelineEntry.Approval }
            if (dropIndex < 0) break
            total -= textSize(mutable.removeAt(dropIndex))
        }
        return mutable
    }

    /**
     * Rows that report rather than carry turn content. They must not break a
     * streaming text block in two when a harness interleaves them with deltas.
     */
    private fun isInformational(entry: AgentTimelineEntry): Boolean =
        entry is AgentTimelineEntry.Notice || entry is AgentTimelineEntry.ModelChoices

    private fun textSize(entry: AgentTimelineEntry): Int = when (entry) {
        is AgentTimelineEntry.UserMessage -> entry.text.length
        is AgentTimelineEntry.AssistantMessage -> entry.text.length
        is AgentTimelineEntry.ReasoningMessage -> entry.text.length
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
        is AgentTimelineEntry.Error -> entry.message.length
        is AgentTimelineEntry.TurnBoundary -> entry.status.length
    }

    companion object {
        const val MAX_ENTRIES: Int = 4000
        /** Roughly 2 MB of UTF-16 text for the live transcript. */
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
