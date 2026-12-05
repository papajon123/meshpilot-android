package ru.papajon.meshcentralmobile.mesh.files

import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.session.*

class AndroidFilesControllerTest {
    @Test fun transportFailureDeletesOwnedContentDocument() = failedContentDownload("transport")
    @Test fun cancellationDeletesOwnedContentDocument() = failedContentDownload("cancel")
    @Test fun sessionCloseDeletesOwnedContentDocument() = failedContentDownload("close")
    @Test fun ownerCancellationDeletesOwnedContentDocument() = failedContentDownload("owner")
    @Test fun shortDownloadDeletesOwnedContentDocument() = failedContentDownload("short")

    @Test fun agentRefusalKeepsItsReason() = assertRefusal(UiText.resource(R.string.relay_agent_refused))
    @Test fun consentDenialKeepsItsReason() = assertRefusal(UiText.resource(R.string.consent_denied))
    @Test fun consentTimeoutKeepsItsReason() = assertRefusal(UiText.resource(R.string.consent_timeout))
    @Test fun agentTextOfARefusalIsItsReason() = assertRefusal(UiText.literal("Failed to start remote files session"))
    @Test fun otherEndsReportDisconnected() =
        assertEndReason(RelayStatus(RelayPhase.Failed, UiText.resource(R.string.relay_remote_closed)), UiText.resource(R.string.files_disconnected), refused = false)
    @Test fun aRefusalReasonWithoutTheFlagIsAnOrdinaryEnd() =
        assertEndReason(RelayStatus(RelayPhase.Failed, UiText.resource(R.string.relay_agent_refused)), UiText.resource(R.string.files_disconnected), refused = false)

    private fun assertRefusal(reason: UiText) = assertEndReason(RelayStatus(RelayPhase.Failed, reason, refused = true), reason, refused = true)

    // The agent asks for consent after the relay reported Connected, so the first listing is refused
    // while the relay waits. That must not end the session before its real end arrives.
    @Test fun consentAskedAfterConnectedThenDeniedIsARefusal() = consentAfterConnected(UiText.resource(R.string.consent_denied))
    @Test fun consentAskedAfterConnectedThenTimedOutIsARefusal() = consentAfterConnected(UiText.resource(R.string.consent_timeout))

    @Test fun consentAskedAfterConnectedThenGrantedLists() = runBlocking {
        val relay = RefusingRelay(consentOnFirstSend = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = FilesController(relay, scope, InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            controller.connect()
            waitFor { controller.state.value.message == UiText.resource(R.string.consent_waiting) }
            relay.grant()
            val request = JSONObject(withTimeout(3000) { relay.sent.receive() }.toString(Charsets.UTF_8))
            assertEquals("ls", request.getString("action"))
            relay.input.send(RelayFrame.Binary(request.put("dir", org.json.JSONArray()).toString().toByteArray()))
            waitFor { controller.state.value.connected && !controller.state.value.busy }
            assertEquals(0, relay.closeCount)
        } finally { controller.close(); scope.cancel() }
    }

    // The relay refused the first listing while it waited for consent, and the consent result arrived
    // before the controller looked at the refusal. Only that result decides the session.

    @Test fun consentGrantedBeforeTheRefusedListingIsCheckedKeepsTheSessionAndLists() = runBlocking {
        val relay = RefusingRelay(consentThenOnFirstSend = { grant() })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = FilesController(relay, scope, InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            controller.connect()
            // The collector may never see consent: Connected again equals the status it handled.
            val request = JSONObject(withTimeout(3000) { relay.sent.receive() }.toString(Charsets.UTF_8))
            assertEquals("ls", request.getString("action"))
            relay.input.send(RelayFrame.Binary(request.put("dir", org.json.JSONArray()).toString().toByteArray()))
            waitFor { controller.state.value.connected && !controller.state.value.busy }
            assertFalse(controller.state.value.refused)
            assertEquals(0, relay.closeCount)
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun consentDeniedBeforeTheRefusedListingIsCheckedIsARefusal() =
        consentEndedBeforeTheCheck(UiText.resource(R.string.consent_denied))
    @Test fun consentTimedOutBeforeTheRefusedListingIsCheckedIsARefusal() =
        consentEndedBeforeTheCheck(UiText.resource(R.string.consent_timeout))

    // The first listing was accepted before the agent asked for consent; the agent may have dropped it.
    // After the grant the listing is sent again, whether or not the controller saw the wait.
    @Test fun aListingSentBeforeAnObservedConsentWaitIsSentAgainAfterTheGrant() = relistAfterGrant(observeWait = true)
    @Test fun aListingSentBeforeAConsentWaitTheControllerNeverSawIsSentAgainAfterTheGrant() = relistAfterGrant(observeWait = false)

    private fun relistAfterGrant(observeWait: Boolean) = runBlocking {
        val relay = RefusingRelay()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = FilesController(relay, scope, InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            controller.connect()
            val first = JSONObject(withTimeout(3000) { relay.sent.receive() }.toString(Charsets.UTF_8))
            assertEquals("ls", first.getString("action"))
            if (observeWait) {
                relay.ask()
                waitFor { controller.state.value.message == UiText.resource(R.string.consent_waiting) }
            }
            relay.grant()
            val again = JSONObject(withTimeout(3000) { relay.sent.receive() }.toString(Charsets.UTF_8))
            assertEquals("ls", again.getString("action"))
            assertNotEquals(first.get("reqid"), again.get("reqid"))
            relay.input.send(RelayFrame.Binary(again.put("dir", org.json.JSONArray()).toString().toByteArray()))
            waitFor { controller.state.value.connected && !controller.state.value.busy }
            assertTrue(relay.sent.tryReceive().isFailure) // No third listing.
            assertEquals(0, relay.closeCount)
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun unansweredFirstListingOnReconnectIsRepeatedAfterConsent() = runBlocking {
        val fresh = RefusingRelay()
        withPreviouslyWorkingSession(fresh) { controller, reconnected ->
            val first = nextListing(fresh)
            // Only the grant is observed by the controller, as with a conflated relay StateFlow.
            // The previous connection's answer cannot count as an answer on this connection.
            fresh.grant()
            val repeated = nextListing(fresh, "No listing after consent on the new connection")
            assertNotEquals(first.getInt("reqid"), repeated.getInt("reqid"))
            assertFalse(reconnected.isCompleted)
            answerListing(fresh, repeated, "new.txt")
            assertTrue(withTimeout(3000) { reconnected.await() })
            assertEquals("new.txt", controller.state.value.entries.single().name)
            assertTrue(controller.state.value.connected)
            assertFalse(controller.state.value.busy)
            // The batch can now use the normal directory listing operation.
            val queued = async { controller.listQueued("") }
            answerListing(fresh, nextListing(fresh), "new.txt")
            assertEquals("new.txt", withTimeout(3000) { queued.await() }.single().name)
        }
    }

    @Test fun reconnectWithoutConsentStaysWaitingUntilConsentTimesOut() =
        reconnectWithoutGrant { refuse(UiText.resource(R.string.consent_timeout)) }

    @Test fun reconnectWithConsentDeniedStaysDisconnected() =
        reconnectWithoutGrant { refuse(UiText.resource(R.string.consent_denied)) }

    @Test fun reconnectWithConnectionLostWhileWaitingStaysDisconnected() =
        reconnectWithoutGrant { close() }

    private fun reconnectWithoutGrant(end: RefusingRelay.() -> Unit) = runBlocking {
        val fresh = RefusingRelay(waitOnConnect = true)
        withPreviouslyWorkingSession(fresh) { controller, reconnected ->
            waitFor { controller.state.value.message == UiText.resource(R.string.consent_waiting) }
            assertFalse(controller.state.value.connected)
            assertTrue(controller.state.value.busy)
            assertTrue(runCatching { controller.listQueued("") }.isFailure)
            assertNull(withTimeoutOrNull(150) { fresh.sent.receive() })
            assertFalse(reconnected.isCompleted)
            fresh.end()
            assertFalse(withTimeout(3000) { reconnected.await() })
            assertFalse(controller.state.value.connected)
            assertFalse(controller.state.value.busy)
            // A previously working session remains in the list for explicit retry, but is not usable.
            assertFalse(controller.state.value.refused)
            assertTrue(runCatching { controller.listQueued("") }.isFailure)
            assertTrue(fresh.sent.tryReceive().isFailure)
        }
    }

    private suspend fun withPreviouslyWorkingSession(
        fresh: RefusingRelay,
        block: suspend CoroutineScope.(FilesController, Deferred<Boolean>) -> Unit,
    ) = coroutineScope {
        val old = RefusingRelay()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = FilesController(old, scope, InstrumentationRegistry.getInstrumentation().targetContext,
            connectionFactory = { fresh })
        try {
            controller.connect()
            answerListing(old, nextListing(old), "old.txt")
            waitFor { controller.state.value.connected && !controller.state.value.busy }
            assertEquals("old.txt", controller.state.value.entries.single().name)
            old.close()
            waitFor { !controller.state.value.connected && !controller.state.value.busy }
            val reconnected = async { controller.reconnectForBatch() }
            try { block(controller, reconnected) } finally { reconnected.cancelAndJoin() }
        } finally { controller.close(); scope.cancel() }
    }

    private suspend fun nextListing(relay: RefusingRelay, missing: String = "No listing request"): JSONObject =
        JSONObject(checkNotNull(withTimeoutOrNull(3000) { relay.sent.receive() }) { missing }.toString(Charsets.UTF_8)).also {
            assertEquals("ls", it.getString("action"))
            assertEquals("", it.getString("path"))
        }

    private suspend fun answerListing(relay: RefusingRelay, request: JSONObject, name: String) {
        val directory = org.json.JSONArray().put(JSONObject().put("n", name).put("t", 3).put("s", 1))
        relay.input.send(RelayFrame.Binary(request.put("dir", directory).toString().toByteArray()))
    }

    private fun consentEndedBeforeTheCheck(end: UiText) = runBlocking {
        val relay = RefusingRelay(consentThenOnFirstSend = { refuse(end) })
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = FilesController(relay, scope, InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            controller.connect()
            waitFor { controller.state.value.refused }
            assertEquals(end, controller.state.value.message)
            assertFalse(controller.state.value.busy)
        } finally { controller.close(); scope.cancel() }
    }

    private fun consentAfterConnected(end: UiText) = runBlocking {
        val relay = RefusingRelay(consentOnFirstSend = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = FilesController(relay, scope, InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            controller.connect()
            waitFor { controller.state.value.message == UiText.resource(R.string.consent_waiting) }
            assertEquals(0, relay.closeCount) // The refused listing did not close the relay.
            relay.refuse(end)
            waitFor { controller.state.value.refused }
            assertEquals(end, controller.state.value.message)
            assertFalse(controller.state.value.busy)
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun refusalPublishedDuringFirstSendKeepsItsReason() = runBlocking {
        val relay = RefusingRelay(refuseOnFirstSend = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = refusedController(relay, scope)
        try {
            controller.connect()
            waitFor { controller.state.value.message == UiText.resource(R.string.relay_agent_refused) }
            assertFalse(controller.state.value.connected)
            assertFalse(controller.state.value.busy)
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun refusalPublishedAfterFramesWereCancelledKeepsItsReason() = runBlocking {
        val relay = RefusingRelay()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val controller = refusedController(relay, scope)
        try {
            controller.connect()
            withTimeout(3000) { relay.sent.receive() } // The first listing is in flight.
            relay.cancelFrames()
            waitFor { controller.state.value.message == UiText.resource(R.string.files_disconnected) }
            relay.refuse()
            waitFor { controller.state.value.message == UiText.resource(R.string.relay_agent_refused) }
            assertFalse(controller.state.value.connected)
            assertFalse(controller.state.value.busy)
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun heldFrameFailureDoesNotReplaceAnAcceptedRefusal() = runBlocking {
        val relay = RefusingRelay()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val controller = FilesController(relay, scope, context)
        val failure = HeldFailure()
        try {
            controller.connect()
            withTimeout(3000) { relay.sent.receive() } // The first listing is in flight.
            relay.input.close(failure)
            failure.awaitHeld() // The frame handler caught the failure and has not taken the mutex.
            relay.refuse()
            waitFor { controller.state.value.message == UiText.resource(R.string.relay_agent_refused) }
            controller.reserveBatch(false, Any()) // The refusal's handler has released the mutex.
            val pending = controllerJobs(scope)
            failure.release()
            waitFor { pending.all { it.isCompleted } }
            failure.assertHeldUntilReleased()
            assertEquals(UiText.resource(R.string.relay_agent_refused), controller.state.value.message)
            assertTrue(controller.state.value.refused)
            assertEquals(1, relay.closeCount)
        } finally { failure.release(); controller.close(); scope.cancel() }
    }

    @Test fun heldFrameFailureOfAReplacedConnectionDoesNotEndTheNewOne() = runBlocking {
        val old = RefusingRelay()
        val fresh = RefusingRelay()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val controller = FilesController(old, scope, context, connectionFactory = { fresh })
        val failure = HeldFailure()
        try {
            controller.connect()
            withTimeout(3000) { old.sent.receive() }
            old.input.close(failure)
            failure.awaitHeld()
            old.state.value = RelayStatus(RelayPhase.Failed, UiText.resource(R.string.relay_remote_closed))
            waitFor { controller.state.value.message == UiText.resource(R.string.files_disconnected) }
            controller.reserveBatch(false, Any())
            val pending = controllerJobs(scope) // Includes the old connection's held frame handler.
            val reconnected = async { controller.reconnectForBatch() }
            val request = JSONObject(withTimeout(3000) { fresh.sent.receive() }.toString(Charsets.UTF_8))
            fresh.input.send(RelayFrame.Binary(request.put("dir", org.json.JSONArray()).toString().toByteArray()))
            assertTrue(reconnected.await())
            failure.release()
            waitFor { pending.all { it.isCompleted } }
            failure.assertHeldUntilReleased()
            assertTrue(controller.state.value.connected)
            assertNotEquals(UiText.resource(R.string.files_disconnected), controller.state.value.message)
            assertEquals(0, fresh.closeCount)
        } finally { failure.release(); controller.close(); scope.cancel() }
    }

    private fun refusedController(relay: RefusingRelay, scope: CoroutineScope) = FilesController(
        AndroidFilesConnection(relay, scope) { error("Unexpected download") }, scope,
        InstrumentationRegistry.getInstrumentation().targetContext)

    private fun assertEndReason(end: RelayStatus, expected: UiText, refused: Boolean) = runBlocking {
        val control = Fake(RelayProtocol.AgentFiles)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val controller = FilesController(AndroidFilesConnection(control, scope) { error("Unexpected download") },
            scope, context)
        try {
            controller.connect()
            control.state.value = end
            waitFor { !controller.state.value.busy }
            assertFalse(controller.state.value.connected)
            assertEquals(expected, controller.state.value.message)
            assertEquals(refused, controller.state.value.refused)
        } finally { controller.close(); scope.cancel() }
    }

    private fun failedContentDownload(failure: String) = runBlocking {
        val control = Fake(RelayProtocol.AgentFiles)
        val download = Fake(RelayProtocol.AgentFileDownload)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val directory = File(context.cacheDir, "updates").apply { mkdirs() }
        val destination = File.createTempFile("incomplete-", ".png", directory)
        val uri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.updates", destination)
        val controller = FilesController(AndroidFilesConnection(control, scope) { download }, scope, context)
        try {
            controller.connect(); listing(control, "", """[{"n":"Images","t":2}]""")
            waitFor { !controller.state.value.busy }
            controller.open(controller.state.value.entries.single())
            listing(control, "Images", """[{"n":"fixture.png","t":3,"s":1347662}]""")
            waitFor { !controller.state.value.busy }
            assertTrue(controller.prepareDownload(controller.state.value.entries.single()))
            controller.downloadChosen(uri)
            listing(control, "Images", """[{"n":"fixture.png","t":3,"s":1347662}]""")
            download.input.send(RelayFrame.Text("""{"op":"ok","size":1347662}"""))
            repeat(19) { download.input.send(RelayFrame.Binary(ByteArray(65_535) { 42 })) }
            waitFor { controller.state.value.transferred == 1_245_165L }
            when (failure) {
                "cancel" -> controller.cancel()
                "close" -> controller.close()
                "owner" -> scope.cancel()
                "short" -> download.input.close()
                else -> {
                    download.state.value = RelayStatus(RelayPhase.Failed)
                    download.input.close(javax.net.ssl.SSLProtocolException("Synthetic TLS integrity failure"))
                }
            }
            waitFor { !controller.state.value.busy }
            assertFalse("An incomplete document must not remain usable", destination.exists())
            assertNotEquals(UiText.resource(R.string.files_download_complete), controller.state.value.message)
        } finally { controller.close(); scope.cancel(); destination.delete() }
    }

    @Test fun lateContentDocumentAfterCloseIsDeleted() = runBlocking {
        val control = Fake(RelayProtocol.AgentFiles)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val controller = FilesController(AndroidFilesConnection(control, scope) { error("Unexpected download") },
            scope, context)
        FixtureDocumentsProvider.resetForTest(context)
        try {
            controller.connect(); listing(control, "", """[{"n":"Images","t":2}]""")
            waitFor { !controller.state.value.busy }
            controller.open(controller.state.value.entries.single())
            listing(control, "Images", """[{"n":"source.bin","t":3,"s":3}]""")
            waitFor { !controller.state.value.busy }
            assertTrue(controller.prepareDownload(controller.state.value.entries.single()))
            controller.close()
            waitFor { !controller.state.value.connected }
            val document = FixtureDocumentsProvider.addForTest(context, "late.bin", byteArrayOf(1, 2, 3),
                allowDelete = true, allowRename = true)
            assertTrue(DocumentsContract.isDocumentUri(context, document))

            controller.downloadChosen(document)

            assertEquals(UiText.resource(R.string.final_fixes_download_removed,
                UiText.resource(R.string.files_disconnected)), controller.state.value.message)
            assertNull(context.contentResolver.query(document, arrayOf(OpenableColumns.DISPLAY_NAME), null,
                null, null))
            assertFalse(FixtureDocumentsProvider.backingFileExists(context,
                DocumentsContract.getDocumentId(document)))
        } finally {
            controller.close(); scope.cancel(); FixtureDocumentsProvider.resetForTest(context)
        }
    }

    @Test fun unsolicitedContentDocumentWithoutPickerIsNeverTouched() = runBlocking {
        val control = Fake(RelayProtocol.AgentFiles)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val controller = FilesController(AndroidFilesConnection(control, scope) { error("Unexpected download") },
            scope, context)
        FixtureDocumentsProvider.resetForTest(context)
        val bytes = byteArrayOf(7, 8, 9)
        val document = FixtureDocumentsProvider.addForTest(context, "keep.bin", bytes,
            allowDelete = true, allowRename = true)
        try {
            controller.connect(); listing(control, "", "[]")
            waitFor { !controller.state.value.busy }

            controller.downloadChosen(document)

            assertEquals(UiText.resource(R.string.files_local_partial), controller.state.value.message)
            assertTrue(controller.state.value.connected)
            assertEquals("keep.bin", context.contentResolver.query(document,
                arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                if (it.moveToFirst()) it.getString(0) else null
            })
            assertArrayEquals(bytes, context.contentResolver.openInputStream(document)?.use { it.readBytes() })
            assertTrue(FixtureDocumentsProvider.backingFileExists(context,
                DocumentsContract.getDocumentId(document)))
        } finally {
            controller.close(); scope.cancel(); FixtureDocumentsProvider.resetForTest(context)
        }
    }

    @Test fun androidUploadRequiresP10Sha256Readback() = verifyUpload(corrupt = false)
    @Test fun androidUploadRejectsSameSizeCorruptReadback() = verifyUpload(corrupt = true)
    @Test fun releasedAgentUploadVerifiesRawReadbackAcrossKeepalives() = verifyUpload(corrupt = false, header = false)
    @Test fun releasedAgentUploadRejectsCorruptRawReadback() = verifyUpload(corrupt = true, header = false)
    @Test fun mediaUploadWaitsForFreshSizeBeforeRawSha256Readback() = verifyUpload(corrupt = false, header = false, staleMedia = true)
    @Test fun mediaSizeThatNeverSettlesFailsWithoutReplayingTheUpload() = verifyUpload(corrupt = false, header = false, staleMedia = true, neverSettles = true)

    private fun verifyUpload(corrupt: Boolean, header: Boolean = true, staleMedia: Boolean = false, neverSettles: Boolean = false) = runBlocking {
        val control = Fake(RelayProtocol.AgentFiles); val transfer = Fake(RelayProtocol.AgentFileDownload)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val source = File.createTempFile("phone-source", ".bin", context.cacheDir).apply { writeBytes(byteArrayOf(123, 0, 42)) }
        val directory = if (staleMedia) "Images" else "Sdcard"
        val name = if (staleMedia) "test.png" else "test.bin"
        var downloadRequests = 0
        val adapter = AndroidFilesConnection(control, scope) { path -> downloadRequests++; assertEquals("$directory/$name", path); transfer }
        val controller = FilesController(adapter, scope, context)
        try {
            controller.connect(); listing(control, "", """[{"n":"$directory","t":2}]""")
            waitFor { !controller.state.value.busy }
            controller.open(controller.state.value.entries.single()); listing(control, directory, "[]")
            waitFor { !controller.state.value.busy }
            controller.proposeUpload(Uri.fromFile(source))
            waitFor { controller.state.value.confirmation != null }
            controller.confirm(name)
            val upload = JSONObject(withTimeout(3000) { control.sent.receive() }.toString(Charsets.UTF_8))
            assertEquals("upload", upload.getString("action")); assertEquals(directory, upload.getString("path"))
            suspend fun response(action: String) { control.input.send(RelayFrame.Binary(JSONObject().put("action", action)
                .put("reqid", upload.getInt("reqid")).toString().toByteArray())) }
            response("uploadstart")
            assertArrayEquals(byteArrayOf(0, 123, 0, 42), withTimeout(3000) { control.sent.receive() })
            control.input.send(RelayFrame.Binary(byteArrayOf(0)))
            response("uploadack")
            assertEquals("uploaddone", JSONObject(withTimeout(3000) { control.sent.receive() }.toString(Charsets.UTF_8)).getString("action"))
            response("uploaddone")
            assertTrue(controller.state.value.busy)
            if (staleMedia) {
                // Real MediaStore may report 0 immediately after closing a newly inserted file.
                listing(control, directory, """[{"n":"$name","t":3,"s":0}]""")
                assertTrue(controller.state.value.busy)
                if (neverSettles) {
                    repeat(5) { listing(control, directory, """[{"n":"$name","t":3,"s":0}]""") }
                    waitFor { !controller.state.value.busy }
                    assertEquals(0, downloadRequests)
                    assertNull(controller.state.value.transferName)
                    assertEquals(UiText.resource(R.string.files_change_unverified), controller.state.value.message)
                    return@runBlocking
                }
            }
            listing(control, directory, """[{"n":"$name","t":3,"s":3}]""")
            if (header) transfer.input.send(RelayFrame.Text("""{"op":"ok","size":3}"""))
            control.input.send(RelayFrame.Binary(byteArrayOf(0)))
            transfer.input.send(RelayFrame.Binary(if (corrupt) byteArrayOf(1, 2, 3) else source.readBytes()))
            transfer.input.close()
            if (!corrupt) listing(control, directory, """[{"n":"$name","t":3,"s":3}]""")
            waitFor { !controller.state.value.busy }
            assertEquals(UiText.resource(if (corrupt) R.string.files_change_unverified else R.string.files_sftp_upload_verified),
                controller.state.value.message)
        } finally { controller.close(); scope.cancel(); source.delete() }
    }

    @Test fun androidDownloadWaitsForP10EndAndFreshListing() = verifyDownload(header = true)
    @Test fun releasedAgentDownloadWaitsForP10EndAndFreshListing() = verifyDownload(header = false)

    private fun verifyDownload(header: Boolean) = runBlocking {
        val control = Fake(RelayProtocol.AgentFiles); val transfer = Fake(RelayProtocol.AgentFileDownload)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val destination = File.createTempFile("phone-file", ".bin", File(context.cacheDir, "updates").apply { mkdirs() })
        val destinationUri = androidx.core.content.FileProvider.getUriForFile(context, "${context.packageName}.updates", destination)
        val adapter = AndroidFilesConnection(control, scope) { path -> assertEquals("Sdcard/file.bin", path); transfer }
        val controller = FilesController(adapter, scope, context)
        try {
            controller.connect()
            listing(control, "", """[{"n":"Sdcard","t":2}]""")
            waitFor { !controller.state.value.busy }
            controller.open(controller.state.value.entries.single())
            listing(control, "Sdcard", """[{"n":"file.bin","t":3,"s":3}]""")
            waitFor { !controller.state.value.busy }
            assertEquals("Sdcard", controller.state.value.path)
            assertTrue(controller.prepareDownload(controller.state.value.entries.single()))
            assertTrue(controller.state.value.busy)
            assertEquals("file.bin", controller.state.value.transferName)
            // No p5/p10 request may start while the system document picker is open.
            assertNull(withTimeoutOrNull(100) { control.sent.receive() })
            controller.downloadChosen(destinationUri)
            listing(control, "Sdcard", """[{"n":"file.bin","t":3,"s":3}]""")
            if (header) transfer.input.send(RelayFrame.Text("""{"op":"ok","size":3}"""))
            transfer.input.send(RelayFrame.Binary(byteArrayOf(123, 0, 42)))
            waitFor { controller.state.value.transferred == 3L }
            assertTrue(controller.state.value.busy)
            transfer.input.close()
            val readback = withTimeout(3000) { control.sent.receive() }
            assertTrue(controller.state.value.busy)
            control.input.send(RelayFrame.Binary(JSONObject(readback.toString(Charsets.UTF_8)).put("dir",
                org.json.JSONArray("""[{"n":"file.bin","t":3,"s":3}]""")).toString().toByteArray()))
            waitFor { !controller.state.value.busy }
            assertArrayEquals(byteArrayOf(123, 0, 42), destination.readBytes())
            assertEquals(UiText.resource(R.string.files_download_complete), controller.state.value.message)
        } finally { controller.close(); scope.cancel(); destination.delete() }
    }

    @Test fun rootQueueAndDuplicateMediaNamesDoNotCloseTheSession() = runBlocking {
        val control = Fake(RelayProtocol.AgentFiles)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val adapter = AndroidFilesConnection(control, scope) { error("No download") }
        val controller = FilesController(adapter, scope, InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            controller.connect(); listing(control, "", """[{"n":"Images","t":2}]""")
            waitFor { !controller.state.value.busy }
            val result = controller.uploadQueued(Uri.parse("content://synthetic/no-file"), "test.jpg", "")
            assertTrue(result is ru.papajon.meshcentralmobile.transfer.TransferOutcome.Failed)
            assertEquals(UiText.resource(R.string.phone_files_choose_category), (result as ru.papajon.meshcentralmobile.transfer.TransferOutcome.Failed).error)
            assertTrue(controller.state.value.connected)
            controller.open(controller.state.value.entries.single())
            listing(control, "Images", """[{"n":"same.jpg","t":3,"s":4,"d":1},{"n":"same.jpg","t":3,"s":8,"d":2}]""")
            waitFor { !controller.state.value.busy }
            assertEquals(2, controller.state.value.entries.size)
            for (entry in controller.state.value.entries) {
                assertFalse(controller.prepareDownload(entry))
                controller.propose(FileChange.Delete, entry)
            }
            assertNull(withTimeoutOrNull(100) { control.sent.receive() })
            assertTrue(controller.state.value.connected)
            assertNull(controller.state.value.confirmation)
        } finally { controller.close(); scope.cancel() }
    }

    @Test fun p5DisconnectMidDownloadReleasesReservationAndReportsPartialFile() = runBlocking {
        val control = Fake(RelayProtocol.AgentFiles); val transfer = Fake(RelayProtocol.AgentFileDownload)
        val uncaught = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> uncaught += e })
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val destination = File.createTempFile("phone-broken", ".bin", context.cacheDir)
        val controller = FilesController(AndroidFilesConnection(control, scope) { transfer }, scope, context)
        try {
            controller.connect(); listing(control, "", """[{"n":"Sdcard","t":2}]""")
            waitFor { !controller.state.value.busy }
            controller.open(controller.state.value.entries.single()); listing(control, "Sdcard", """[{"n":"test.bin","t":3,"s":6}]""")
            waitFor { !controller.state.value.busy }
            assertTrue(controller.prepareDownload(controller.state.value.entries.single()))
            controller.downloadChosen(Uri.fromFile(destination))
            listing(control, "Sdcard", """[{"n":"test.bin","t":3,"s":6}]""")
            transfer.input.send(RelayFrame.Binary(byteArrayOf(1, 2, 3)))
            waitFor { controller.state.value.transferred == 3L }
            control.close()
            waitFor { !controller.state.value.connected && !controller.state.value.busy }
            assertNull(controller.state.value.transferName)
            assertEquals(UiText.resource(R.string.files_partial), controller.state.value.message)
            assertTrue(uncaught.isEmpty())
        } finally { controller.close(); scope.cancel(); destination.delete() }
    }

    @Test fun androidDeleteWaitsForPhonePermissionResponseBeforeReadback() = runBlocking {
        val control = Fake(RelayProtocol.AgentFiles)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val adapter = AndroidFilesConnection(control, scope) { error("Unexpected download") }
        val controller = FilesController(adapter, scope, InstrumentationRegistry.getInstrumentation().targetContext)
        try {
            controller.connect(); listing(control, "", """[{"n":"Images","t":2}]""")
            waitFor { !controller.state.value.busy }
            controller.open(controller.state.value.entries.single())
            listing(control, "Images", """[{"n":"test.jpg","t":3,"s":3}]""")
            waitFor { !controller.state.value.busy }
            controller.propose(FileChange.Rename, controller.state.value.entries.single())
            delay(100); assertNull(controller.state.value.confirmation)
            controller.propose(FileChange.Delete, controller.state.value.entries.single())
            waitFor { controller.state.value.confirmation != null }
            controller.confirm("")
            val deletion = JSONObject(withTimeout(3000) { control.sent.receive() }.toString(Charsets.UTF_8))
            assertEquals("rm", deletion.getString("action")); assertTrue(deletion.get("reqid") is String)
            assertNull(withTimeoutOrNull(100) { control.sent.receive() })
            control.input.send(RelayFrame.Binary(JSONObject().put("action", "rm").put("reqid", deletion.getString("reqid"))
                .put("success", true).toString().toByteArray()))
            listing(control, "Images", "[]")
            waitFor { !controller.state.value.busy }
            assertEquals(UiText.resource(R.string.files_change_verified), controller.state.value.message)
        } finally { controller.close(); scope.cancel() }
    }

    private suspend fun listing(control: Fake, path: String, entries: String) {
        val request = JSONObject(withTimeout(3000) { control.sent.receive() }.toString(Charsets.UTF_8))
        assertEquals("ls", request.getString("action")); assertEquals(path, request.getString("path"))
        control.input.send(RelayFrame.Binary(request.put("dir", org.json.JSONArray(entries)).toString().toByteArray()))
    }
    private suspend fun waitFor(condition: () -> Boolean) = withTimeout(3000) { while (!condition()) delay(10) }
    private class Fake(override val protocol: RelayProtocol) : RelayConnection {
        override val state = MutableStateFlow(RelayStatus())
        val input = Channel<RelayFrame>(16)
        val sent = Channel<ByteArray>(16)
        override val incoming = input.receiveAsFlow()
        override fun connect() { state.value = RelayStatus(RelayPhase.Connected) }
        override fun sendText(value: String): Boolean = error("p5 must use binary")
        override fun sendBinary(value: ByteArray) = sent.trySend(value).isSuccess
        override fun close() { input.close(); state.value = RelayStatus(RelayPhase.Closed) }
    }
}
