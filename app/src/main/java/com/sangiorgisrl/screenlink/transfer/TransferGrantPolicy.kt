package com.sangiorgisrl.screenlink.transfer

/**
 * When the app must keep the local permission or staged copy behind a queue row.
 *
 * A completed row is done: the upload has read its source and the download has
 * written its document. Every other terminal state still has a Retry button in
 * the queue (see TransfersScreen), so the source of a failed/cancelled upload and
 * the destination folder of a failed/cancelled download have to survive until
 * the user clears that row. Releasing them earlier makes Retry fail with a
 * permission or missing-file error the user did not cause.
 *
 * Pure and shared so the queue and the Files screen cannot disagree about it.
 */
object TransferGrantPolicy {

    /** Whether an upload row may still need its picked document / staged copy. */
    fun uploadSourceStillNeeded(status: TransferStatus): Boolean = when (status) {
        TransferStatus.Queued,
        TransferStatus.Running,
        TransferStatus.Failed,
        TransferStatus.Cancelled,
        -> true

        TransferStatus.Completed -> false
    }

    /** Whether a download row may still need its picked destination folder grant. */
    fun downloadFolderStillNeeded(status: TransferStatus): Boolean = when (status) {
        TransferStatus.Queued,
        TransferStatus.Running,
        TransferStatus.Failed,
        TransferStatus.Cancelled,
        -> true

        TransferStatus.Completed -> false
    }
}
