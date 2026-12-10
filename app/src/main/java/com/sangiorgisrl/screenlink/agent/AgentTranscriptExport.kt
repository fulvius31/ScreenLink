package com.sangiorgisrl.screenlink.agent

/**
 * A plain-text rendering of a transcript, for "Share transcript".
 *
 * The UI renders Markdown and cards, which is the wrong thing to paste into a
 * chat or a bug report. This keeps the conversation and the tool evidence in a
 * linear, readable form. Pure so the shape is unit-tested rather than checked by
 * sharing a transcript by hand.
 */
object AgentTranscriptExport {

    fun text(session: AgentSession, timeline: AgentTimeline): String = buildString {
        appendLine("# ${session.title}")
        appendLine(
            "${session.connectionName} · ${session.workspace} · " +
                session.harness.name.lowercase(),
        )
        session.model?.let { appendLine("Model: $it") }
        appendLine()

        for (entry in timeline.entries) {
            when (entry) {
                is AgentTimelineEntry.UserMessage -> {
                    appendLine("You:")
                    appendLine(entry.text)
                    appendLine()
                }

                is AgentTimelineEntry.AssistantMessage -> {
                    appendLine("Assistant:")
                    appendLine(entry.text)
                    appendLine()
                }

                is AgentTimelineEntry.ReasoningMessage -> {
                    appendLine("Reasoning:")
                    appendLine(entry.text)
                    appendLine()
                }

                is AgentTimelineEntry.ToolCall -> {
                    append("[Tool: ${entry.name}]")
                    if (entry.status.isNotBlank()) append(" (${entry.status})")
                    appendLine()
                    entry.input?.takeIf { it.isNotBlank() }?.let {
                        appendLine("Input:")
                        appendLine(it)
                    }
                    entry.output?.takeIf { it.isNotBlank() }?.let {
                        appendLine("Output:")
                        appendLine(it)
                    }
                    appendLine()
                }

                is AgentTimelineEntry.Diff -> {
                    append("[Diff")
                    entry.path?.let { append(": $it") }
                    appendLine("]")
                    appendLine(entry.patch)
                    appendLine()
                }

                is AgentTimelineEntry.Approval -> {
                    appendLine("[Approval: ${entry.approval.title}]")
                    if (entry.resolved) appendLine("Resolved")
                    appendLine()
                }

                is AgentTimelineEntry.Notice -> {
                    appendLine("[Notice] ${entry.text}")
                    appendLine()
                }

                is AgentTimelineEntry.ModelChoices -> {
                    appendLine("[Models offered: ${entry.models.size}]")
                    appendLine()
                }

                is AgentTimelineEntry.Aside -> {
                    appendLine("[Aside] ${entry.question}")
                    appendLine(entry.text)
                    appendLine()
                }

                is AgentTimelineEntry.BackgroundJobs -> {
                    appendLine("[Background jobs: ${entry.jobs.size}]")
                    appendLine()
                }

                is AgentTimelineEntry.Error -> {
                    appendLine("[Error] ${entry.message}")
                    appendLine()
                }

                is AgentTimelineEntry.TurnBoundary -> {
                    appendLine("[Turn ${entry.status}]")
                    appendLine()
                }
            }
        }
    }.trimEnd()
}
