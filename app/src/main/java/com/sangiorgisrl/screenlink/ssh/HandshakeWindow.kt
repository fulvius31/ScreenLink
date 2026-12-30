package com.sangiorgisrl.screenlink.ssh

/**
 * How long an SSH handshake is allowed to take, per dial attempt.
 *
 * A dial can reach the port and then sit in silence: sshd sends its banner late when
 * something ahead of it is slow - a reverse DNS lookup for a source address it has never
 * seen (exactly what a phone arriving over a VPN from mobile data looks like), PAM or LDAP
 * in the auth path, a loaded host. OpenSSH-based clients wait tens of seconds for that and
 * never mention it; a client that gives up at 15 s reports a stall and looks broken while
 * the other SSH app on the same phone "works fine".
 *
 * So the window GROWS with each automatic re-dial: the first try keeps the snappy default,
 * and the ones that follow give a slow-but-working server more room instead of concluding
 * that the link is dead. The idle keepalive window is unaffected - [SshClient] re-arms it
 * once the handshake is over.
 */
object HandshakeWindow {

    /** The window for a dial the user asked for: long enough for a busy server, short
     *  enough that a wrong address does not feel like a hang. */
    const val BASE_MS = 15_000

    /** The ceiling for the patient retries: past a minute and a half of silence, the server
     *  is not going to answer this handshake. */
    const val MAX_MS = 90_000

    /**
     * The window for re-dial number [attempt] (1 for the first automatic one).
     *
     * Attempts 2 and 3 get a 30 s and 45 s window - enough to cover the ~20-30 s a DNS
     * lookup that is about to time out costs - and everything after that waits the full
     * ceiling.
     */
    fun forAttempt(attempt: Int): Int {
        if (attempt <= 1) return BASE_MS
        val step = BASE_MS.toLong() * attempt
        return step.coerceAtMost(MAX_MS.toLong()).toInt()
    }

    /**
     * The window for a server whose SSH banner was MEASURED at [bannerLatencyMs].
     *
     * A measured figure beats a guess: the probe saw the host speak after that long, so the
     * next dial has to exceed it by a margin instead of failing one second short.
     */
    fun learnedFrom(bannerLatencyMs: Long): Int =
        (bannerLatencyMs + BASE_MS).coerceAtMost(MAX_MS.toLong()).toInt()
}
