package ru.papajon.meshcentralmobile.mesh.files

import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.session.RelayConnection
import ru.papajon.meshcentralmobile.mesh.session.RelayFrame
import ru.papajon.meshcentralmobile.mesh.session.RelayPhase
import ru.papajon.meshcentralmobile.mesh.session.RelayProtocol
import ru.papajon.meshcentralmobile.mesh.session.RelayStatus
import ru.papajon.meshcentralmobile.transfer.TransferOutcome

@RunWith(Parameterized::class)
class UploadDestinationTest(private val protocol: RelayProtocol) {
    companion object {
        @JvmStatic @Parameterized.Parameters(name = "{0}")
        fun protocols() = listOf(RelayProtocol.AgentFiles, RelayProtocol.SshFiles)
        private const val DIRECTORY = "/fixture"
        private const val ORIGINAL = "Original.bin"
        private const val ALTERNATE = "copy.bin"
    }

    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val replacement = byteArrayOf(21, 0, 23)
    private lateinit var directory: File
    private lateinit var local: File
    private lateinit var original: File
    private lateinit var originalDigest: ByteArray
    private lateinit var relay: FileRelay
    private lateinit var controller: FilesController

    @Before fun setup() = runBlocking {
        directory = File.createTempFile("upload-destination-", ".tmp", context.cacheDir).apply {
            check(delete() && mkdir())
        }
        local = File.createTempFile("upload-source-", ".bin", File(context.cacheDir, "updates").apply { mkdirs() })
            .apply { writeBytes(replacement) }
        connect() // The original appears after the initial listing, so cached entries are insufficient.
        original = File(directory, ORIGINAL).apply { writeBytes(byteArrayOf(7, 42, -1)) }
        originalDigest = sha256(original.readBytes())
    }

    @After fun cleanup() {
        controller.close()
        scope.cancel()
        local.delete()
        directory.deleteRecursively()
    }

    @Test fun staleListingBlocksOverwriteAndTheDialogAcceptsADifferentName() = runBlocking {
        controller.proposeUpload(android.net.Uri.fromFile(local))
        val confirmation = requireNotNull(await { it.confirmation != null }.confirmation)
        controller.confirm(ORIGINAL.lowercase())
        relay.replyToListing(relay.next("ls"))
        val blocked = await { it.message == UiText.resource(R.string.files_exists) }
        assertSame(confirmation, blocked.confirmation)
        assertOriginal()

        assertTrue(controller.state.value.connected)
        controller.confirm(ALTERNATE)
        relay.replyToListing(relay.next("ls"))
        val upload = relay.next("upload")
        assertEquals(ALTERNATE, upload.getString("name"))
        completeUpload(upload, replacement)
        await { it.message == UiText.resource(R.string.files_sftp_upload_verified) }
        assertArrayEquals(sha256(replacement), sha256(File(directory, ALTERNATE).readBytes()))
        assertOriginal(ORIGINAL, ALTERNATE)
    }

    @Test fun queuedCancellationBeforeListingCannotMutateOrApproveTheRetry() = runBlocking {
        val first = async { controller.uploadQueued(contentUri(), ORIGINAL, DIRECTORY) }
        val oldListing = relay.next("ls")
        controller.cancel()
        assertEquals(TransferOutcome.Cancelled(partialRemote = false), withTimeout(5_000) { first.await() })

        val retry = async { controller.uploadQueued(contentUri(), ORIGINAL, DIRECTORY) }
        val newListing = relay.next("ls")
        relay.replyToListing(oldListing, JSONArray()) // A late free-name answer belongs to the cancelled attempt.
        relay.replyToListing(newListing)
        assertEquals(TransferOutcome.Failed(UiText.resource(R.string.files_exists)), withTimeout(5_000) { retry.await() })
        assertOriginal()
    }

    @Test fun closingDuringListingPublicationBlocksTheOpen() = runBlocking {
        val result = async { controller.uploadQueued(contentUri(), ALTERNATE, DIRECTORY) }
        val listing = relay.next("ls")
        // Resume inline when the listing is published, before its handler can open the file.
        val closing = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            await { state -> state.entries.any { it.name == ORIGINAL } }
            controller.close()
        }
        relay.replyToListing(listing)
        withTimeout(5_000) { closing.join() }
        assertEquals(TransferOutcome.Cancelled(partialRemote = false), withTimeout(5_000) { result.await() })
        await { !it.connected }
        assertOriginal()
    }

    @Test fun listingReplyDeliveredAfterCloseCannotStartUpload() = runBlocking {
        val result = async { controller.uploadQueued(contentUri(), ALTERNATE, DIRECTORY) }
        val listing = relay.next("ls")
        controller.close()
        relay.replyToListing(listing)
        assertEquals(TransferOutcome.Cancelled(partialRemote = false), withTimeout(5_000) { result.await() })
        await { !it.connected }
        assertOriginal()
    }

    @Test fun documentPickerUploadCanRetryLateConflictWithTheSameUriAndADifferentName() = runBlocking {
        val source = FixtureDocumentsProvider.addForTest(context, ORIGINAL, replacement, true, true)
        try {
            assertEquals("content", source.scheme)
            val request = requireNotNull(controller.prepareUpload())
            controller.uploadChosen(request, source)
            val confirmation = requireNotNull(await { it.confirmation != null }.confirmation)
            assertEquals(source, confirmation.source)
            controller.confirm(ORIGINAL)
            relay.replyToListing(relay.next("ls")) // The conflict is discovered after confirming.
            relay.replyToListing(relay.next("ls")) // The finished batch refreshes the folder.
            await { !it.batchBusy }
            assertEquals(DownloadStatus.Failed, controller.batch.state.value.rows.single().status)
            assertOriginal()

            assertTrue(controller.batch.retry(0, uploadName = ALTERNATE))
            relay.replyToListing(relay.next("ls"))
            val upload = relay.next("upload")
            assertEquals(ALTERNATE, upload.getString("name"))
            completeUpload(upload, replacement)
            relay.replyToListing(relay.next("ls"))
            await { !it.batchBusy }
            val row = controller.batch.state.value.rows.single()
            assertEquals(ALTERNATE, row.name)
            assertEquals(DownloadStatus.Succeeded, row.status)
            assertTrue(controller.state.value.entries.any { it.name == ALTERNATE })
            assertArrayEquals(sha256(replacement), sha256(File(directory, ALTERNATE).readBytes()))
            assertOriginal(ORIGINAL, ALTERNATE)
        } finally {
            FixtureDocumentsProvider.resetForTest(context)
        }
    }

    @Test fun verifiedUploadPublishesIdleStateBeforeResumingCaller() = runBlocking {
        // Fence the initial listing handler. Withhold the transfer replies until the inline
        // caller has suspended in uploadQueued, then observe state at the point it resumes.
        controller.reserveBatch(false)
        val result = async(Dispatchers.Unconfined) {
            val outcome = controller.uploadQueued(contentUri(), ALTERNATE, DIRECTORY)
            outcome to controller.state.value
        }
        relay.replyToListing(relay.next("ls"))
        completeUpload(relay.next("upload"), replacement)

        val (outcome, snapshot) = withTimeout(5_000) { result.await() }
        assertEquals(TransferOutcome.Success(replacement.size.toLong()), outcome)
        assertFalse("The resumed upload caller must be able to refresh the folder", snapshot.busy)
        assertTrue(snapshot.connected)
        assertNull(snapshot.transferName)
        assertNull(snapshot.transferred)
        assertEquals(UiText.resource(R.string.files_sftp_upload_verified), snapshot.message)
        assertArrayEquals(replacement, File(directory, ALTERNATE).readBytes())
        assertOriginal(ORIGINAL, ALTERNATE)
    }

    @Test fun verifiedDownloadPublishesIdleStateBeforeResumingCaller() = runBlocking {
        checkDownloadCompletion(rejected = false)
    }

    @Test fun rejectedDownloadPublishesIdleStateBeforeResumingCaller() = runBlocking {
        checkDownloadCompletion(rejected = true)
    }

    private suspend fun checkDownloadCompletion(rejected: Boolean) = coroutineScope {
        val destination = FixtureDocumentsProvider.addForTest(context, "download.bin", byteArrayOf(), true, true)
        val expected = original.readBytes()
        try {
            controller.reserveBatch(false)
            val result = async(Dispatchers.Unconfined) {
                val outcome = controller.downloadQueued(DIRECTORY, RemoteFile(ORIGINAL, 3), destination, {})
                outcome to controller.state.value
            }
            relay.replyToListing(relay.next("ls"))
            val request = relay.next("download")
            relay.reply(JSONObject().put("action", "download").put("sub", "start").put("id", request.getInt("id")))
            assertEquals("startack", relay.next("download").getString("sub"))
            val payload = if (rejected) expected.copyOf(expected.size + 1) else expected
            relay.frames.send(RelayFrame.Binary(byteArrayOf(1, 0, 0, 1) + payload))
            if (rejected || protocol == RelayProtocol.SshFiles) assertEquals("stop", relay.next("download").getString("sub"))
            if (!rejected) relay.replyToListing(relay.next("ls"))

            val (outcome, snapshot) = withTimeout(5_000) { result.await() }
            assertTrue(snapshot.connected)
            assertFalse("The resumed download caller must be able to clean up the remote archive", snapshot.busy)
            assertNull(snapshot.transferName)
            assertNull(snapshot.transferred)
            if (rejected) {
                assertEquals((outcome as TransferOutcome.Failed).error, snapshot.message)
                assertFalse(FixtureDocumentsProvider.backingFileExists(context, DocumentsContract.getDocumentId(destination)))
            } else {
                assertEquals(TransferOutcome.Success(expected.size.toLong()), outcome)
                assertEquals(UiText.resource(R.string.files_download_complete), snapshot.message)
                assertArrayEquals(expected, context.contentResolver.openInputStream(destination)!!.use { it.readBytes() })
            }
        } finally {
            FixtureDocumentsProvider.resetForTest(context)
        }
    }

    @Test fun interruptedCheckLeavesOriginalAndFreshConnectionChecksAgain() = runBlocking {
        val first = async { controller.uploadQueued(contentUri(), ORIGINAL, DIRECTORY) }
        relay.next("ls")
        relay.close()
        assertTrue(withTimeout(5_000) { first.await() } is TransferOutcome.Failed)
        assertOriginal()

        controller.close()
        connect()
        val retry = async { controller.uploadQueued(contentUri(), ORIGINAL, DIRECTORY) }
        relay.replyToListing(relay.next("ls"))
        assertEquals(TransferOutcome.Failed(UiText.resource(R.string.files_exists)), withTimeout(5_000) { retry.await() })
        assertOriginal()
    }

    @Test fun lateOpenAfterCancellationIsCleanedUpWithoutSendingAChunk() = runBlocking {
        val owner = async { controller.uploadQueued(contentUri(), ALTERNATE, DIRECTORY) }
        relay.replyToListing(relay.next("ls"))
        val upload = relay.next("upload")
        owner.cancel()
        relay.uploadEvent("uploadstart", upload)
        relay.next("uploadcancel")
        relay.uploadEvent("uploadcancel", upload)
        relay.replyToListing(relay.next("ls"))
        await { !it.busy }
        assertOriginal()
    }

    @Test fun cancellationAckAndIncompleteListingDoNotConfirmCleanup() = runBlocking {
        relay.keepFileOnCancel = true
        val result = async { controller.uploadQueued(contentUri(), ALTERNATE, DIRECTORY) }
        relay.replyToListing(relay.next("ls"))
        val upload = relay.next("upload")
        relay.uploadEvent("uploadstart", upload)
        relay.nextChunk()
        controller.cancel()
        relay.next("uploadcancel")
        relay.uploadEvent("uploadcancel", upload)
        relay.replyToListing(relay.next("ls"), JSONArray())
        assertEquals(TransferOutcome.Cancelled(partialRemote = true), withTimeout(5_000) { result.await() })
        assertEquals(UiText.resource(R.string.files_change_unverified), controller.state.value.message)
        assertOriginal(ORIGINAL, ALTERNATE)
    }

    @Test fun alternativeWriteFailureLeavesOriginalEvenIfTheNextAttemptUsesItsName() = runBlocking {
        val result = async { controller.uploadQueued(contentUri(), ALTERNATE, DIRECTORY) }
        relay.replyToListing(relay.next("ls"))
        val upload = relay.next("upload")
        relay.uploadEvent("uploadstart", upload)
        relay.nextChunk()
        // The Agent emits uploaderror, while MeshCentral SFTP emits uploaddone on write failure.
        relay.uploadEvent(if (protocol == RelayProtocol.SshFiles) "uploaddone" else "uploaderror", upload)
        assertTrue(withTimeout(5_000) { result.await() } is TransferOutcome.Failed)
        assertOriginal(ORIGINAL, ALTERNATE)

        controller.close()
        connect()
        val retry = async { controller.uploadQueued(contentUri(), ORIGINAL, DIRECTORY) }
        relay.replyToListing(relay.next("ls"))
        assertEquals(TransferOutcome.Failed(UiText.resource(R.string.files_exists)), withTimeout(5_000) { retry.await() })
        assertOriginal(ORIGINAL, ALTERNATE)
    }

    @Test fun alternativeDigestFailureLeavesOriginal() = runBlocking {
        val result = async { controller.uploadQueued(contentUri(), ALTERNATE, DIRECTORY) }
        relay.replyToListing(relay.next("ls"))
        val upload = relay.next("upload")
        completeUpload(upload, byteArrayOf(21, 0, 24), verified = false)
        assertTrue(withTimeout(5_000) { result.await() } is TransferOutcome.Failed)
        assertOriginal(ORIGINAL, ALTERNATE)
    }

    private suspend fun connect() {
        relay = FileRelay(protocol, directory)
        controller = FilesController(relay, scope, context)
        controller.connect()
        if (protocol == RelayProtocol.SshFiles) relay.frames.send(RelayFrame.Text("c"))
        relay.replyToListing(relay.next("ls"))
        await { it.connected && !it.busy }
    }

    private fun contentUri() = FileProvider.getUriForFile(context, "${context.packageName}.updates", local)

    private suspend fun completeUpload(upload: JSONObject, readBack: ByteArray, verified: Boolean = true) {
        relay.uploadEvent("uploadstart", upload)
        assertArrayEquals(replacement, relay.nextChunk())
        relay.uploadEvent("uploadack", upload)
        relay.next("uploaddone")
        relay.uploadEvent("uploaddone", upload)
        relay.replyToListing(relay.next("ls"))
        val read = relay.next("download")
        assertEquals("$DIRECTORY/$ALTERNATE", read.getString("path"))
        relay.reply(JSONObject().put("action", "download").put("sub", "start").put("id", read.getInt("id")))
        assertEquals("startack", relay.next("download").getString("sub"))
        relay.frames.send(RelayFrame.Binary(byteArrayOf(1, 0, 0, 1) + readBack))
        if (protocol == RelayProtocol.SshFiles) assertEquals("stop", relay.next("download").getString("sub"))
        if (verified) relay.replyToListing(relay.next("ls"))
    }

    private fun assertOriginal(vararg files: String) {
        assertArrayEquals(originalDigest, sha256(original.readBytes()))
        assertEquals(files.toSet().ifEmpty { setOf(ORIGINAL) }, directory.list()!!.toSet())
    }

    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)

    private suspend fun await(predicate: (FilesState) -> Boolean) = withTimeout(5_000) { controller.state.first(predicate) }

    /** Isolated relay fixture with the upstream's truncating open and unlink-on-cancel. */
    private class FileRelay(override val protocol: RelayProtocol, private val directory: File) : RelayConnection {
        override val state = MutableStateFlow(RelayStatus())
        val frames = Channel<RelayFrame>(16)
        private val sent = Channel<RelayFrame>(16)
        override val incoming = frames.receiveAsFlow()
        private var destination: File? = null
        var keepFileOnCancel = false

        override fun connect() { state.value = RelayStatus(RelayPhase.Connected) }
        override fun close() { state.value = RelayStatus(RelayPhase.Closed) }

        override fun sendText(value: String): Boolean {
            val request = JSONObject(value)
            when (request.getString("action")) {
                "upload" -> {
                    val name = request.getString("name")
                    val existing = directory.listFiles()!!.firstOrNull { it.name.equals(name, ignoreCase = true) }
                    destination = (existing ?: File(directory, name)).apply { writeBytes(byteArrayOf()) }
                }
                "uploadcancel" -> {
                    if (!keepFileOnCancel) requireNotNull(destination).delete()
                    destination = null
                }
                "uploaddone" -> destination = null
                "ls", "download" -> Unit
                else -> error("Unexpected file command: $value")
            }
            return sent.trySend(RelayFrame.Text(value)).isSuccess
        }

        override fun sendBinary(value: ByteArray): Boolean {
            requireNotNull(destination).appendBytes(value.copyOfRange(1, value.size))
            return sent.trySend(RelayFrame.Binary(value)).isSuccess
        }

        suspend fun next(action: String): JSONObject {
            val frame = withTimeout(5_000) { sent.receive() } as RelayFrame.Text
            return JSONObject(frame.value).also { assertEquals(action, it.getString("action")) }
        }

        suspend fun nextChunk(): ByteArray {
            val frame = withTimeout(5_000) { sent.receive() } as RelayFrame.Binary
            return frame.value.copyOfRange(1, frame.value.size)
        }

        suspend fun replyToListing(request: JSONObject, entries: JSONArray = JSONArray().apply {
            directory.listFiles()!!.forEach { put(JSONObject().put("n", it.name).put("t", 3).put("s", it.length())) }
        }) = reply(JSONObject().put("path", DIRECTORY).put("reqid", request.getInt("reqid")).put("dir", entries))

        suspend fun uploadEvent(action: String, request: JSONObject) =
            reply(JSONObject().put("action", action).put("reqid", request.getInt("reqid")))

        suspend fun reply(message: JSONObject) = frames.send(RelayFrame.Binary(message.toString().toByteArray()))
    }
}
