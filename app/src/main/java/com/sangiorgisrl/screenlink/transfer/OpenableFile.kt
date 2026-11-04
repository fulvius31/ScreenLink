package com.sangiorgisrl.screenlink.transfer

/**
 * The decision behind "open the file this row just copied".
 *
 * The Intent itself belongs to Android and cannot be unit tested; what CAN be tested -
 * and what actually goes wrong in practice - is WHICH row may be opened and with what
 * type. Both answers live here, so the queue row and the view model ask the same
 * question instead of each inventing one.
 */
object OpenableFile {

    /**
     * The device document behind [job], or null when this row has nothing to open.
     *
     * Three things have to be true, and each one is a real failure mode:
     *  - it is a **download**: an upload's `localUri` is the file the app *read* on the
     *    way out, and offering to open that would be a different file from the one the
     *    row is about;
     *  - it **completed**: a failed or cancelled copy had its half-written document
     *    deleted by the queue, so its row points at a name that no longer exists;
     *  - the URI is a **`content://`** one: everything the app writes goes through SAF.
     *    Handing ACTION_VIEW a `file://` URI throws `FileUriExposedException` on any
     *    device the app supports, so a URI that is not a document is not openable here.
     */
    fun uriFor(job: TransferStore.Job): String? =
        job.localUri.takeIf {
            it.isNotBlank() &&
                job.direction == TransferDirection.Download &&
                job.status == TransferStatus.Completed &&
                it.startsWith("content://")
        }

    /**
     * The type to name in the VIEW intent.
     *
     * Naming it is what makes the system offer a viewer that can actually read the
     * file; an extension this app does not know falls back to octet-stream, which is
     * what the document was created with in the first place.
     */
    fun mimeType(fileName: String): String = SafMime.guess(fileName) ?: SafMime.OCTET_STREAM
}
