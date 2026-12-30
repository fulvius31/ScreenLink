package com.sangiorgisrl.screenlink.agent

/** One page of older transcript rows loaded from the append-only event log. */
data class AgentTimelinePage(
    val entries: List<AgentTimelineEntry>,
    /** True when even older rows exist before this page. */
    val hasOlder: Boolean,
)

/**
 * Pages the transcript backwards through the persisted event log.
 *
 * The live [AgentTimeline] keeps only a bounded window. Old rows remain in the
 * JSONL event log, so a page is rebuilt by replaying events up to the first
 * event that produced the oldest row currently on screen. Replay itself uses
 * the same bounded reducer, so even a page load cannot hold the whole
 * transcript in memory.
 */
object AgentTimelinePager {

    /** Rows returned per page request. */
    const val PAGE_ENTRIES: Int = 500

    /**
     * The event that first created [entry], or null when the event belongs to
     * another row. Streamed rows are keyed by the id of their first delta;
     * tool rows by their tool id; approval rows by the approval id.
     */
    fun eventMatches(entry: AgentTimelineEntry, event: AgentEvent): Boolean = when (entry) {
        is AgentTimelineEntry.ToolCall -> when (event) {
            is AgentEvent.ToolStarted -> event.toolId == entry.id
            is AgentEvent.ToolInputDelta -> event.toolId == entry.id
            is AgentEvent.ToolOutput -> event.toolId == entry.id
            is AgentEvent.ToolFinished -> event.toolId == entry.id
            else -> false
        }
        is AgentTimelineEntry.Approval ->
            event is AgentEvent.ApprovalRequest && event.approval.id == entry.id
        is AgentTimelineEntry.BackgroundJobs ->
            event is AgentEvent.BackgroundJobs && event.eventId == entry.id
        is AgentTimelineEntry.ModelChoices ->
            event is AgentEvent.ModelChoices && event.eventId == entry.id
        else -> event.eventId == entry.id
    }

    /**
     * The page immediately older than [before], or null when [before] cannot be
     * found in [events] (for example an in-memory approval row that was never
     * persisted).
     */
    fun pageBefore(
        events: Sequence<AgentEvent>,
        before: AgentTimelineEntry,
        excludeIds: Set<String> = emptySet(),
        pageSize: Int = PAGE_ENTRIES,
    ): AgentTimelinePage? {
        require(pageSize > 0) { "pageSize must be positive" }
        var prefix = AgentTimeline()
        var found = false
        for (event in events) {
            if (eventMatches(before, event)) {
                found = true
                break
            }
            // A page only needs the two-page-window around the anchor; trimming
            // against the full 4000-row live limit would make every replay O(N*window).
            prefix = prefix.applyBounded(
                event = event,
                maxEntries = pageSize * 2,
                maxChars = AgentTimeline.MAX_TOTAL_TEXT_CHARS,
            )
        }
        if (!found) return null
        // Filter excluded rows BEFORE taking the page, so already-live rows at the
        // anchor cannot make a full page look empty and stop paging early.
        val filtered = prefix.entries.filterNot { it.id in excludeIds }
        val entries = filtered.takeLast(pageSize)
        val older = prefix.hasOlder || filtered.size > pageSize
        return AgentTimelinePage(entries = entries, hasOlder = older)
    }
}
