package com.sangiorgisrl.screenlink.ssh

import com.jcraft.jsch.JSchException
import com.sangiorgisrl.screenlink.security.SecretDecryptionException
import java.net.ConnectException
import java.net.SocketTimeoutException
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Separating "the remote command finished" from "the wire died", and "a refusal" from
 * "a network that did not answer".
 *
 * Both separations decide whether the app reconnects on its own, so both are pinned
 * here rather than inferred at the call site.
 */
class TransportEndTest {

    private val challenge = HostKeyChallenge(
        connectionId = 1L,
        connectionName = "prod",
        host = "10.8.0.5",
        port = 22,
        fingerprint = "SHA256:abc",
    )

    // --- the remote command vs the wire -----------------------------------------

    @Test
    fun `an exit status means the command finished`() {
        // OpenSSH sends the exit-status request (RFC 4254 6.10) only when the remote
        // command finished, so a status of 0 or 1 is the server's own words.
        assertTrue(
            TransportEnds.remoteCloseOrDied(exitStatus = 0, exitSignal = null) == TransportEnd.RemoteClosed,
        )
        assertTrue(
            TransportEnds.remoteCloseOrDied(exitStatus = 1, exitSignal = null) == TransportEnd.RemoteClosed,
        )
    }

    @Test
    fun `an exit signal is still the command ending`() {
        // A signal-killed command reports exit-signal and NO exit status.
        assertTrue(
            TransportEnds.remoteCloseOrDied(exitStatus = -1, exitSignal = "TERM") == TransportEnd.RemoteClosed,
        )
    }

    @Test
    fun `no exit status at all means the session vanished`() {
        // JSch starts Channel.exitstatus at -1 and writes it only when the server sends
        // exit-status, so a dead wire leaves the -1 forever: a killed sshd, a dropped
        // tunnel, a keepalive that ran out of retries.
        assertTrue(
            TransportEnds.remoteCloseOrDied(exitStatus = -1, exitSignal = null) == TransportEnd.LinkDied,
        )
        // A bogus negative value is not a report either.
        assertTrue(
            TransportEnds.remoteCloseOrDied(exitStatus = -42, exitSignal = null) == TransportEnd.LinkDied,
        )
    }

    // --- which ends a different network path can fix --------------------------------

    @Test
    fun `only path problems are owed another dial when the path changes`() {
        // The tab already spent its automatic attempts on the path it had. A NEW path is
        // new evidence - the VPN coming back up over 5G, say - so a link that died or a
        // dial that got no answer is dialled again. A command that finished, a tab the app
        // closed, or a refusal is somebody's answer, and another dial cannot undo it.
        listOf(TransportEnd.LinkDied, TransportEnd.Stalled, TransportEnd.Failed).forEach { end ->
            assertTrue(end.endedByPath, "$end is a path problem")
        }
        listOf(TransportEnd.RemoteClosed, TransportEnd.ClosedByApp, TransportEnd.Refused)
            .forEach { end ->
                assertFalse(end.endedByPath, "$end was answered, not lost")
            }
    }

    // --- refusal vs network ------------------------------------------------------

    @Test
    fun `a refused host key is a human decision, not a retry`() {
        assertTrue(TransportEnds.needsAHuman(HostKeyNotConfirmedException(challenge)))
        assertTrue(TransportEnds.needsAHuman(HostKeyProbeMismatchException(challenge, "SHA256:xyz")))
        // PinnedHostKeyRepository answered CHANGED and JSch aborted the handshake.
        assertTrue(TransportEnds.needsAHuman(JSchException("reject HostKey 10.8.0.5: key ...")))
        assertTrue(TransportEnds.needsAHuman(JSchException("HostKey has been changed: 10.8.0.5")))
    }

    @Test
    fun `rejected credentials are a human decision`() {
        assertTrue(TransportEnds.needsAHuman(JSchException("Auth fail")))
        assertTrue(TransportEnds.needsAHuman(JSchException("Too many bad auths")))
        // A stored secret the Keystore will not open is local: dialling cannot help.
        assertTrue(TransportEnds.needsAHuman(SecretDecryptionException(IllegalStateException("gone"))))
    }

    @Test
    fun `a refusal nested in a wrapper is still a refusal`() {
        val wrapped = JSchException("unable to authenticate", JSchException("Auth fail"))
        assertTrue(TransportEnds.needsAHuman(wrapped))
    }

    @Test
    fun `a network that did not answer is NOT a refusal`() {
        // These are the failures a network handover actually produces, and every one of
        // them deserves another dial once the path settles.
        listOf(
            JSchException("java.net.ConnectException: Connection refused"),
            JSchException("java.net.SocketTimeoutException: Connect timed out"),
            JSchException("java.net.UnknownHostException: vpn.example.net"),
            SocketTimeoutException("Connect timed out"),
            ConnectException("Connection refused"),
            JSchException("session is down"),
        ).forEach { error ->
            assertFalse(TransportEnds.needsAHuman(error), "\"${error.message}\" is retryable")
        }
    }
}
