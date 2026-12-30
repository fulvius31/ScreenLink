package com.sangiorgisrl.screenlink.transfer

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class TransferGrantPolicyTest {

    @Test
    fun `only a completed upload releases its source`() {
        for (status in listOf(
            TransferStatus.Queued,
            TransferStatus.Running,
            TransferStatus.Failed,
            TransferStatus.Cancelled,
        )) {
            assertTrue(TransferGrantPolicy.uploadSourceStillNeeded(status), "$status")
        }
        assertFalse(TransferGrantPolicy.uploadSourceStillNeeded(TransferStatus.Completed))
    }

    @Test
    fun `only a completed download releases its destination grant`() {
        for (status in listOf(
            TransferStatus.Queued,
            TransferStatus.Running,
            TransferStatus.Failed,
            TransferStatus.Cancelled,
        )) {
            assertTrue(TransferGrantPolicy.downloadFolderStillNeeded(status), "$status")
        }
        assertFalse(TransferGrantPolicy.downloadFolderStillNeeded(TransferStatus.Completed))
    }
}
