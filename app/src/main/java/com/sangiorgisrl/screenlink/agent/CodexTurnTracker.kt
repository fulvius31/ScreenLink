package com.sangiorgisrl.screenlink.agent

/**
 * Tracks Codex's active turn across two independent streams: the JSON-RPC
 * response to `turn/start` and the `turn/started` / `turn/completed`
 * notifications. They can arrive in either order, so a turn that finished
 * before its start response must not be resurrected as active.
 *
 * Pure and synchronized so the SSH reader thread and the IO coroutines can share
 * it without locking the adapter itself.
 */
internal class CodexTurnTracker(
    private val completedMemory: Int = 64,
) {
    data class Snapshot(val active: Boolean, val turnId: String?)

    private val completed = object : LinkedHashSet<String>() {
        override fun add(element: String): Boolean {
            val added = super.add(element)
            if (size > completedMemory) {
                val oldest = iterator()
                if (oldest.hasNext()) {
                    oldest.next()
                    oldest.remove()
                }
            }
            return added
        }
    }
    private var active = false
    private var currentTurnId: String? = null

    @Synchronized
    fun snapshot(): Snapshot = Snapshot(active, currentTurnId)

    @Synchronized
    fun onStarted(turnId: String?) {
        if (turnId != null && completed.contains(turnId)) {
            active = false
            currentTurnId = null
            return
        }
        active = true
        currentTurnId = turnId
    }

    @Synchronized
    fun onStartResponse(turnId: String?) {
        onStarted(turnId)
    }

    @Synchronized
    fun onSteerResponse(turnId: String?) {
        if (turnId == null) return
        if (completed.contains(turnId)) {
            active = false
            currentTurnId = null
        } else {
            currentTurnId = turnId
        }
    }

    @Synchronized
    fun onFinished(turnId: String?) {
        if (turnId != null) completed.add(turnId)
        active = false
        currentTurnId = null
    }

    @Synchronized
    fun onInterrupted() {
        active = false
        currentTurnId = null
    }

    @Synchronized
    fun reset() {
        active = false
        currentTurnId = null
        completed.clear()
    }
}
