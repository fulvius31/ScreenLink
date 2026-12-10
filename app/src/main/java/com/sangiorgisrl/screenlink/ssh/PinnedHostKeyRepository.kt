package com.sangiorgisrl.screenlink.ssh

import com.jcraft.jsch.HostKey
import com.jcraft.jsch.HostKeyRepository
import com.jcraft.jsch.UserInfo

/**
 * JSch [HostKeyRepository] that enforces ScreenLink's trust policy during the SSH
 * key exchange - i.e. BEFORE the client sends any password or key to the server.
 *
 * JSch consults this repository's [check] during the handshake. Combined with
 * `StrictHostKeyChecking=yes`, a host key that matches neither the pinned standard
 * fingerprint nor the pinned legacy fingerprint makes JSch abort the connection as
 * a changed host key, and no credential ever reaches the (possible) attacker.
 *
 * First contact (no pin) and same-key legacy pins are accepted; the standard pin is
 * then written by the caller after the connection is established (TOFU).
 */
class PinnedHostKeyRepository(
    private val pinnedFingerprint: String?,
    /**
     * The endpoint this pin belongs to.
     *
     * JSch only passes the hostname to [check], not the port, so the port half of
     * the endpoint binding is enforced by [ConnectionRepository.save], which clears
     * a pin whenever host or port changes. Checking the host here is still useful
     * defence in depth and catches a repository wired to the wrong profile.
     */
    private val expectedHost: String? = null,
) : HostKeyRepository {

    override fun check(host: String?, key: ByteArray): Int {
        val pinned = pinnedFingerprint
        if (pinned.isNullOrEmpty()) return HostKeyRepository.OK
        if (!hostMatches(host, expectedHost)) {
            return HostKeyRepository.CHANGED
        }
        if (pinned == Fingerprints.standardFromWireBlob(key)) return HostKeyRepository.OK
        val legacy = try {
            Fingerprints.legacyFromWireBlob(key)
        } catch (_: Exception) {
            // Cannot build the legacy text for this blob - fall through to standard only.
            null
        }
        if (legacy != null && pinned == legacy) return HostKeyRepository.OK
        return HostKeyRepository.CHANGED
    }

    /**
     * Compare the endpoint [host] JSch reports with the connection's host.
     *
     * JSch rewrites a non-default port into `[host]:port` before consulting the
     * repository (Session.checkHost), so a pin saved for a connection on, say,
     * port 2222 would otherwise never match its own expected host and every such
     * connection would be refused as a changed key. Strip that wrapper before
     * comparing; the port half of the endpoint binding is enforced by
     * [ConnectionRepository.save], which clears the pin whenever host or port
     * changes.
     */
    private fun hostMatches(host: String?, expectedHost: String?): Boolean {
        if (expectedHost == null) return true
        if (host == null) return false
        val bare = if (host.startsWith("[") && host.contains("]:")) {
            host.substringAfter("[").substringBefore("]:")
        } else {
            host
        }
        return bare.equals(expectedHost, ignoreCase = true)
    }

    override fun add(hostkey: HostKey?, ui: UserInfo?) {
        // Pinning is written by the caller (repository.rebindFingerprint); this
        // in-memory repository never persists keys on its own.
    }

    override fun remove(host: String?, alg: String?) {}

    override fun remove(host: String?, alg: String?, key: ByteArray?) {}

    override fun getKnownHostsRepositoryID(): String = "screenlink-in-memory"

    override fun getHostKey(): Array<HostKey> = emptyArray()

    override fun getHostKey(host: String?, alg: String?): Array<HostKey> = emptyArray()
}
