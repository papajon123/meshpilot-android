package ru.papajon.meshcentralmobile.mesh.files

import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import ru.papajon.meshcentralmobile.mesh.session.*
import java.util.concurrent.Executor

internal suspend fun FilesBatch.delayDiscard(uri: Uri, beforeDispatch: suspend (Job) -> Unit) {
    val queued = CompletableDeferred<Runnable>()
    val dispatcher = Executor { queued.complete(it) }.asCoroutineDispatcher()
    val cleanup = requireNotNull(choose(uri, true, dispatcher))
    try {
        withTimeout(5000) { beforeDispatch(cleanup) }
    } finally {
        withTimeout(5000) { queued.await().run(); cleanup.join() }
    }
}

class FilesBatchTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val tree get() = DocumentsContract.buildTreeDocumentUri(context.packageName + FixtureDocumentsProvider.AUTHORITY_SUFFIX, FixtureDocumentsProvider.ROOT_ID)

    private suspend fun done(controller: FilesController) {
        withTimeout(8000) { controller.batch.state.first { it.rows.isNotEmpty() && !it.pending } }
        withTimeout(5000) { controller.state.first { !it.batchBusy } }
    }
    private fun documents(parent: String = FixtureDocumentsProvider.ROOT_ID): List<Pair<String, String>> {
        val uri = DocumentsContract.buildChildDocumentsUriUsingTree(tree, parent)
        return context.contentResolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)!!.use { cursor ->
            buildList { while (cursor.moveToNext()) add(cursor.getString(0) to cursor.getString(1)) }
        }
    }
    private fun bytes(id: String): ByteArray = context.contentResolver.openInputStream(DocumentsContract.buildDocumentUriUsingTree(tree, id))!!.use { it.readBytes() }

    // The fixture provider belongs to this app, so simulate only Android's persisted flags.
    // Use real lease accounting, queue, relay and document I/O.
    private class Grants {
        var flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
        val released = mutableListOf<Int>()

        fun acquire(uri: Uri) = SafGrantLease.acquire(uri, write = true, current = { flags },
            take = { flags = flags or it },
            release = { released += it; flags = flags and it.inv() })
    }

    private suspend fun withDestination(
        expectWriteLease: Boolean,
        allowCleanup: Boolean = true,
        test: suspend (FilesController, BatchRelay, Uri, Grants) -> Unit,
    ) {
        FixtureDocumentsProvider.resetForTest(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relay = BatchRelay().apply {
            files["/fixture/old.txt"] = byteArrayOf(1)
            files["/fixture/new.txt"] = byteArrayOf(2)
        }
        val controller = FilesController(relay, scope, context)
        val grants = Grants()
        val uri = FixtureDocumentsProvider.addForTest(context, "target.txt", byteArrayOf(7), allowCleanup, allowCleanup)
        try {
            controller.connectToBatchFixture()
            val batch = controller.batch
            assertTrue(batch.prepare(controller.state.value.entries.filter { it.name == "old.txt" }, singleDocument = true))
            test(controller, relay, uri, grants)
            batch.closeAndJoin()
            // An obsolete document retained by the batch would be deleted on close.
            assertEquals("target.txt", documents().single().second)
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, grants.flags)
            assertEquals(if (!expectWriteLease) emptyList<Int>() else listOf(Intent.FLAG_GRANT_WRITE_URI_PERMISSION), grants.released)
        } finally { controller.close(); scope.cancel(); FixtureDocumentsProvider.resetForTest(context) }
    }

    private suspend fun delayedGrant(
        cancel: Boolean = true,
        deny: Boolean = false,
        beforeReturn: suspend (FilesController, Uri, Grants) -> Unit = { _, _, _ -> },
        verify: suspend (FilesController, BatchRelay, Uri, Grants) -> Unit,
    ) = coroutineScope {
        withDestination(expectWriteLease = !deny) { controller, relay, uri, grants ->
            val batch = controller.batch
            val entered = CompletableDeferred<Unit>()
            val resume = CompletableDeferred<Unit>()
            val result = async {
                batch.chosen(uri, true) {
                    val lease = if (deny) null else grants.acquire(it)
                    entered.complete(Unit)
                    resume.await()
                    lease ?: throw SecurityException()
                }
            }
            try {
                withTimeout(5000) { entered.await() }
                if (cancel) {
                    batch.cancel()
                    withTimeout(5000) { controller.state.first { !it.batchBusy } }
                }
                beforeReturn(controller, uri, grants)
            } finally { resume.complete(Unit) }
            result.await()
            verify(controller, relay, uri, grants)
        }
    }

    @Test fun cancelAfterChooseBeforeDispatchProtectsDestinationAndReplacement() = runBlocking {
        for (replace in listOf(false, true)) withDestination(expectWriteLease = replace) { controller, relay, uri, grants ->
            val batch = controller.batch
            val resume = CompletableDeferred<Unit>()
            val dispatcher = Executor { command -> launch { resume.await(); command.run() } }.asCoroutineDispatcher()
            val result = requireNotNull(batch.choose(uri, true, dispatcher))
            try {
                batch.cancel()
                withTimeout(5000) { controller.state.first { !it.batchBusy } }
                if (replace) {
                    assertTrue(batch.prepare(controller.state.value.entries.filter { it.name == "new.txt" }, true))
                    batch.chosen(uri, true) { grants.acquire(it) }
                    done(controller)
                }
            } finally { resume.complete(Unit) }
            withTimeout(5000) { result.join() }

            val expected = if (replace) 1 else 0
            assertEquals(expected, relay.downloads)
            assertEquals(expected, FixtureDocumentsProvider.writeOpens)
            assertEquals(0, FixtureDocumentsProvider.deleteAttempts)
            assertEquals(0, FixtureDocumentsProvider.renameAttempts)
            assertArrayEquals(if (replace) byteArrayOf(2) else byteArrayOf(7), bytes(DocumentsContract.getDocumentId(uri)))
            assertTrue(grants.released.isEmpty())
            if (replace) {
                assertEquals("new.txt", batch.state.value.rows.single().name)
                assertEquals(1, batch.state.value.completed)
                assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION, grants.flags)
            } else {
                assertEquals(DownloadBatchState(), batch.state.value)
                assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, grants.flags)
            }
        }
    }

    @Test fun cancelledDiscardAndProviderRefusalStillAllowSameUriReplacement() = runBlocking {
        withDestination(expectWriteLease = true, allowCleanup = false) { controller, relay, uri, grants ->
            val batch = controller.batch
            val replacement = controller.state.value.entries.filter { it.name == "new.txt" }
            batch.cancel()
            withTimeout(5000) { controller.state.first { !it.batchBusy } }
            batch.delayDiscard(uri) { cleanup ->
                cleanup.cancel()
                assertNull(batch.choose(uri, true, Dispatchers.IO))
                assertFalse(batch.prepare(replacement, true))
            }
            assertEquals(1, FixtureDocumentsProvider.deleteAttempts)
            assertEquals(1, FixtureDocumentsProvider.renameAttempts)
            assertEquals(0, relay.downloads)
            assertEquals(0, FixtureDocumentsProvider.writeOpens)
            assertArrayEquals(byteArrayOf(7), bytes(DocumentsContract.getDocumentId(uri)))

            assertTrue(batch.prepare(replacement, true))
            batch.chosen(uri, true) { grants.acquire(it) }
            done(controller)
            assertEquals(1, relay.downloads)
            assertEquals(1, batch.state.value.completed)
            assertArrayEquals(byteArrayOf(2), bytes(DocumentsContract.getDocumentId(uri)))
            assertTrue(grants.released.isEmpty())
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION, grants.flags)
        }
    }

    @Test fun cancelDuringGrantDoesNotStartOrWrite() = runBlocking {
        delayedGrant { controller, relay, uri, grants ->
            assertEquals(DownloadBatchState(), controller.batch.state.value)
            assertFalse(controller.state.value.batchBusy)
            assertEquals(0, relay.downloads)
            assertArrayEquals(byteArrayOf(7), bytes(DocumentsContract.getDocumentId(uri)))
            assertEquals(listOf(Intent.FLAG_GRANT_WRITE_URI_PERMISSION), grants.released)
        }
    }

    @Test fun lateGrantOrDenialCannotFinishReplacementPicker() = runBlocking {
        for (deny in listOf(false, true)) delayedGrant(deny = deny, beforeReturn = { controller, _, _ ->
            assertTrue(controller.batch.prepare(controller.state.value.entries.filter { it.name == "new.txt" }, true))
        }) { controller, relay, uri, _ ->
            assertTrue(controller.batch.state.value.choosing)
            assertTrue(controller.state.value.batchBusy)
            assertEquals(0, relay.downloads)
            assertArrayEquals(byteArrayOf(7), bytes(DocumentsContract.getDocumentId(uri)))
        }
    }

    @Test fun lateGrantKeepsReplacementDocumentAndLeaseAtSameUri() = runBlocking {
        delayedGrant(beforeReturn = { controller, uri, grants ->
            assertTrue(controller.batch.prepare(controller.state.value.entries.filter { it.name == "new.txt" }, true))
            controller.batch.chosen(uri, true) { grants.acquire(it) }
            done(controller)
        }) { controller, relay, uri, grants ->
            assertEquals("new.txt", controller.batch.state.value.rows.single().name)
            assertEquals(1, controller.batch.state.value.completed)
            assertEquals(1, relay.downloads)
            assertArrayEquals(byteArrayOf(2), bytes(DocumentsContract.getDocumentId(uri)))
            assertTrue(grants.released.isEmpty())
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION, grants.flags)
        }
    }

    @Test fun delayedGrantWithoutCancelDownloadsOnce() = runBlocking {
        delayedGrant(cancel = false) { controller, relay, uri, grants ->
            done(controller)
            assertEquals(1, controller.batch.state.value.completed)
            assertEquals(1, relay.downloads)
            assertArrayEquals(byteArrayOf(1), bytes(DocumentsContract.getDocumentId(uri)))
            assertTrue(grants.released.isEmpty())
        }
    }

    @Test fun downloadsSeveralFilesThroughSafAndVerifiesEveryByte() = runBlocking {
        FixtureDocumentsProvider.resetForTest(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relay = BatchRelay()
        relay.files["/fixture/one.txt"] = "one".toByteArray()
        relay.files["/fixture/two.bin"] = ByteArray(32_800) { (it % 251).toByte() }
        val controller = FilesController(relay, scope, context)
        try {
            controller.connectToBatchFixture()
            assertTrue(controller.batch.prepare(controller.state.value.entries))
            assertTrue(controller.state.value.batchBusy)
            controller.batch.chosen(tree); done(controller)
            assertEquals(2, controller.batch.state.value.completed)
            val docs = documents().associate { it.second to it.first }
            relay.files.forEach { (path, expected) -> assertArrayEquals(expected, bytes(requireNotNull(docs[path.substringAfterLast('/')])) ) }
            assertTrue(documents().none { it.second.endsWith(".partial") })
        } finally { controller.close(); scope.cancel(); FixtureDocumentsProvider.resetForTest(context) }
    }

    @Test fun failedFileWaitsForExplicitRetryAndKeepsTheRelay() = runBlocking {
        FixtureDocumentsProvider.resetForTest(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relay = BatchRelay().apply { files["/fixture/a.txt"] = "retry".toByteArray(); failDownload = true }
        var created = 0
        var fresh: BatchRelay? = null
        val controller = FilesController(relay, scope, context, connectionFactory = {
            created++; BatchRelay(relay.files).also { fresh = it }
        })
        try {
            controller.connectToBatchFixture()
            assertTrue(controller.batch.prepare(controller.state.value.entries))
            controller.batch.chosen(tree); done(controller)
            assertEquals(DownloadStatus.Failed, controller.batch.state.value.rows.single().status)
            assertEquals(0, created)
            assertEquals(1, relay.downloads)
            relay.failDownload = false
            controller.batch.retry(0); done(controller)
            assertEquals(0, created)
            assertNull(fresh)
            assertEquals(2, relay.downloads)
            assertEquals(1, controller.batch.state.value.completed)
            assertArrayEquals("retry".toByteArray(), bytes(documents().single().first))
        } finally { controller.close(); scope.cancel(); FixtureDocumentsProvider.resetForTest(context) }
    }

    @Test fun sftpFolderUsesRecursiveVerifiedFilesAndNoZipRequest() = runBlocking {
        FixtureDocumentsProvider.resetForTest(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relay = BatchRelay(sftp = true).apply {
            files["/fixture/folder/one.txt"] = byteArrayOf(1, 2)
            files["/fixture/folder/nested/two.bin"] = ByteArray(16_380) { 7 }
            files["/fixture/folder/empty"] = byteArrayOf()
        }
        val controller = FilesController(relay, scope, context)
        try {
            controller.connectToBatchFixture()
            assertTrue(controller.batch.prepare(controller.state.value.entries))
            controller.batch.chosen(tree); done(controller)
            assertEquals(1, controller.batch.state.value.completed)
            assertEquals(0, relay.zips)
            // Even an empty file must pass the ordinary download verification.
            assertEquals(3, relay.downloads)
            val folder = documents().single().first
            val children = documents(folder).associate { it.second to it.first }
            assertArrayEquals(byteArrayOf(1, 2), bytes(children.getValue("one.txt")))
            assertArrayEquals(byteArrayOf(), bytes(children.getValue("empty")))
            assertArrayEquals(ByteArray(16_380) { 7 }, bytes(documents(children.getValue("nested")).single().first))
        } finally { controller.close(); scope.cancel(); FixtureDocumentsProvider.resetForTest(context) }
    }

    private suspend fun recursiveFile(
        sftp: Boolean,
        configure: BatchRelay.() -> Unit = {},
        cancel: Boolean = false,
        checkResult: (FilesController, BatchRelay) -> Unit,
    ) {
        FixtureDocumentsProvider.resetForTest(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relay = BatchRelay(sftp = sftp).apply {
            files["/fixture/folder/note.txt"] = byteArrayOf()
            ignoreZip = true
            configure()
        }
        val controller = FilesController(relay, scope, context,
            operationTimeoutMillis = 2_000, archiveStartTimeoutMillis = 500)
        try {
            controller.connectToBatchFixture()
            assertTrue(controller.batch.prepare(controller.state.value.entries))
            controller.batch.chosen(tree)
            if (cancel) {
                withTimeout(5000) { while (relay.downloads == 0) delay(10) }
                controller.batch.cancel()
            }
            done(controller)
            checkResult(controller, relay)
        } finally { controller.close(); scope.cancel(); FixtureDocumentsProvider.resetForTest(context) }
    }

    private fun assertRecursiveFile(controller: FilesController, relay: BatchRelay, data: ByteArray) {
        assertEquals(1, relay.downloads)
        assertEquals(DownloadStatus.Succeeded, controller.batch.state.value.rows.single().status)
        assertEquals(data.size.toLong(), controller.batch.state.value.bytes)
        val (folder, name) = documents().single()
        assertEquals("folder", name)
        val (child, childName) = documents(folder).single()
        assertEquals("note.txt", childName)
        assertArrayEquals(data, bytes(child))
    }

    private fun assertIncomplete(controller: FilesController, relay: BatchRelay, status: DownloadStatus = DownloadStatus.Failed) {
        assertEquals(1, relay.downloads)
        assertEquals(status, controller.batch.state.value.rows.single().status)
        assertEquals(0, controller.batch.state.value.completed)
        val (folder, name) = documents().single()
        assertEquals("folder.partial", name)
        assertTrue(documents(folder).isEmpty())
    }

    @Test fun recursiveEmptyFileUsesVerifiedDownloadForBothBackends() = runBlocking {
        for (sftp in listOf(false, true)) recursiveFile(sftp) { controller, relay ->
            assertRecursiveFile(controller, relay, byteArrayOf())
        }
    }

    @Test fun recursiveRefusedEmptyFileIsNotPublishedForEitherBackend() = runBlocking {
        for (sftp in listOf(false, true)) recursiveFile(sftp, { failDownload = true }) { controller, relay ->
            assertIncomplete(controller, relay)
        }
    }

    @Test fun recursiveInterruptedEmptyFileIsNotPublishedForEitherBackend() = runBlocking {
        for (sftp in listOf(false, true)) recursiveFile(sftp, {
            disconnectPaths += "/fixture/folder/note.txt"
        }) { controller, relay -> assertIncomplete(controller, relay) }
    }

    @Test fun recursiveUnansweredEmptyFileTimesOutForBothBackends() = runBlocking {
        for (sftp in listOf(false, true)) recursiveFile(sftp, { stallDownload = true }) { controller, relay ->
            assertIncomplete(controller, relay)
            assertFalse(controller.state.value.connected)
        }
    }

    @Test fun agentEmptyFileNeedsReadCompletionAfterOpen() = runBlocking {
        recursiveFile(false, { stallRead = true }) { controller, relay ->
            assertIncomplete(controller, relay)
            assertFalse(controller.state.value.connected)
            assertTrue(relay.commands.any { it.optString("sub") == "startack" })
        }
    }

    @Test fun refusedEmptyFileKeepsVerifiedSiblingButNotFolderSuccess() = runBlocking {
        for (sftp in listOf(false, true)) recursiveFile(sftp, {
            files["/fixture/folder/other.txt"] = byteArrayOf(7)
            failPaths += "/fixture/folder/note.txt"
        }) { controller, relay ->
            assertEquals(2, relay.downloads)
            assertEquals(DownloadStatus.Failed, controller.batch.state.value.rows.single().status)
            val (folder, name) = documents().single()
            assertEquals("folder.partial", name)
            val (child, childName) = documents(folder).single()
            assertEquals("other.txt", childName)
            assertArrayEquals(byteArrayOf(7), bytes(child))
        }
    }

    @Test fun recursiveEmptyFileReadCanBeCancelledForBothBackends() = runBlocking {
        for (sftp in listOf(false, true)) recursiveFile(sftp, { stallDownload = true }, cancel = true) { controller, relay ->
            assertIncomplete(controller, relay, DownloadStatus.Cancelled)
        }
    }

    @Test fun sizeGainBeforeDownloadUsesFreshMetadataForBothBackends() = runBlocking {
        val data = "new contents".toByteArray()
        for (sftp in listOf(false, true)) recursiveFile(sftp, {
            var listings = 0
            beforeList = { path ->
                if (path == "/fixture/folder" && ++listings == 2) files["$path/note.txt"] = data
            }
        }) { controller, relay -> assertRecursiveFile(controller, relay, data) }
    }

    @Test fun sizeGainAfterDownloadStartsLeavesFolderIncompleteForBothBackends() = runBlocking {
        for (sftp in listOf(false, true)) recursiveFile(sftp, {
            var listings = 0
            beforeList = { path ->
                if (path == "/fixture/folder" && ++listings == 3) files["$path/note.txt"] = byteArrayOf(1)
            }
        }) { controller, relay -> assertIncomplete(controller, relay) }
    }

    @Test fun agentArchiveWaitsForCompletionDownloadsAndRemovesOwnedTemporaryFile() = runBlocking {
        FixtureDocumentsProvider.resetForTest(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relay = BatchRelay().apply { files["/fixture/folder/a"] = byteArrayOf(8) }
        val controller = FilesController(relay, scope, context)
        try {
            controller.connectToBatchFixture()
            assertTrue(controller.batch.prepare(controller.state.value.entries))
            controller.batch.chosen(tree); done(controller)
            assertEquals(1, controller.batch.state.value.completed)
            assertNull(controller.batch.state.value.rows.single().detail)
            assertTrue(controller.state.value.connected)
            assertEquals(1, relay.zips)
            assertEquals("folder.zip", documents().single().second)
            assertTrue(relay.files.keys.none { it.endsWith(".zip") })
            assertTrue(relay.files.containsKey("/fixture/folder/a"))
            assertEquals(1, relay.deletes)
        } finally { controller.close(); scope.cancel(); FixtureDocumentsProvider.resetForTest(context) }
    }

    @Test fun confirmedUploadCanBeRetriedWithoutLosingItsSource() = runBlocking {
        FixtureDocumentsProvider.resetForTest(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relay = BatchRelay().apply { failUpload = true }
        var fresh: BatchRelay? = null
        val controller = FilesController(relay, scope, context, connectionFactory = {
            BatchRelay(relay.files).also { fresh = it }
        })
        val payload = ByteArray(32_800) { (it % 127).toByte() }
        val source = FixtureDocumentsProvider.addForTest(context, "upload.bin", payload, true, true)
        try {
            controller.connectToBatchFixture()
            controller.proposeUpload(source)
            withTimeout(5000) { controller.state.first { it.confirmation != null } }
            assertEquals(0, relay.uploads)
            controller.confirm("upload.bin")
            done(controller)
            assertEquals(DownloadStatus.Failed, controller.batch.state.value.rows.single().status)
            assertEquals(1, relay.uploads)
            assertNull(fresh)
            assertTrue(controller.batch.retry(0)); done(controller)
            assertEquals(1, controller.batch.state.value.completed)
            assertEquals(1, fresh!!.uploads)
            assertArrayEquals(payload, relay.files.getValue("/fixture/upload.bin"))
            assertArrayEquals(payload, context.contentResolver.openInputStream(source)!!.use { it.readBytes() })
        } finally { controller.close(); scope.cancel(); FixtureDocumentsProvider.resetForTest(context) }
    }

    @Test fun retryCannotStealAGroupDeletionReservation() = runBlocking {
        FixtureDocumentsProvider.resetForTest(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relay = BatchRelay().apply { files["/fixture/a"] = ByteArray(5); stallDelete = true }
        val controller = FilesController(relay, scope, context)
        try {
            controller.connectToBatchFixture()
            assertTrue(controller.batch.prepare(controller.state.value.entries))
            val missingTree = DocumentsContract.buildTreeDocumentUri(context.packageName + FixtureDocumentsProvider.AUTHORITY_SUFFIX, "missing-root")
            controller.batch.chosen(missingTree); done(controller)
            assertEquals(DownloadStatus.Failed, controller.batch.state.value.rows.single().status)
            assertTrue(controller.state.value.connected)
            controller.proposeDelete(controller.state.value.entries)
            withTimeout(5000) { controller.state.first { it.confirmation != null } }
            controller.confirm("")
            withTimeout(5000) { controller.state.first { it.batchBusy && !it.busy && relay.deletes == 1 } }
            assertFalse(controller.batch.retry(0))
            assertTrue(controller.state.value.batchBusy)
            assertEquals(0, relay.downloads)
            controller.cancel()
            withTimeout(5000) { controller.state.first { !it.batchBusy } }
            assertTrue(relay.files.containsKey("/fixture/a"))
        } finally { controller.close(); scope.cancel(); FixtureDocumentsProvider.resetForTest(context) }
    }

    @Test fun cancellingStopsQueueAndDiscardsPartialDocument() = runBlocking {
        FixtureDocumentsProvider.resetForTest(context)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val relay = BatchRelay().apply { files["/fixture/a"] = ByteArray(200); files["/fixture/b"] = ByteArray(100); stallDownload = true }
        val controller = FilesController(relay, scope, context)
        try {
            controller.connectToBatchFixture()
            assertTrue(controller.batch.prepare(controller.state.value.entries))
            controller.batch.chosen(tree)
            withTimeout(5000) { controller.state.first { it.transferName != null } }
            controller.batch.cancel(); done(controller)
            assertEquals(0, controller.batch.state.value.completed)
            assertTrue(controller.batch.state.value.rows.all { it.status == DownloadStatus.Cancelled })
            assertTrue(documents().isEmpty())
            assertTrue(relay.downloads <= 1)
        } finally { controller.close(); scope.cancel(); FixtureDocumentsProvider.resetForTest(context) }
    }
}

/** Synthetic Agent/SFTP server. Answers through public relay frames, not controller internals. */
internal suspend fun FilesController.connectToBatchFixture() {
    connect()
    val root = withTimeout(5_000) { state.first { it.connected && !it.busy } }
    assertEquals("/", root.path)
    open(root.entries.single { it.name == "fixture" && it.directory })
    withTimeout(5_000) { state.first { it.connected && !it.busy && it.path == "/fixture" } }
}

internal class BatchRelay(
    val files: MutableMap<String, ByteArray> = java.util.concurrent.ConcurrentHashMap(),
    private val sftp: Boolean = false,
    private val directories: Set<String> = setOf("/fixture"),
) : RelayConnection {
    override val protocol = if (sftp) RelayProtocol.SshFiles else RelayProtocol.AgentFiles
    override val state = MutableStateFlow(RelayStatus())
    private val frames = Channel<RelayFrame>(Channel.UNLIMITED)
    override val incoming = frames.receiveAsFlow()
    var failDownload = false
    val failPaths = mutableSetOf<String>()
    val disconnectPaths = mutableSetOf<String>()
    val sizes = mutableMapOf<String, Long>()
    val commands = java.util.concurrent.CopyOnWriteArrayList<JSONObject>()
    val nullListPaths = mutableSetOf<String>()
    var onDelete: ((JSONObject) -> Unit)? = null
    var downloadStops = 0
    var beforeList: ((String) -> Unit)? = null
    var ignoreZip = false
    var stallZip = false
    var corruptZip = false
    var closeBeforeZipCancel = false
    var zipCancelled = false
    var ignoreUploadCancel = false
    var stallUpload = false
    private var zipPath: String? = null
    @Volatile var stallDownload = false
    var stallRead = false
    val zipRequested = CompletableDeferred<Unit>()
    val uploadRequested = CompletableDeferred<Unit>()
    private var downloadId = 0
    var stallDelete = false
    var failUpload = false
    var uploads = 0
    private var uploadPath = ""
    private var uploadId = 0
    private var uploaded = java.io.ByteArrayOutputStream()
    @Volatile var downloads = 0
    @Volatile var deletes = 0
    @Volatile var zips = 0
    private var content = ByteArray(0)
    private var offset = 0
    override fun connect() { state.value = RelayStatus(RelayPhase.Connected); if (sftp) emit("c") }
    override fun sendText(value: String): Boolean {
        val request = JSONObject(value)
        commands += request
        when (request.optString("action")) {
            "ls" -> {
                val path = request.getString("path").ifEmpty { "/" }
                val reply = JSONObject().put("action", "ls").put("path", path).put("reqid", request.getInt("reqid"))
                beforeList?.invoke(path)
                if (path in nullListPaths) {
                    emit(reply.put("dir", JSONObject.NULL).toString())
                    return true
                }
                val names = linkedMapOf<String, JSONObject>()
                val prefix = path.trimEnd('/') + "/"
                directories.forEach { directory ->
                    if (directory.startsWith(prefix)) {
                        val child = directory.removePrefix(prefix).substringBefore('/')
                        names[child] = JSONObject().put("n", child).put("t", 2)
                    }
                }
                files.forEach { (name, data) ->
                    if (name.startsWith(prefix)) {
                        val relative = name.removePrefix(prefix)
                        val child = relative.substringBefore('/')
                        names[child] = JSONObject().put("n", child).put("t", if ('/' in relative) 2 else 3).put("s", if ('/' in relative) 0 else sizes[name] ?: data.size.toLong())
                    }
                }
                emit(reply.put("dir", JSONArray(names.values.toList())).toString())
            }
            "download" -> when (request.optString("sub")) {
                "start" -> {
                    downloads++
                    downloadId = request.getInt("id")
                    if (request.getString("path") in disconnectPaths) close()
                    else if (failDownload || request.getString("path") in failPaths) emit(request.put("sub", "cancel").toString())
                    else {
                        content = files.getValue(request.getString("path")); offset = 0
                        if (!stallDownload) emit(request.put("sub", "start").toString())
                    }
                }
                "ack", "startack" -> {
                    if (stallRead) return true
                    val end = minOf(offset + 16_380, content.size)
                    val final = end == content.size
                    frames.trySend(RelayFrame.Binary(byteArrayOf(1, 0, 0, if (final) 1 else 0) + content.copyOfRange(offset, end)))
                    offset = end
                }
                "stop" -> downloadStops++
            }
            "zip" -> {
                zips++; zipRequested.complete(Unit)
                if (ignoreZip) return true
                zipPath = request.getString("path") + "/" + request.getString("output")
                val bytes = java.io.ByteArrayOutputStream()
                java.util.zip.ZipOutputStream(bytes).use { zip ->
                    zip.putNextEntry(java.util.zip.ZipEntry("fixture.txt")); zip.write(byteArrayOf(1, 2, 3)); zip.closeEntry()
                }
                files[zipPath!!] = if (corruptZip) ByteArray(64) else bytes.toByteArray()
                emit("""{"action":"refresh"}""") // unrelated early refresh must not complete it
                emit("""{"action":"dialogmessage","msg":"zipping"}""")
                if (stallZip) return true
                emit("""{"action":"dialogmessage","msg":null}""")
                emit("""{"action":"refresh"}""")
            }
            "cancel" -> {
                zipCancelled = true
                zipPath?.let { files.remove(it) }
                emit("""{"action":"dialogmessage","msg":null}""")
                emit("""{"action":"refresh"}""")
            }
            "uploadcancel" -> {
                if (!ignoreUploadCancel) { files.remove(uploadPath); emit(JSONObject().put("action", "uploadcancel").put("reqid", uploadId).toString()) }
            }
            "upload" -> {
                uploads++; uploadId = request.getInt("reqid"); uploadRequested.complete(Unit)
                uploadPath = request.getString("path") + "/" + request.getString("name")
                uploaded = java.io.ByteArrayOutputStream()
                emit(JSONObject().put("action", if (failUpload) "uploaderror" else "uploadstart").put("reqid", uploadId).toString())
            }
            "uploaddone" -> {
                files[uploadPath] = uploaded.toByteArray()
                emit(JSONObject().put("action", "uploaddone").put("reqid", uploadId).toString())
            }
            "rm" -> {
                deletes++
                val names = request.getJSONArray("delfiles")
                if (!stallDelete) repeat(names.length()) {
                    val target = request.getString("path") + "/" + names.getString(it)
                    files.remove(target)
                    if (request.optBoolean("rec")) files.keys.filter { it.startsWith("$target/") }.forEach(files::remove)
                }
                onDelete?.invoke(request)
            }
        }
        return true
    }
    fun releaseStalledDownload() {
        stallDownload = false
        if (downloads > 0) emit(JSONObject().put("action", "download").put("sub", "start").put("id", downloadId).toString())
    }
    private fun emit(text: String) { check(frames.trySend(RelayFrame.Text(text)).isSuccess) }
    override fun sendBinary(value: ByteArray): Boolean {
        uploaded.write(value, 1, value.size - 1)
        if (!stallUpload) emit(JSONObject().put("action", "uploadack").put("reqid", uploadId).toString())
        return true
    }
    override fun close() { if (stallZip && zips > 0 && !zipCancelled) closeBeforeZipCancel = true; state.value = RelayStatus(RelayPhase.Closed) }
}
