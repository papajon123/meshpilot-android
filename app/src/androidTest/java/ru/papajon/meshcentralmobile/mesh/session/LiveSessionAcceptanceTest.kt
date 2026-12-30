package ru.papajon.meshcentralmobile.mesh.session

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import ru.papajon.meshcentralmobile.BuildConfig
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.MeshCentralClient
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.files.AgentFilesProtocol
import ru.papajon.meshcentralmobile.mesh.files.FilesController
import ru.papajon.meshcentralmobile.model.ProfileCatalog
import ru.papajon.meshcentralmobile.security.SecureVault
import ru.papajon.meshcentralmobile.transfer.TransferOutcome

/**
 * Explicit opt-in only: -e liveFixture http://10.0.2.2:19857/fixture.
 * Uses the isolated local Linux fixture, never an app-configured or production server.
 * Credentials live in the same profile-scoped vault namespace as the application.
 * file:// is only a ContentResolver stream fixture here; this does not test the SAF picker UI.
 */
class LiveSessionAcceptanceTest {
    private lateinit var context: Context
    private lateinit var fixture: Fixture
    private lateinit var scope: CoroutineScope
    private lateinit var vault: SecureVault
    private lateinit var client: MeshCentralClient
    private val localFiles = mutableListOf<File>()
    private val testDirectory = "$TEST_DIRECTORY/android-live-${UUID.randomUUID()}"
    private var remoteCleanup: Pair<RelayProtocol, String>? = null
    private val connections = mutableListOf<RelayConnection>()
    private val controllers = mutableListOf<FilesController>()
    private val owner = UUID.randomUUID().toString()
    private val disk by lazy {
        InstrumentationRegistry.getInstrumentation().context.assets.open("live_disk.py").bufferedReader().use { it.readText() }
    }
    private var terminal: LiveTerminal? = null
    private var probeRequired = false
    private var action = "terminal"
    private var moment = "setup"
    private var pause: LiveUploadGate.Pause? = null
    private var stage = "bootstrap"

    // No data class: avoid a generated toString containing fixture credentials.
    private class Fixture(json: JSONObject) {
        val serverUrl = json.getString("serverUrl")
        val username = json.getString("username")
        val password = json.getString("password")
        val agentNodeId = json.getString("agentNodeId")
        val sshNodeId = json.getString("sshNodeId")
        val sshUsername = json.getString("sshUsername")
        val sshPassword = json.getString("sshPassword")
        val directory = json.getString("testDirectory")
    }

    @Before fun setup() {
        val argument = InstrumentationRegistry.getArguments().getString("liveFixture")
        assumeTrue("Live fixture argument is absent or is not the isolated emulator fixture", argument == FIXTURE_URL)
        assumeTrue("Live fixture requires a debug build", BuildConfig.DEBUG)
        context = InstrumentationRegistry.getInstrumentation().targetContext
        safeRun {
            val http = OkHttpClient.Builder().connectTimeout(10, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS).followRedirects(false).build()
            try {
                http.newCall(Request.Builder().url(FIXTURE_URL).build()).execute().use { response ->
                    assertTrue("Fixture bootstrap was not ready", response.code == 200)
                    val body = requireNotNull(response.body)
                    assertTrue("Unexpected fixture response size", body.contentLength() in 1..16_384)
                    fixture = Fixture(JSONObject(body.string()))
                }
            } finally {
                http.connectionPool.evictAll()
                http.dispatcher.executorService.shutdown()
            }
            assertTrue("Fixture server is outside the isolated emulator endpoint", fixture.serverUrl == FIXTURE_SERVER)
            assertTrue("Fixture directory is outside the test directory", fixture.directory == TEST_DIRECTORY)
            assertTrue("Fixture device identifiers are invalid", fixture.agentNodeId.startsWith("node//") && fixture.sshNodeId.startsWith("node//"))
            // Separate test preferences preserve any credentials in the debug app's ordinary vault.
            val isolatedContext = object : ContextWrapper(context) {
                override fun getApplicationContext(): Context = this
                override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("live-fixture-$name", mode)
            }
            vault = SecureVault(isolatedContext, ProfileCatalog.DEFAULT_ID)
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            client = MeshCentralClient(vault, scope)
            client.setAllowSelfSignedCertificates(true)
            client.login(fixture.serverUrl, fixture.username, fixture.password)
            stage = "authenticated device snapshot"
            withTimeout(45_000) {
                client.clientState.first { state ->
                    state.socketConnected && !state.requiresSignIn && state.devicesCurrent &&
                        state.devices.any { it.nodeId == fixture.agentNodeId } &&
                        state.devices.any { it.nodeId == fixture.sshNodeId }
                }
            }
        }
    }

    @After fun cleanup() {
        if (::client.isInitialized) {
            try {
                controllers.forEach { it.close() }
                terminal?.close()
                terminal = null
                connections.forEach { it.close() }
                remoteCleanup?.let { (protocol, script) ->
                    safeRun {
                        stage = "remove fixture files and verify no leftovers"
                        action = "cleanup"
                        moment = "cleanup"
                        pause = null
                        runPython(protocol, script + "\ncleanup(root, owner, files, ${if (probeRequired) "True" else "False"})")
                        observe("directory", "removed")
                    }
                }
            } finally {
                terminal?.close()
                client.logout(clearStoredCredentials = false)
                client.close()
                vault.clearCredentials()
                scope.cancel()
                localFiles.forEach { it.delete() }
            }
        }
    }

    @Test fun agentTerminalExecutesUniqueMarker() = safeRun {
        stage = "Agent terminal marker"
        runPython(RelayProtocol.AgentTerminal, "pass")
    }

    @Test fun sshTerminalAuthenticatesWithoutSavingAndWaitsForShell() = safeRun {
        stage = "SSH terminal marker after shell output"
        runPython(RelayProtocol.SshTerminal, "pass")
    }

    @Test fun agentFilesBrowseUploadAndDownloadBytes() = safeRun {
        exerciseFiles(sftp = false)
    }

    @Test fun sftpMarkerEmptyExactBlockAndUploadReadback() = safeRun {
        exerciseFiles(sftp = true)
    }

    @Test fun agentPreservesOriginalDuringSeparateUploads() = safeRun {
        exerciseUploadSafety(RelayProtocol.AgentFiles, RelayProtocol.AgentTerminal)
    }

    @Test fun sftpPreservesOriginalDuringSeparateUploads() = safeRun {
        exerciseUploadSafety(RelayProtocol.SshFiles, RelayProtocol.SshTerminal)
    }

    private suspend fun exerciseUploadSafety(fileProtocol: RelayProtocol, terminal: RelayProtocol) {
        val originalName = "original.bin"
        val copyName = "complete.bin"
        val interruptions = listOf("cancel", "disconnect")
        val names = listOf(originalName, copyName) + interruptions.map { "$it.bin" }
        val paths = fixturePaths(names)
        val original = "original fixture contents\n".toByteArray()
        val payload = ByteArray(3 * AgentFilesProtocol.CHUNK_SIZE + 19) { (it % 251).toByte() }
        val source = File.createTempFile("live-copy-", ".bin", File(context.cacheDir, "updates").apply { mkdirs() })
        localFiles += source
        source.writeBytes(payload)
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.updates", source)

        stage = "$fileProtocol reserve upload safety directory"
        reserveDirectory(terminal, paths)
        stage = "$fileProtocol seed original"
        runPython(terminal, paths + "\nowned(root, owner)\nfiles[0].write_bytes(base64.b64decode('${base64(original)}'))")
        val originalCheck = "(files[0], 'original', ${original.size}, '${base64(sha256(original))}')"
        val copyCheck = "(files[1], 'complete', ${payload.size}, '${base64(sha256(payload))}')"
        val both = "$originalCheck, $copyCheck"
        action = "conflict"
        val gate = LiveUploadGate(create(fileProtocol))
        val files = openFiles(gate)
        assertTrue("Original missing from live listing", files.state.value.entries.any { it.name == originalName })
        stage = "$fileProtocol refuse occupied name on open connection"
        check(gate.state.value.phase == RelayPhase.Connected && files.state.value.connected)
        val conflict = withTimeout(45_000) { files.uploadQueued(uri, originalName, testDirectory) }
        assertTrue("Expected occupied name refusal", conflict == TransferOutcome.Failed(UiText.resource(R.string.files_exists)))
        assertTrue("Connection ended during conflict", gate.state.value.phase == RelayPhase.Connected && files.state.value.connected)
        verifyDisk(terminal, paths, originalCheck, "original")
        action = "copy"

        stage = "$fileProtocol verify distinct copy and original"
        val success = withTimeout(90_000) { files.uploadQueued(uri, copyName, testDirectory) }
        assertTrue("Separate copy did not pass readback", success == TransferOutcome.Success(payload.size.toLong()))
        verifyDisk(terminal, paths, both, "complete")

        for (operation in interruptions) {
            action = operation
            moment = "ack"
            val disconnect = operation == "disconnect"
            val current = LiveUploadGate.Pause("$operation.bin", fileProtocol)
            check(current.limit >= AgentFilesProtocol.CHUNK_SIZE && current.limit < payload.size)
            val index = names.indexOf(current.name)
            val partial = "$both, (files[$index], 'partial', ${current.limit}, None"
            pause = current
            gate.pause = current
            // The same shell just returned a verified command marker. No connection or login
            // is attempted inside the controller's 30-second idle timeout.
            stage = "$fileProtocol await acknowledged partial write"
            val result = withTimeout(55_000) {
                val upload = async { files.uploadQueued(uri, current.name, testDirectory) }
                try {
                    withTimeout(25_000) {
                        select<Unit> {
                            current.acknowledged.onAwait { }
                            upload.onAwait { error("Upload ended before pause") }
                        }
                    }
                    moment = "before"
                    stage = "$fileProtocol verify partial write on disk"
                    verifyDisk(terminal, paths, "$partial, False)", "partial")
                    check(current.withinDeadline() && current.sent == current.limit && !upload.isCompleted &&
                        files.state.value.busy && files.state.value.connected && gate.state.value.phase == RelayPhase.Connected)
                    moment = "interrupt"
                    if (disconnect) {
                        stage = "$fileProtocol disconnect during write"
                        gate.interrupt(current)
                    } else {
                        stage = "$fileProtocol cancel during write"
                        files.cancel()
                        withTimeout(4_000) { current.cancelSent.await() }
                        check(current.withinDeadline())
                    }
                    withTimeout(15_000) { upload.await() }
                } finally {
                    if (!upload.isCompleted) gate.close()
                }
            }
            gate.pause = null
            moment = "after"
            stage = "$fileProtocol inspect original and interrupted copy"
            verifyDisk(terminal, paths, "$partial, True)", "partial")
            if (disconnect) {
                val reason = if (fileProtocol == RelayProtocol.SshFiles) R.string.files_sftp_unverified else R.string.files_partial
                assertTrue("Expected interrupted transfer after relay closure",
                    gate.closedByTest && result == TransferOutcome.Failed(UiText.resource(reason)) && !files.state.value.connected)
            } else {
                assertTrue("Expected acknowledged cancellation on open connection",
                    result == TransferOutcome.Cancelled(partialRemote = true) && files.state.value.connected &&
                        files.state.value.message == UiText.resource(R.string.files_change_unverified))
            }
        }
    }

    private suspend fun verifyDisk(protocol: RelayProtocol, paths: String, checks: String, expected: String) {
        val record = requireNotNull(runPython(protocol, "$paths\nowned(root, owner)\nverify([$checks])"))
        val (target, reason, visible, prefix) = record.split(' ')
        observe(target, reason, visible, prefix)
        val absent = moment == "after" && reason == "absent" && visible == "none"
        val matched = reason == "ok" && (expected != "partial" ||
            (prefix == "match" && visible.toInt() in AgentFilesProtocol.CHUNK_SIZE..requireNotNull(pause).sent))
        assertTrue("Disk verification failed", target == expected && (matched || absent))
    }

    private fun observe(target: String, reason: String, visible: String = "none", prefix: String = "unknown") {
        val sent = pause?.sent ?: 0
        val phase = terminal?.phase ?: "idle"
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("meshpilotProbe", "$action $moment $target $reason $sent $visible $prefix $phase")
        })
    }

    private fun base64(data: ByteArray) = Base64.encodeToString(data, Base64.NO_WRAP)

    private suspend fun reserveDirectory(terminalProtocol: RelayProtocol, paths: String) {
        action = "reserve"
        // Register before sending mkdir. Teardown must also work if the shell loses its reply.
        remoteCleanup = terminalProtocol to paths
        runPython(terminalProtocol, paths + "\nreserve(root, owner)")
        action = "seed"
    }

    private suspend fun openFiles(connection: RelayConnection): FilesController {
        val fileProtocol = connection.protocol
        val files = FilesController(connection, scope, context).also { controllers += it }
        files.connect()
        if (fileProtocol == RelayProtocol.SshFiles) {
            stage = "SFTP authentication request"
            withTimeout(45_000) { files.state.first { it.authRequired } }
            files.authenticatePassword(fixture.sshUsername, fixture.sshPassword)
        }
        stage = "$fileProtocol initial directory"
        withTimeout(45_000) { files.state.first { it.connected && !it.busy } }
        files.browse(testDirectory)
        withTimeout(45_000) { files.state.first { it.connected && !it.busy && it.path == testDirectory } }
        return files
    }

    private suspend fun exerciseFiles(sftp: Boolean) {
        val terminalProtocol = if (sftp) RelayProtocol.SshTerminal else RelayProtocol.AgentTerminal
        val fileProtocol = if (sftp) RelayProtocol.SshFiles else RelayProtocol.AgentFiles
        val markerName = "маркер.txt"
        val emptyName = "empty.bin"
        val exactName = "exact.bin"
        val uploadName = "upload-юникод.bin"
        val probeName = "проверка-'\".txt"
        val names = listOf(markerName, emptyName, exactName, uploadName, probeName)
        val paths = fixturePaths(names)
        val markerBytes = "isolated Android fixture marker\n".toByteArray(Charsets.UTF_8)
        val marker64 = Base64.encodeToString(markerBytes, Base64.NO_WRAP)
        stage = "$fileProtocol reserve a private fixture directory"
        reserveDirectory(terminalProtocol, paths)
        stage = "$fileProtocol seed owned fixture files"
        runPython(terminalProtocol, paths + "\n" + """
            owned(root, owner)
            marker, empty, exact, upload, probe = files
            marker.write_bytes(base64.b64decode('$marker64'))
            empty.write_bytes(b'')
            exact.write_bytes(bytes((i % 256 for i in range(16380))))
            probe.touch(exist_ok=False)
        """.trimIndent())

        probeRequired = true
        val files = openFiles(create(fileProtocol))
        assertTrue("Owned marker missing from live directory response", files.state.value.entries.any { it.name == markerName })

        downloadAndCheck(files, markerName, markerBytes, "$fileProtocol marker download")
        if (sftp) {
            downloadAndCheck(files, emptyName, byteArrayOf(), "SFTP zero-byte download")
            downloadAndCheck(files, exactName, ByteArray(16_380) { (it % 256).toByte() }, "SFTP exact-block download")
        }

        stage = "$fileProtocol upload confirmation"
        val payload = ByteArray(3 * 16_380 + 19) { (it % 256).toByte() }.also { it[0] = '{'.code.toByte() }
        val source = localFile().apply { writeBytes(payload) }
        files.proposeUpload(Uri.fromFile(source))
        await { files.state.value.confirmation != null }
        files.confirm(uploadName)
        stage = "$fileProtocol upload and server verification"
        val success = R.string.files_sftp_upload_verified // Both adapters require verified SHA-256 readback.
        await {
            files.state.value.connected && !files.state.value.busy &&
                files.state.value.message == UiText.resource(success)
        }
        assertTrue("Uploaded file was not verified in the live directory", files.state.value.entries.any { it.name == uploadName && it.size == payload.size.toLong() })
        // Independently re-download and compare SHA-256 even after the SFTP controller's own readback.
        downloadAndCheck(files, uploadName, payload, "$fileProtocol independent upload readback")
    }

    // Transport paths as data. Android JSON can escape slashes, which Python literals preserve.
    private fun fixturePaths(names: List<String>): String {
        require(names.all { it.isNotBlank() && it !in setOf(".", "..") && '/' !in it && '\\' !in it })
        val json = JSONArray(names).toString()
        val encoded = Base64.encodeToString(json.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return """
            import base64, json, pathlib
            root = pathlib.Path('$testDirectory')
            owner = b'$owner'
            files = [root / p for p in json.loads(base64.b64decode('$encoded'))]
            if any(p.parent != root for p in files):
                raise ValueError()
        """.trimIndent()
    }

    private suspend fun downloadAndCheck(files: FilesController, name: String, expected: ByteArray, description: String) {
        stage = "$description refresh"
        // Reset the previous completion message before waiting for the next operation's completion.
        if (files.state.value.message != null) {
            files.refresh()
            await { files.state.value.connected && !files.state.value.busy && files.state.value.message == null }
        }
        stage = description
        val destination = localFile()
        files.download("$testDirectory/$name", name, Uri.fromFile(destination))
        await {
            files.state.value.connected && !files.state.value.busy &&
                files.state.value.message == UiText.resource(R.string.files_download_complete)
        }
        assertTrue("Downloaded fixture byte count differs", destination.length() == expected.size.toLong())
        assertTrue("Downloaded fixture SHA-256 differs", MessageDigest.isEqual(sha256(expected), sha256(destination.readBytes())))
    }

    private fun create(protocol: RelayProtocol): RelayConnection {
        val nodeId = if (protocol == RelayProtocol.SshFiles || protocol == RelayProtocol.SshTerminal) fixture.sshNodeId else fixture.agentNodeId
        val device: MeshDevice = client.clientState.value.devices.single { it.nodeId == nodeId }
        return client.createRelayConnection(device, protocol, JSONObject().put("cols", 80).put("rows", 24)).also { connections += it }
    }

    private suspend fun runPython(protocol: RelayProtocol, script: String): String? {
        val shell = terminal ?: LiveTerminal(create(protocol), scope).also {
            terminal = it
            it.prepare(fixture.sshUsername, fixture.sshPassword)
        }
        val command = if (script == "pass") script else "$disk\n$script"
        return shell.run(command, if (moment == "before") 10_000 else 15_000)
    }

    private suspend fun await(predicate: () -> Boolean) {
        withTimeout(45_000) { while (!predicate()) delay(20) }
    }
    private fun localFile() = File.createTempFile("android-live-", ".bin", context.cacheDir).also { localFiles += it }
    private fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
    private fun safeRun(block: suspend () -> Unit) = runBlocking {
        try { block() }
        catch (failure: Exception) {
            val reason = when (failure) {
                is TimeoutCancellationException -> "timeout"
                is LiveTerminal.CommandFailed -> "command"
                is kotlinx.coroutines.channels.ClosedReceiveChannelException -> "closed"
                else -> "failed"
            }
            val target = when {
                terminal?.phase != "ready" -> "terminal"
                moment == "cleanup" -> "directory"
                else -> "controller"
            }
            if (terminal != null) observe(target, reason)
            throw AssertionError("Live fixture step failed: $stage ($reason)")
        }
    }

    companion object {
        private const val FIXTURE_URL = "http://10.0.2.2:19857/fixture"
        private const val FIXTURE_SERVER = "https://10.0.2.2:19856"
        private const val TEST_DIRECTORY = "/tmp/mesh-fixture"
    }
}
