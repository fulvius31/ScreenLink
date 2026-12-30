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

    /** A VIEW intent with no type would match everything; a provider never has to say it. */
    private const val WILDCARD = "*/*"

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

    /**
     * The types to name in the VIEW intent, best first.
     *
     * The extension guess goes FIRST because it names what the file IS, which is what
     * makes a PDF open in a PDF viewer instead of in a file manager.
     *
     * [providerType] - what the document's own provider calls it, from
     * `ContentResolver.getType` - goes SECOND because the two can disagree: a folder that
     * refused the type it was asked for stored the document as octet-stream, and an intent
     * naming a type no installed app registered for finds no viewer even though the file
     * is perfectly openable. Asking the provider as well is what saves that case, and it
     * also covers a provider that normalized the type on the way in (".md" stored as
     * "text/plain").
     *
     * Never empty, never repeats: the caller walks the list and stops at the first type an
     * app accepts.
     */
    fun intentTypes(fileName: String, providerType: String?): List<String> {
        val provider = providerType?.trim()?.takeIf { it.isNotEmpty() && it != WILDCARD }
        return listOfNotNull(mimeType(fileName), provider).distinct()
    }
}
