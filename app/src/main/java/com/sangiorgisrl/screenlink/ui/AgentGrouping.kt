package com.sangiorgisrl.screenlink.ui

import com.sangiorgisrl.screenlink.agent.AgentSession

/**
 * One row of the agents hub, with its nesting depth.
 *
 * Top-level sessions sit at depth 0; a sub-agent sits one level deeper than
 * the session that spawned it, so a parent with twenty children reads as one
 * parent with twenty children instead of twenty-one unrelated rows.
 */
data class AgentListRow(val session: AgentSession, val depth: Int)

/**
 * Order the hub's sessions as a forest: every session whose parent is also
 * in [sessions] nests under that parent, and roots keep newest-first order
 * (the input is already sorted by `updatedAt` descending, but the children
 * of one parent are re-sorted here so the rule does not depend on the
 * caller). A child whose parent is absent from the list — filtered out, or
 * deleted — becomes a root rather than vanishing, and a parent cycle (which
 * the store never creates, but a corrupt restore could) is broken instead
 * of looping forever.
 */
fun groupAgentSessions(sessions: List<AgentSession>): List<AgentListRow> {
    if (sessions.isEmpty()) return emptyList()
    val byId = sessions.associateBy { it.id }
    val childrenOf = sessions
        .filter { it.parentSessionId != null && it.parentSessionId in byId }
        .groupBy { it.parentSessionId!! }
    val roots = sessions
        .filter { it.parentSessionId == null || it.parentSessionId !in byId }
        .sortedByDescending { it.updatedAt }
    val rows = ArrayList<AgentListRow>()
    val visited = HashSet<String>()
    fun emit(session: AgentSession, depth: Int) {
        if (!visited.add(session.id)) return
        rows += AgentListRow(session, depth)
        childrenOf[session.id]
            ?.sortedByDescending { it.updatedAt }
            ?.forEach { emit(it, depth + 1) }
    }
    roots.forEach { emit(it, 0) }
    // Anything still unvisited belongs to a parent cycle; surface it as a
    // root so it stays reachable instead of being swallowed by the guard.
    sessions
        .filter { it.id !in visited }
        .sortedByDescending { it.updatedAt }
        .forEach { emit(it, 0) }
    return rows
}
