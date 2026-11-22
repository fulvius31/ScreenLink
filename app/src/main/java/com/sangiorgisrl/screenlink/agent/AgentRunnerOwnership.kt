package com.sangiorgisrl.screenlink.agent

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Process-wide ownership tokens for one live agent session.
 *
 * A runner's cleanup is asynchronous and can outlive its foreground service
 * instance. Starting the same session again must transfer ownership without the
 * old cleanup detaching the new transport or overwriting its status.
 */
internal class AgentRunnerOwnership {
    private val epochs = ConcurrentHashMap<String, Long>()
    private val next = AtomicLong()

    fun begin(sessionId: String): Long {
        val epoch = next.incrementAndGet()
        epochs[sessionId] = epoch
        return epoch
    }

    fun isCurrent(sessionId: String, epoch: Long): Boolean =
        epochs[sessionId] == epoch

    /** Only removes the entry if it still belongs to [epoch]. */
    fun finish(sessionId: String, epoch: Long) {
        epochs.remove(sessionId, epoch)
    }
}
