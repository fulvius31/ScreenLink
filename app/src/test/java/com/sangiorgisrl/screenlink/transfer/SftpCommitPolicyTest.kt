package com.sangiorgisrl.screenlink.transfer

import com.jcraft.jsch.ChannelSftp
import com.jcraft.jsch.SftpException
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SftpCommitPolicyTest {

    private fun unsupported() =
        SftpException(ChannelSftp.SSH_FX_OP_UNSUPPORTED, "hardlink@openssh.com is not supported")

    @Test
    fun `a successful hardlink is the atomic no-replace commit`() {
        var renamed = false
        val method = SftpCommitPolicy.commit(
            leaf = "report.pdf",
            hardlink = {},
            exists = { error("hardlink succeeded; no fallback check is needed") },
            rename = { renamed = true },
        )

        assertEquals(SftpCommitMethod.Hardlink, method)
        assertTrue(!renamed)
    }

    @Test
    fun `an unsupported hardlink falls back only after the destination is still free`() {
        var renamed = false
        val method = SftpCommitPolicy.commit(
            leaf = "report.pdf",
            hardlink = { throw unsupported() },
            exists = { false },
            rename = { renamed = true },
        )

        assertEquals(SftpCommitMethod.Rename, method)
        assertTrue(renamed)
    }

    @Test
    fun `a destination that appeared during the upload is never replaced`() {
        var renamed = false
        assertThrows(DestinationExistsException::class.java) {
            SftpCommitPolicy.commit(
                leaf = "report.pdf",
                hardlink = { throw unsupported() },
                exists = { true },
                rename = { renamed = true },
            )
        }
        assertTrue(!renamed)
    }

    @Test
    fun `a non-unsupported hardlink failure is not hidden by the fallback`() {
        assertThrows(SftpException::class.java) {
            SftpCommitPolicy.commit(
                leaf = "report.pdf",
                hardlink = {
                    throw SftpException(ChannelSftp.SSH_FX_PERMISSION_DENIED, "Permission denied")
                },
                exists = { false },
                rename = { error("permission failure must not fall through to rename") },
            )
        }
    }
}
