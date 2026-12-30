package com.sangiorgisrl.screenlink.transfer

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpException

internal enum class SftpCommitMethod { Hardlink, Rename }

/**
 * Commit a fully uploaded temporary file without intentionally replacing anything.
 *
 * SFTP v3's rename has no portable "fail if the destination exists" flag, and
 * OpenSSH's server implements it with POSIX rename (which replaces). The OpenSSH
 * hardlink extension is the atomic primitive we can rely on: `link(2)` fails if the
 * destination already exists. When the server does not offer it, the caller falls
 * back to a last-moment existence check followed by rename; that fallback is honest
 * about its narrow race in the README rather than claiming an absolute guarantee.
 */
internal object SftpCommitPolicy {

    fun commit(
        leaf: String,
        hardlink: () -> Unit,
        exists: () -> Boolean,
        rename: () -> Unit,
    ): SftpCommitMethod {
        try {
            hardlink()
            return SftpCommitMethod.Hardlink
        } catch (e: SftpException) {
            // A hardlink failure can mean "the destination is already there" (the
            // atomic no-replace outcome we want) or "this server lacks the extension".
            if (exists()) throw DestinationExistsException(leaf)
            if (!isUnsupported(e)) throw e
        }
        // Last-moment fallback for servers without the hardlink extension. This is
        // still a check-then-rename window; the README says so explicitly.
        if (exists()) throw DestinationExistsException(leaf)
        rename()
        return SftpCommitMethod.Rename
    }

    private fun isUnsupported(e: SftpException): Boolean =
        e.id == ChannelSftp.SSH_FX_OP_UNSUPPORTED ||
            e.message?.contains("hardlink", ignoreCase = true) == true
}
