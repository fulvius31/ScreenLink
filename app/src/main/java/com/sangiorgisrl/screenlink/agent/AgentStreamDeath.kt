package com.sangiorgisrl.screenlink.agent

import androidx.annotation.StringRes
import com.sangiorgisrl.screenlink.R

/**
 * What the death of a harness event stream MEANS, and what to do about it.
 *
 * An OpenCode harness is reached through two transports stacked on each other: the SSH
 * session, and a local port-forward through it into the server's HTTP API. The stack
 * fails in shapes a plain socket error cannot tell apart, and guessing wrong in either
 * direction is user-visible:
 *
 *  - the raw JDK text `Failed to connect to /127.0.0.1:34567` reaches the transcript when
 *    the LOCAL forward is no longer attached to anything. It names a loopback address the
 *    user never chose and cannot act on - the honest sentence is that the agent's own
 *    tunnel into the harness died;
 *  - the stream can die while the SSH session still looks alive: over a handover a stale
 *    socket keeps ACCEPTING writes (JSch's keepalive probe happily succeeds) while nothing
 *    is ever answered. If the runner treats such a stream death as an ordinary end, the
 *    row stays attached to a zombie and every prompt fails with the loopback error above -
 *    which is exactly the "the terminal reconnects but the agent does not" complaint;
 *  - but a stream ending because the HARNESS itself closed, or because the user stopped
 *    the session, is an ordinary end and must not trigger a re-dial.
 *
 * Pure, and decided here where all three signals can be tested together.
 */
object AgentStreamDeath {

    /**
     * The adapter-composed transcript line, in the codebase's convention for adapter
     * literals (the adapter is language-agnostic; the service resolves the localized
     * [R.string.agent_stream_dead] from the same detection).
     */
    const val BROKE_MESSAGE =
        "The agent\'s tunnel into its server on the host died mid-session."

    /**
     * Whether a transport failure is the signature of a dead LOCAL forward: the client
     * could not even open its own loopback port. Only that precise text - the JDK's
     * `Failed to connect to /127.0.0.1:<port>` - is claimed for it; anything else keeps
     * whatever wording produced it.
     */
    fun isLocalForwardDeath(message: String?): Boolean =
        message != null &&
            message.startsWith("Failed to connect to /") &&
            message.contains(":")

    /**
     * The sentence for a dead local forward, or null when [message] is something else and
     * the caller should pass it through untouched.
     */
    @StringRes
    fun mapMessageRes(message: String?): Int? =
        if (isLocalForwardDeath(message)) R.string.agent_stream_dead else null

    /**
     * Whether a harness whose event stream just ended should be re-attached
     * automatically.
     *
     * [streamBroke] is the adapter's own verdict: the stream ended with nobody asking -
     * neither the client closing it nor the harness standing down. That alone is a dead
     * tunnel, whatever the SSH session says.
     *
     * A stream that ended CLEANLY over an SSH session that is NO LONGER CONNECTED is the
     * other path-death shape: the harness did not stand down, the transport under it did.
     * Re-attach it. A clean end over a still-connected SSH is the harness itself closing
     * (a process exit), and restarting that would undo what just happened.
     *
     * Only a user stop vetoes either case: ending a session you stopped would undo what
     * you just did. (This is also why [streamBroke] must never be read as "this end was
     * already explained" - the break signal is the reason to re-attach, and feeding it
     * back as a reason not to is what left the row pointing at a dead transport.)
     */
    fun decideReattach(
        streamBroke: Boolean,
        sshStillConnected: Boolean,
        userStopped: Boolean,
    ): Boolean = !userStopped && (streamBroke || !sshStillConnected)
}
