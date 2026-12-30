package com.sangiorgisrl.screenlink.ui

import com.sangiorgisrl.screenlink.agent.AgentSession
import com.sangiorgisrl.screenlink.agent.AgentSessionStatus

/**
 * The agents hub's search and filter controls. Every field defaults to
 * "no restriction": a blank query and null status and machine match
 * everything.
 */
data class AgentSessionFilter(
    val query: String = "",
    val status: AgentSessionStatus? = null,
    /** Exact server name (`connectionName`), or null for every machine. */
    val machine: String? = null,
) {
    val isDefault: Boolean
        get() = query.isBlank() && status == null && machine == null
}

/**
 * The sessions matching [filter], plus the ancestors of each match.
 *
 * Keeping ancestors is what makes the hub's nesting survive a search: a
 * child whose title matches must still appear under its parent, not as an
 * orphan, and a "Running" filter must show the idle parent a running
 * child belongs to. Ancestors are context, so they are included even when
 * they do not themselves match the status or machine filter.
 *
 * The query matches (case-insensitively) the title, workspace, server name
 * and model - the four facts a row displays. Input order is preserved, so
 * the caller's newest-first ordering survives.
 */
fun filterAgentSessions(
    sessions: List<AgentSession>,
    filter: AgentSessionFilter,
): List<AgentSession> {
    if (filter.isDefault) return sessions
    val query = filter.query.trim().lowercase()
    fun matches(session: AgentSession): Boolean =
        (filter.status == null || session.status == filter.status) &&
            (filter.machine == null || session.connectionName == filter.machine) &&
            (query.isEmpty() || listOf(
                session.title,
                session.workspace,
                session.connectionName,
                session.model.orEmpty(),
            ).any { query in it.lowercase() })
    val byId = sessions.associateBy { it.id }
    val keep = HashSet<String>()
    for (match in sessions.filter(::matches)) {
        var current: AgentSession? = match
        while (current != null && keep.add(current.id)) {
            current = current.parentSessionId?.let { byId[it] }
        }
    }
    if (keep.isEmpty()) return emptyList()
    return sessions.filter { it.id in keep }
}
