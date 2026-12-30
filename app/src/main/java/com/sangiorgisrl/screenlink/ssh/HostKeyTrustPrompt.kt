package com.sangiorgisrl.screenlink.ssh

import androidx.annotation.VisibleForTesting
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The app-wide [HostKeyConfirmation]: publishes the key that needs confirming and
 * waits for the dialog to answer.
 *
 * Application-scoped on purpose (like LiveTerminalStore and TransferStore): the
 * connection that is asking may belong to a copy queue or a terminal tab, while the
 * dialog that answers it is drawn by whichever screen happens to be in front.
 *
 * Fails closed everywhere it can:
 *  - a second concurrent question is refused rather than queued, because two
 *    pending challenges would let the user confirm the key of a connection they
 *    are not looking at;
 *  - nobody answering is a refusal, not a timeout that eventually connects.
 */
class HostKeyTrustPrompt : HostKeyConfirmation {

    /**
     * The challenge and its answer travel together. Keeping them in one atomic
     * reference is what prevents an old answer from clearing a newer question: the
     * old answer can only clear the exact challenge it consumed.
     */
    private data class Question(
        val challenge: HostKeyChallenge,
        val answer: CompletableDeferred<Boolean>,
    )

    private val _pending = MutableStateFlow<HostKeyChallenge?>(null)

    /** What the UI should show right now, or null when nothing is being asked. */
    val pending: StateFlow<HostKeyChallenge?> = _pending.asStateFlow()

    private val active = AtomicReference<Question?>(null)

    /**
     * Which exact question owns the visible dialog. Guarded by [stateLock] so a
     * late answer and a newly published question cannot interleave their clears.
     */
    private var pendingQuestion: Question? = null
    private val stateLock = Any()

    override suspend fun confirm(challenge: HostKeyChallenge): Boolean {
        val question = Question(challenge, CompletableDeferred())
        // Only one question at a time: whoever loses the race is refused instead of
        // stacking a second dialog whose buttons would answer the wrong connection.
        //
        // The SAME server asking twice is not a second question. Two taps on Connect,
        // or a terminal tab and a copy queue starting together, otherwise make the
        // second connect fail with "the host key was not confirmed" for a key nobody
        // ever refused - which reads exactly like the connection itself is broken.
        val existing = active.get()
        if (existing != null) return joinOrRefuse(existing, challenge)
        if (!active.compareAndSet(null, question)) {
            val raced = active.get() ?: return false
            return joinOrRefuse(raced, challenge)
        }
        synchronized(stateLock) {
            pendingQuestion = question
            _pending.value = challenge
        }
        return try {
            question.answer.await()
        } finally {
            active.compareAndSet(question, null)
            // Whatever ends the wait - an answer, a cancelled connect, the confirm
            // window expiring - anyone who joined this question is released with it.
            question.answer.complete(false)
            clearIfStillCurrent(question)
        }
    }

    /**
     * Joins [existing] when both challenges describe the same server, and refuses
     * otherwise. The fingerprint is part of the identity on purpose: the same host
     * presenting a different key is the man-in-the-middle shape, and two questions
     * about it must never collapse into one approval.
     */
    private suspend fun joinOrRefuse(existing: Question, challenge: HostKeyChallenge): Boolean {
        val other = existing.challenge
        val sameServer = other.connectionId == challenge.connectionId &&
            other.host == challenge.host &&
            other.port == challenge.port &&
            other.fingerprint == challenge.fingerprint
        return sameServer && existing.answer.await()
    }

    /** Called by the dialog: did the user vouch for the key currently on screen? */
    fun respond(trusted: Boolean) = respondInternal(trusted) {}

    /**
     * Test seam for the answer/clear interleaving. Production calls [respond] with
     * a no-op hook; the regression test uses the hook to publish the next question
     * in the tiny window after this answer consumed its own question.
     */
    @VisibleForTesting
    internal fun respondInternal(trusted: Boolean, beforeClear: () -> Unit) {
        val question = active.getAndSet(null) ?: return
        question.answer.complete(trusted)
        beforeClear()
        // If a newer question was published while the answer was being delivered,
        // leave it alone. Clearing it would strand its waiter until timeout.
        clearIfStillCurrent(question)
    }

    private fun clearIfStillCurrent(question: Question) {
        synchronized(stateLock) {
            if (pendingQuestion === question) {
                pendingQuestion = null
                _pending.value = null
            }
        }
    }

    /** True while a question is open - used by tests and by the dialog's state. */
    fun isAsking(): Boolean = active.get() != null
}
