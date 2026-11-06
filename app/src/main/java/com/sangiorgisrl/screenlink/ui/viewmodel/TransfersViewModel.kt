package com.sangiorgisrl.screenlink.ui.viewmodel

import android.app.Application
import android.content.ActivityNotFoundException
import android.content.Intent
import androidx.core.net.toUri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.sangiorgisrl.screenlink.R
import com.sangiorgisrl.screenlink.ScreenLinkApp
import com.sangiorgisrl.screenlink.i18n.UiText
import com.sangiorgisrl.screenlink.i18n.uiArg
import com.sangiorgisrl.screenlink.transfer.OpenableFile
import com.sangiorgisrl.screenlink.transfer.TransferStatus
import com.sangiorgisrl.screenlink.transfer.TransferStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The copy queue on its own screen.
 *
 * Deliberately thin: the queue is application-scoped (`TransferStore`), so this view
 * model only mirrors it, hands the four actions over, and reports what they did.
 * Closing the screen - or being killed with the app in the background - changes
 * nothing about what is copying; the notification is what keeps the process alive.
 */
class TransfersViewModel(application: Application) : AndroidViewModel(application) {

    private val app = application as ScreenLinkApp
    private val transfers = app.transfers

    /**
     * Every queued / running / finished copy, straight from the app-scoped queue.
     *
     * No `stateIn` wrapper: the queue is already a hot StateFlow, and a
     * `stateIn` share opens every subscription on the `emptyList()` it was given - the
     * screen would open on "No copies yet" for a frame while a file is still copying.
     * See the note on [TransferStore.jobs].
     */
    val jobs: StateFlow<List<TransferStore.Job>> = transfers.jobs

    /** One-shot confirmations, resolved to text by the screen that shows them. */
    private val _messages = Channel<UiText>(Channel.BUFFERED)
    val messages: Channel<UiText> = _messages

    fun cancel(jobId: String) {
        transfers.cancel(jobId)
        _messages.trySend(UiText.Resource(R.string.files_transfer_cancelled))
    }

    /**
     * Stop every copy the queue still owns.
     *
     * A batch queued against the wrong server (or the wrong folder) is otherwise ten
     * taps on ten rows, which is not a fair thing to ask of someone watching a list
     * they do not want.
     */
    fun cancelAll() {
        val active = transfers.jobs.value.count {
            it.status == TransferStatus.Queued || it.status == TransferStatus.Running
        }
        if (active == 0) return
        transfers.cancelAll()
        _messages.trySend(UiText.Resource(R.string.files_transfers_cancelled_all))
    }

    /**
     * Run one copy again.
     *
     * [TransferStore.retry] answers null when that row is no longer in the queue (the
     * user cleared it, or another window of the app did), and silence there reads as
     * "it started again" while nothing is copying.
     */
    fun retry(jobId: String) {
        val group = transfers.retry(jobId)
        if (group == null) {
            _messages.trySend(UiText.Resource(R.string.err_transfer_not_found))
        }
    }

    /**
     * Open a file the queue just copied onto the device, with whatever app the user
     * has for it.
     *
     * A copy the user cannot open is half a copy: they asked for the file, the row
     * says "Done", and the route to it is currently a folder they have to go and find
     * in another app. So the finished row asks for the file directly.
     *
     * [OpenableFile.uriFor] answers "is there a file behind this row at all?" - the
     * screen only draws the button when it does, and the question is asked again here
     * because the row can have been cleared between the tap and this call.
     *
     * Two details of the Intent are not optional. The document belongs to the picked
     * folder's provider, not to this app, so the intent carries a transient read
     * grant: without it the viewer is refused the file it was just handed. And this is
     * an Application context with no Activity in hand, so the task flag is required.
     *
     * A phone with no app for that type is a normal outcome, not a crash: the row says
     * so in words the user can act on.
     *
     * The type is asked for twice over, in the order [OpenableFile.intentTypes] gives:
     * what the extension says the file is, then what the document's own provider says it
     * is. A provider that refused the type it was asked for stored the document as
     * octet-stream, and an intent that names a type nobody registered for finds no viewer
     * for a file that opens fine - the second attempt is what reaches those.
     *
     * Losing the folder's permission is the other way this can fail, and it arrives as a
     * SecurityException from the provider that is asked to hand the document over. That
     * one is not a normal outcome but it is a recoverable one, so it gets its own words
     * instead of a crash.
     *
     * The provider question is asked on an IO thread, so this returns before the file is
     * open: the answer comes from whichever app owns the picked folder, and the launch
     * itself stays on the main thread where starting an Activity belongs.
     */
    fun openCopiedFile(jobId: String) {
        val job = transfers.jobs.value.firstOrNull { it.id == jobId } ?: return
        val uriString = OpenableFile.uriFor(job) ?: return
        val uri = uriString.toUri()
        viewModelScope.launch {
            // What the provider itself calls the document. Reading it can fail (the grant is
            // gone, the provider is gone), which is not a reason to refuse an open attempt that
            // might still work - the extension guess is tried either way.
            //
            // OFF the main thread, and not for tidiness: this is a ContentResolver query, a
            // binder call into whichever app owns the picked folder. A folder on the phone
            // answers in milliseconds, but a SAF root backed by cloud storage answers after a
            // round trip, and a tap that waits on it is an ANR on the way to opening a file.
            // Every other provider call in this app is already off the main thread.
            val providerType = withContext(Dispatchers.IO) {
                runCatching { app.contentResolver.getType(uri) }.getOrNull()
            }
            var failure: UiText? = null
            for (type in OpenableFile.intentTypes(job.fileName, providerType)) {
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, type)
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                try {
                    // Back on the main thread (viewModelScope): starting an Activity from a
                    // background thread is not supported.
                    app.startActivity(intent)
                    failure = null
                    break
                } catch (_: ActivityNotFoundException) {
                    // No app for THAT type: try the next candidate before saying anything.
                    failure = UiText.Resource(R.string.files_error_no_app_for_file, uiArg(job.fileName))
                } catch (_: SecurityException) {
                    // The folder grant was revoked, or the provider will not hand the document
                    // to another app. Uncaught this is a crash on the way to opening a file.
                    failure = UiText.Resource(R.string.files_error_cannot_open_file, uiArg(job.fileName))
                    break
                } catch (_: IllegalArgumentException) {
                    // The URI is no longer one the provider recognizes: the file was moved or
                    // deleted in the files app after the copy finished.
                    failure = UiText.Resource(R.string.files_error_cannot_open_file, uiArg(job.fileName))
                    break
                }
            }
            failure?.let { message -> _messages.trySend(message) }
        }
    }

    fun clearFinished() { transfers.clearFinished() }
}
