package com.sangiorgisrl.screenlink.ssh

import com.jcraft.jsch.Channel
import com.sangiorgisrl.screenlink.security.SecretDecryptionException

/**
 * Why one SSH transport stopped, as the transport itself reported it.
 *
 * The distinction decides whether the app may dial again on its own, so it is
 * stated once here instead of being guessed from a UI message: [RemoteClosed] is
 * the remote command finishing (`exit`, a logout, a `screen` that ended), which is
 * something the user did and must not be undone by a reconnect; [LinkDied] is the
 * wire stopping underneath a session the user is still in, which is exactly what a
 * reconnect is for.
 */
enum class TransportEnd {
    /** The server reported the command finished: an exit-status or an exit-signal. */
    RemoteClosed,

    /** The socket or SSH session stopped underneath us, with no word from the command. */
    LinkDied,

    /** The link stopped taking our output for long enough that continuing would drop typing. */
    Stalled,

    /** The app closed it because the user asked (tab closed, disconnect, service stopping). */
    ClosedByApp,

    /** A handshake the server, our trust policy or the key store refused - only a human fixes it. */
    Refused,

    /** The dial itself failed for another reason (refused port, no route, no DNS, timeout). */
    Failed,
}

/**
 * True when this end is about the PATH rather than about an answer: a link that died, a
 * link that stopped taking output, a dial that never got through. Those are the ends a
 * DIFFERENT path can fix, which is what makes a later network change worth another dial
 * even after the automatic budget ran out. A command that finished, a tab the app closed,
 * or a refusal is somebody's decision, and dialling again cannot undo it.
 */
val TransportEnd.endedByPath: Boolean
    get() = this == TransportEnd.LinkDied || this == TransportEnd.Stalled || this == TransportEnd.Failed

/**
 * The measured rules for reading [TransportEnd] from what JSch leaves behind.
 *
 * Read out of the shipped `com.github.mwiede:jsch` 2.28.8 class file rather than
 * assumed: `Channel.exitstatus` is initialised to **-1** in the constructor and is
 * written only by `setExitStatus(...)`, which the SSH packet reader calls when the
 * server sends the `exit-status` channel request (RFC 4254 6.10). OpenSSH sends
 * that request - or `exit-signal` - **only when the remote command finished**, so
 * the pair (`exitStatus`, `exitSignal`) separates "the server told us the command
 * is over" from "the session vanished and nothing ever reported an exit". A dead
 * wire keeps the -1 forever.
 */
object TransportEnds {

    /**
     * Classify a channel whose output stream ended.
     *
     * [exitStatus] is [Channel.getExitStatus] and [exitSignal] is
     * [Channel.getExitSignal] at the moment the stream ended: JSch delivers the
     * exit-status request before the channel close, so a reader that has already
     * seen the end of the stream has also already been given the exit status.
     */
    fun remoteCloseOrDied(exitStatus: Int, exitSignal: String?): TransportEnd =
        if (exitStatus >= 0 || exitSignal != null) TransportEnd.RemoteClosed else TransportEnd.LinkDied

    /**
     * True when another handshake cannot fix this: the failure is an answer, not a
     * dropped wire, and dialing again would spend the user's chances somewhere else.
     *
     *  - a host key our policy refused (never confirmed, or a key that moved under
     *    the pin) - the next handshake meets the same key, and hammering a refused
     *    one is what a man-in-the-middle probe looks like;
     *  - a credential the server rejected - the password and the key are the same
     *    ones this app already has, and repeated failures is how an account gets
     *    locked or rate-limited;
     *  - a stored secret that will not decrypt - the Keystore, not the network.
     */
    fun needsAHuman(error: Throwable): Boolean {
        if (error is HostKeyNotConfirmedException) return true
        if (error is HostKeyProbeMismatchException) return true
        if (error is SecretDecryptionException) return true
        var cause: Throwable? = error
        var depth = 0
        while (cause != null && depth < MAX_CAUSE_DEPTH) {
            val message = cause.message?.lowercase()
            if (message != null && REFUSAL_MARKERS.any(message::contains)) return true
            cause = cause.cause
            depth++
        }
        return false
    }

    /** The same bounded walk [isDeadTransport] uses: a `cause` chain is overridable. */
    private const val MAX_CAUSE_DEPTH = 32

    /** Lower-cased, matched with [String.contains]: JSch nests the cause in its own sentence. */
    private val REFUSAL_MARKERS = listOf(
        "auth fail",            // JSch's words for a rejected password or key
        "too many bad auths",
        "reject hostkey",       // PinnedHostKeyRepository answered CHANGED
        "hostkey has been changed",
    )
}
