package com.sangiorgisrl.screenlink.agent

/**
 * What this app remembers about the models it has already run, so starting a
 * repeat session does not mean typing the model id again.
 *
 * Nothing is stored here: every persisted [AgentSession] already carries the model
 * its harness reported, so the memory is a read over the session list and cannot
 * drift out of step with it. That also means forgetting a model means deleting the
 * session that used it - which is the honest shape, since the remembered value is
 * exactly "what ran here before" and nothing else.
 */
object AgentModelMemory {

    /**
     * The model last used on [connectionId], or null when nothing has run there
     * with a known model. "Last" is by update time, so the model of the session the
     * user most recently worked in wins even if it was created first, and a session
     * that switched models mid-flight reports the one it ended on
     * ([AgentSessionStore.setModel] moves the session's update time).
     *
     * The agent hub has ONE model field for all three harnesses, so the memory is
     * keyed by connection alone: a per-harness memory would have nowhere to be
     * shown, and picking a harness's model behind the user's back at start time
     * would be worse than a value they can see and edit.
     */
    fun lastUsed(sessions: List<AgentSession>, connectionId: Long): String? {
        if (connectionId <= 0L) return null
        return sessions
            .filter { it.connectionId == connectionId }
            .filter { it.model != null && it.model!!.isNotBlank() }
            .maxByOrNull { it.updatedAt }
            ?.model
            ?.trim()
    }
}
