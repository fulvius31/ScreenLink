package com.sangiorgisrl.screenlink.ssh

import com.jcraft.jsch.JSch

/**
 * The SSH algorithms this app is willing to negotiate.
 *
 * JSch 2.28.8 already defaults to modern key exchange, ciphers, host keys and
 * public-key signature algorithms, but its default MAC list still contains
 * HMAC-SHA1 variants. SSH permits the client and server to pick the first
 * mutually supported MAC, so leaving that default in place would allow a
 * downgrade to SHA-1 even though every other default is modern.
 *
 * Pin the policy here instead of in a UI or connection call site: the terminal,
 * overview and SFTP copy queue all create the same JSch client, and a future
 * JSch upgrade must not silently widen this list.
 */
object SshAlgorithmPolicy {

    /**
     * Modern key exchange only. JSch 2.28.8 happens to default to this list, but
     * pinning it here is the point of this policy: a future library upgrade must
     * not silently add a weaker group or SHA-1 KEX back into the negotiation.
     */
    private const val KEX =
        "mlkem768x25519-sha256,curve25519-sha256,curve25519-sha256@libssh.org," +
            "ecdh-sha2-nistp256,ecdh-sha2-nistp384,ecdh-sha2-nistp521," +
            "diffie-hellman-group-exchange-sha256,diffie-hellman-group16-sha512," +
            "diffie-hellman-group18-sha512,diffie-hellman-group14-sha256"

    /** Modern host keys and public-key signature algorithms; no ssh-rsa/SHA-1. */
    private val KEY_ALGORITHMS = listOf(
        "ssh-ed25519-cert-v01@openssh.com",
        "ecdsa-sha2-nistp256-cert-v01@openssh.com",
        "ecdsa-sha2-nistp384-cert-v01@openssh.com",
        "ecdsa-sha2-nistp521-cert-v01@openssh.com",
        "rsa-sha2-512-cert-v01@openssh.com",
        "rsa-sha2-256-cert-v01@openssh.com",
        "ssh-ed25519",
        "ecdsa-sha2-nistp256",
        "ecdsa-sha2-nistp384",
        "ecdsa-sha2-nistp521",
        "rsa-sha2-512",
        "rsa-sha2-256",
    ).joinToString(",")

    /** AEAD or CTR ciphers only; no CBC and no 3DES. */
    private const val CIPHERS =
        "aes128-gcm@openssh.com,aes256-gcm@openssh.com,aes128-ctr,aes192-ctr,aes256-ctr"

    /** SHA-2 MACs only; the JSch default still offers HMAC-SHA1. */
    private const val MACS =
        "hmac-sha2-256-etm@openssh.com,hmac-sha2-512-etm@openssh.com," +
            "hmac-sha2-256,hmac-sha2-512"

    /**
     * Apply the policy to JSch's process-wide configuration.
     *
     * Idempotent: JSch stores these strings in a static table, so applying it
     * before every client (or from a test) simply replaces them with the same
     * secure values.
     */
    fun apply() {
        JSch.setConfig("kex", KEX)
        JSch.setConfig("server_host_key", KEY_ALGORITHMS)
        JSch.setConfig("PubkeyAcceptedAlgorithms", KEY_ALGORITHMS)
        JSch.setConfig("cipher.s2c", CIPHERS)
        JSch.setConfig("cipher.c2s", CIPHERS)
        JSch.setConfig("mac.s2c", MACS)
        JSch.setConfig("mac.c2s", MACS)
        JSch.setConfig("compression.s2c", "none")
        JSch.setConfig("compression.c2s", "none")
    }
}
