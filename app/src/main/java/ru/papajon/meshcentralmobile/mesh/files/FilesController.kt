package ru.papajon.meshcentralmobile.mesh.files

import ru.papajon.meshcentralmobile.json.optText

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.isActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.session.RelayConnection
import ru.papajon.meshcentralmobile.mesh.session.RelayFrame
import ru.papajon.meshcentralmobile.mesh.session.RelayPhase
import ru.papajon.meshcentralmobile.mesh.session.RelayProtocol
import ru.papajon.meshcentralmobile.mesh.session.RelayStatus
import ru.papajon.meshcentralmobile.mesh.session.ended
import ru.papajon.meshcentralmobile.transfer.TransferOutcome

enum class FileChange { CreateDirectory, Rename, Delete, Upload }
enum class UploadPickerPhase { None, Choosing, Cancelled }

/** In-memory only; never persisted in a Bundle, saved state, log or preferences. */
class FileConfirmation(
    val change: FileChange,
    val path: String,
    val name: String = "",
    val directory: Boolean = false,
    internal val source: Uri? = null,
    val entries: List<RemoteFile> = emptyList(),
)

class UploadPickerRequest internal constructor(internal val path: String) {
    internal val registryKey = "file-upload-${java.util.UUID.randomUUID()}"
    private enum class Launch { Pending, Started, Cancelled }
    private val launch = AtomicReference(Launch.Pending)
    internal fun start(): Boolean = launch.compareAndSet(Launch.Pending, Launch.Started)
    internal fun cancelBeforeLaunch(): Boolean = launch.compareAndSet(Launch.Pending, Launch.Cancelled)
}

data class FilesState(
    val connected: Boolean = false,
    val busy: Boolean = false,
    val path: String = "",
    val entries: List<RemoteFile> = emptyList(),
    val message: UiText? = null,
    val confirmation: FileConfirmation? = null,
    val transferred: Long? = null,
    val transferName: String? = null,
    val sftp: Boolean = false,
    val authRequired: Boolean = false,
    val askKeyPass: Boolean = false,
    val androidPhone: Boolean = false,
    val batchBusy: Boolean = false,
    val uploadPickerPhase: UploadPickerPhase = UploadPickerPhase.None,
    val uploadPickerRequest: UploadPickerRequest? = null,
    /** The computer ended this agent session before it ever worked ([RelayStatus.refused]); its owner closes it. */
    val refused: Boolean = false,
    val awaitingReplacementListing: Boolean = false,
) {
    val uploadPickerPending: Boolean get() = uploadPickerPhase == UploadPickerPhase.Choosing
    val uploadPickerOutstanding: Boolean get() = uploadPickerPhase != UploadPickerPhase.None
}

/** One operation and one chunk in flight. Every retry requires a new explicit user action.
 * All protocol and SAF stream work runs on IO, serialized by a mutex; no per-frame coroutine queue.
 */
class FilesController(connection: RelayConnection, scope: CoroutineScope, context: Context,
    private val connectionFactory: (() -> RelayConnection?)? = null,
    private val operationTimeoutMillis: Long = 30_000,
    private val uploadCancelTimeoutMillis: Long = 31_000,
    private val archiveStartTimeoutMillis: Long = 5_000,
    private val archiveCancelTimeoutMillis: Long = 5_000,
    private val openReadback: (Uri) -> InputStream? = context.applicationContext.contentResolver::openInputStream,
) {
    private val appContext = context.applicationContext
    private var connection = connection
    private val sftp = connection.protocol == RelayProtocol.SshFiles
    private val androidPhone = connection.androidFiles
    private val resolver = context.applicationContext.contentResolver
    private val documentCleanup = DownloadDocumentCleanup(context)
    private val worker = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]) + Dispatchers.IO)
    private val mutex = Mutex()
    // Session disposal and sending a truncating open share a synchronous boundary.
    private val uploadOpenLock = Any()
    private val started = AtomicBoolean(false)
    private val closed = AtomicBoolean(false)
    private val disposed = AtomicBoolean(false)
    private var frameJob: Job? = null
    private var stateJob: Job? = null
    private var consentJob: Job? = null
    /** The agent answered a listing in this session, on any of its connections: a later refusal does not close it. */
    private var worked = false
    /** A matching listing reply on the current connection only, reset before reconnecting. */
    private var listingAnsweredOnConnection = false
    /**
     * The relay's consent grant count ([RelayStatus.consentGrants]) when the first listing was sent, -1
     * before. Until a listing is answered, a later grant lists again: the agent may have dropped one
     * sent before consent.
     */
    private var listedGrants = -1
    private var operation: CompletableDeferred<*>? = null
    private var deletionSent = false
    private var batchOwner: Any? = null
    private var archiveCompletion: CompletableDeferred<Unit>? = null
    private var archiveStarted = false
    private var archiveClosed = false
    private var archiveStartSignal: CompletableDeferred<Unit>? = null
    private var archiveActivity: Channel<Unit>? = null
    private var archiveCancelRequested = false
    private var archiveDraining = false
    val batch = FilesBatch(this, scope, context)
    private val mutable = MutableStateFlow(FilesState(sftp = sftp, androidPhone = androidPhone))
    val state: StateFlow<FilesState> = mutable.asStateFlow()
    private var sequence = 0
    private var listingId: Int? = null
    private var listingPath = ""
    private var androidDeleteId: String? = null
    private var androidDeletePath: String = ""
    private var verification: ((List<RemoteFile>) -> Boolean)? = null
    private var listingHandler: ((List<RemoteFile>) -> Unit)? = null
    private var timeout: Job? = null
    private var transfer: Transfer? = null
    private var pendingCancel: PendingCancel? = null
    private val selectedDownload = AtomicReference<Pair<String, RemoteFile>?>(null)
    private val pendingPicker = AtomicBoolean(false)
    private val lateDocumentMessage = AtomicReference<UiText?>(null)

    init {
        worker.coroutineContext[Job]?.invokeOnCompletion {
            // Completion may race a picker callback on the UI scope. Serialize even final
            // cleanup, and release the foreground reservation after owner cancellation too.
            scope.launch(NonCancellable + Dispatchers.IO) {
                mutex.withLock {
                    closed.set(true)
                    val cancelledTransfer = transfer
                    val pendingUploadCancel = pendingCancel
                    pendingCancel = null
                    connection.close()
                    val removed = cleanup()
                    mutable.value = mutable.value.copy(connected = false, busy = false, confirmation = null,
                        message = removed?.let { downloadCleanupMessage(text(R.string.files_cancelled), it) } ?: mutable.value.message)
                    cancelledTransfer?.completeCancelledOnClose()
                    pendingUploadCancel?.completion?.complete(TransferOutcome.Cancelled(partialRemote = true))
                }
            }
        }
    }

    private class Transfer(
        var id: Int,
        val name: String,
        var input: InputStream? = null,
        var output: OutputStream? = null,
        val destination: Uri? = null,
        var stage: Stage,
        var bytes: Long = 0,
        var outstanding: Int = 0,
        val remotePath: String = "",
        val remoteParent: String = "",
        var expectedSize: Long? = null,
        val digest: java.security.MessageDigest = SftpFilesAdapter.digest(),
        var expectedDigest: ByteArray? = null,
        val queued: CompletableDeferred<TransferOutcome>? = null,
        val progress: ((Long) -> Unit)? = null,
        val uploadCaller: Job? = null,
        val uploadConfirmation: FileConfirmation? = null,
        var remoteTouched: Boolean = false,
        var cancelRequested: Boolean = false,
        var mediaSizeChecks: Int = 0,
    )
    private class PendingCancel(val completion: CompletableDeferred<TransferOutcome>?)
    private enum class Stage { DownloadPreflight, DownloadStart, DownloadData, DownloadPostflight, UploadPreflight, UploadStart, UploadAck, UploadDone, UploadCancel }

    fun connect() {
        if (!started.compareAndSet(false, true) || closed.get() || disposed.get()) return
        if (connection.protocol != RelayProtocol.AgentFiles && !sftp) {
            mutable.value = FilesState(message = text(R.string.files_unsupported))
            connection.close()
            return
        }
        mutable.value = mutable.value.copy(busy = true, message = text(R.string.files_connecting))
        // Covers a silent SFTP WebSocket before either sshauth or c; waiting for user input is exempt.
        armTimeout()
        val source = connection
        frameJob = worker.launch {
            try {
                source.incoming.collect { frame ->
                    withCurrent(source) {
                        if (!closed.get()) guarded {
                            when (frame) {
                                is RelayFrame.Text -> receiveText(frame.value)
                                is RelayFrame.Binary -> {
                                    val bytes = frame.value
                                    if (sftp && bytes.size == 1 && bytes[0] == 'c'.code.toByte()) {
                                        receiveText("c")
                                    } else if (bytes.firstOrNull() == '{'.code.toByte()) {
                                        if (bytes.size > AgentFilesProtocol.MAX_JSON_BYTES) fail(R.string.files_directory_failed, preferReason = true)
                                        else receiveJson(bytes.toString(Charsets.UTF_8))
                                    } else receiveDownload(bytes)
                                }
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (failure: Exception) {
                ru.papajon.meshcentralmobile.model.FailureLog.record("FilesController", "Files relay receive", failure)
                withCurrent(source) { fail(R.string.files_disconnected) }
            }
        }
        stateJob = worker.launch {
            source.state.collect { status ->
                withCurrent(source) {
                    if (closed.get()) { showLateRelayFailure(status); return@withCurrent }
                    when (status.phase) {
                        RelayPhase.Waiting -> if ((status.message as? UiText.Resource)?.id == R.string.consent_waiting) {
                            timeout?.cancel()
                            mutable.value = mutable.value.copy(connected = false, busy = true, message = status.message)
                        }
                        RelayPhase.Connected -> if (!sftp && !closed.get() && needsListing(status)) startListing(source, status.consentGrants)
                        RelayPhase.Closed, RelayPhase.Failed -> {
                            val reason = (status.message as? UiText.Resource)?.id
                            // Keep the computer's reason: the workspace closes refused sessions.
                            if (status.refused && !sftp) {
                                fail(R.string.relay_agent_refused, refusal = status.message ?: text(R.string.relay_session_not_started))
                            } else if (reason == R.string.relay_routing_failed && routingFailureBeforeListing()) {
                                fail(R.string.relay_routing_failed)
                            } else if (listingId != null && reason == R.string.relay_buffer_limit) {
                                fail(R.string.files_directory_failed, preferReason = true)
                            } else fail(R.string.files_disconnected)
                        }
                        else -> Unit
                    }
                }
            }
        }
        source.connect()
    }

    /** The first listing is due: not sent on this connection yet, or sent before a consent grant and unanswered. */
    private fun needsListing(status: RelayStatus): Boolean =
        (!mutable.value.connected && (!mutable.value.awaitingReplacementListing || listingId == null)) ||
            (!listingAnsweredOnConnection && status.consentGrants != listedGrants)

    /** The first listing of a Connected agent relay, for its consent grant count [grants]. Runs under the mutex. */
    private suspend fun startListing(source: RelayConnection, grants: Int) {
        if (!mutable.value.awaitingReplacementListing) mutable.value = mutable.value.copy(connected = true)
        guarded {
            try { list(""); listedGrants = grants }
            catch (rejected: SendRejected) {
                // An open relay refuses a send only while it is not Connected: the agent asked for consent
                // after the relay reported Connected. The consent result decides the session, not this
                // refusal. An end is final and published before the refusal ([ended]), so this one read
                // cannot contradict the relay's answer, whether or not consent has been granted since.
                val now = source.state.value
                if (now.ended) throw rejected
                timeout?.cancel()
                listingId = null
                mutable.value = mutable.value.copy(connected = false, busy = true,
                    message = if (now.phase == RelayPhase.Waiting) text(R.string.consent_waiting) else null)
                listAfterConsent(source)
            }
        }
    }

    /**
     * Lists once the relay is Connected again, also when consent was granted before this started. The
     * state collector sees the grant too, as a new Connected status ([RelayStatus.consentGrants]);
     * whichever lists first wins ([needsListing], under the mutex). An end is left to the collector.
     */
    private fun listAfterConsent(source: RelayConnection) {
        consentJob?.cancel()
        consentJob = worker.launch {
            val next = source.state.first { it.phase == RelayPhase.Connected || it.ended }
            withCurrent(source) {
                if (next.phase == RelayPhase.Connected && !closed.get() && needsListing(next)) startListing(source, next.consentGrants)
            }
        }
    }

    /**
     * Runs [block] under the mutex for an event of [source]. Mutex.lock does not check cancellation
     * when the mutex is free, so a handler cancelled before it got there (by the end of its session or
     * a reconnect) would otherwise overwrite the result, such as a refusal, or end the new connection.
     */
    private suspend inline fun withCurrent(source: RelayConnection, block: () -> Unit) {
        mutex.withLock {
            if (currentCoroutineContext().isActive && source === connection) block()
        }
    }

    fun browse(path: String) = action {
        if (available()) list(path)
    }

    fun authenticatePassword(username: String, password: String) = authenticate {
        require(username.isNotBlank() && username.length <= 256 && password.length <= 16_384)
        SftpFilesAdapter.password(username, password)
    }
    fun authenticateKey(username: String, key: String, passphrase: String) = authenticate {
        require(username.isNotBlank() && username.length <= 256 && key.length in 1..65_536 && passphrase.length <= 16_384)
        SftpFilesAdapter.privateKey(username, key, passphrase)
    }
    fun authenticateSavedKey(passphrase: String) = authenticate {
        require(mutable.value.askKeyPass && passphrase.length <= 16_384)
        SftpFilesAdapter.savedKey(passphrase)
    }
    private fun authenticate(message: () -> JSONObject) = action {
        if (!sftp || !mutable.value.authRequired) return@action
        send(message())
        mutable.value = mutable.value.copy(authRequired = false, busy = true, message = text(R.string.files_connecting))
        armTimeout()
    }
    fun parent() = browse(AgentFilesProtocol.parent(state.value.path))
    fun refresh() = browse(state.value.path)
    fun open(entry: RemoteFile) {
        if (entry.directory && entry.actionable && entry in state.value.entries) browse(AgentFilesProtocol.join(state.value.path, entry.name))
    }

    /** The selection stays with the session across Activity recreation, never in a Bundle. */
    suspend fun prepareDownload(entry: RemoteFile): Boolean = mutex.withLock {
        val snapshot = state.value
        if (closed.get() || !worker.coroutineContext[Job]!!.isActive || !snapshot.connected || snapshot.busy || snapshot.batchBusy ||
            entry.directory || !entry.actionable || entry !in snapshot.entries) return@withLock false
        selectedDownload.set(snapshot.path to entry)
        pendingPicker.set(true)
        // The picker covers our Activity. Reserve the operation now so the foreground
        // transfer service protects the sockets before a destination URI exists.
        mutable.value = snapshot.copy(busy = true, transferName = entry.name, transferred = null, message = null)
        true
    }

    suspend fun downloadPreparationFailed() = withContext(NonCancellable) { mutex.withLock {
        pendingPicker.set(false)
        if (selectedDownload.getAndSet(null) == null || closed.get()) return@withLock
        mutable.value = mutable.value.copy(busy = false, transferName = null, transferred = null,
            message = text(R.string.workspace_background_unavailable))
    } }

    suspend fun downloadChosen(destination: Uri?) = withContext(Dispatchers.IO + NonCancellable) { mutex.withLock {
        val ownedPicker = pendingPicker.getAndSet(false)
        val selected = selectedDownload.getAndSet(null)
        if (destination == null) {
            if (selected != null && !closed.get()) {
                mutable.value = mutable.value.copy(busy = false, transferName = null, transferred = null)
            }
            return@withLock
        }
        if (closed.get() || selected == null) {
            // Only this controller's outstanding ACTION_CREATE_DOCUMENT callback owns the URI.
            // An unsolicited callback or non-content URI must never delete an unrelated file.
            val removed = if (ownedPicker) documentCleanup.discard(destination) else null
            val message = removed?.let { downloadCleanupMessage(text(R.string.files_disconnected), it) }
                ?: text(R.string.files_local_partial)
            if (closed.get()) lateDocumentMessage.set(message)
            mutable.value = mutable.value.copy(message = message)
            return@withLock
        }
        guarded { beginDownload(AgentFilesProtocol.join(selected.first, selected.second.name), selected.second.name, destination, fromPicker = true) }
    } }

    /**
     * Explicitly confirmed batch upload with no dependency on [FilesState.confirmation].
     *
     * The call is serialized with every other controller operation. [directory] must be the exact
     * current controller path; it is rechecked before any bytes are sent, so a late target cannot be
     * silently used. The stream is always opened from the start: a retry never resumes an offset.
     * Success is returned only by the audited uploaddone -> read-back SHA-256/size -> postflight
     * path; a status message is never interpreted as success.
     */
    suspend fun uploadQueued(uri: Uri, name: String, directory: String, onProgress: (Long) -> Unit = {}): TransferOutcome =
        uploadInternal(uri, name, directory, false, onProgress)

    internal suspend fun uploadBatchQueued(uri: Uri, name: String, directory: String, onProgress: (Long) -> Unit): TransferOutcome =
        uploadInternal(uri, name, directory, true, onProgress)

    private suspend fun uploadInternal(
        uri: Uri,
        name: String,
        directory: String,
        internalBatch: Boolean,
        onProgress: (Long) -> Unit,
    ): TransferOutcome {
        if (closed.get() || disposed.get()) return TransferOutcome.Failed(text(R.string.transfer_error_closed))
        if (uri.scheme != android.content.ContentResolver.SCHEME_CONTENT) {
            return TransferOutcome.Failed(text(R.string.transfer_error_content_uri))
        }
        if (!validUploadName(directory, name)) {
            return TransferOutcome.Failed(text(R.string.files_invalid_name))
        }

        val completion = CompletableDeferred<TransferOutcome>()
        val caller = currentCoroutineContext()[Job]
        mutex.withLock {
            if (closed.get() || disposed.get()) {
                completion.complete(TransferOutcome.Failed(text(R.string.transfer_error_closed)))
                return@withLock
            }
            if (directory != mutable.value.path) {
                completion.complete(TransferOutcome.Failed(text(R.string.transfer_error_path_changed)))
                return@withLock
            }
            if (!mutable.value.connected) {
                completion.complete(TransferOutcome.Failed(text(R.string.files_disconnected)))
                return@withLock
            }
            if (directory.isEmpty()) {
                completion.complete(TransferOutcome.Failed(text(if (androidPhone) R.string.phone_files_choose_category
                    else R.string.files_directory_failed)))
                return@withLock
            }
            if (mutable.value.busy || (mutable.value.batchBusy && !internalBatch) || transfer != null || listingId != null || verification != null ||
                listingHandler != null || mutable.value.confirmation != null) {
                completion.complete(TransferOutcome.Failed(text(R.string.transfer_error_busy)))
                return@withLock
            }
            val stream = try {
                resolver.openInputStream(uri)
            } catch (_: Exception) {
                null
            }
            if (stream == null) {
                completion.complete(TransferOutcome.Failed(text(R.string.transfer_error_stream)))
                return@withLock
            }
            val current = Transfer(
                id = ++sequence,
                name = name,
                input = stream,
                stage = Stage.UploadPreflight,
                remotePath = AgentFilesProtocol.join(directory, name),
                remoteParent = directory,
                queued = completion,
                progress = onProgress,
                uploadCaller = caller,
            )
            guarded { prepareUploadDestination(current) }
        }

        return try {
            completion.await()
        } catch (cancelled: CancellationException) {
            // The queue can cancel its child job. Finish the protocol operation without leaving a
            // stream, timer or deferred behind; never turn this path into a success.
            withContext(NonCancellable) { abortQueuedUpload(completion) }
        }
    }

    internal fun validUploadName(directory: String, name: String): Boolean = AgentFilesProtocol.validName(name) &&
        (!WindowsFileNames.isWindowsPath(directory) || WindowsFileNames.safeComponent(name))

    private fun uploadNameOccupied(entries: List<RemoteFile>, name: String): Boolean {
        // Case and normalization rules vary with the mounted filesystem. Also account for the
        // trailing dots and spaces that a Win32 path can alias, including on an SFTP host.
        fun normalized(value: String) = java.text.Normalizer.normalize(value.trimEnd('.', ' '), java.text.Normalizer.Form.NFC)
        val candidate = normalized(name)
        return entries.any { normalized(it.name).equals(candidate, ignoreCase = true) }
    }

    private fun prepareUploadDestination(current: Transfer) {
        transfer = current
        mutable.value = mutable.value.copy(busy = true, transferred = 0L, transferName = current.name, message = null)
        reportProgress(current, 0L)
        if (androidPhone) {
            sendUploadStart(current)
            return
        }
        // The Agent and MeshCentral SFTP file relays expose truncating opens and no negotiated
        // atomic replacement. Recheck even for a queued retry or a stale confirmation.
        list(current.remoteParent) { entries ->
            when {
                current.uploadCaller?.isActive == false -> finishUploadPreflight(current, R.string.files_cancelled)
                uploadNameOccupied(entries, current.name) -> finishUploadPreflight(current, R.string.files_exists)
                else -> sendUploadStart(current)
            }
        }
    }

    private fun sendUploadStart(current: Transfer) {
        val sent = synchronized(uploadOpenLock) {
            if (disposed.get() || closed.get() || current.uploadCaller?.isActive == false) {
                false
            } else {
                current.stage = Stage.UploadStart
                current.remoteTouched = true
                send(JSONObject().put("action", "upload").put("path", current.remoteParent).put("name", current.name)
                    .put("reqid", current.id).put("append", false))
                true
            }
        }
        if (sent) armTimeout() else finishUploadPreflight(current, R.string.files_cancelled)
    }

    private fun finishUploadPreflight(current: Transfer, reason: Int) {
        listingId = null
        listingHandler = null
        cleanupTransfer()
        val message = text(reason)
        mutable.value = mutable.value.copy(busy = false, message = message,
            confirmation = current.uploadConfirmation?.takeIf { reason == R.string.files_exists })
        current.queued?.complete(if (reason == R.string.files_cancelled) TransferOutcome.Cancelled(partialRemote = false)
            else TransferOutcome.Failed(message))
    }

    internal suspend fun reserveBatch(
        active: Boolean, owner: Any = batch, expectedPath: String? = null, retry: Boolean = false,
    ) = mutex.withLock {
        if (active) {
            val state = mutable.value
            // An explicit retry can reserve a disconnected queue before its next relay opens.
            val canReserve = batchOwner == null && !state.busy && !state.authRequired &&
                (!state.awaitingReplacementListing || (retry && closed.get()))
            check(!disposed.get() && state.confirmation == null &&
                (canReserve || (!retry && batchOwner === owner)) &&
                (expectedPath == null || state.path == expectedPath))
            batchOwner = owner
        } else {
            if (batchOwner !== owner) return@withLock
            batchOwner = null
        }
        mutable.value = mutable.value.copy(batchBusy = active)
    }

    /** Starts a new connection in the current window. Only the initial directory listing is requested. */
    internal suspend fun reopen(): UiText? = mutex.withLock {
        val state = mutable.value
        when {
            disposed.get() || !worker.isActive || state.refused -> text(R.string.files_disconnected)
            state.batchBusy || batch.state.value.pending || pendingPicker.get() -> text(R.string.workspace_transfers_active)
            !closed.get() -> null // A second tap can arrive after the new connection has already started.
            !connectReplacementLocked() -> text(R.string.relay_connection_failed)
            else -> {
                lateDocumentMessage.set(null)
                null
            }
        }
    }

    internal suspend fun reconnectForBatch(): Boolean {
        mutex.withLock {
            if (disposed.get() || !worker.isActive) return false
            if (!closed.get()) return mutable.value.connected
            if (!connectReplacementLocked()) return false
        }
        // A human entering SSH credentials is deliberately not put on a password deadline.
        state.first { (it.connected && !it.busy) || closed.get() }
        return state.value.connected
    }

    private fun connectReplacementLocked(): Boolean {
        val fresh = connectionFactory?.invoke() ?: return false
        if (fresh === connection) return false
        if (fresh.protocol != connection.protocol || fresh.androidFiles != androidPhone) {
            fresh.close()
            return false
        }
        frameJob?.cancel()
        stateJob?.cancel()
        consentJob?.cancel()
        connection.close()
        connection = fresh
        closed.set(false)
        started.set(false)
        listedGrants = -1
        listingAnsweredOnConnection = false
        mutable.value = mutable.value.copy(connected = false, busy = true, authRequired = false, message = null,
            refused = false, awaitingReplacementListing = true)
        connect()
        return true
    }

    internal suspend fun listQueued(path: String): List<RemoteFile> {
        val result = CompletableDeferred<List<RemoteFile>>()
        mutex.withLock {
            check(!closed.get() && mutable.value.connected && !mutable.value.busy)
            operation = result
            try { list(path) { entries ->
                mutable.value = mutable.value.copy(busy = false)
                operation = null; result.complete(entries)
            } } catch (_: Exception) { fail(R.string.files_operation_failed) }
        }
        return result.await()
    }

    internal class ArchiveUnavailable : java.io.IOException("Archive did not start")

    /** The agent acknowledged `zipping`, but the archive never completed (write error or silence). */
    internal class ArchiveInterrupted : java.io.IOException("Archive was started but not produced")

    internal suspend fun archiveQueued(path: String, entry: RemoteFile, output: String): RemoteFile {
        check(!sftp && !androidPhone && entry.directory && entry.type != 1)
        // Cannot prove the output name is free: treat it as "not started" and copy per file.
        try { check(listQueued(path).none { it.name.equals(output, ignoreCase = true) }) }
        catch (_: ListingUnavailable) { throw ArchiveUnavailable() }
        val result = CompletableDeferred<Unit>()
        val beginning = CompletableDeferred<Unit>()
        val activity = Channel<Unit>(Channel.CONFLATED)
        mutex.withLock {
            check(!closed.get() && !mutable.value.busy)
            operation = result; archiveCompletion = result; archiveStartSignal = beginning
            archiveStarted = false; archiveClosed = false; archiveCancelRequested = false
            archiveActivity = activity; archiveDraining = false
            mutable.value = mutable.value.copy(busy = true, message = text(R.string.tools_archiving))
            try { send(AgentArchiveProtocol.request(path, entry.name, output)) }
            catch (_: Exception) { fail(R.string.tools_archive_failed) }
        }
        if (withTimeoutOrNull(archiveStartTimeoutMillis) { beginning.await(); true } != true) {
            mutex.withLock { if (archiveActivity === activity) archiveActivity = null }
            cancelBatchOperation()
            check(!closed.get())
            // The fresh listing is a protocol fence after cancel. Never overwrite an uncertain archive.
            check(listQueued(path).none { it.name == output })
            throw ArchiveUnavailable()
        }
        // Only activity (zipping/zippingFile) extends this deadline. There is no second absolute
        // 600-second limit: a healthy but long archive keeps making progress.
        val completed = try {
            awaitArchiveCompletion(result, activity, operationTimeoutMillis)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // A started archive that reports an error is also retried per file, not re-zipped.
            false
        } finally {
            mutex.withLock { if (archiveActivity === activity) archiveActivity = null }
        }
        if (!completed) {
            abortArchiveAfterStart()
            throw ArchiveInterrupted()
        }
        mutex.withLock { operation = null }
        val produced = listQueued(path).singleOrNull { it.name == output } ?: throw ArchiveInterrupted()
        check(!produced.directory && produced.actionable && produced.sizeKnown && produced.size >= 22)
        return produced
    }

    /** Still verified absence after the interrupted ZIP. Keep the session for the per-file fallback. */
    internal class ListingUnavailable(val remote: String, val detail: UiText) : java.io.IOException("Listing unavailable")

    internal class SelectionChanged(val deleted: List<String> = emptyList()) : java.io.IOException("Selection changed")

    internal suspend fun deleteQueued(path: String, entries: List<RemoteFile>) {
        require(entries.isNotEmpty() && entries.all { it.actionable && it.type != 1 })
        val deleted = mutableListOf<String>()
        try {
        // A file that became a directory must NEVER inherit another selection's recursive flag.
        for (group in DeletionPlan.groups(entries)) {
            val fresh = listQueued(path)
            if (!group.all { expected -> DeletionPlan.unchanged(expected, fresh.singleOrNull { it.name == expected.name }) }) {
                throw SelectionChanged(deleted.toList())
            }
            mutex.withLock {
                check(!closed.get() && !mutable.value.busy)
                deletionSent = true
                send(JSONObject().put("action", "rm").put("path", path)
                    .put("delfiles", JSONArray(group.map { it.name })).put("rec", group.first().directory))
            }
            val names = group.map { it.name }.toSet()
            var absent = false
            repeat(10) {
                if (!absent) {
                    absent = listQueued(path).none { it.name in names }
                    if (!absent) delay(300)
                }
            }
            check(absent) { "Deletion unverified" }
            deleted += group.map { it.name }
        }
        } finally { withContext(NonCancellable) { mutex.withLock { deletionSent = false } } }
    }

    private class LocalFailure(cause: Throwable) : java.io.IOException("Local document failure", cause)

    internal suspend fun downloadQueued(path: String, entry: RemoteFile, destination: Uri, progress: (Long) -> Unit,
        archive: Boolean = false): TransferOutcome {
        val result = CompletableDeferred<TransferOutcome>()
        withContext(NonCancellable) { mutex.withLock {
            if (closed.get() || !mutable.value.connected || mutable.value.busy) {
                documentCleanup.discard(destination)
                result.complete(TransferOutcome.Failed(text(R.string.files_disconnected)))
                return@withLock
            }
            try {
                beginDownload(AgentFilesProtocol.join(path, entry.name), entry.name, destination, false, result, progress)
                if (transfer?.queued !== result && !result.isCompleted) result.complete(TransferOutcome.Failed(text(R.string.files_operation_failed)))
            } catch (error: Exception) {
                if (transfer?.queued === result && error is LocalFailure) {
                    // A SAF write/read failure is a destination problem, not a relay failure:
                    // finish only this row and leave the session usable for later items.
                    cleanupTransfer()
                    val message = text(R.string.review_local_failed)
                    mutable.value = mutable.value.copy(busy = false, message = message)
                    result.complete(TransferOutcome.Failed(message))
                } else if (transfer?.queued === result) {
                    fail(R.string.files_operation_failed)
                    result.complete(TransferOutcome.Failed(text(R.string.files_operation_failed)))
                } else {
                    documentCleanup.discard(destination)
                    result.complete(TransferOutcome.Failed(text(R.string.files_operation_failed)))
                }
            }
        } }
        return try { result.await() } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                mutex.withLock {
                    val current = transfer
                    if (current?.queued === result) {
                        if (archive) {
                            // The remote archive is ours and already listed. Stop the stream,
                            // drop every late block (no transfer is published until the next
                            // listing fences the relay), then let the queue delete the archive
                            // in this same session.
                            current.cancelRequested = true
                            runCatching { send(JSONObject().put("action", "download").put("sub", "stop").put("id", current.id)) }
                            cleanupTransfer()
                            mutable.value = mutable.value.copy(busy = false)
                            result.complete(TransferOutcome.Cancelled(partialRemote = true))
                        } else {
                            current.cancelRequested = true
                            fail(R.string.files_cancelled)
                        }
                    }
                }
            }
            throw cancelled
        }
    }

    internal suspend fun cancelBatchOperation() {
        val zip = mutex.withLock {
            if (archiveCompletion != null) {
                archiveCancelRequested = true
                runCatching { send(JSONObject().put("action", "cancel")) }
                archiveCompletion
            } else {
                val current = transfer
                if (current?.stage == Stage.UploadPreflight) {
                    finishUploadPreflight(current, R.string.files_cancelled)
                } else if (mutable.value.busy && !closed.get()) {
                    fail(R.string.files_cancelled)
                }
                null
            }
        } ?: return
        val finished = withTimeoutOrNull(archiveCancelTimeoutMillis) { runCatching { zip.await() }.isSuccess } == true
        mutex.withLock {
            if (archiveCompletion === zip) {
                timeout?.cancel()
                archiveCompletion = null; archiveStartSignal = null; archiveActivity = null
                if (operation === zip) operation = null
                // No stream-close proof: keep the session, but discard stale archive replies
                // until the next refresh so the per-file fallback can use the relay.
                if (!finished) archiveDraining = true
                runCatching { zip.completeExceptionally(java.io.IOException("Archive cancelled")) }
                mutable.value = mutable.value.copy(busy = false)
            }
        }
    }

    /** Abort a ZIP that started but stopped producing activity; never fail the whole session. */
    private suspend fun abortArchiveAfterStart() {
        val zip = mutex.withLock {
            archiveCancelRequested = true
            runCatching { send(JSONObject().put("action", "cancel")) }
            archiveCompletion
        } ?: return
        val finished = withTimeoutOrNull(archiveCancelTimeoutMillis) { runCatching { zip.await() }.isSuccess } == true
        mutex.withLock {
            if (archiveCompletion === zip) {
                timeout?.cancel()
                archiveCompletion = null; archiveStartSignal = null; archiveActivity = null
                if (operation === zip) operation = null
                if (!finished) archiveDraining = true
                runCatching { zip.completeExceptionally(java.io.IOException("Archive interrupted")) }
                mutable.value = mutable.value.copy(busy = false)
            }
        }
    }

    internal fun archiveLeft(path: String) {
        val display = RemoteFile(path, 3).displayName
        mutable.value = mutable.value.copy(message = UiText.resource(R.string.review_archive_left, display))
        ArchiveCleanupNotice.show(appContext, display)
    }

    internal fun batchMessage(id: Int) = batchMessage(text(id))

    internal fun batchMessage(message: UiText) {
        worker.launch { mutex.withLock { if (!disposed.get()) mutable.value = mutable.value.copy(message = message) } }
    }

    fun proposeDelete(entries: List<RemoteFile>) = action {
        if (!available() || androidPhone || entries.isEmpty() || entries.size > 1000 ||
            entries.any { !it.actionable || it.type == 1 || it !in mutable.value.entries }) return@action
        mutable.value = mutable.value.copy(confirmation = FileConfirmation(FileChange.Delete, mutable.value.path,
            entries.joinToString("\n") { it.displayName }, entries.any { it.directory }, entries = entries.toList()))
    }

    fun propose(change: FileChange, entry: RemoteFile? = null) = action {
        if (androidPhone && (change == FileChange.CreateDirectory || change == FileChange.Rename ||
            (change == FileChange.Delete && mutable.value.path.isEmpty()))) return@action
        if (!available() || (change == FileChange.Upload)) return@action
        if ((change == FileChange.Rename || change == FileChange.Delete) &&
            (entry == null || entry.type == 1 || !entry.actionable || entry !in mutable.value.entries)) return@action
        mutable.value = mutable.value.copy(
            confirmation = FileConfirmation(change, mutable.value.path, entry?.name.orEmpty(), entry?.directory == true,
                entries = if (change == FileChange.Delete && !androidPhone && entry != null) listOf(entry) else emptyList()),
            message = null,
        )
    }

    /** Reserve the selected remote folder before SAF covers the Activity. No upload starts yet. */
    suspend fun prepareUpload(): UploadPickerRequest? = mutex.withLock {
        val snapshot = mutable.value
        if (disposed.get() || !worker.isActive || !available() || snapshot.uploadPickerOutstanding ||
            (androidPhone && snapshot.path.isEmpty())) return@withLock null
        val request = UploadPickerRequest(snapshot.path)
        mutable.value = snapshot.copy(busy = true, uploadPickerPhase = UploadPickerPhase.Choosing,
            uploadPickerRequest = request, message = null)
        request
    }

    fun uploadPreparationFailed(request: UploadPickerRequest) = action {
        if (mutable.value.uploadPickerRequest === request) releaseUploadPicker(text(R.string.workspace_background_unavailable))
    }

    fun uploadChosen(request: UploadPickerRequest, uri: Uri?) = action {
        val snapshot = mutable.value
        if (snapshot.uploadPickerRequest !== request) return@action
        if (snapshot.uploadPickerPhase == UploadPickerPhase.Cancelled) {
            // Cancellation releases foreground work, but the OS still owes this picker a result.
            // Consume it before another upload can start; leave any other operation untouched.
            releaseUploadPicker()
            return@action
        }
        if (uri == null) { releaseUploadPicker(); return@action }
        if (!snapshot.uploadPickerPending || !snapshot.connected || snapshot.path != request.path ||
            snapshot.batchBusy || snapshot.confirmation != null) {
            releaseUploadPicker(text(if (snapshot.connected) R.string.files_cancelled else R.string.files_disconnected))
            return@action
        }
        // Provider metadata stays on the controller's IO worker. Keep the reservation while it is read.
        val confirmation = uploadConfirmation(uri, request.path)
        if (disposed.get() || closed.get() || !worker.isActive) {
            releaseUploadPicker(text(R.string.files_cancelled))
            return@action
        }
        mutable.value = mutable.value.copy(busy = false, uploadPickerPhase = UploadPickerPhase.None,
            uploadPickerRequest = null, confirmation = confirmation, message = null)
    }

    private fun releaseUploadPicker(message: UiText? = null) {
        if (mutable.value.uploadPickerPending) {
            mutable.value = mutable.value.copy(busy = false, uploadPickerPhase = UploadPickerPhase.None,
                uploadPickerRequest = null, message = message)
        } else {
            mutable.value = mutable.value.copy(uploadPickerPhase = UploadPickerPhase.None, uploadPickerRequest = null)
        }
    }

    fun proposeUpload(uri: Uri) = action {
        if (!available()) return@action
        if (androidPhone && mutable.value.path.isEmpty()) return@action
        mutable.value = mutable.value.copy(confirmation = uploadConfirmation(uri, mutable.value.path), message = null)
    }

    private fun uploadConfirmation(uri: Uri, path: String): FileConfirmation {
        var name = ""
        resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) name = cursor.getString(0).orEmpty()
        }
        return FileConfirmation(FileChange.Upload, path, name, source = uri)
    }

    fun dismissConfirmation() = action { mutable.value = mutable.value.copy(confirmation = null) }

    /** Invoked only by the explicit confirmation button. */
    fun confirm(name: String) = action {
        val request = mutable.value.confirmation ?: return@action
        if (!mutable.value.connected || mutable.value.busy || mutable.value.batchBusy) return@action
        val validName = if (request.change == FileChange.Upload) validUploadName(request.path, name)
            else request.change == FileChange.Delete || AgentFilesProtocol.validName(name)
        if (!validName) {
            mutable.value = mutable.value.copy(message = text(R.string.files_invalid_name))
            return@action
        }
        if (request.change == FileChange.Upload && request.path.isEmpty()) {
            mutable.value = mutable.value.copy(message = text(R.string.files_directory_failed))
            return@action
        }
        if (((request.change == FileChange.Rename || request.change == FileChange.CreateDirectory) &&
            mutable.value.entries.any { it.name.equals(name, ignoreCase = true) }) ||
            (request.change == FileChange.Upload && !androidPhone && uploadNameOccupied(mutable.value.entries, name))) {
            mutable.value = mutable.value.copy(message = text(R.string.files_exists))
            return@action
        }
        if (request.entries.isNotEmpty()) {
            check(request.path == mutable.value.path)
            val owner = Any()
            batchOwner = owner
            mutable.value = mutable.value.copy(confirmation = null, batchBusy = true, message = null)
            worker.launch {
                try {
                    deleteQueued(request.path, request.entries)
                    batchMessage(R.string.files_change_verified)
                } catch (changed: SelectionChanged) {
                    batchMessage(if (changed.deleted.isEmpty()) text(R.string.review_source_changed)
                        else UiText.resource(R.string.review_source_changed_deleted, changed.deleted.joinToString(", ")))
                }
                catch (_: Exception) { batchMessage(R.string.files_change_unverified) }
                finally { withContext(NonCancellable) { reserveBatch(false, owner) } }
            }
            return@action
        }
        if (request.change == FileChange.Upload && !androidPhone && request.source?.scheme == "content") {
            batchOwner = batch
            mutable.value = mutable.value.copy(confirmation = null, batchBusy = true)
            worker.launch { batch.upload(requireNotNull(request.source), name, request.path) }
            return@action
        }
        mutable.value = mutable.value.copy(confirmation = null, busy = true, message = null)
        when (request.change) {
            FileChange.CreateDirectory -> {
                verification = { entries -> entries.any { it.name == name && it.directory } }
                send(JSONObject().put("action", "mkdir").put("path", AgentFilesProtocol.join(request.path, name)))
                list(request.path)
            }
            FileChange.Rename -> {
                verification = { entries -> entries.none { it.name == request.name } && entries.any { it.name == name } }
                send(JSONObject().put("action", "rename").put("path", request.path)
                    .put("oldname", request.name).put("newname", name))
                list(request.path)
            }
            FileChange.Delete -> {
                verification = { entries -> entries.none { it.name == request.name } }
                val message = JSONObject().put("action", "rm").put("path", request.path)
                    .put("delfiles", JSONArray().put(request.name)).put("rec", request.directory)
                if (androidPhone) {
                    androidDeleteId = (++sequence).toString()
                    androidDeletePath = request.path
                    message.put("reqid", androidDeleteId)
                }
                send(message)
                if (androidPhone) armTimeout() else list(request.path)
            }
            FileChange.Upload -> {
                val stream = requireNotNull(resolver.openInputStream(requireNotNull(request.source)))
                prepareUploadDestination(Transfer(++sequence, name, input = stream, stage = Stage.UploadPreflight,
                    remotePath = AgentFilesProtocol.join(request.path, name), remoteParent = request.path,
                    uploadConfirmation = request))
            }
        }
    }

    /** destination must be a new document returned by ACTION_CREATE_DOCUMENT. */
    fun download(remotePath: String, name: String, destination: Uri) = action {
        beginDownload(remotePath, name, destination, fromPicker = false)
    }

    private fun beginDownload(remotePath: String, name: String, destination: Uri, fromPicker: Boolean,
        completion: CompletableDeferred<TransferOutcome>? = null, onProgress: ((Long) -> Unit)? = null) {
        val snapshot = mutable.value
        val ready = if (fromPicker) snapshot.connected && snapshot.busy && snapshot.transferName == name &&
            snapshot.confirmation == null && transfer == null else if (completion != null) snapshot.connected && !snapshot.busy && snapshot.confirmation == null else available()
        if (!ready) {
            val message = documentCleanup.discard(destination)?.let {
                downloadCleanupMessage(text(R.string.files_disconnected), it)
            } ?: text(R.string.files_local_partial)
            mutable.value = if (fromPicker && transfer == null) mutable.value.copy(busy = false, transferName = null,
                transferred = null, message = message)
            else mutable.value.copy(message = message)
            return
        }
        require(AgentFilesProtocol.usableExistingName(name, 3) &&
            (!WindowsFileNames.isWindowsPath(remotePath) || WindowsFileNames.safeComponent(name)))
        val id = ++sequence
        val current = Transfer(id, name, destination = destination,
            stage = Stage.DownloadPreflight,
            remotePath = remotePath, remoteParent = AgentFilesProtocol.parent(remotePath), queued = completion, progress = onProgress)
        transfer = current
        current.output = try { requireNotNull(resolver.openOutputStream(destination, "wt")) }
        catch (error: Exception) { throw LocalFailure(error) }
        mutable.value = mutable.value.copy(busy = true, transferred = 0L, transferName = name, message = null)
        prepareRemoteDownload(current)
    }

    fun cancel() = action {
        val snapshot = mutable.value
        if (snapshot.uploadPickerPending) {
            val message = text(R.string.files_cancelled)
            if (snapshot.uploadPickerRequest?.cancelBeforeLaunch() == true) releaseUploadPicker(message)
            else {
                // Keep the launched picker identifiable until Android delivers its result.
                mutable.value = snapshot.copy(busy = false, uploadPickerPhase = UploadPickerPhase.Cancelled, message = message)
            }
            return@action
        }
        if (batch.state.value.pending) { batch.cancel(); return@action }
        val current = transfer
        when {
            current?.stage == Stage.UploadPreflight -> finishUploadPreflight(current, R.string.files_cancelled)
            current?.cancelRequested == true -> Unit
            current?.input != null -> beginUploadCancel(current)
            current != null -> {
                // The upload itself is already complete and is being read back. There is no safe
                // remote cancel for that phase; report an honest partial result and end the session.
                current.cancelRequested = true
                fail(if (current.destination != null) R.string.files_cancelled
                    else if (verification != null) R.string.files_change_unverified
                    else if (sftp) R.string.files_sftp_unverified else R.string.files_local_partial)
            }
            pendingCancel != null -> Unit
            else -> fail(if (verification != null) R.string.files_change_unverified
                else R.string.files_cancelled)
        }
    }

    fun close() {
        if (!synchronized(uploadOpenLock) { disposed.compareAndSet(false, true) }) return
        ru.papajon.meshcentralmobile.background.FileTransferService.beginCleanup()
        worker.launch(NonCancellable) {
            try { withContext(NonCancellable) {
                batch.closeAndJoin()
                cancelBatchOperation()
                mutex.withLock {
                    closed.set(true)
                    val closedOperation = operation
                    operation = null
                    val cancelledTransfer = transfer
                    val pendingUploadCancel = pendingCancel
                    pendingCancel = null
                    val removed = cleanup()
                    connection.close()
                    mutable.value = mutable.value.copy(connected = false, busy = false, batchBusy = false, confirmation = null,
                        message = removed?.let { downloadCleanupMessage(text(R.string.files_cancelled), it) } ?: mutable.value.message)
                    closedOperation?.completeExceptionally(java.io.IOException("Session closed"))
                    cancelledTransfer?.completeCancelledOnClose()
                    pendingUploadCancel?.completion?.complete(TransferOutcome.Cancelled(partialRemote = true))
                }
            } } finally {
                worker.cancel()
                ru.papajon.meshcentralmobile.background.FileTransferService.endCleanup()
            }
        }
    }

    private fun available(): Boolean = !closed.get() && mutable.value.connected && !mutable.value.busy && mutable.value.confirmation == null && !mutable.value.batchBusy
    private fun action(block: suspend () -> Unit) {
        if (closed.get() || disposed.get()) return
        worker.launch { mutex.withLock { if (!closed.get() && !disposed.get()) guarded(block) } }
    }
    private suspend fun guarded(block: suspend () -> Unit) {
        try { block() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (failure: Exception) {
            ru.papajon.meshcentralmobile.model.FailureLog.record("FilesController", "Files message handling", failure)
            if (failure is org.json.JSONException && mutable.value.awaitingReplacementListing && listingId != null) {
                fail(R.string.files_directory_failed)
            } else fail(R.string.files_operation_failed)
        }
    }
    private fun send(message: JSONObject) { if (!connection.sendText(message.toString())) throw SendRejected() }
    private class SendRejected : IllegalStateException("The relay did not accept the message")
    private fun list(path: String, after: ((List<RemoteFile>) -> Unit)? = null) {
        listingId = ++sequence
        listingPath = path
        listingHandler = after
        mutable.value = mutable.value.copy(busy = true,
            message = if (transfer?.expectedDigest != null) text(R.string.files_sftp_verifying) else null)
        send(JSONObject().put("action", "ls").put("path", path).put("reqid", listingId))
        armTimeout()
    }

    private fun receiveText(raw: String) {
        if (sftp && raw == "c") {
            check(!mutable.value.connected && listingId == null)
            timeout?.cancel()
            mutable.value = mutable.value.copy(connected = !mutable.value.awaitingReplacementListing,
                authRequired = false, askKeyPass = false)
            list("/")
        } else receiveJson(raw)
    }
    private fun armTimeout() {
        timeout?.cancel()
        timeout = worker.launch {
            delay(operationTimeoutMillis)
            mutex.withLock {
                // Cancelled after its delay but before it got the mutex: the session already ended or reconnected.
                if (!currentCoroutineContext().isActive) return@withLock
                // A running archive owns its own idle deadline (activity-based). It must not
                // turn a silent ZIP into a disconnected file session.
                if (archiveCompletion == null) fail(R.string.files_timeout)
            }
        }
    }

    private fun receiveJson(raw: String) {
        if (!AgentFilesProtocol.jsonWithinLimit(raw)) {
            if (androidPhone && AgentFilesProtocol.isMediaCategory(listingPath) && listingId != null) mediaListingTooLarge()
            else if (listingHandler != null && operation != null) failQueuedListing()
            else fail(R.string.files_directory_failed, preferReason = true)
            return
        }
        val message = JSONObject(raw)
        if (archiveDraining && !message.has("dir")) {
            // Stale replies from an interrupted ZIP must not fail the new per-file operation.
            if (AgentArchiveProtocol.reply(message) == ArchiveReply.Refresh) archiveDraining = false
            return
        }
        archiveCompletion?.let { completion ->
            when (AgentArchiveProtocol.reply(message)) {
                ArchiveReply.Started -> {
                    archiveStarted = true; archiveStartSignal?.complete(Unit)
                    archiveActivity?.trySend(Unit); armTimeout()
                }
                ArchiveReply.Progress -> if (archiveStarted) { archiveActivity?.trySend(Unit); armTimeout() }
                ArchiveReply.Closed -> if (archiveStarted || archiveCancelRequested) archiveClosed = true
                ArchiveReply.Refresh -> if ((archiveStarted || archiveCancelRequested) && archiveClosed) {
                    timeout?.cancel(); archiveCompletion = null
                    mutable.value = mutable.value.copy(busy = false)
                    completion.complete(Unit)
                }
                ArchiveReply.Failed -> if (archiveStarted) {
                    timeout?.cancel()
                    mutable.value = mutable.value.copy(busy = false)
                    completion.completeExceptionally(java.io.IOException("Archive failed after start"))
                } else fail(R.string.tools_archive_failed)
                ArchiveReply.Ignored -> Unit
            }
            return
        }
        if (androidPhone && message.optText("error") == "directory-too-large" && listingId != null &&
            message.optInt("reqid", -1) == listingId && message.optText("path") == listingPath) {
            mediaListingTooLarge()
            return
        }
        if (sftp) when (message.optText("action")) {
            "sshauth" -> {
                check(!mutable.value.connected)
                timeout?.cancel()
                mutable.value = mutable.value.copy(busy = false, authRequired = true,
                    askKeyPass = message.optBoolean("askkeypass"), message = text(R.string.files_sftp_auth_notice))
                return
            }
            "autherror", "connectionerror", "sessiontimeout" -> {
                fail(R.string.files_sftp_auth_failed)
                return
            }
        }
        if (message.has("dir")) {
            if (listingId == null || message.optInt("reqid", -1) != listingId) return
            val checkingUpload = transfer?.takeIf { it.stage == Stage.UploadPreflight }
            val matchesPath = (message.opt("path") as? String)?.trimEnd('/') == listingPath.trimEnd('/')
            val replacement = mutable.value.awaitingReplacementListing
            if (replacement && connection.state.value.phase != RelayPhase.Connected) return
            if (replacement && message.has("path") && !matchesPath) {
                fail(R.string.files_directory_failed)
                return
            }
            if (checkingUpload != null && !matchesPath) {
                finishUploadPreflight(checkingUpload, R.string.files_directory_failed)
                return
            }
            if (pendingCancel != null && !matchesPath) {
                finishUploadCancel()
                return
            }
            if (!replacement) worked = true
            listingAnsweredOnConnection = true
            val entries = try {
                if (sftp) SftpFilesAdapter.entries(message) else AgentFilesProtocol.entries(message,
                    phoneMedia = androidPhone && AgentFilesProtocol.isMediaCategory(listingPath), requestedPath = listingPath)
            } catch (_: Exception) {
                if (replacement) {
                    fail(R.string.files_directory_failed)
                    return
                }
                if (checkingUpload != null) {
                    finishUploadPreflight(checkingUpload, R.string.files_directory_failed)
                    return
                }
                if (pendingCancel != null) {
                    finishUploadCancel()
                    return
                }
                if (listingHandler != null) {
                    // Only listQueued owns `operation`; a transfer handler must still end the session.
                    if (operation != null) failQueuedListing()
                    else fail(R.string.files_directory_failed, preferReason = true)
                    return
                }
                timeout?.cancel()
                listingId = null
                val changed = verification != null
                verification = null
                mutable.value = mutable.value.copy(busy = false,
                    message = text(if (changed) R.string.files_change_unverified else R.string.files_directory_failed))
                return
            }
            worked = true
            timeout?.cancel()
            listingId = null
            val after = listingHandler
            listingHandler = null
            if (after != null) {
                mutable.value = mutable.value.copy(path = message.optText("path", listingPath), entries = entries)
                after(entries)
                return
            }
            val result = verification?.invoke(entries)
            verification = null
            if (pendingCancel != null) {
                mutable.value = mutable.value.copy(entries = entries)
                finishUploadCancel()
            } else {
                mutable.value = mutable.value.copy(busy = false, connected = replacement || mutable.value.connected,
                    awaitingReplacementListing = false,
                    path = message.optText("path", listingPath), entries = entries,
                    message = result?.let { text(if (it) R.string.files_change_verified else R.string.files_change_unverified) })
            }
            return
        }
        if (message.optText("ctrlChannel") == "102938") return
        if (androidPhone && message.optText("action") == "rm" && androidDeleteId != null &&
            message.optText("reqid") == androidDeleteId) {
            androidDeleteId = null
            // A response alone is not proof: reread even after an agent-reported failure.
            list(androidDeletePath)
            return
        }
        val current = transfer ?: return
        when (message.optText("action")) {
            "download" -> {
                if (message.optInt("id", -1) != current.id ||
                    (current.output == null && current.expectedDigest == null)) return
                when (message.optText("sub")) {
                    "start" -> {
                        check(current.stage == Stage.DownloadStart)
                        current.stage = Stage.DownloadData
                        if (sftp && current.expectedSize == 0L) {
                            finishVerifiedDownload(current)
                            return
                        }
                        send(JSONObject().put("action", "download").put("sub", "startack").put("id", current.id).put("ack", 1))
                        armTimeout()
                    }
                    "cancel" -> if (!androidPhone && current.destination != null && current.expectedDigest == null) {
                        rejectDownload(R.string.sftp_live_download_refused)
                    } else fail(if (!androidPhone) R.string.files_operation_failed
                        else if (message.optText("error") == "transport") R.string.final_fixes_download_transport_failed
                        else R.string.final_fixes_download_invalid)
                }
            }
            "uploaderror" -> if (!message.has("reqid") || message.optInt("reqid", -1) == current.id) fail(R.string.files_operation_failed)
            "uploadstart", "uploadack" -> {
                if (message.optInt("reqid", -1) != current.id) return
                if (current.stage == Stage.UploadCancel) return
                val start = message.optText("action") == "uploadstart"
                check(current.stage == if (start) Stage.UploadStart else Stage.UploadAck)
                if (current.uploadCaller?.isActive == false) beginUploadCancel(current)
                if (start && current.cancelRequested) {
                    sendUploadCancel(current)
                    return
                }
                if (current.cancelRequested) return
                if (!start) current.bytes += current.outstanding
                if (current.queued == null) mutable.value = mutable.value.copy(transferred = current.bytes)
                reportProgress(current, current.bytes)
                uploadNext(current)
            }
            "uploaddone" -> {
                if (message.optInt("reqid", -1) != current.id) return
                if (current.stage == Stage.UploadCancel) return // A late SFTP write error may also send uploaddone.
                check(current.stage == Stage.UploadDone)
                // Both protocols must prove content, never merely an existing file of the same size.
                // SFTP additionally emits uploaddone on write errors; the stage check rejects that.
                reportProgress(current, current.bytes)
                current.expectedDigest = current.digest.digest()
                current.expectedSize = current.bytes
                current.bytes = 0
                current.id = ++sequence
                current.stage = Stage.DownloadPreflight
                mutable.value = mutable.value.copy(transferred = 0L, message = text(R.string.files_sftp_verifying))
                prepareRemoteDownload(current)
            }
            "uploadcancel" -> {
                if (message.optInt("reqid", -1) != current.id || current.stage != Stage.UploadCancel) return
                pendingCancel = PendingCancel(current.queued)
                cleanupTransfer()
                // Refresh the view. A listing cannot verify cleanup or the prior identity of the
                // opened file. In particular SFTP acknowledges cancellation before unlink finishes.
                list(current.remoteParent)
            }
        }
    }

    private fun finishUploadCancel() {
        val completion = pendingCancel?.completion
        pendingCancel = null
        timeout?.cancel()
        listingId = null
        mutable.value = mutable.value.copy(busy = false, message = text(R.string.files_change_unverified))
        completion?.complete(TransferOutcome.Cancelled(partialRemote = true))
    }

    private fun mediaListingTooLarge() {
        if (mutable.value.awaitingReplacementListing) {
            fail(R.string.phone_files_directory_too_large)
            return
        }
        if (listingHandler != null && operation != null) {
            failQueuedListing()
            return
        }
        if (transfer != null || listingHandler != null) {
            fail(R.string.phone_files_directory_too_large, preferReason = true)
            return
        }
        timeout?.cancel()
        listingId = null
        verification = null
        val pendingUploadCancel = pendingCancel
        pendingCancel = null
        mutable.value = mutable.value.copy(busy = false, path = listingPath, entries = emptyList(),
            message = text(R.string.phone_files_directory_too_large))
        pendingUploadCancel?.completion?.complete(TransferOutcome.Cancelled(partialRemote = true))
    }

    /** A queued subfolder listing failed: end that row only, never the shared session. */
    private fun failQueuedListing() {
        val failedPath = listingPath
        timeout?.cancel()
        listingId = null
        listingHandler = null
        val failed = operation
        operation = null
        mutable.value = mutable.value.copy(busy = false)
        failed?.completeExceptionally(ListingUnavailable(failedPath,
            UiText.resource(R.string.review_folder_unavailable, RemoteFile(failedPath, 3).displayName)))
    }

    private fun uploadNext(current: Transfer) {
        val data = ByteArray(AgentFilesProtocol.CHUNK_SIZE)
        val count = requireNotNull(current.input).read(data)
        if (count < 0) {
            current.input?.close()
            current.input = null
            current.stage = Stage.UploadDone
            reportProgress(current, current.bytes)
            send(JSONObject().put("action", "uploaddone").put("reqid", current.id))
        } else {
            check(count > 0)
            current.digest.update(data, 0, count)
            current.outstanding = count
            current.stage = Stage.UploadAck
            check(connection.sendBinary(AgentFilesProtocol.uploadFrame(data, count)))
        }
        armTimeout()
    }

    private fun receiveDownload(data: ByteArray) {
        val current = transfer ?: return
        check(current.stage == Stage.DownloadData)
        val final = AgentFilesProtocol.downloadFinal(data)
        val nextBytes = current.bytes + data.size - 4
        val expectedSize = requireNotNull(current.expectedSize)
        if (nextBytes !in 0..expectedSize || (final && nextBytes != expectedSize)) {
            if (!androidPhone && current.destination != null && current.expectedDigest == null) {
                // We received the single outstanding chunk and will grant no further credit.
                send(JSONObject().put("action", "download").put("sub", "stop").put("id", current.id))
                rejectDownload(if (sftp) R.string.files_sftp_unverified else R.string.files_partial)
                return
            }
            error("Download size mismatch")
        }
        val sizeReached = if (sftp) SftpFilesAdapter.reachedExpectedSize(expectedSize, nextBytes, final) else false
        if (current.expectedDigest != null) current.digest.update(data, 4, data.size - 4)
        else {
            requireNotNull(current.output).write(data, 4, data.size - 4)
            current.digest.update(data, 4, data.size - 4)
        }
        current.bytes += data.size - 4
        reportProgress(current, current.bytes)
        if (current.queued == null) mutable.value = mutable.value.copy(transferred = current.bytes)
        if (sftp && sizeReached) {
            finishVerifiedDownload(current)
        } else if (final && (current.expectedDigest != null || androidPhone || current.queued != null)) {
            finishVerifiedDownload(current)
        } else if (final) {
            current.output?.close()
            current.output = null
            cleanupTransfer(keepDownload = true)
            mutable.value = mutable.value.copy(busy = false,
                message = text(R.string.files_download_complete))
        } else {
            send(JSONObject().put("action", "download").put("sub", "ack").put("id", current.id))
            armTimeout()
        }
    }

    private fun prepareRemoteDownload(current: Transfer) {
        list(current.remoteParent) { entries ->
            val entry = entries.singleOrNull { it.name == current.name && !it.directory && it.actionable && it.sizeKnown }
            if (entry != null && androidPhone && AgentFilesProtocol.isMediaCategory(current.remoteParent) &&
                current.expectedDigest != null && current.expectedSize != entry.size && current.mediaSizeChecks < 5) {
                // MediaStore publishes the new length asynchronously after uploaddone.
                // Only re-read metadata (at most five times); never repeat the upload or
                // accept a stale size. The subsequent p10 SHA-256 check remains mandatory.
                current.mediaSizeChecks++
                worker.launch {
                    delay(1_000)
                    mutex.withLock {
                        if (!closed.get() && transfer === current && current.stage == Stage.DownloadPreflight) {
                            guarded { prepareRemoteDownload(current) }
                        }
                    }
                }
                return@list
            }
            if (entry == null || (current.expectedSize != null && current.expectedSize != entry.size)) {
                if (!androidPhone && current.destination != null && current.expectedDigest == null) rejectDownload(if (sftp) R.string.files_sftp_unverified else R.string.files_partial)
                else fail(if (sftp) R.string.files_sftp_unverified else R.string.files_operation_failed)
            } else {
                current.expectedSize = entry.size
                startDownload(current)
            }
        }
    }

    private fun startDownload(current: Transfer) {
        current.stage = Stage.DownloadStart
        send(JSONObject().put("action", "download").put("sub", "start").put("path", current.remotePath).put("id", current.id)
            .apply { if (androidPhone) put("size", current.expectedSize) })
        armTimeout()
    }

    private fun finishVerifiedDownload(current: Transfer) {
        check(current.bytes == current.expectedSize)
        // No further ack: exact-size upstream downloads otherwise silently omit their final header.
        if (sftp) send(JSONObject().put("action", "download").put("sub", "stop").put("id", current.id))
        current.output?.close()
        current.output = null
        if (current.expectedDigest != null && !SftpFilesAdapter.matches(requireNotNull(current.expectedDigest), current.digest.digest())) {
            fail(if (sftp) R.string.files_sftp_unverified else R.string.files_change_unverified)
            return
        }
        if (current.destination != null && current.queued != null) {
            // A close failure cannot undo a mismatch already established at EOF.
            var mismatch = false
            val readCompleted = runCatching {
                val receivedDigest = current.digest.digest()
                val localDigest = SftpFilesAdapter.digest()
                requireNotNull(openReadback(current.destination)).use { input ->
                    val buffer = ByteArray(32_768)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        localDigest.update(buffer, 0, read); total += read
                    }
                    mismatch = total != current.bytes || !SftpFilesAdapter.matches(receivedDigest, localDigest.digest())
                }
            }.isSuccess
            if (mismatch || !readCompleted) {
                rejectDownload { result ->
                    if (mismatch) damagedDownloadMessage(result)
                    else text(R.string.review_local_failed)
                }
                return
            }
        }
        current.stage = Stage.DownloadPostflight
        list(current.remoteParent) { entries ->
            val unchangedSize = entries.singleOrNull { it.name == current.name && !it.directory && it.actionable &&
                it.sizeKnown && it.size == current.expectedSize } != null
            if (!unchangedSize) {
                if (!androidPhone && current.destination != null && current.expectedDigest == null) rejectDownload(if (sftp) R.string.files_sftp_unverified else R.string.files_partial)
                else fail(if (sftp) R.string.files_sftp_unverified else R.string.files_change_unverified)
            } else {
                val verifiedUpload = current.expectedDigest != null
                val bytes = current.expectedSize ?: current.bytes
                reportProgress(current, bytes)
                cleanupTransfer(keepDownload = true)
                mutable.value = mutable.value.copy(busy = false, message = text(
                    if (verifiedUpload) R.string.files_sftp_upload_verified else R.string.files_download_complete))
                // The queue may resume immediately and check busy before listing or cleaning up.
                current.queued?.complete(TransferOutcome.Success(bytes))
            }
        }
    }

    private fun damagedDownloadMessage(result: DownloadDocumentCleanup.Result?): UiText =
        when (result) {
            DownloadDocumentCleanup.Result.Deleted -> text(R.string.download_damaged_deleted)
            DownloadDocumentCleanup.Result.Marked -> text(R.string.download_damaged_marked)
            is DownloadDocumentCleanup.Result.Retained -> result.displayName?.let { name ->
                UiText.resource(R.string.download_damaged_retained, RemoteFile(name, 3).displayName)
            } ?: text(R.string.download_damaged_unnamed)
            null -> text(R.string.review_local_failed)
        }

    private fun rejectDownload(reason: Int) = rejectDownload { result ->
        result?.let { downloadCleanupMessage(text(reason), it) } ?: text(reason)
    }

    private fun rejectDownload(describe: (DownloadDocumentCleanup.Result?) -> UiText) {
        val current = transfer ?: return
        val message = describe(cleanupTransfer())
        mutable.value = mutable.value.copy(busy = false, message = message)
        current.queued?.complete(TransferOutcome.Failed(message))
    }

    private fun cleanupTransfer(keepDownload: Boolean = false): DownloadDocumentCleanup.Result? {
        timeout?.cancel()
        var removed: DownloadDocumentCleanup.Result? = null
        transfer?.let { current ->
            runCatching { current.input?.close() }
            runCatching { current.output?.close() }
            if (!keepDownload) removed = current.destination?.let(documentCleanup::discard)
        }
        transfer = null
        mutable.value = mutable.value.copy(transferred = null, transferName = null)
        return removed
    }
    private fun cleanup(): DownloadDocumentCleanup.Result? {
        selectedDownload.set(null)
        mutable.value.uploadPickerRequest?.cancelBeforeLaunch()
        mutable.value = mutable.value.copy(uploadPickerPhase = UploadPickerPhase.None, uploadPickerRequest = null)
        val removed = cleanupTransfer()
        listingId = null
        androidDeleteId = null
        verification = null
        listingHandler = null
        archiveActivity = null
        archiveDraining = false
        return removed
    }
    /** [refusal] is the computer's reason for ending a session that never worked; it marks the state refused. */
    private fun fail(reason: Int, preferReason: Boolean = false, refusal: UiText? = null) {
        val failedOperation = operation; operation = null
        val failedArchiveStart = archiveStartSignal; archiveStartSignal = null
        val failedCancel = pendingCancel; pendingCancel = null
        archiveCompletion = null
        val failedTransfer = transfer
        val partial = failedTransfer != null && failedTransfer.stage != Stage.UploadPreflight
        val changed = deletionSent || verification != null || transfer?.expectedDigest != null || failedCancel != null
        val unverifiedSftp = sftp && partial
        val removed = cleanup()
        val message = lateDocumentMessage.get() ?: refusal ?: if (removed != null) downloadCleanupMessage(text(reason), removed)
            else text(if (preferReason) reason
            else if (unverifiedSftp) R.string.files_sftp_unverified else if (changed) R.string.files_change_unverified else if (partial) R.string.files_partial else reason)
        closed.set(true)
        mutable.value = mutable.value.copy(connected = false, busy = false, confirmation = null, authRequired = false,
            message = message, refused = refusal != null && canRejectWindow())
        connection.close()
        frameJob?.cancel()
        consentJob?.cancel()
        // A transport end can surface as a failed send or a cancelled frame stream before the relay
        // publishes its diagnosis. Read it now or when the relay publishes its end.
        if (reason == R.string.files_disconnected || reason == R.string.files_operation_failed) showLateRelayFailure(connection.state.value)
        else stateJob?.cancel()
        // Wake the queue only after it can observe the disconnected state.
        failedOperation?.completeExceptionally(java.io.IOException("File operation failed"))
        failedArchiveStart?.completeExceptionally(java.io.IOException("File operation failed"))
        if (failedTransfer?.cancelRequested == true) {
            failedTransfer.queued?.complete(TransferOutcome.Cancelled(partialRemote = true))
        } else {
            failedTransfer?.queued?.complete(TransferOutcome.Failed(message))
        }
        failedCancel?.completion?.complete(TransferOutcome.Cancelled(partialRemote = true))
    }

    /**
     * The session already ended with a generic send or frame failure. Once the relay publishes its end,
     * show a refusal in its place, so the workspace closes the session and frees its slot, and stop
     * watching the relay state.
     */
    private fun canRejectWindow(): Boolean = !worked && !mutable.value.awaitingReplacementListing

    private fun routingFailureBeforeListing(): Boolean = !worked || mutable.value.awaitingReplacementListing

    private fun showLateRelayFailure(status: RelayStatus) {
        if (status.phase != RelayPhase.Closed && status.phase != RelayPhase.Failed) return
        val shown = mutable.value.message
        if (!disposed.get() &&
            (shown == text(R.string.files_disconnected) || shown == text(R.string.files_operation_failed))) {
            if (!sftp && status.refused) {
                mutable.value = mutable.value.copy(message = status.message ?: text(R.string.relay_session_not_started),
                    refused = canRejectWindow())
            } else if (status.message == text(R.string.relay_routing_failed) && routingFailureBeforeListing()) {
                mutable.value = mutable.value.copy(message = status.message)
            }
        }
        stateJob?.cancel()
    }

    private fun downloadCleanupMessage(reason: UiText, result: DownloadDocumentCleanup.Result): UiText =
        UiText.resource(when (result) {
            DownloadDocumentCleanup.Result.Deleted -> R.string.final_fixes_download_removed
            DownloadDocumentCleanup.Result.Marked -> R.string.final_fixes_download_marked
            is DownloadDocumentCleanup.Result.Retained -> R.string.final_fixes_download_retained
        }, reason)

    /** Returns true while cancellation is awaiting the open or cancel acknowledgement. */
    private fun beginUploadCancel(current: Transfer): Boolean {
        if (current.cancelRequested) return true
        val input = current.input ?: return false
        current.cancelRequested = true
        runCatching { input.close() }
        current.input = null
        // SFTP opens asynchronously. Cancelling before uploadstart can be ignored upstream,
        // so wait for the handle to exist and cancel without sending the first chunk.
        return if (current.stage == Stage.UploadStart) true else sendUploadCancel(current)
    }

    private fun sendUploadCancel(current: Transfer): Boolean {
        current.stage = Stage.UploadCancel
        if (!connection.sendText(JSONObject().put("action", "uploadcancel").put("reqid", current.id).toString())) {
            fail(R.string.files_operation_failed)
            return false
        }
        armTimeout()
        return true
    }

    /**
     * Cancellation of the caller's coroutine must still terminate the protocol operation. We send
     * the normal uploadcancel, refresh the folder, and close everything if the protocol
     * cannot answer in the same 30-second bound. The returned value is never a fake success.
     */
    private suspend fun abortQueuedUpload(completion: CompletableDeferred<TransferOutcome>): TransferOutcome {
        var awaitingAck = false
        mutex.withLock {
            if (!completion.isCompleted) {
                val current = transfer?.takeIf { it.queued === completion }
                when {
                    current == null -> {
                        if (pendingCancel?.completion === completion) awaitingAck = true
                        else completion.complete(TransferOutcome.Cancelled(partialRemote = false))
                    }
                    current.stage == Stage.UploadPreflight -> finishUploadPreflight(current, R.string.files_cancelled)
                    current.cancelRequested -> awaitingAck = true
                    current.input != null -> awaitingAck = beginUploadCancel(current)
                    else -> {
                        // The upload body already ended and its read-back is in flight: there is no
                        // safe remote cancel, so end the session and report a possible replacement.
                        current.cancelRequested = true
                        fail(R.string.files_partial)
                    }
                }
            }
        }
        if (awaitingAck) {
            val outcome = withTimeoutOrNull(uploadCancelTimeoutMillis) { completion.await() }
            if (outcome != null) return outcome
            mutex.withLock {
                if (!completion.isCompleted) {
                    // The acknowledgement may already have arrived and left a refresh pending.
                    // End it with this relay before a reconnect can request its first listing.
                    fail(R.string.files_partial, preferReason = true)
                }
            }
        }
        return completion.await()
    }

    private fun Transfer.completeCancelledOnClose() {
        queued?.complete(TransferOutcome.Cancelled(partialRemote = remoteTouched || expectedDigest != null))
    }

    private fun reportProgress(current: Transfer, bytes: Long) {
        runCatching { current.progress?.invoke(bytes) }
    }

    private fun text(id: Int): UiText = UiText.resource(id)
}
