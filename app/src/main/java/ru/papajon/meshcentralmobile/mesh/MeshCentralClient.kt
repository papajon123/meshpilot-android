package ru.papajon.meshcentralmobile.mesh

import ru.papajon.meshcentralmobile.json.optText
import ru.papajon.meshcentralmobile.forward.canForwardPorts

import android.util.Log
import android.os.SystemClock
import androidx.annotation.StringRes
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONObject
import ru.papajon.meshcentralmobile.BuildConfig
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.input.NativeRemoteInputSink
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.AuthCookie
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.ClipMessage
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.Close
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.Meshes
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.NodeUpdated
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.Nodes
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.RoutingResult
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.ServerInfo
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.UserInfo
import ru.papajon.meshcentralmobile.mesh.amt.AmtAccess
import ru.papajon.meshcentralmobile.mesh.amt.AmtAccessLoss
import ru.papajon.meshcentralmobile.mesh.amt.AmtAccessState
import ru.papajon.meshcentralmobile.mesh.amt.AmtConnectionRights
import ru.papajon.meshcentralmobile.mesh.amt.AmtEventCoverage
import ru.papajon.meshcentralmobile.mesh.amt.AmtDesktopSession
import ru.papajon.meshcentralmobile.mesh.amt.AmtRightsEvent
import ru.papajon.meshcentralmobile.mesh.amt.AmtProofOutcome
import ru.papajon.meshcentralmobile.mesh.amt.AmtSignInPrompt
import ru.papajon.meshcentralmobile.mesh.amt.AmtSignInResult
import ru.papajon.meshcentralmobile.mesh.amt.amtAddressedDevice
import ru.papajon.meshcentralmobile.mesh.amt.amtMeshes
import ru.papajon.meshcentralmobile.mesh.amt.amtNode
import ru.papajon.meshcentralmobile.mesh.amt.readAmtSignedInSnapshot
import ru.papajon.meshcentralmobile.mesh.chat.ChatController
import ru.papajon.meshcentralmobile.mesh.chat.ChatPhase
import ru.papajon.meshcentralmobile.mesh.chat.ChatRelayAuthorization
import ru.papajon.meshcentralmobile.mesh.chat.readChatRelayAuthorization
import ru.papajon.meshcentralmobile.model.ConnectionState
import ru.papajon.meshcentralmobile.security.SecureVault
import ru.papajon.meshcentralmobile.security.CredentialOperation
import ru.papajon.meshcentralmobile.security.RememberedDeviceTrust
import ru.papajon.meshcentralmobile.mesh.session.ManagedRelayConnection
import ru.papajon.meshcentralmobile.mesh.session.RelayConnection
import ru.papajon.meshcentralmobile.mesh.session.RelayCredentials
import ru.papajon.meshcentralmobile.mesh.session.RelayProtocol
import ru.papajon.meshcentralmobile.mesh.session.SessionAvailability
import ru.papajon.meshcentralmobile.mesh.tls.ServerCertificateFailure
import ru.papajon.meshcentralmobile.mesh.tls.ServerTls
import ru.papajon.meshcentralmobile.mesh.tls.serverCertificateFailure

/**
 * MeshCentral control channel (`/control.ashx`) plus the desktop relay it drives.
 *
 * Authentication uses the `x-meshauth` HTTP header, the same mechanism MeshCtrl uses:
 * `base64(user),base64(password)[,base64(2fa)]` (MeshCentral 1.2.5 `webserver.js:9165`).
 * The regular `POST /login` form flow is not used, which keeps the session independent of a
 * browser cookie jar and gives precise `{action:'close', cause, msg}` failure reporting.
 */
class MeshCentralClient(
    private val secureVault: SecureVault,
    private val scope: CoroutineScope,
    private val singleAttempt: Boolean = false,
    private val chatCookieElapsedMillis: () -> Long = SystemClock::elapsedRealtime,
    private val requestUserConsent: () -> Boolean = { false },
) : Closeable, NativeRemoteInputSink {
    private val cookieJar = MeshCookieJar()
    private class ControlCookieScope(val serverUrl: String, val username: String, val isolated: Boolean)
    private var baseUrl: HttpUrl? = null
    private var pinnedSpkiSha256: String? = null
    private var expectedSpkiSha256: String? = null
    val backgroundAccessRejected: Boolean get() = authRejected || certificateRejected
    val configuredServerAddress: String? get() = baseUrl?.toString()
    internal val canRestoreSignIn: Boolean get() = sessionUsername == null && !certificateRejected
    private var allowSelfSignedCertificates = false
    @Volatile private var certificateRejected = false
    private val transportSockets = ConcurrentHashMap.newKeySet<WebSocket>()
    private class TlsTransport(val client: OkHttpClient, val rememberedTrust: RememberedDeviceTrust?)
    @Volatile private var tlsTransport = createTlsTransport()
    private val okHttpClient: OkHttpClient get() = tlsTransport.client

    private fun createTlsTransport(): TlsTransport {
        val trust = when {
            baseUrl == null -> null
            baseUrl?.isHttps == false -> if (BuildConfig.DEBUG) RememberedDeviceTrust.DebugHttp else null
            pinnedSpkiSha256 != null -> RememberedDeviceTrust.Pinned(requireNotNull(pinnedSpkiSha256))
            BuildConfig.DEBUG && allowSelfSignedCertificates -> null // A bypass is never platform trust.
            else -> RememberedDeviceTrust.Platform
        }
        return TlsTransport(createHttpClient(), trust)
    }

    private fun createHttpClient(): OkHttpClient = OkHttpClient.Builder()
        .cookieJar(cookieJar)
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        // x-meshauth is a custom credential header: never forward it to a redirect target.
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(!singleAttempt)
        .apply { ServerTls(baseUrl, pinnedSpkiSha256, BuildConfig.DEBUG && allowSelfSignedCertificates, expectedSpkiSha256 = expectedSpkiSha256).applyTo(this) }
        .build()

    /** Desktop and all tool/file relays resolve the current immutable TLS policy at connect time. */
    private val socketFactory = object : WebSocket.Factory {
        override fun newWebSocket(request: Request, listener: WebSocketListener): WebSocket {
            val transport = tlsTransport
            val identity = request.tag(ControlCookieScope::class.java)
            // A queued request retains its own identity even if the user switches accounts before
            // OkHttp asks for cookies. Relays have no control identity tag and use the ordinary jar.
            val requestTransport = transportFor(request, transport.client) {
                val controlCookies = if (identity?.isolated == true) MeshCookieJar() else cookieJar
                if (identity == null) transport.client else transport.client.newBuilder()
                .cookieJar(controlCookies.forControlRequest { url ->
                    secureVault.rememberedDevice.cookieForRequest(identity.serverUrl, identity.username, url,
                        BuildConfig.DEBUG, transport.rememberedTrust)
                }).build()
            }
            val socket = requestTransport.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) = listener.onOpen(webSocket, response)
                override fun onMessage(webSocket: WebSocket, text: String) = listener.onMessage(webSocket, text)
                override fun onMessage(webSocket: WebSocket, bytes: ByteString) = listener.onMessage(webSocket, bytes)
                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = listener.onClosing(webSocket, code, reason)
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    transportSockets.remove(webSocket)
                    listener.onClosed(webSocket, code, reason)
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    transportSockets.remove(webSocket)
                    listener.onFailure(webSocket, t, response)
                }
            })
            transportSockets.add(socket)
            return socket
        }
    }
    private var controlSocket: WebSocket? = null
    @Volatile private var controlConnected = false
    private val controlRetry = ConnectionRetryPolicy()
    private var networkAvailable = true
    private var networkLossPending = false
    private var waitingForNetwork = false
    private var controlReconnectJob: Job? = null
    private data class ControlHandoffCheck(val socket: WebSocket, val tag: String, val deadline: Job)
    private var controlHandoffCheck: ControlHandoffCheck? = null
    private var handoffSerial = 0L
    private var authCookieJob: Job? = null
    private var manualClose = false
    @Volatile private var authRejected = false
    @Volatile private var appForeground = true
    @Volatile private var pendingDesktopResume = false

    private var sessionUsername: String? = null
    private var sessionPassword: String? = null
    private var sessionToken: String? = null
    private var sessionCredentialRecord: SecureVault.CredentialRecord? = null
    @Volatile private var sessionLoginKey: String? = null
    private class SignInPreparation(
        val job: Job, val operation: CredentialOperation, val source: CredentialOperation?,
        val saved: SecureVault.CredentialRecord?,
    ) {
        var accessKey: SecureVault.LoginKeySnapshot? = null
    }
    private var signInPreparation: SignInPreparation? = null
    private var profileCredentialOperation: CredentialOperation? = null
    private var allowsAutomaticSignIn: () -> Boolean = { true }
    private var explicitSignInChallenge: () -> String? = { null }
    private var signInWasExplicit = false
    private var explicitAttemptPending = false
    private var sessionCredentialOperation = CredentialOperation()
    private var rememberDeviceRequested = false
    private var awaitingRememberCookie = false
    private val rememberedDeviceRevision = AtomicLong()
    private val rememberedDeviceMonitor = Any()
    private var rememberCookieDays = 30
    @Volatile private var authCookie: String? = null
    @Volatile private var relayCookie: String? = null
    private val sessionGeneration = AtomicLong()
    private val additionalRelays = ConcurrentHashMap.newKeySet<ManagedRelayConnection>()
    private val chatIdentityGeneration = AtomicLong()
    private class ChatRelayCookie(val value: String, val receivedAt: Long, val isolated: Boolean)
    private var chatNetworkRevision = 0L
    private var chatControlNetworkRevision = -1L
    private var chatRelayCookie: ChatRelayCookie? = null
    private val rejectedChatCookies = mutableSetOf<String>()
    private var chatCookieRefresh: Job? = null
    private var chatSignInRejection: Close? = null
    private val chats = ConcurrentHashMap.newKeySet<ru.papajon.meshcentralmobile.mesh.chat.ChatController>()
    private val chatDeviceIds = ConcurrentHashMap<ru.papajon.meshcentralmobile.mesh.chat.ChatController, String>()
    private val _controlFailures = kotlinx.coroutines.flow.MutableSharedFlow<ru.papajon.meshcentralmobile.mesh.control.ControlRequestFailure>(extraBufferCapacity = 64)
    val controlFailures: kotlinx.coroutines.flow.SharedFlow<ru.papajon.meshcentralmobile.mesh.control.ControlRequestFailure> = _controlFailures
    private val controlRequests = ru.papajon.meshcentralmobile.mesh.control.ControlRequestBroker(
        onLateFailure = { _controlFailures.tryEmit(it) }, send = ::sendControlJson)
    private val taskToolsBroker = ru.papajon.meshcentralmobile.management.tasks.TaskToolsBroker(send = ::sendControlJson)

    fun taskTools(nodeId: String): ru.papajon.meshcentralmobile.management.tasks.TaskToolsTransport =
        object : ru.papajon.meshcentralmobile.management.tasks.TaskToolsTransport {
            override val device get() = clientState.value.devices.firstOrNull { it.nodeId == nodeId }
            override val current get() = controlConnected && clientState.value.socketConnected && clientState.value.devicesCurrent
            override val features2 get() = clientState.value.serverCapabilities.features2
            override val generation get() = taskToolsBroker.generation(nodeId)
            override suspend fun read(type: String, pid: Long?, timeoutMillis: Long): JSONObject {
                val target = requireNotNull(device)
                check(ru.papajon.meshcentralmobile.management.tasks.TaskToolsProtocol.canRead(target, current))
                val command = JSONObject().put("action", "msg").put("type", type).put("nodeid", nodeId)
                if (pid != null) command.put("pid", pid)
                return taskToolsBroker.request(command, timeoutMillis)
            }
            override suspend fun serviceDetails(name: String): JSONObject {
                check(ru.papajon.meshcentralmobile.management.tasks.TaskToolsProtocol.canRead(requireNotNull(device), current))
                return taskToolsBroker.request(JSONObject().put("action", "msg").put("type", "service").put("nodeid", nodeId).put("serviceName", name))
            }
            override fun kill(process: ru.papajon.meshcentralmobile.management.tasks.AgentProcess, confirmed: Boolean): Boolean {
                if (!taskToolsBroker.certain(nodeId, "ps")) throw ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("uncertain_reply")
                return sendControlJson(ru.papajon.meshcentralmobile.management.tasks.TaskToolsProtocol.kill(requireNotNull(device), current, process, confirmed, features2))
            }
            override fun service(service: ru.papajon.meshcentralmobile.management.tasks.AgentService,
                action: ru.papajon.meshcentralmobile.management.tasks.TaskServiceAction, confirmed: Boolean): Boolean {
                if (!taskToolsBroker.certain(nodeId, "services")) throw ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("uncertain_reply")
                return sendControlJson(ru.papajon.meshcentralmobile.management.tasks.TaskToolsProtocol.service(requireNotNull(device), current, service, action, confirmed, features2))
            }
        }
    private val eventRefresh = ru.papajon.meshcentralmobile.mesh.control.CoalescingRefresh(scope) {
        requestControl(MeshControlMessages.meshes(), "meshes")
        if (!nodesTimedOut) {
            requestNodes(silent = true)
            kotlinx.coroutines.withTimeout(15_000) {
                while (synchronized(phoneInfoLock) { nodesPager.pending || nodesExternalBusy || deferredNodes != null }) delay(20)
            }
        }
    }
    internal val eventSnapshotRefreshCount: Int get() = eventRefresh.executions
    internal val eventSnapshotRefreshIdle: Boolean get() = eventRefresh.idle
    private val phoneInfoRevision = AtomicLong()
    private val phoneInfoRequests = ConcurrentHashMap<String, Long>()
    private val phoneInfoLock = Any()

    suspend fun requestControl(
        command: JSONObject,
        responseAction: String,
        nodeId: String? = null,
        timeoutMillis: Long = 15_000,
        isolatedSnapshot: Boolean = false,
    ): JSONObject {
        if (!controlConnected || _clientState.value.userId == null) {
            throw ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("not_authenticated")
        }
        val phoneInfo = responseAction == "getsysinfo" && nodeId != null &&
            _clientState.value.devices.any { it.nodeId == nodeId && it.isAndroidAgent }
        val revision = synchronized(phoneInfoLock) {
            if (phoneInfo) phoneInfoRevision.incrementAndGet().also { phoneInfoRequests[nodeId!!] = it } else 0L
        }
        val generation = sessionGeneration.get()
        val meshRead = if (responseAction == "meshes" && !isolatedSnapshot) synchronized(phoneInfoLock) {
            observedAmtTarget()?.let { AmtBrowserRead("", it, it.revision) }
        } else null
        val reply = if (command.optString("action") == "nodes") {
            requestNodesControl(command, timeoutMillis, isolatedSnapshot)
        } else controlRequests.request(command, responseAction, nodeId, timeoutMillis, isolatedSnapshot)
        synchronized(phoneInfoLock) {
            if (generation == sessionGeneration.get()) observeAmtMeshes(meshRead, reply)
            if (phoneInfo && controlConnected && generation == sessionGeneration.get() && phoneInfoRequests[nodeId] == revision) {
                updatePhoneInput(nodeId!!, PhoneRemoteInput.fromSystemInfo(reply))
            }
        }
        return reply
    }

    private fun sendAmtObservedMeshes() = synchronized(phoneInfoLock) {
        val id = "android-amt-mesh-list-${++amtMeshSerial}"
        if (sendControlJson(MeshControlMessages.meshes().put("tag", id))) {
            observedAmtTarget()?.let { amtMeshReads[id] = AmtBrowserRead(id, it, it.revision) }
            while (amtMeshReads.size > 8) amtMeshReads.remove(amtMeshReads.keys.first())
        }
    }

    private fun observeAmtMeshes(read: AmtBrowserRead?, frame: JSONObject) {
        val tag = frame.optText("tag")
        if (read == null || read.target !== observedAmtTarget() || read.target.revision != read.revision ||
            tag.isBlank() || frame.optText("responseid").let { it.isNotBlank() && it != tag }) return
        read.target.observeMeshes(frame.amtMeshes())
        amtEvidenceChanged(read.target, read.revision)
    }

    suspend fun createDeviceInvitation(groupId: String, hours: Int): ru.papajon.meshcentralmobile.management.DeviceInvitation {
        val state = _clientState.value
        val group = state.groups.first { it.id == groupId }
        val server = requireNotNull(baseUrl)
        val started = System.currentTimeMillis()
        val command = ru.papajon.meshcentralmobile.management.DeviceAdmin.invite(group, state, hours)
        val reply = requestControl(command, "createInviteLink")
        return ru.papajon.meshcentralmobile.management.DeviceAdmin.parseInvite(reply, groupId, hours, server, started, secureVault.getLoginKey(server.toString()), state.serverCapabilities)
    }

    private fun adminDevice(nodeId: String) = _clientState.value.devices.first { it.nodeId == nodeId }
    private fun adminCurrent() = _clientState.value.socketConnected && _clientState.value.devicesCurrent

    suspend fun editDevice(nodeId: String, name: String, description: String, tags: String, original: MeshDevice = adminDevice(nodeId)) {
        val command = ru.papajon.meshcentralmobile.management.DeviceAdmin.edit(adminDevice(nodeId), adminCurrent(), name, description, tags, true, original)
        if (command.length() == 2) return
        ru.papajon.meshcentralmobile.management.DeviceAdmin.requireSuccess(requestControl(command, "changedevice", nodeId))
        verifyAdminDevice(nodeId) { ru.papajon.meshcentralmobile.management.DeviceAdmin.editMatches(command, it) }
    }

    suspend fun moveDevice(nodeId: String, groupId: String) {
        val group = _clientState.value.groups.first { it.id == groupId }
        val device = adminDevice(nodeId)
        val source = _clientState.value.groups.firstOrNull { it.id == device.meshId }
        val command = ru.papajon.meshcentralmobile.management.DeviceAdmin.move(device, source, group, adminCurrent(), true)
        ru.papajon.meshcentralmobile.management.DeviceAdmin.requireSuccess(requestControl(command, "changeDeviceMesh", nodeId))
        verifyAdminDevice(nodeId) { it.meshId == groupId }
    }

    private suspend fun verifyAdminDevice(nodeId: String, matches: (MeshDevice) -> Boolean) {
        val observed = resolveDevice(nodeId, refresh = true)
        if (observed != null && matches(observed)) return
        error("Change not observed")
    }

    suspend fun readDeviceNotes(nodeId: String): String {
        require(adminCurrent())
        adminDevice(nodeId)
        return ru.papajon.meshcentralmobile.management.DeviceAdmin.parseNotes(
            requestControl(ru.papajon.meshcentralmobile.management.DeviceAdmin.readNotes(nodeId), "getNotes", nodeId), nodeId)
    }

    suspend fun saveDeviceNotes(nodeId: String, notes: String) {
        val command = ru.papajon.meshcentralmobile.management.DeviceAdmin.notes(adminDevice(nodeId), adminCurrent(), notes, true)
        check(sendControlJson(command))
        repeat(5) {
            kotlinx.coroutines.delay(200)
            if (readDeviceNotes(nodeId) == notes) return
        }
        error("Notes not observed")
    }

    private fun updatePhoneInput(nodeId: String, capability: PhoneRemoteInput) {
        _clientState.update { state -> state.copy(devices = state.devices.map {
            if (it.nodeId == nodeId && it.isAndroidAgent) it.copy(remoteInput = capability) else it
        }) }
        syncPhoneDesktop()
    }

    private fun refreshPhoneInput(nodeId: String) {
        if (!_clientState.value.devices.any { it.nodeId == nodeId && it.isAndroidAgent }) return
        synchronized(phoneInfoLock) {
            phoneInfoRequests[nodeId] = phoneInfoRevision.incrementAndGet()
            updatePhoneInput(nodeId, PhoneRemoteInput.Unknown)
        }
        scope.launch {
            try {
                requestControl(JSONObject().put("action", "getsysinfo").put("nodeid", nodeId), "getsysinfo", nodeId)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                // Unknown stays view-only. Never infer support from a version or cached UI.
                ru.papajon.meshcentralmobile.model.FailureLog.record(TAG, "Phone input capability query", failure)
            }
        }
    }

    private fun syncPhoneDesktop() {
        val target = desktopState.value.device?.takeIf { it.isAndroidAgent } ?: return
        val state = _clientState.value
        relay.updatePhoneDevice(state.devices.firstOrNull { it.nodeId == target.nodeId }
            ?.takeIf { controlConnected && state.devicesCurrent })
    }

    private var clipboardRequest: ClipboardRequest? = null

    /** No server acknowledgement exists for uninstallagent in 1.3.1. Never imply completion. */
    fun requestAgentUninstall(nodeId: String, typedName: String): Boolean {
        val state = _clientState.value
        val target = state.devices.firstOrNull { it.nodeId == nodeId } ?: return false
        if (!controlConnected || state.userId == null || state.requiresSignIn) return false
        val command = ru.papajon.meshcentralmobile.management.DeviceRemovalCommand.create(
            target, state.socketConnected && state.devicesCurrent,
            ru.papajon.meshcentralmobile.management.DeviceRemovalAction.UninstallAgent, true, typedName)
        return sendControlJson(command)
    }

    /** Queue one audited phone command. True means sent locally, never executed remotely. */
    fun sendPhoneCommand(nodeId: String, request: PhoneRequest): Boolean {
        val state = _clientState.value
        val target = state.devices.firstOrNull { it.nodeId == nodeId } ?: return false
        if (!controlConnected || state.requiresSignIn || state.userId == null ||
            !PhoneCommands.canSend(target, state.devicesCurrent, request.action)) return false
        return sendControlJson(PhoneCommands.message(nodeId, request))
    }
    private var clipboardTimeoutJob: Job? = null

    /** One desktop slot: the Mesh Agent relay and the Intel AMT session take turns writing it. */
    private val sharedDesktopState = MutableStateFlow(RemoteDesktopState())

    private val relay = MeshDesktopRelay(
        okHttpClient = socketFactory,
        scope = scope,
        _desktopState = sharedDesktopState,
        sendControlMessage = ::sendControlJson,
        onCertificateFailure = ::reportRelayCertificateFailure,
        phoneInputAllowed = { device ->
            val state = _clientState.value
            controlConnected && state.devicesCurrent && !state.requiresSignIn &&
                state.devices.firstOrNull { it.nodeId == device.nodeId }?.phoneInputAllowed == true
        },
    )

    private val amtDesktop = AmtDesktopSession(
        socketFactory = socketFactory,
        state = sharedDesktopState,
        authCookie = { amtAuthCookie },
        onCertificateFailure = ::reportRelayCertificateFailure,
    )
    // Access evidence and check jobs share the control read lock. The relay uses only its local
    // decision under its own lock, so input, frame publication and policy changes cannot interleave.
    private var amtAccess: AmtAccessState? = null
    private var amtConnection = AmtConnectionRights()
    private var amtEventCoverage: AmtEventCoverage = AmtEventCoverage.Unknown
    private var amtEventCoveragePending = false
    private var currentNodesLimit: Int? = null
    @Volatile private var amtAuthCookie: String? = null
    private var amtCheck: Job? = null
    private var amtRound: Job? = null
    private var amtRoundTicket: AmtReadTicket? = null
    private data class AmtBrowserRead(val id: String, val target: AmtAccessState, val revision: Long)
    private var amtBrowserRead: AmtBrowserRead? = null
    private val amtMeshReads = linkedMapOf<String, AmtBrowserRead>()
    private var amtMeshSerial = 0L
    private val _amtSignInPrompt = MutableStateFlow<AmtSignInPrompt?>(null)
    val amtSignInPrompt: StateFlow<AmtSignInPrompt?> = _amtSignInPrompt
    private val _amtSignInResult = MutableStateFlow<AmtSignInResult?>(null)
    val amtSignInResult: StateFlow<AmtSignInResult?> = _amtSignInResult
    private var amtPromptTarget: AmtAccessState? = null
    private var amtUserSignIn: Job? = null
    private data class AmtEntry(val target: AmtAccessState, val generation: Long, val revision: Long, val expiresAt: Long)
    private var amtEntry: AmtEntry? = null

    /** Intel AMT sessions that ended for good; the workspace releases their desktop slot. */
    val amtFailures: kotlinx.coroutines.flow.SharedFlow<ru.papajon.meshcentralmobile.mesh.amt.AmtSessionFailure> get() = amtDesktop.failures

    /** Intel AMT owns the desktop slot; input and session controls go to it instead of the agent relay. */
    private val amtOwnsDesktop: Boolean get() = amtDesktop.active

    private val _clientState = MutableStateFlow(MeshClientState())
    private val nodesPager = NodesPager()
    private var nodesTimeout: Job? = null
    private var nodesRefreshJob: Job? = null
    private val membershipChecks = MembershipChecks()
    private var membershipWorker: Job? = null
    private val deviceReadRevisions = DeviceReadRevisions()
    internal val pendingMembershipChecks get() = membershipChecks.size
    internal val trackedDeviceReads get() = deviceReadRevisions.size
    private var deviceListPollJob: Job? = null
    private val nodesControlMutex = kotlinx.coroutines.sync.Mutex()
    private var nodesExternalBusy = false
    private data class DeferredNodes(val filter: String, val collect: Boolean, val skip: Int, val ids: Set<String>? = null) {
        val query get() = DeviceListQuery(filter, collect, ids)
    }
    private var deferredNodes: DeferredNodes? = null
    private var requestedNodes: DeferredNodes? = null
    // A reply from a page sent before a late callback cannot prove the browser's event scope.
    private var browserCoverageRevision = 0L
    private var browserCoverageRequestRevision = 0L
    private var browserCoverageNeedsRepair = false
    private var addressedCoverageRequestRevision = 0L
    private val nodesWatchdog = NodesWatchdog()
    private val nodesTimedOut get() = nodesWatchdog.timedOut
    private var deviceListVisible = false
    private var nodesSubscriptionDirty = false
    private var selectedDeviceId: String? = null
    private var selectionLookupJob: Job? = null

    fun selectDevice(nodeId: String?) {
        selectedDeviceId = nodeId
        selectionLookupJob?.cancel()
        selectionLookupJob = if (nodeId == null) null else scope.launch {
            clientState.first { it.socketConnected && it.devicesCurrent && it.userId != null }
            try { resolveDevice(nodeId) }
            catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
            catch (failure: Exception) {
                // Card shows the missing state; the retained-device refresh can retry.
                ru.papajon.meshcentralmobile.model.FailureLog.record(TAG, "Selected device lookup", failure)
            }
        }
    }

    /** Addressed reads never replace list membership or change its query/offset. */
    suspend fun resolveDevice(nodeId: String, refresh: Boolean = false, timeoutMillis: Long = 15_000): MeshDevice? {
        val state = clientState.value
        if (!state.socketConnected || !state.devicesCurrent || state.userId == null) return null
        if (!refresh) state.devices.firstOrNull { it.nodeId == nodeId }?.let { return it }
        val generation = sessionGeneration.get()
        val revision = synchronized(phoneInfoLock) { deviceReadRevisions.begin(nodeId) }
        _clientState.update { it.copy(resolvingDeviceIds = it.resolvingDeviceIds + nodeId) }
        try {
            readAddressedDevice(nodeId, "", timeoutMillis) { device ->
                if (!controlConnected || generation != sessionGeneration.get())
                    throw ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("disconnected")
                if (!revision.invalidated) {
                    if (device == null) handleNodeEvent(MeshNodeEvent.NodeRemoved(nodeId))
                    else upsertDevice(device, addressed = true)
                }
            }
            return clientState.value.devices.firstOrNull { it.nodeId == nodeId }
        } finally {
            synchronized(phoneInfoLock) { deviceReadRevisions.end(revision) }
            if (generation == sessionGeneration.get()) _clientState.update { it.copy(resolvingDeviceIds = it.resolvingDeviceIds - nodeId) }
        }
    }

    /** MeshCentral also returns [] for a DB error: confirm absence with a second spaced read. */
    private suspend fun readAddressedDevice(nodeId: String, filter: String, timeoutMillis: Long = 15_000,
        stillWanted: () -> Boolean = { true }, onResult: (MeshDevice?) -> Unit) = kotlinx.coroutines.withTimeout(timeoutMillis) {
        val generation=sessionGeneration.get()
        repeat(2) { attempt ->
            var empty = false
            requestNodesControl(MeshControlMessages.nodes().put("id",nodeId).put("skip",0).put("filter",filter),
                timeoutMillis, isolatedSnapshot = true, expectedGeneration=generation, stillWanted = stillWanted) { frame ->
                val parsed = MeshControlParser.parse(frame) as? Nodes
                    ?: throw ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("invalid_nodes")
                if (parsed.result != null && !parsed.result.equals("ok",true))
                    throw ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("server_rejected")
                val device = parsed.devices.firstOrNull { it.nodeId == nodeId }
                empty = device == null
                if (device != null || attempt == 1) onResult(device)
            }
            if (!empty) return@withTimeout
            if (attempt == 0) delay(1_000)
        }
    }

    private fun retainedDeviceIds(): Set<String> = additionalRelays.map { it.nodeId }.toSet() +
        chatDeviceIds.values + listOfNotNull(selectedDeviceId, desktopState.value.device?.nodeId)
    fun setDeviceBrowserFilter(filter: DeviceBrowserFilter) { _clientState.update { it.copy(deviceBrowserFilter = filter) } }
    fun setDeviceBrowserSearch(query: String) { _clientState.update { it.copy(deviceBrowserSearch = query) } }
    internal val deviceBrowserSkip: Int get() = synchronized(phoneInfoLock) {
        requestedNodes?.skip ?: _clientState.value.devicePage.skip
    }
    fun restoreDeviceBrowser(filter: DeviceBrowserFilter, search: String?, query: DeviceListQuery, skip: Int) {
        _clientState.update { it.copy(deviceBrowserFilter=filter,deviceBrowserSearch=search) }
        val normalized=query.normalized()
        if (controlConnected) requestNodes(normalized.filter,normalized.collect,skip,ids=normalized.ids)
        else {
            requestedNodes=DeferredNodes(normalized.filter,normalized.collect,skip.coerceAtLeast(0),normalized.ids)
            _clientState.update { it.copy(deviceQuery=normalized) }
        }
    }
    private var externalNodes: PendingNodesRead? = null
    private var externalNodesRestoreEvents = false
    private var externalAmtObservation: AmtBrowserRead? = null
    private var externalEventsResponseId: String? = null
    private var externalNodesSerial = 0L

    /** Inspector verification shares the socket's paging state, so it must join the same queue. */
    private suspend fun requestNodesControl(command: JSONObject, timeout: Long, isolatedSnapshot: Boolean = false,
        expectedGeneration: Long = sessionGeneration.get(),
        stillWanted: () -> Boolean = { true }, restoreGlobalEvents: Boolean = false,
        onReply: (JSONObject) -> Unit = {}): JSONObject = kotlinx.coroutines.withTimeout(timeout) {
        val generation = expectedGeneration
        val owner = coroutineContext[Job]
        nodesControlMutex.lock()
        var claimed = false
        var sent: PendingNodesRead? = null
        try {
            run {
                while (synchronized(phoneInfoLock) { nodesExternalBusy }) delay(20)
                synchronized(phoneInfoLock) {
                    if (generation != sessionGeneration.get()) throw ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("disconnected")
                    if (!stillWanted()) throw kotlinx.coroutines.CancellationException("superseded_nodes_read")
                    nodesExternalBusy = true; claimed = true
                }
                while (synchronized(phoneInfoLock) { nodesPager.pending }) delay(20)
                val pending = synchronized(phoneInfoLock) {
                    if (!controlConnected || generation != sessionGeneration.get()) throw ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("disconnected")
                    if (!stillWanted()) throw kotlinx.coroutines.CancellationException("superseded_nodes_read")
                    val kind = when {
                        restoreGlobalEvents -> AddressedNodesRequest.Amt
                        isolatedSnapshot -> AddressedNodesRequest.Snapshot
                        else -> AddressedNodesRequest.Ordinary
                    }
                    val pending = PendingNodesRead(kind.id(generation, ++externalNodesSerial)) { frame ->
                        if (owner?.isActive == true && stillWanted()) onReply(frame)
                    }
                    externalNodes = pending
                    externalAmtObservation = observedAmtTarget()?.takeIf {
                        !restoreGlobalEvents && command.optText("id") == it.nodeId
                    }?.let { AmtBrowserRead(pending.id, it, it.revision) }
                    externalNodesRestoreEvents = restoreGlobalEvents
                    val payload = JSONObject(command.toString()).put("responseid", pending.id)
                    addressedCoverageRequestRevision = browserCoverageRevision
                    if (!sendControlJson(payload)) {
                        externalNodes = null
                        throw ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("send_failed")
                    }
                    sent = pending
                    if (!restoreGlobalEvents) trackAmtEventCoverageRequest(command)
                    nodesSubscriptionDirty = true
                    scheduleNodesTimeout()
                    pending
                }
                val answer = pending.answer.await()
                if (restoreGlobalEvents) pending.eventsRestored.await()
                answer
            }
        } finally {
            // AMT can abandon a read and repair paging when the DB callback arrives. The other
            // readers keep their existing ordering until the server answers or disconnects.
            if (claimed) synchronized(phoneInfoLock) {
                if (generation == sessionGeneration.get()) {
                    if (sent == null) releaseNodesControl()
                    else if (restoreGlobalEvents && externalNodes === sent) abandonAmtNodes(requireNotNull(sent))
                }
            }
            nodesControlMutex.unlock()
        }
    }

    private fun abandonAmtNodes(read: PendingNodesRead) {
        read.disconnected()
        clearExternalNodes()
        restoreBrowserAfterAmtRead()
        releaseNodesControl()
    }

    private fun restoreBrowserAfterAmtRead() {
        browserCoverageRevision++
        browserCoverageNeedsRepair = true
        repairBrowserCoverageWhenIdle()
    }

    private fun repairBrowserCoverageWhenIdle() {
        if (!browserCoverageNeedsRepair || nodesExternalBusy || nodesPager.pending) return
        val intent = deferredNodes ?: requestedNodes ?: return
        requestNodes(intent.filter, intent.collect, intent.skip, silent = true, ids = intent.ids)
    }

    private fun clearExternalNodes() {
        externalNodes = null
        externalNodesRestoreEvents = false
        externalAmtObservation = null
        externalEventsResponseId = null
        nodesTimeout?.cancel()
        nodesWatchdog.complete()
    }

    private fun releaseNodesControl() {
        nodesExternalBusy = false
        val next = deferredNodes
        deferredNodes = null
        if (next != null) requestNodes(next.filter, next.collect, next.skip, ids = next.ids)
        else repairBrowserCoverageWhenIdle()
    }

    private fun acceptNodesControl(frame: JSONObject): Boolean = synchronized(phoneInfoLock) {
        if (frame.optText("action") != "nodes") return@synchronized false
        val id = frame.optText("responseid")
        val pending = externalNodes
        if (pending == null || id != (externalEventsResponseId ?: pending.id)) {
            if (!AddressedNodesRequest.issuedOn(id, sessionGeneration.get(), externalNodesSerial)) return@synchronized false
            // Even when the original request is gone, its callback can replace the server's event filter.
            currentNodesLimit = null
            updateAmtEventCoverage(AmtEventCoverage.Unknown)
            restoreBrowserAfterAmtRead()
            return@synchronized true
        }
        val restoring = externalEventsResponseId != null
        val amtRead = externalNodesRestoreEvents
        val parsed = MeshControlParser.parse(frame) as? Nodes
        val coverage = if (addressedCoverageRequestRevision == browserCoverageRevision)
            readAmtEventCoverage(frame, parsed) else AmtEventCoverage.Unknown
        if (addressedCoverageRequestRevision == browserCoverageRevision) updateAmtEventCoverage(coverage, reconcile = false)
        if (!restoring) {
            externalAmtObservation?.let { read ->
                if (read.target === observedAmtTarget() && read.revision == read.target.revision) {
                    if (parsed != null) observeAmtNode(read.target, frame, parsed, addressed = true)
                }
            }
            pending.received(frame)
        }
        if (!amtRead) amtAccess?.let(::applyAmtAccess)
        val state = clientState.value
        val needsRestore = !restoring && frame.optInt("limit", state.devicePage.limit ?: state.serverCapabilities.maxDeviceView ?: 0) == 1 &&
            (amtRead || state.devicePage.completeSnapshot)
        if (needsRestore) {
            // With limit>1 a single addressed record already resets visibleDevices on the server.
            externalEventsResponseId = pending.id + "-events"
            addressedCoverageRequestRevision = browserCoverageRevision
            if (sendControlJson(MeshControlMessages.nodes(externalEventsResponseId, 0, null, "")
                    .put("id", "android-events-${java.util.UUID.randomUUID()}"))) {
                scheduleNodesTimeout()
                return@synchronized true
            }
        }
        val resetFailed = needsRestore || restoring && if (amtRead) !restoredAmtEvents(frame, coverage)
            else frame.has("result") && !frame.optString("result").equals("ok", true)
        clearExternalNodes()
        if (resetFailed) {
            _clientState.update { it.copy(lastError = UiText.Resource(R.string.devices_page_failed)) }
            if (amtRead) restoreBrowserAfterAmtRead()
        }
        releaseNodesControl()
        if (amtRead && resetFailed) pending.eventsRestored.completeExceptionally(
            ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("amt_events_restore_failed"),
        ) else pending.eventsRestored.complete(Unit)
        true
    }

    private fun restoredAmtEvents(frame: JSONObject, coverage: AmtEventCoverage): Boolean {
        val nodes = frame.opt("nodes")
        val empty = when (nodes) {
            is org.json.JSONArray -> nodes.length() == 0
            is JSONObject -> nodes.keys().asSequence().all { nodes.optJSONArray(it)?.length() == 0 }
            else -> false
        }
        return empty && coverage == AmtEventCoverage.Unrestricted && frame.optText("filter").isBlank()
    }
    val clientState: StateFlow<MeshClientState> = _clientState
    val certificateTrustRequired: Boolean get() = certificateRejected
    val desktopState: StateFlow<RemoteDesktopState> = relay.desktopState

    val portForwards = ru.papajon.meshcentralmobile.forward.PortForwardManager(
        allowed = { rule -> canForward(rule.nodeId) },
        connect = { rule, local, onBytes, onFinished ->
            val generation = sessionGeneration.get()
            val server = requireNotNull(baseUrl)
            val cookie = requireNotNull(authCookie)
            ru.papajon.meshcentralmobile.forward.TcpRelayBridge(
                local, socketFactory,
                Request.Builder().url(ru.papajon.meshcentralmobile.forward.tcpRelayUrl(server, rule, cookie))
                    .tag(ru.papajon.meshcentralmobile.forward.RawTcpTransport::class.java, ru.papajon.meshcentralmobile.forward.RawTcpTransport).build(),
                scope, { generation == sessionGeneration.get() && canForward(rule.nodeId) }, onBytes, onFinished,
            )
        },
    )

    fun canForward(nodeId: String): Boolean {
        val state = _clientState.value
        return controlConnected && !certificateRejected && !state.requiresSignIn && state.devicesCurrent &&
            !authCookie.isNullOrBlank() && state.devices.any {
                it.nodeId == nodeId && it.canForwardPorts()
            }
    }

    private val forwardSessionWatch = scope.launch { clientState.collect { portForwards.validateSession() } }

    private val amtPolicyWatch = scope.launch {
        amtFailures.collect { failure ->
            synchronized(phoneInfoLock) { if (amtDesktop.isTerminal(failure)) clearAmtAccess() }
        }
    }

    private val _clipboardState = MutableStateFlow<ClipboardTransfer?>(null)
    val clipboardState: StateFlow<ClipboardTransfer?> = _clipboardState

    val remoteInputSink: NativeRemoteInputSink = this

    private val phoneDesktopSyncJob = scope.launch {
        clientState.collect { syncPhoneDesktop() }
    }
    private val retainedDeviceRefreshJob = scope.launch {
        while (true) {
            delay(10_000)
            if (!appForeground || !controlConnected || !clientState.value.devicesCurrent ||
                !clientState.value.devicePage.serverLimited || nodesTimedOut || nodesPager.pending || nodesExternalBusy) continue
            for (id in retainedDeviceIds().filter { DeviceListPolicy.refreshRetained(clientState.value.devicePage,it) }) {
                if (!appForeground || !controlConnected) break
                try { resolveDevice(id, refresh = true, timeoutMillis = 5_000) }
                catch (_: kotlinx.coroutines.TimeoutCancellationException) { /* Retry on the next bounded pass. */ }
                catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
                catch (failure: Exception) {
                    // Transport/authorization errors must not close unrelated sessions.
                    ru.papajon.meshcentralmobile.model.FailureLog.record(TAG, "Retained device refresh", failure)
                }
            }
        }
    }

    /** Existing debug/test override only. Release builds always use platform trust or an explicit pin. */
    fun setAllowSelfSignedCertificates(enabled: Boolean) {
        if (!BuildConfig.DEBUG || allowSelfSignedCertificates == enabled) return
        // Startup restores this flag before the saved pin. Clear only an already active policy;
        // explicit preference changes also clear through SettingsRepository.
        if (sessionUsername != null) forgetRememberedDevice()
        allowSelfSignedCertificates = enabled
        invalidateTlsConnections()
        replaceTlsTransport()
    }

    fun setPinnedServerKey(spkiSha256: String?) {
        setServerKeyPolicy(spkiSha256, null)
    }

    fun setServerKeyPolicy(spkiSha256: String?, expected: String?) {
        require(spkiSha256 == null || spkiSha256.matches(Regex("[0-9a-f]{64}")))
        require(expected == null || expected.matches(Regex("[0-9a-f]{64}")))
        require(spkiSha256 == null || expected == null)
        require((spkiSha256 == null && expected == null) || baseUrl != null) { "Configure the endpoint before its key" }
        if (pinnedSpkiSha256 == spkiSha256 && expectedSpkiSha256 == expected) return
        val previousTrust = tlsTransport.rememberedTrust
        pinnedSpkiSha256 = spkiSha256
        expectedSpkiSha256 = expected
        invalidateTlsConnections()
        replaceTlsTransport()
        // With no session, this can be the first restore of a saved pin. The next sign-in
        // checks the remembered cookie against the resolved transport policy off Main.
        if (sessionUsername != null && previousTrust != tlsTransport.rememberedTrust) forgetRememberedDevice()
        _clientState.update { it.copy(rememberedDeviceExpiresAt = null) }
    }

    /** Explicit confirmation reuses only the current attempt's in-memory credentials. */
    fun retryAfterCertificateTrust() = retryAfterCertificateTrust(null)

    internal fun retryAfterCertificateTrust(source: CredentialOperation?) {
        val failure = _clientState.value.certificateFailure ?: return
        if (!failure.canApprove) return
        if (pinnedSpkiSha256 != failure.spkiSha256 || baseUrl?.toString() != failure.serverAddress) return
        loginFrom(source, baseUrl?.toString() ?: return, sessionUsername ?: return, sessionPassword ?: return,
            sessionToken, rememberDeviceRequested, continuing = true)
    }

    fun dismissCertificateFailure() {
        // Keep certificateRejected set: dismissing a dialog is never a network retry.
        forgetRememberedDevice()
        _clientState.update { it.copy(certificateFailure = null) }
    }

    private fun invalidateTlsConnections() {
        closeChats()
        disconnectControl(manual = true)
        relay.disconnect()
        disconnectAmtDesktop()
        pendingDesktopResume = false
        cookieJar.clear()
        authCookie = null
        relayCookie = null
        relay.updateRelayCredentials(null, null)
        concurrentSnapshot(transportSockets).forEach { it.cancel() }
        transportSockets.clear()
        _clientState.update {
            it.copy(connectionState = ConnectionState.Offline, userId = null,
                requiresSignIn = true, socketConnected = false, devicesCurrent = false)
        }
    }

    private fun replaceTlsTransport() {
        val previous = okHttpClient
        concurrentSnapshot(transportSockets).forEach { it.cancel() }
        transportSockets.clear()
        tlsTransport = createTlsTransport()
        disposeTransport(previous)
    }

    private fun disposeTransport(transport: OkHttpClient) {
        transport.dispatcher.cancelAll()
        // Conscrypt may write TLS close_notify while evicting an idle connection.
        // It must not run on the UI thread, including after the owning scope is cancelled.
        scope.launch(Dispatchers.IO + NonCancellable) { transport.connectionPool.evictAll() }
        transport.dispatcher.executorService.shutdown()
    }

    private fun rejectCertificate(failure: ServerCertificateFailure) {
        forgetRememberedDevice()
        certificateRejected = true
        invalidateTlsConnections()
        val reason = MeshConnectionError.describeCertificate(failure)
        _clientState.update {
            it.copy(connectionState = ConnectionState.Failed, certificateFailure = failure,
                twoFactorChallenge = null, lastError = reason, message = reason)
        }
    }

    /** Relay listeners call this only after checking their own current socket/session identity. */
    private fun reportRelayCertificateFailure(failure: ServerCertificateFailure) {
        val transport = okHttpClient
        val generation = sessionGeneration.get()
        scope.launch {
            if (transport === okHttpClient && generation == sessionGeneration.get() && !manualClose) {
                rejectCertificate(failure)
            }
        }
    }

    internal fun configureProfileServer(
        serverUrl: String, operation: CredentialOperation,
        allowsAutomaticSignIn: () -> Boolean = { true }, explicitSignInChallenge: () -> String? = { null },
    ) {
        profileCredentialOperation = operation
        this.allowsAutomaticSignIn = allowsAutomaticSignIn
        this.explicitSignInChallenge = explicitSignInChallenge
        configureServer(serverUrl)
    }

    fun configureServer(serverUrl: String) {
        val parsed = serverUrl.toHttpUrlOrNullNormalized() ?: return
        if (baseUrl == parsed) return
        closeChats()
        // A different endpoint cannot inherit an earlier endpoint's trust decision.
        if (baseUrl != null) {
            pinnedSpkiSha256 = null
            expectedSpkiSha256 = null
            forgetRememberedDevice()
        }
        disconnectControl(manual = true)
        relay.disconnect()
        disconnectAmtDesktop()
        cookieJar.clear()
        sessionUsername = null
        sessionPassword = null
        sessionToken = null
        sessionLoginKey = null
        sessionCredentialRecord = null
        explicitAttemptPending = false
        rememberCookieDays = 30
        authCookie = null
        relayCookie = null
        relay.updateRelayCredentials(null, null)
        isSiteAdmin = false
        userRemoveRights = null
        userGroupIds = emptySet()
        baseUrl = parsed
        requestedNodes = null
        certificateRejected = false
        replaceTlsTransport()
        _clientState.value = MeshClientState(
            connectionState = ConnectionState.Offline,
            message = UiText.Resource(R.string.runtime_server_saved),
        )
    }

    /** Signs in with `x-meshauth`. [token] carries a two-factor code, or a `**email**` request. */
    fun login(serverUrl: String, username: String, password: String, token: String? = null, rememberDevice: Boolean = true) =
        loginFrom(null, serverUrl, username, password, token, rememberDevice)

    internal fun loginFrom(
        source: CredentialOperation?, serverUrl: String, username: String, password: String,
        token: String? = null, rememberDevice: Boolean = true, checkSavedCredentials: Boolean = false,
        automatic: Boolean = false, continuing: Boolean = false,
    ) {
        if (source != null && source.whileCurrent { true } == null) return
        if (automatic && !allowsAutomaticSignIn()) return
        val parsed = serverUrl.toHttpUrlOrNullNormalized()
        if (parsed == null) {
            _clientState.value = MeshClientState(
                connectionState = ConnectionState.Failed,
                message = UiText.Resource(R.string.runtime_server_invalid),
            )
            return
        }
        if (username.isBlank()) {
            _clientState.update {
                it.copy(
                    connectionState = ConnectionState.Failed,
                    message = UiText.Resource(R.string.runtime_username_required),
                )
            }
            return
        }

        val user = username.trim()
        val operation = CredentialOperation(source ?: profileCredentialOperation)
        // A continuation or reconnect belongs to the original attempt, even if another
        // vault instance writes credentials while the user is completing authentication.
        val previousRecord = if (continuing) sessionCredentialRecord ?: return else null
        if (baseUrl != parsed || sessionUsername != user) closeChats()
        if (baseUrl != parsed) configureServer(serverUrl)
        disconnectControl(manual = true)
        // A preceding save may finish just before cancellation. Capture that result as part
        // of the new attempt instead of treating our own preceding write as a conflict.
        val record = previousRecord ?: secureVault.snapshotCredentials(operation) ?: return
        val previousUser = sessionUsername
        if (previousUser != user) {
            if (previousUser != null) rememberedDeviceRevision.incrementAndGet()
            rememberCookieDays = 30
            relay.disconnect()
            disconnectAmtDesktop()
            isSiteAdmin = false
            userRemoveRights = null
            userGroupIds = emptySet()
            requestedNodes = null
            _clientState.value = MeshClientState()
        }
        manualClose = false
        authRejected = false
        certificateRejected = false
        waitingForNetwork = false
        controlRetry.reset()
        baseUrl = parsed
        sessionUsername = user
        sessionPassword = password
        sessionCredentialRecord = record
        sessionToken = token?.takeIf { it.isNotBlank() }
        sessionLoginKey = null
        signInWasExplicit = !automatic
        explicitAttemptPending = signInWasExplicit
        rememberDeviceRequested = rememberDevice && MeshAuth.isVerificationCode(sessionToken) && rememberCookieDays > 0
        cookieJar.clear()
        authCookie = null
        relayCookie = null
        relay.updateRelayCredentials(null, null)

        _clientState.update {
            it.copy(
                connectionState = ConnectionState.Connecting,
                requiresSignIn = it.requiresSignIn || !allowsAutomaticSignIn(),
                message = UiText.Resource(R.string.runtime_connecting_server),
                lastError = null,
                twoFactorChallenge = it.twoFactorChallenge.takeIf { chatSignInRejection != null },
                certificateFailure = null,
                rememberedDeviceExpiresAt = null,
            )
        }
        val server = parsed.toString()
        val trust = tlsTransport.rememberedTrust
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val prepared = withContext(Dispatchers.IO) {
                if (checkSavedCredentials) {
                    val saved = secureVault.readCredentials(server, record)
                    if (saved == null || saved.username != user || saved.password != password) return@withContext null
                }
                val key = secureVault.readLoginKey(server, operation) ?: return@withContext null
                val expiry = secureVault.rememberedDevice.prepareSignIn(server, user, trust, operation)
                key to expiry
            }
            val pending = signInPreparation?.takeIf { it.operation === operation } ?: return@launch
            if (prepared == null || operation.whileCurrent { true } == null) {
                cancelPreparingSignIn(source)
                return@launch
            }
            pending.accessKey = prepared.first
            sessionLoginKey = prepared.first.value
            _clientState.update { it.copy(rememberedDeviceExpiresAt = prepared.second) }
            openControlSocket()
        }
        signInPreparation = SignInPreparation(job, operation, source, record.takeIf { checkSavedCredentials })
        job.start()
        if (!networkAvailable) waitForNetwork()
    }

    fun requestTwoFactorCode(channel: TwoFactorChannel) = requestTwoFactorCode(channel, null)

    internal fun requestTwoFactorCode(channel: TwoFactorChannel, source: CredentialOperation?) {
        val username = sessionUsername ?: return
        val password = sessionPassword ?: return
        loginFrom(
            source = source,
            serverUrl = baseUrl?.toString() ?: return,
            username = username,
            password = password,
            token = channel.requestToken,
            continuing = true,
        )
    }

    fun submitTwoFactorCode(code: String, rememberDevice: Boolean = true) =
        submitTwoFactorCode(code, rememberDevice, null)

    internal fun submitTwoFactorCode(code: String, rememberDevice: Boolean, source: CredentialOperation?) {
        if (chatSignInRejection != null && !MeshAuth.isVerificationCode(code)) return
        val username = sessionUsername ?: return
        val password = sessionPassword ?: return
        loginFrom(source, baseUrl?.toString() ?: return, username, password, code, rememberDevice, continuing = true)
    }

    fun loginWithStoredCredentials(serverUrl: String): Boolean {
        if (!allowsAutomaticSignIn()) return false
        val credentials = secureVault.getCredentials(serverUrl) ?: return false
        loginFrom(null, serverUrl, credentials.username, credentials.password, checkSavedCredentials = true, automatic = true)
        return true
    }

    fun refreshDevices() {
        if (nodesTimedOut) return // Automatic inspector refresh must neither hide the error nor close sessions.
        if (!controlConnected) {
            retryConnection()
            return
        }
        requestControlSnapshot()
    }

    /** Only a genuine server page is polled; snapshots and ID selections are explicit reads. */
    fun setDeviceListVisible(visible: Boolean) {
        deviceListVisible = visible
        deviceListPollJob?.cancel()
        if (!visible) nodesRefreshJob?.cancel()
        if (visible && nodesSubscriptionDirty && _clientState.value.devicePage.pagingActive &&
            !nodesTimedOut && !nodesPager.pending && !nodesExternalBusy) requestNodes(silent = true)
        deviceListPollJob = if (!visible) null else scope.launch {
            while (true) {
                delay(15_000)
                synchronized(phoneInfoLock) {
                    if (DeviceListPolicy.poll(_clientState.value.devicePage, deviceListVisible, appForeground,
                        controlConnected, nodesPager.pending || nodesExternalBusy, nodesTimedOut)) requestNodes(silent = true)
                }
            }
        }
    }

    /** Only explicit UI retry may replace a timed-out transport. */
    fun retryDevices() {
        if (nodesWatchdog.mayReconnect(explicitRetry = true)) retryConnection() else refreshDevices()
    }

    fun searchDevices(filter: String, collectAll: Boolean, ids: Set<String>? = null) = synchronized(phoneInfoLock) {
        val query = DeviceListQuery(filter, collectAll, ids).normalized()
        val current = requestedNodes?.query ?: _clientState.value.devicePage.query
        if (DeviceListPolicy.queryChanged(query, current)) requestNodes(query.filter, query.collect, 0, ids = query.ids)
    }

    fun changeDevicePage(forward: Boolean) = synchronized(phoneInfoLock) {
        val page = _clientState.value.devicePage
        if (page.loading || (forward && !page.hasNext) || (!forward && !page.hasPrevious)) return@synchronized
        requestNodes(page.filter, false, (page.skip + (if (forward) 1 else -1) * (page.limit ?: 1)).coerceAtLeast(0))
    }

    private fun requestNodes(
        filter: String = requestedNodes?.filter ?: _clientState.value.devicePage.filter,
        collectAll: Boolean = requestedNodes?.collect ?: _clientState.value.devicePage.collecting,
        skip: Int = requestedNodes?.skip ?: _clientState.value.devicePage.skip,
        silent: Boolean = false,
        ids: Set<String>? = if (requestedNodes != null) requestedNodes?.ids else _clientState.value.devicePage.requestedIds,
    ) = synchronized(phoneInfoLock) {
        if (!controlConnected) return@synchronized
        val query = DeviceListQuery(filter, collectAll, ids).normalized()
        val intent = DeferredNodes(query.filter, collectAll, skip, query.ids)
        if (nodesPager.pending && requestedNodes == intent) return@synchronized
        cancelMembershipChecks()
        requestedNodes = intent
        _clientState.update { state -> state.copy(deviceQuery = query,
            devicePage = state.devicePage.copy(loading = !nodesTimedOut && DeviceListPolicy.hideRows(state.devicePage, query, skip, silent)),
            lastError = if (nodesTimedOut) state.lastError else null) }
        if (nodesTimedOut) scheduleNodesTimeout() // Keep the actionable error, but give the queued intent a deadline.
        if (nodesExternalBusy) { deferredNodes = requestedNodes; return@synchronized }
        nodesPager.request(query.filter, collectAll, skip, query.ids,
            restoreEmptyScope = browserCoverageNeedsRepair)?.let(::sendNodesRequest)
        nodesPager.emptyResult()?.let { result ->
            val retained = mergeNodes(emptyList(), replaceAll = true)
            _clientState.update { state -> state.copy(devicePage = requireNotNull(result.page), devices = retained, devicesCurrent = true) }
        }
    }

    private fun sendNodesRequest(request: JSONObject) {
        browserCoverageRequestRevision = browserCoverageRevision
        amtBrowserRead = observedAmtTarget()?.let { AmtBrowserRead(request.optString("responseid"), it, it.revision) }
        nodesTimeout?.cancel()
        if (!sendControlJson(request)) {
            ru.papajon.meshcentralmobile.model.FailureLog.record(TAG, "Device page request send")
            finishNodesFailure()
            return
        }
        trackAmtEventCoverageRequest(request)
        scheduleNodesTimeout()
    }

    private fun scheduleNodesTimeout() {
        nodesTimeout?.cancel()
        val ticket = nodesWatchdog.arm()
        nodesTimeout = scope.launch {
            delay(30_000)
            synchronized(phoneInfoLock) {
                if (!nodesWatchdog.expire(ticket)) return@synchronized
                if (amtConnection.server?.maxDeviceView != null) updateAmtEventCoverage(AmtEventCoverage.Unknown)
                // Do not free the wire slot. Explicit Retry can replace a genuinely stuck socket.
                ru.papajon.meshcentralmobile.model.FailureLog.record(TAG, "Device page response (timeout)")
                finishNodesFailure(keepFlight = true, invalidateSnapshot = externalNodes == null)
            }
        }
    }

    private fun finishNodesFailure(keepFlight: Boolean = false, invalidateSnapshot: Boolean = true) {
        if (!keepFlight) nodesPager.reset()
        _clientState.update { it.copy(devicePage = it.devicePage.copy(loading = false), devicesCurrent = it.devicesCurrent && !invalidateSnapshot,
            lastError = UiText.Resource(R.string.devices_page_failed)) }
    }

    private fun canReconcileDevices(ignoreBusy: Boolean = false): Boolean =
        requestedNodes?.collect != true && requestedNodes?.ids == null &&
            DeviceListPolicy.reconcile(_clientState.value.devicePage, deviceListVisible, appForeground,
                controlConnected, !ignoreBusy && (nodesPager.pending || nodesExternalBusy), nodesTimedOut)

    private fun refreshDevicePageSoon() {
        if (!canReconcileDevices(ignoreBusy = true) || nodesRefreshJob?.isActive == true) return
        nodesRefreshJob = scope.launch {
            delay(350)
            while (nodesPager.pending && deviceListVisible && appForeground && controlConnected) delay(100)
            synchronized(phoneInfoLock) { if (canReconcileDevices()) requestNodes(silent = true) }
        }
    }

    /** Let the server's collation decide membership without re-scanning the collected list. */
    private fun refreshFilteredSnapshotNode(device: MeshDevice) {
        if (!membershipChecks.offer(device.nodeId,device.name,System.nanoTime()/1_000_000)) membershipCheckFailed()
        startMembershipWorker()
    }

    private fun membershipCheckFailed() {
        // Keep cached rows/actions usable. A bounded queue can overflow; explicit Retry reconciles it.
        _clientState.update { it.copy(lastError=UiText.Resource(R.string.devices_page_failed)) }
    }

    private fun cancelMembershipChecks() {
        membershipChecks.clear(); membershipWorker?.cancel(); membershipWorker=null
    }

    private fun startMembershipWorker() {
        if (!appForeground || !membershipChecks.hasWaiting || membershipWorker?.isActive==true) return
        membershipWorker=scope.launch {
            try {
                while (membershipChecks.hasWaiting && appForeground && controlConnected) {
                    val quiet=500-(System.nanoTime()/1_000_000-membershipChecks.lastEventMillis)
                    if(quiet>0) { delay(quiet);continue }
                    if(nodesTimedOut) break
                    if(nodesPager.pending || nodesExternalBusy || nodesControlMutex.isLocked) { delay(100);continue }
                    val ticket=membershipChecks.take() ?: break
                    val query=clientState.value.devicePage.query
                    val generation=sessionGeneration.get()
                    fun wanted() = membershipChecks.isCurrent(ticket) && generation==sessionGeneration.get() &&
                        clientState.value.deviceQuery==query && clientState.value.devicePage.query==query &&
                        DeviceListPolicy.serverFilteredSnapshot(clientState.value.devicePage)
                    try {
                        readAddressedDevice(ticket.id,query.filter,stillWanted=::wanted) { match ->
                            if(wanted()) {
                                // Existing rows already received the event. Do not overwrite newer connectivity.
                                if(match!=null && clientState.value.devices.none { it.nodeId==ticket.id }) upsertDevice(match,addressed=true)
                                _clientState.update { state ->
                                    val ids=if(match!=null) state.devicePage.nodeIds.orEmpty()+ticket.id else state.devicePage.nodeIds.orEmpty()-ticket.id
                                    state.copy(devicePage=state.devicePage.copy(nodeIds=ids,totalCount=ids.size,returnedCount=ids.size))
                                }
                            }
                        }
                    } catch (_: kotlinx.coroutines.TimeoutCancellationException) { if(wanted()) membershipCheckFailed() }
                    catch (cancelled: kotlinx.coroutines.CancellationException) { if(coroutineContext[Job]?.isActive!=true) throw cancelled }
                    catch (_: Exception) { if(wanted()) membershipCheckFailed() }
                    finally { membershipChecks.finish(ticket) }
                    delay(750)
                }
            } finally { if(membershipWorker===coroutineContext[Job]) membershipWorker=null }
        }
    }

    /** A user retry starts a new attempt budget, even after automatic retries were exhausted. */
    fun retryConnection() {
        if (sessionUsername == null || sessionPassword == null || authRejected || certificateRejected) return
        controlRetry.reset()
        manualClose = false
        openControlSocket()
    }

    fun onNetworkAvailable() {
        networkLossPending = false
        networkAvailable = true
        invalidateChatNetworkBinding()
        relay.onNetworkAvailable()
        if (_clientState.value.controlVerificationRequired && sessionToken == null) {
            waitForChatVerification()
            return
        }
        // New chat relays must use a cookie issued on the replacement network, including its IP
        // binding. Do not wait for the old control socket's ping timeout after a network handoff.
        if (chats.any { it.state.value.active } && sessionUsername != null && !manualClose &&
            !authRejected && !certificateRejected && !controlRetry.exhausted) {
            openControlSocket()
            return
        }
        // A real network event may supersede an in-flight connect on the old network. It must
        // never reset the server refusal budget or resubmit a rejected password/one-time code.
        if (!singleAttempt && waitingForNetwork && !manualClose && !authRejected && !certificateRejected && !controlRetry.exhausted) {
            openControlSocket()
        }
    }

    internal fun onDefaultNetworkChanged() {
        networkLossPending = false
        if (waitingForNetwork) {
            onNetworkAvailable()
            return
        }
        // A new chat relay may need an IP-bound cookie even when the existing sockets still work.
        invalidateChatNetworkBinding()
        val socket = controlSocket ?: return
        val state = _clientState.value
        if (singleAttempt || !controlConnected || !state.devicesCurrent || state.requiresSignIn ||
            sessionToken != null || manualClose || authRejected || certificateRejected || controlRetry.exhausted) return

        // MeshCentral echoes the tag on a meshes read. A pong can be unsolicited or belong
        // to an earlier check, and a health read must not update the current device groups.
        cancelControlHandoffCheck()
        val tag = "$CONTROL_HANDOFF_TAG_PREFIX${++handoffSerial}"
        val deadline = scope.launch(start = CoroutineStart.LAZY) {
            if (socket.send(MeshControlMessages.meshes().put("tag", tag).toString())) delay(CONTROL_HANDOFF_TIMEOUT_MILLIS)
            if (controlSocket === socket && controlHandoffCheck?.tag == tag && controlConnected &&
                !networkLossPending && !authRejected && !certificateRejected) {
                if (chatSignInRejection == null) openControlSocket(cancelPrevious = true)
                else {
                    disconnectControl(manual = false, cancelSocket = true)
                    waitForChatVerification()
                }
            }
        }
        controlHandoffCheck = ControlHandoffCheck(socket, tag, deadline)
        deadline.start()
    }

    private fun cancelControlHandoffCheck() {
        controlHandoffCheck?.deadline?.cancel()
        controlHandoffCheck = null
    }

    internal fun onDefaultNetworkLossPending() {
        networkLossPending = true
        cancelControlHandoffCheck()
        cancelChatCookieRefresh()
    }

    fun onNetworkLost() {
        networkLossPending = false
        networkAvailable = false
        cancelChatCookieRefresh()
        concurrentSnapshot(chats).forEach { it.onNetworkLost() }
        relay.onNetworkLost()
        amtControlDisconnected()
        amtDesktop.onNetworkLost()
        if (signInPreparation != null || manualClose || authRejected || certificateRejected ||
            controlRetry.exhausted || sessionUsername == null) return
        // A dispatched chat code may already have been consumed. Only an unsent explicit
        // attempt can still use its code when the network returns.
        val interruptedChatSignIn = chatSignInRejection != null && sessionToken != null && !explicitAttemptPending
        if (!interruptedChatSignIn && !canResumeControl()) return
        disconnectControl(manual = false, cancelSocket = true)
        if (interruptedChatSignIn) {
            sessionToken = null
            rememberDeviceRequested = false
            waitForChatVerification()
        } else waitForNetwork()
    }

    private fun waitForNetwork() {
        waitingForNetwork = true
        _clientState.update { it.copy(connectionState = ConnectionState.Reconnecting,
            socketConnected = false, devicesCurrent = false,
            message = UiText.Resource(R.string.reliability_waiting_network)) }
    }

    private fun waitForChatVerification() {
        waitingForNetwork = false
        _clientState.update { it.copy(connectionState = ConnectionState.Failed,
            message = UiText.Resource(R.string.runtime_auth_two_factor_required)) }
    }

    fun onAppBackground() {
        appForeground = false
        nodesRefreshJob?.cancel()
        relay.onAppBackground()
        amtDesktop.setPaused(true)
    }

    fun onAppForeground() {
        appForeground = true
        startMembershipWorker()
        if (networkAvailable && !networkLossPending && waitingForNetwork) onNetworkAvailable()
        if (amtOwnsDesktop) amtDesktop.setPaused(false)
        pendingDesktopResume = relay.hasActiveSession() && !controlConnected
        relay.resumeAfterBackground(controlReady = controlConnected)
    }

    fun connectDesktop(device: MeshDevice) {
        val url = baseUrl
        if (url == null) {
            _clientState.update {
                it.copy(connectionState = ConnectionState.Failed, message = UiText.Resource(R.string.runtime_server_not_set))
            }
            return
        }
        if (!controlConnected || !_clientState.value.devicesCurrent) {
            _clientState.update {
                it.copy(connectionState = ConnectionState.Failed, message = UiText.Resource(R.string.runtime_sign_in_before_desktop))
            }
            return
        }
        val target = _clientState.value.devices.firstOrNull { it.nodeId == device.nodeId } ?: device
        disconnectAmtDesktop()
        relay.connect(url, if (target.isAndroidAgent) target.copy(remoteInput = PhoneRemoteInput.Unknown) else target,
            requestConsent = requestUserConsent())
        if (target.isAndroidAgent) refreshPhoneInput(target.nodeId)
        pendingDesktopResume = false
        _clientState.update {
            it.copy(
                connectionState = ConnectionState.LoadingRemoteDesktop,
                message = UiText.resource(R.string.runtime_opening_device, device.name),
            )
        }
    }

    /**
     * Opens the Intel AMT remote desktop through the server (`webrelay.ashx?p=2`), as the web panel's
     * hardware KVM does. Returns false without a session or when [IntelAmtPolicy] rules it out.
     */
    fun connectAmtDesktop(device: MeshDevice): Long? = synchronized(phoneInfoLock) {
        val url = baseUrl ?: return null
        val state = _clientState.value
        val owner = state.userId
        if (!controlConnected || !state.devicesCurrent || amtAuthCookie.isNullOrBlank() || owner == null) {
            _clientState.update {
                it.copy(connectionState = ConnectionState.Failed, message = UiText.Resource(R.string.runtime_sign_in_before_desktop))
            }
            return null
        }
        val target = state.devices.firstOrNull { it.nodeId == device.nodeId } ?: return null
        if (target.intelAmt == null) return null
        pendingDesktopResume = false
        relay.disconnect()
        clearAmtAccess()
        val verified = amtEntry?.takeIf { it.target.owner == owner && it.target.nodeId == target.nodeId &&
            it.generation == sessionGeneration.get() && it.revision == it.target.revision &&
            android.os.SystemClock.elapsedRealtime() < it.expiresAt }
        amtEntry = null
        dismissAmtSignIn()
        val evidence = verified?.target ?: AmtAccessState(owner, target.nodeId).also(amtConnection::seed)
        evidence.eventCoverage(amtEventCoverage.covers(target.nodeId))
        if (amtEventCoveragePending) evidence.eventCoveragePending()
        amtAccess = evidence
        val generation = amtDesktop.connect(url, target, AmtAccess.Pending)
        _clientState.update {
            it.copy(
                connectionState = ConnectionState.LoadingRemoteDesktop,
                message = UiText.resource(R.string.runtime_opening_device, target.name),
            )
        }
        applyAmtAccess(evidence)
        generation
    }

    private fun clearAmtAccess() {
        amtAccess = null
        amtBrowserRead = null
        amtMeshReads.clear()
        amtRound?.cancel()
        amtRound = null
        amtRoundTicket = null
        amtCheck?.cancel()
        amtCheck = null
    }

    private fun disconnectAmtDesktop() = synchronized(phoneInfoLock) {
        clearAmtAccess()
        amtDesktop.disconnect()
    }

    private fun amtControlDisconnected() = synchronized(phoneInfoLock) {
        amtConnection = AmtConnectionRights()
        amtEventCoverage = AmtEventCoverage.Unknown
        amtEventCoveragePending = false
        currentNodesLimit = null
        browserCoverageRevision = 0L
        browserCoverageRequestRevision = 0L
        addressedCoverageRequestRevision = 0L
        browserCoverageNeedsRepair = false
        amtMeshReads.clear()
        amtRound?.cancel()
        if (externalNodesRestoreEvents) {
            externalNodes?.disconnected()
            clearExternalNodes()
            nodesExternalBusy = false
        }
        amtEntry = null
        dismissAmtSignIn()
        if (!authRejected) _amtSignInResult.value = null
        amtAuthCookie = null
        amtAccess?.let {
            it.disconnected()
            it.eventCoverage(false)
            applyAmtAccess(it)
        }
    }

    private fun endAmtAccess(loss: AmtAccessLoss) {
        val target = amtAccess
        if (target != null && !loss.covers(target.nodeId, target.establishedGroup)) return
        amtDesktop.onAccessLost(loss, target?.establishedGroup)
        clearAmtAccess()
    }

    private fun applyAmtAccess(target: AmtAccessState) {
        amtRoundTicket?.let { if (!it.current(target)) amtRound?.cancel() }
        when (val decision = target.access()) {
            AmtAccess.Denied -> endAmtAccess(
                if (target.groupWasDeleted) AmtAccessLoss.GroupDeleted(requireNotNull(target.establishedGroup))
                else AmtAccessLoss.RightsDenied
            )
            is AmtAccess.Allowed -> {
                target.appliedAccess(decision)
                amtDesktop.updateAccess(decision, target.establishedGroup)
                amtCheck?.cancel()
                amtCheck = null
            }
            AmtAccess.Pending -> {
                amtDesktop.updateAccess(decision, target.establishedGroup)
                if (amtCheck == null) {
                    amtCheck = scope.launch(start = CoroutineStart.LAZY) { recheckAmtAccess(target) }
                    amtCheck?.start()
                }
            }
        }
    }

    private fun observeAmtNode(target: AmtAccessState, frame: JSONObject, result: Nodes, addressed: Boolean) {
        val revision = target.revision
        val device = frame.amtNode(result, target.nodeId)
        if (device != null) target.observeNode(device, addressed)
        else if (result.devices.any { it.nodeId == target.nodeId } && result.result?.equals("ok", true) != false) {
            target.uncertainNode()
        } else return
        amtEvidenceChanged(target, revision)
    }

    private fun observedAmtTarget(): AmtAccessState? = amtAccess ?: amtPromptTarget ?: amtEntry?.target

    private fun trackAmtEventCoverageRequest(request: JSONObject) {
        val serverLimit = amtConnection.server?.maxDeviceView
        if (serverLimit == null && currentNodesLimit == null && amtEventCoverage !is AmtEventCoverage.Page) return
        // A newly opened desktop still needs to know that the in-flight selection may narrow coverage.
        amtEventCoveragePending = true
        observedAmtTarget()?.let { target ->
            if (!AmtEventCoverage.preservesTarget(request, target.nodeId, currentNodesLimit, serverLimit)) {
                target.eventCoveragePending()
                if (target === amtAccess) applyAmtAccess(target)
            }
        }
    }

    private fun readAmtEventCoverage(frame: JSONObject, nodes: Nodes?): AmtEventCoverage {
        if (nodes == null) {
            currentNodesLimit = null
            return AmtEventCoverage.Unknown
        }
        val coverage = AmtEventCoverage.read(frame, nodes, amtConnection.server?.maxDeviceView)
        currentNodesLimit = nodes.limit.takeUnless { coverage == AmtEventCoverage.Unknown }
        return coverage
    }

    private fun updateAmtEventCoverage(coverage: AmtEventCoverage, reconcile: Boolean = true) {
        amtEventCoverage = coverage
        amtEventCoveragePending = false
        observedAmtTarget()?.let { target ->
            val covered = coverage.covers(target.nodeId)
            if (covered && target.eventsCovered && !target.eventsCoveragePending) return
            val previous = target.revision
            target.eventCoverage(covered)
            if (reconcile || target !== amtAccess) amtEvidenceChanged(target, previous)
        }
    }

    private fun closeAmtPrompt(target: AmtAccessState, reason: UiText) {
        amtEntry = null
        if (amtPromptTarget !== target) return
        dismissAmtSignIn()
        _amtSignInResult.value = AmtSignInResult(target.nodeId, reason)
    }

    private fun amtEvidenceChanged(target: AmtAccessState, previous: Long) {
        if (target === amtAccess) applyAmtAccess(target)
        else if (target.access() == AmtAccess.Denied) closeAmtPrompt(target,
            if (target.groupWasDeleted) AmtAccessLoss.GroupDeleted(requireNotNull(target.establishedGroup)).reason
            else AmtAccessLoss.RightsDenied.reason)
        else if (target.revision != previous) {
            if (amtEntry?.target === target) amtEntry = null
            if (amtPromptTarget === target && _amtSignInPrompt.value?.busy == true) {
                amtUserSignIn?.cancel()
                amtUserSignIn = null
                _amtSignInPrompt.update { it?.copy(busy = false, reason = AmtAccessLoss.Unconfirmed.reason) }
            }
        }
    }

    private fun handleAmtEvent(event: MeshNodeEvent, rights: AmtRightsEvent?) {
        val targetBefore = observedAmtTarget()
        val previous = targetBefore?.revision
        rights?.let(amtConnection::event)
        (amtPromptTarget ?: amtEntry?.target)?.let { pending ->
            val revision = if (pending === targetBefore) requireNotNull(previous) else pending.revision
            rights?.let(pending::event)
            val changed = when (event) {
                is MeshNodeEvent.NodeRemoved -> event.nodeId == pending.nodeId
                is MeshNodeEvent.MeshDeleted -> {
                    pending.meshDeleted(event.meshId)
                    pending.revision != revision || event.meshId == pending.establishedGroup
                }
                is MeshNodeEvent.MeshChanged -> {
                    if (event.nodeId == pending.nodeId) pending.moved(event.meshId)
                    pending.revision != revision
                }
                else -> pending.revision != revision
            }
            if (changed) {
                val reason = when (event) {
                    is MeshNodeEvent.NodeRemoved -> AmtAccessLoss.Removed(event.nodeId).reason
                    is MeshNodeEvent.MeshDeleted -> pending.establishedGroup?.takeIf { it == event.meshId }
                        ?.let { AmtAccessLoss.GroupDeleted(it).reason }
                    else -> (AmtAccessLoss.RightsDenied.reason).takeIf { pending.access() == AmtAccess.Denied }
                }
                amtEntry = null
                if (reason != null) closeAmtPrompt(pending, reason)
                else if (amtPromptTarget === pending) {
                    amtEvidenceChanged(pending, revision)
                }
            }
        }
        val target = amtAccess ?: return
        when (event) {
            is MeshNodeEvent.NodeRemoved -> { endAmtAccess(AmtAccessLoss.Removed(event.nodeId)); return }
            is MeshNodeEvent.MeshDeleted -> {
                if (target.establishedGroup == event.meshId) {
                    endAmtAccess(AmtAccessLoss.GroupDeleted(event.meshId))
                    return
                }
                target.meshDeleted(event.meshId)
            }
            is MeshNodeEvent.MeshChanged -> if (event.nodeId == target.nodeId) target.moved(event.meshId)
            is MeshNodeEvent.NodeConnected -> if (event.nodeId == target.nodeId) target.connected(event.conn)
            else -> Unit
        }
        rights?.let(target::event)
        applyAmtAccess(target)
    }

    private suspend fun recheckAmtAccess(target: AmtAccessState) {
        var signInGeneration: Long? = null
        var signInAllowed = true
        var signInAttempts = 0
        var afterPrimaryVersion: Long? = null
        val finished = withTimeoutOrNull(AMT_ACCESS_DEADLINE_MILLIS) {
            while (true) {
                delay(AMT_ACCESS_RETRY_MILLIS)
                val ticket = synchronized(phoneInfoLock) {
                    if (amtAccess !== target || target.access() != AmtAccess.Pending) return@withTimeoutOrNull true
                    val generation = sessionGeneration.get()
                    if (signInGeneration != generation) {
                        signInGeneration = generation
                        signInAllowed = true
                        signInAttempts = 0
                        afterPrimaryVersion = null
                    }
                    val primaryVersion = target.currentPrimaryReadVersion()
                    val primaryReady = afterPrimaryVersion == null || primaryVersion != null && primaryVersion != afterPrimaryVersion
                    if (!controlConnected || amtConnection.login == null || amtConnection.server == null) null
                    else AmtReadTicket(generation, target.revision,
                        target.eventsCovered && !target.eventsCoveragePending && target.needsFreshSignIn() &&
                            signInAllowed && signInAttempts < 2 && !target.needsPrimaryReadBeforeSignIn() &&
                            primaryReady,
                        target.establishedGroup)
                } ?: continue
                try {
                    supervisorScope {
                        val attempt = async(start = CoroutineStart.LAZY) read@{
                            if (ticket.signIn) {
                                val request = synchronized(phoneInfoLock) {
                                    if (ticket.current(target)) controlRequest(token = null, isolated = true)
                                        ?.also { signInAttempts++ } else null
                                } ?: return@read
                                val outcome = readAmtSignedInSnapshot(socketFactory, request, target.owner, target.nodeId, ticket.group)
                                synchronized(phoneInfoLock) {
                                    if (ticket.current(target) && (outcome !is AmtProofOutcome.Confirmed || !target.eventsCoveragePending)) {
                                        val primaryVersion = target.currentPrimaryReadVersion()
                                        val unresolved = handleAmtProof(target, outcome)
                                        // Zero represents a login made before any current primary pair.
                                        if (unresolved) afterPrimaryVersion = primaryVersion ?: 0L
                                        signInAllowed = outcome == AmtProofOutcome.Unavailable || unresolved
                                    }
                                }
                            } else checkAmtOnControl(target, ticket)
                        }
                        synchronized(phoneInfoLock) {
                            if (ticket.current(target)) {
                                amtRoundTicket = ticket
                                amtRound = attempt
                                attempt.start()
                            } else attempt.cancel()
                        }
                        try { attempt.await() } finally {
                            synchronized(phoneInfoLock) {
                                if (amtRound === attempt) { amtRound = null; amtRoundTicket = null }
                            }
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    // The shared addressed queue can reject a superseded ticket while this job
                    // still owns the deadline. Keep checking its current revision in that case.
                    if (kotlin.coroutines.coroutineContext[Job]?.isActive != true) throw cancelled
                } catch (_: ru.papajon.meshcentralmobile.mesh.control.ControlRequestException) {
                    // The server may reject a read or a replaced socket may drop it. Retry within the original deadline.
                }
            }
            @Suppress("UNREACHABLE_CODE")
            true
        }
        if (finished == null) synchronized(phoneInfoLock) {
            if (amtAccess === target && target.access() == AmtAccess.Pending) endAmtAccess(AmtAccessLoss.Unconfirmed)
        }
    }

    /** Returns true when the authenticated snapshot still needs corroboration. */
    private fun handleAmtProof(target: AmtAccessState, outcome: AmtProofOutcome): Boolean {
        when (outcome) {
            is AmtProofOutcome.Confirmed -> {
                val proof = outcome.snapshot
                when (target.freshSignIn(proof.user, proof.server, proof.device, proof.groups)) {
                    AmtAccess.Denied -> endAmtAccess(if (target.groupWasDeleted)
                        AmtAccessLoss.GroupDeleted(requireNotNull(target.establishedGroup)) else AmtAccessLoss.RightsDenied)
                    is AmtAccess.Allowed -> applyAmtAccess(target)
                    AmtAccess.Pending -> return true
                }
            }
            is AmtProofOutcome.Revoked -> {
                // The proof socket has already authenticated and established the event's target.
                endAmtAccess(AmtAccessLoss.VerificationFailed(outcome.loss.reason))
            }
            is AmtProofOutcome.Challenge -> {
                val reason = MeshAuthDiagnostics.describe(MeshAuthFailure.TwoFactorRequired)
                amtPromptTarget = target
                _amtSignInPrompt.value = AmtSignInPrompt(target.nodeId, reason, outcome.challenge)
                endAmtAccess(AmtAccessLoss.VerificationFailed(reason))
            }
            is AmtProofOutcome.Rejected -> {
                val reason = MeshAuthDiagnostics.describe(outcome.failure)
                if (outcome.retryable) {
                    amtPromptTarget = target
                    _amtSignInPrompt.value = AmtSignInPrompt(target.nodeId, reason, passwordRequired = true)
                }
                endAmtAccess(AmtAccessLoss.VerificationFailed(reason))
            }
            is AmtProofOutcome.Trust -> endAmtAccess(AmtAccessLoss.VerificationFailed(
                MeshConnectionError.describeCertificate(outcome.failure),
            ))
            AmtProofOutcome.IdentityChanged -> endAmtAccess(AmtAccessLoss.SignInRefused)
            AmtProofOutcome.Unavailable -> Unit
        }
        return false
    }

    fun dismissAmtSignIn() = synchronized(phoneInfoLock) {
        amtUserSignIn?.cancel()
        amtUserSignIn = null
        amtPromptTarget = null
        _amtSignInPrompt.value = null
    }

    fun consumeAmtSignInResult(result: AmtSignInResult): UiText? = synchronized(phoneInfoLock) {
        if (_amtSignInResult.value !== result) return@synchronized null
        _amtSignInResult.value = null
        result.reason
    }

    private fun finishAmtSignIn(target: AmtAccessState, reason: UiText) {
        amtUserSignIn = null
        amtPromptTarget = null
        _amtSignInPrompt.value = null
        _amtSignInResult.value = AmtSignInResult(target.nodeId, reason)
    }

    /** A user-supplied password or one-time code is scoped to this AMT verification. */
    fun submitAmtSignIn(password: String?, token: String?) = synchronized(phoneInfoLock) {
        val prompt = _amtSignInPrompt.value ?: return@synchronized
        val target = amtPromptTarget ?: return@synchronized
        if (prompt.busy || !controlConnected || prompt.passwordRequired && password.isNullOrBlank() ||
            prompt.challenge != null && token.isNullOrBlank()) return@synchronized
        val request = controlRequest(token?.takeIf(String::isNotBlank), isolated = true, passwordOverride = password)
            ?: return@synchronized
        val generation = sessionGeneration.get()
        val revision = target.revision
        val group = target.establishedGroup
        _amtSignInPrompt.value = prompt.copy(busy = true)
        val attempt = scope.launch(start = CoroutineStart.LAZY) {
            val job = coroutineContext[Job]
            fun ownsPrompt() = amtUserSignIn === job && amtPromptTarget === target && controlConnected &&
                generation == sessionGeneration.get()
            val outcome = withTimeoutOrNull(AMT_ACCESS_DEADLINE_MILLIS) {
                val timedJob = coroutineContext[Job]
                fun wanted() = synchronized(phoneInfoLock) {
                    timedJob?.isActive == true && ownsPrompt() && revision == target.revision
                }
                val result = readAmtSignedInSnapshot(socketFactory, request, target.owner, target.nodeId, group)
                if (result is AmtProofOutcome.Confirmed) {
                    // Keep the proof from this one submission. Use the same control generation and
                    // evidence revision for the primary read, then reconcile both under the lock.
                    val needsPrimary = synchronized(phoneInfoLock) {
                        wanted() && !finishConfirmedAmtSignIn(target, generation, result)
                    }
                    if (needsPrimary) {
                        val primary = try {
                            readAmtOnControl(target, generation, ::wanted)
                        } catch (cancelled: kotlinx.coroutines.CancellationException) {
                            if (timedJob?.isActive != true) throw cancelled
                            null
                        } catch (_: ru.papajon.meshcentralmobile.mesh.control.ControlRequestException) {
                            null
                        }
                        if (primary != null) synchronized(phoneInfoLock) {
                            if (wanted() && target.snapshot(primary.device, primary.groups)) {
                                finishConfirmedAmtSignIn(target, generation, result)
                            }
                        }
                    }
                }
                result
            } ?: AmtProofOutcome.Unavailable
            synchronized(phoneInfoLock) completion@{
                if (!ownsPrompt()) return@completion
                amtUserSignIn = null
                if (revision != target.revision) {
                    _amtSignInPrompt.value = prompt.copy(reason = AmtAccessLoss.Unconfirmed.reason)
                    return@completion
                }
                val updated = when (outcome) {
                    is AmtProofOutcome.Confirmed, AmtProofOutcome.Unavailable ->
                        prompt.copy(reason = AmtAccessLoss.Unconfirmed.reason)
                    is AmtProofOutcome.Challenge -> prompt.copy(challenge = outcome.challenge,
                        reason = MeshAuthDiagnostics.describe(MeshAuthFailure.TwoFactorRequired))
                    is AmtProofOutcome.Rejected -> {
                        val reason = MeshAuthDiagnostics.describe(outcome.failure)
                        if (!outcome.retryable) {
                            finishAmtSignIn(target, reason)
                            return@completion
                        }
                        prompt.copy(challenge = null, passwordRequired = true, reason = reason)
                    }
                    is AmtProofOutcome.Trust -> {
                        finishAmtSignIn(target, MeshConnectionError.describeCertificate(outcome.failure))
                        return@completion
                    }
                    is AmtProofOutcome.Revoked -> {
                        finishAmtSignIn(target, outcome.loss.reason)
                        return@completion
                    }
                    AmtProofOutcome.IdentityChanged -> {
                        finishAmtSignIn(target, AmtAccessLoss.SignInRefused.reason)
                        return@completion
                    }
                }
                _amtSignInPrompt.value = updated
            }
        }
        amtUserSignIn = attempt
        attempt.start()
    }

    private fun finishConfirmedAmtSignIn(target: AmtAccessState, generation: Long, outcome: AmtProofOutcome.Confirmed): Boolean {
        val primaryDenied = target.access() == AmtAccess.Denied
        if (!primaryDenied && (!target.eventsCovered || target.eventsCoveragePending)) return false
        val proof = outcome.snapshot
        val decision = if (primaryDenied) AmtAccess.Denied
            else target.freshSignIn(proof.user, proof.server, proof.device, proof.groups)
        when (decision) {
            is AmtAccess.Allowed -> {
                if (target.access() !is AmtAccess.Allowed) return false
                amtEntry = AmtEntry(target, generation, target.revision,
                    android.os.SystemClock.elapsedRealtime() + AMT_ACCESS_DEADLINE_MILLIS)
                finishAmtSignIn(target, UiText.Resource(R.string.login_status_authenticated))
            }
            AmtAccess.Denied -> finishAmtSignIn(target, if (target.groupWasDeleted)
                AmtAccessLoss.GroupDeleted(requireNotNull(target.establishedGroup)).reason else AmtAccessLoss.RightsDenied.reason)
            AmtAccess.Pending -> return false
        }
        return true
    }

    private inner class AmtReadTicket(val generation: Long, val revision: Long, val signIn: Boolean, val group: String?) {
        fun current(target: AmtAccessState): Boolean = controlConnected && amtAccess === target &&
            generation == sessionGeneration.get() && revision == target.revision
    }

    private suspend fun checkAmtOnControl(target: AmtAccessState, ticket: AmtReadTicket) {
        fun wanted() = synchronized(phoneInfoLock) { ticket.current(target) }
        val primary = readAmtOnControl(target, ticket.generation, ::wanted) ?: return
        synchronized(phoneInfoLock) {
            if (ticket.current(target)) {
                target.snapshot(primary.device, primary.groups)
                applyAmtAccess(target)
            }
        }
    }

    private data class AmtPrimarySnapshot(val device: MeshDevice, val groups: List<MeshGroup>)

    private suspend fun readAmtOnControl(
        target: AmtAccessState, generation: Long, wanted: () -> Boolean,
    ): AmtPrimarySnapshot? = coroutineScope {
        if (!wanted()) return@coroutineScope null
        val meshes = async {
            requestControl(MeshControlMessages.meshes(), "meshes", nodeId = target.nodeId, timeoutMillis = AMT_ACCESS_DEADLINE_MILLIS,
                isolatedSnapshot = true).amtMeshes()
                ?: throw ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("invalid_amt_meshes")
        }
        val node = async {
            val reply = requestNodesControl(
                MeshControlMessages.nodes(skip = 0, filter = "").put("id", target.nodeId),
                AMT_ACCESS_DEADLINE_MILLIS, isolatedSnapshot = true, expectedGeneration = generation,
                stillWanted = wanted, restoreGlobalEvents = true,
            )
            reply.amtAddressedDevice(target.nodeId)
                ?: throw ru.papajon.meshcentralmobile.mesh.control.ControlRequestException("unconfirmed_amt_node")
        }
        AmtPrimarySnapshot(node.await(), meshes.await())
    }

    /** Creates a single-use connection. Unknown metadata leaves the decision to the server. */
    fun createRelayConnection(device: MeshDevice, protocol: RelayProtocol, options: JSONObject? = null,
                              usage: Int = protocol.usage): RelayConnection {
        val generation = sessionGeneration.get()
        val server = baseUrl
        val connection = ManagedRelayConnection(
            protocol = protocol,
            nodeId = device.nodeId,
            socketFactory = socketFactory,
            scope = scope,
            credentials = {
                val cookie = authCookie
                if (server != null && !cookie.isNullOrBlank()) RelayCredentials(server, cookie, relayCookie) else null
            },
            validSession = {
                generation == sessionGeneration.get() && controlConnected &&
                    !_clientState.value.requiresSignIn && _clientState.value.devicesCurrent &&
                    _clientState.value.devices.any { it.nodeId == device.nodeId }
            },
            availability = {
                val state = _clientState.value
                state.devices.firstOrNull { it.nodeId == device.nodeId }
                    ?.sessionAvailability(protocol, state.serverCapabilities) ?: SessionAvailability.Unknown
            },
            sendControl = ::sendControlJson,
            onFinished = { additionalRelays.remove(it) },
            onCertificateFailure = ::reportRelayCertificateFailure,
            options = AgentConsent.options(usage, requestUserConsent(), options),
            androidFileListings = device.isAndroidAgent && protocol == RelayProtocol.AgentFiles,
            usage = usage,
        )
        additionalRelays.add(connection)
        // Also covers a concurrent logout during creation; the stale object can never connect.
        if (generation != sessionGeneration.get()) connection.close()
        return if (device.isAndroidAgent && protocol == RelayProtocol.AgentFiles) {
            ru.papajon.meshcentralmobile.mesh.files.AndroidFilesConnection(connection, scope) { path ->
                createRelayConnection(device, RelayProtocol.AgentFileDownload, JSONObject().put("file", path))
            }
        } else connection
    }

    private fun closeAdditionalRelays() {
        // Invalidate before walking the registry so a concurrent creation cannot start in the gap.
        controlConnected = false
        sessionGeneration.incrementAndGet()
        amtControlDisconnected()
        portForwards.stopAll()
        concurrentSnapshot(additionalRelays).forEach { it.close() }
        clearChatNetworkCookie()
    }

    private fun closeChats() {
        chatIdentityGeneration.incrementAndGet()
        setChatSignInRejection(null)
        concurrentSnapshot(chats).forEach { it.close() }
    }

    private fun setChatSignInRejection(rejection: Close?) {
        chatSignInRejection = rejection
        _clientState.update { it.copy(chatVerificationPending = rejection != null) }
    }

    private fun invalidateChatNetworkBinding() {
        chatNetworkRevision++
        clearChatNetworkCookie()
    }

    private fun clearChatNetworkCookie() {
        chatRelayCookie = null
        rejectedChatCookies.clear()
        cancelChatCookieRefresh()
    }

    private fun cancelChatCookieRefresh() {
        chatCookieRefresh?.cancel()
        chatCookieRefresh = null
    }

    private fun refreshChatCookie(owner: String) {
        // All recovering chats share one request. A completed failure remains until an
        // explicit retry or a route change, so the chat's wait loop cannot keep signing in.
        if (chatCookieRefresh != null || sessionToken != null || chatSignInRejection != null) return
        val revision = chatNetworkRevision
        val generation = sessionGeneration.get()
        val profile = profileCredentialOperation
        if (profile != null && profile.whileCurrent { true } != true) return
        val primaryOnRoute = chatControlNetworkRevision == revision
        val request = if (primaryOnRoute) null else (controlRequest(token = null, isolated = true) ?: return)
        chatCookieRefresh = scope.launch(start = CoroutineStart.LAZY) {
            if (request == null) {
                if (sendControlJson(MeshControlMessages.authCookie())) delay(CHAT_COOKIE_REFRESH_TIMEOUT_MILLIS)
                return@launch
            }
            val authorization = withTimeoutOrNull(CHAT_COOKIE_REFRESH_TIMEOUT_MILLIS) {
                readChatRelayAuthorization(socketFactory, request, owner)
            } ?: return@launch
            fun applyAuthorization() {
                if (revision != chatNetworkRevision || generation != sessionGeneration.get() ||
                    _clientState.value.userId != owner || authRejected || certificateRejected || networkLossPending) return
                when (authorization) {
                    is ChatRelayAuthorization.Cookie ->
                        storeChatRelayCookie(authorization.value, isolated = true)
                    is ChatRelayAuthorization.SignInRequired ->
                        setChatSignInRejection(authorization.rejection)
                }
            }
            if (profile == null) applyAuthorization() else profile.whileCurrent(::applyAuthorization)
        }
        chatCookieRefresh?.start()
    }

    private fun storeChatRelayCookie(value: String?, isolated: Boolean) {
        if (value.isNullOrBlank() || value in rejectedChatCookies || value == chatRelayCookie?.value) return
        chatRelayCookie = ChatRelayCookie(value, chatCookieElapsedMillis(), isolated)
        cancelChatCookieRefresh()
    }

    private fun rejectChatCookie(cookie: ChatRelayCookie) {
        if (chatRelayCookie !== cookie) return
        rejectedChatCookies.add(cookie.value)
        chatRelayCookie = null
    }

    private fun currentChatCookie(): ChatRelayCookie? {
        val cookie = chatRelayCookie ?: return null
        if (chatCookieElapsedMillis() - cookie.receivedAt < CHAT_COOKIE_MAX_AGE_MILLIS) return cookie
        rejectChatCookie(cookie)
        return null
    }

    /** Messenger authenticates with authcookie.cookie (userid/domainid), not the agent rcookie. */
    fun createChat(device: MeshDevice, onBackgroundMessage: () -> Unit = {}, onEnded: () -> Unit = {}): ru.papajon.meshcentralmobile.mesh.chat.ChatController {
        val generation = chatIdentityGeneration.get()
        val owner = _clientState.value.userId
        val server = baseUrl
        fun valid(): Boolean {
            val state = _clientState.value
            if (generation != chatIdentityGeneration.get() || owner == null || owner != state.userId ||
                server != baseUrl || state.requiresSignIn || authRejected || certificateRejected) return false
            // An established browser relay does not depend on the agent or the control transport.
            // Recheck grants/deletion as soon as an authoritative snapshot is available.
            return !state.devicesCurrent || state.devices.firstOrNull { it.nodeId == device.nodeId }
                ?.let(ru.papajon.meshcentralmobile.mesh.chat.ChatProtocol::authorized) == true
        }
        val chat = ru.papajon.meshcentralmobile.mesh.chat.ChatController(
            scope = scope, socketFactory = socketFactory,
            request = {
                if (!valid() || !networkAvailable || networkLossPending || !controlConnected ||
                    !_clientState.value.devicesCurrent || server == null || owner == null) null
                else {
                    currentChatCookie()?.let { cookie ->
                        ru.papajon.meshcentralmobile.mesh.chat.ChatProtocol.request(server, device.nodeId, owner, cookie.value)
                            .newBuilder().tag(ChatRelayCookie::class.java, cookie).build()
                    } ?: run {
                        refreshChatCookie(owner)
                        null
                    }
                }
            },
            validSession = ::valid,
            refreshAuthorization = {
                (valid() && currentChatCookie() == null).also { stale ->
                    if (stale && chatCookieRefresh?.isCompleted == true) chatCookieRefresh = null
                }
            },
            onAuthorizationRejected = { request, earlyClose ->
                val cookie = request.tag(ChatRelayCookie::class.java)
                if (!valid() || cookie == null || (earlyClose && !cookie.isolated)) false
                else {
                    rejectChatCookie(cookie)
                    true
                }
            },
            signInRequired = { chatSignInRejection != null },
            invite = {
                val state = _clientState.value
                val target = state.devices.firstOrNull { it.nodeId == device.nodeId }
                valid() && controlConnected && target != null &&
                    ru.papajon.meshcentralmobile.mesh.chat.ChatProtocol.allowed(target, state.devicesCurrent) &&
                    sendControlJson(ru.papajon.meshcentralmobile.mesh.chat.ChatProtocol.invite(device.nodeId))
            },
            // The controller owns screen visibility and unread state, including another foreground tool.
            onIncoming = onBackgroundMessage,
            onFailure = { failure -> failure.serverCertificateFailure()?.let(::reportRelayCertificateFailure) },
            onClose = { chats.remove(it); chatDeviceIds.remove(it); onEnded() },
        )
        chats.add(chat)
        chatDeviceIds[chat] = device.nodeId
        val observer = scope.launch { clientState.collect { if (!valid()) chat.close() } }
        scope.launch {
            chat.state.first { it.phase == ru.papajon.meshcentralmobile.mesh.chat.ChatPhase.Closed }
            observer.cancel()
        }
        if (generation != chatIdentityGeneration.get()) chat.close()
        return chat
    }

    /** A user gesture hands a chat's challenge to the normal sign-in screen. */
    internal fun beginChatSignIn(chat: ChatController): Boolean {
        if (chat !in chats || chat.state.value.phase != ChatPhase.SignInRequired) return false
        return beginPendingChatSignIn()
    }

    /** A lost control connection can be recovered even after its originating chat is closed. */
    internal fun beginControlSignIn(): Boolean {
        if (!_clientState.value.controlVerificationRequired) return false
        return beginPendingChatSignIn()
    }

    private fun beginPendingChatSignIn(): Boolean {
        val rejection = chatSignInRejection ?: return false
        fun begin(): Boolean {
            val state = _clientState.value
            if (!state.requiresSignIn || state.twoFactorChallenge == null) handleClose(rejection)
            return true
        }
        val profile = profileCredentialOperation
        return if (profile == null) begin() else profile.whileCurrent(::begin) == true
    }

    /** Leaving the code screen cancels its attempt but keeps the challenge available. */
    internal fun cancelPendingChatSignIn(): Boolean {
        val rejection = chatSignInRejection ?: return false
        if (!_clientState.value.requiresSignIn) return false
        if (signInPreparation != null || !authRejected) {
            disconnectControl(manual = true, cancelSocket = true)
            explicitAttemptPending = false
            handleClose(rejection)
        }
        return true
    }

    fun reconnectDesktop() {
        if (amtOwnsDesktop) { amtDesktop.reconnect(); return }
        desktopState.value.device?.takeIf { it.isAndroidAgent }?.let { refreshPhoneInput(it.nodeId) }
        relay.reconnect()
    }

    fun requestRemoteRefresh(): Boolean = if (amtOwnsDesktop) amtDesktop.requestRefresh() else relay.requestRefresh()

    fun setRemoteQuality(jpegQuality: Int, frameRate: Int, scaling: Int = desktopState.value.quality.scaling): Boolean =
        relay.setQuality(jpegQuality, frameRate, scaling)

    fun setAppLocked(locked: Boolean) { relay.setAppLocked(locked); amtDesktop.setAppLocked(locked) }

    fun setRemoteInputSuppressed(suppressed: Boolean) { relay.setInputSuppressed(suppressed); amtDesktop.setInputSuppressed(suppressed) }

    fun setRemotePaused(paused: Boolean): Boolean {
        amtDesktop.setPaused(paused)
        return if (amtOwnsDesktop) true else relay.setPaused(paused)
    }

    fun selectRemoteDisplay(display: Int): Boolean = relay.selectDisplay(display)

    fun requestRemoteDisplays(): Boolean = relay.requestDisplays()

    fun sendRemoteDoubleClick(x: Int, y: Int): Boolean =
        if (amtOwnsDesktop) amtDesktop.sendMouseDoubleClick(x, y) else relay.sendDoubleClick(x, y)

    fun sendRemoteCtrlShiftEsc(): Boolean = if (amtOwnsDesktop) amtDesktop.sendCtrlShiftEsc() else relay.sendCtrlShiftEsc()

    fun disconnectDesktop() {
        pendingDesktopResume = false
        relay.disconnect()
        disconnectAmtDesktop()
        _clientState.update {
            it.copy(connectionState = if (controlConnected) ConnectionState.Authenticated else ConnectionState.Offline)
        }
    }

    fun logout(clearStoredCredentials: Boolean, clearRememberedDevice: Boolean = true) {
        selectDevice(null)
        closeChats()
        requestedNodes = null
        rememberDeviceRequested = false
        awaitingRememberCookie = false
        if (clearRememberedDevice) forgetRememberedDevice()
        isSiteAdmin = false
        userRemoveRights = null
        userGroupIds = emptySet()
        relay.disconnect()
        disconnectAmtDesktop()
        disconnectControl(manual = true)
        cookieJar.clear()
        sessionUsername = null
        sessionPassword = null
        sessionToken = null
        sessionLoginKey = null
        sessionCredentialRecord = null
        explicitAttemptPending = false
        authCookie = null
        relayCookie = null
        relay.updateRelayCredentials(null, null)
        clipboardRequest = null
        clipboardTimeoutJob?.cancel()
        _clipboardState.value = null
        if (clearStoredCredentials) secureVault.clearCredentials()
        _clientState.value = MeshClientState(
            connectionState = ConnectionState.Offline,
            message = UiText.Resource(R.string.runtime_session_ended),
        )
    }

    internal fun cancelPreparingSignIn(source: CredentialOperation?) {
        val preparing = signInPreparation ?: return
        if (preparing.source === source && !cancelPendingChatSignIn()) {
            logout(clearStoredCredentials = false, clearRememberedDevice = false)
        }
    }

    internal fun cancelPreparingSignIn() {
        signInPreparation?.let { cancelPreparingSignIn(it.source) }
    }

    /** Forget locally without ending an accepted session; a pending reply must not restore it. */
    fun forgetRememberedDevice() {
        synchronized(rememberedDeviceMonitor) { rememberedDeviceRevision.incrementAndGet() }
        rememberDeviceRequested = false
        awaitingRememberCookie = false
        secureVault.rememberedDevice.clear()
        _clientState.update { it.copy(rememberedDeviceExpiresAt = null) }
    }

    internal fun consumeSavedSignInWriteFailure(): Boolean =
        _clientState.getAndUpdate { it.copy(savedSignInWriteFailed = false) }.savedSignInWriteFailed

    override fun close() {
        closeChats()
        forwardSessionWatch.cancel()
        amtPolicyWatch.cancel()
        portForwards.close()

        selectionLookupJob?.cancel()
        retainedDeviceRefreshJob.cancel()
        deviceListPollJob?.cancel()
        phoneDesktopSyncJob.cancel()
        relay.disconnect()
        disconnectAmtDesktop()
        disconnectControl(manual = true)
        concurrentSnapshot(transportSockets).forEach { it.cancel() }
        transportSockets.clear()
        disposeTransport(okHttpClient)
    }

    // region clipboard

    /** "Get the clipboard from the PC" — the text is returned through [clipboardState]. */
    fun fetchClipboardFromRemote(device: MeshDevice): Boolean {
        if (!controlConnected) {
            _clipboardState.value = ClipboardTransfer(
                kind = ClipboardKind.Fetch,
                nodeId = device.nodeId,
                status = ClipboardStatus.Failed,
                detail = UiText.Resource(R.string.runtime_sign_in_before_clipboard),
            )
            return false
        }
        return startClipboardRequest(
            request = ClipboardRequest(kind = ClipboardKind.Fetch, nodeId = device.nodeId, tag = nextTag()),
            message = { tag -> MeshControlMessages.fetchClipboard(device.nodeId, tag) },
        )
    }

    /** "Send this text to the PC clipboard". */
    fun sendClipboardToRemote(device: MeshDevice, text: String): Boolean = sendClipboardToRemote(device) { text }

    internal fun sendClipboardToRemote(device: MeshDevice, readText: () -> String): Boolean {
        if (!controlConnected) {
            _clipboardState.value = ClipboardTransfer(
                kind = ClipboardKind.Send,
                nodeId = device.nodeId,
                status = ClipboardStatus.Failed,
                detail = UiText.Resource(R.string.runtime_sign_in_before_clipboard),
            )
            return false
        }
        if (_clientState.value.clipboardWriteRestricted(device.nodeId)) {
            _clipboardState.value = ClipboardTransfer(
                kind = ClipboardKind.Send,
                nodeId = device.nodeId,
                status = ClipboardStatus.Failed,
                detail = UiText.Resource(R.string.session_clipboard_write_restricted),
            )
            return false
        }
        val text = readText()
        if (text.isEmpty()) {
            _clipboardState.value = ClipboardTransfer(
                kind = ClipboardKind.Send,
                nodeId = device.nodeId,
                status = ClipboardStatus.Failed,
                detail = UiText.Resource(R.string.runtime_clipboard_text_required),
            )
            return false
        }
        return startClipboardRequest(
            request = ClipboardRequest(ClipboardKind.Send, device.nodeId, nextTag(), text = text),
            message = { tag -> MeshControlMessages.sendClipboard(device.nodeId, text, tag) },
        )
    }

    fun clearClipboardStatus() {
        clipboardTimeoutJob?.cancel()
        clipboardRequest = null
        _clipboardState.value = null
    }

    private fun startClipboardRequest(request: ClipboardRequest, message: (String?) -> JSONObject): Boolean {
        clipboardTimeoutJob?.cancel()
        clipboardRequest = request
        _clipboardState.value = ClipboardTransfer(
            kind = request.kind,
            nodeId = request.nodeId,
            text = request.text,
            status = ClipboardStatus.Pending,
            detail = if (request.kind == ClipboardKind.Fetch) {
                UiText.Resource(R.string.runtime_clipboard_waiting_fetch)
            } else {
                UiText.Resource(R.string.runtime_clipboard_sending)
            },
        )
        if (!sendControlJson(message(request.tag))) {
            clipboardRequest = null
            _clipboardState.value = ClipboardTransfer(
                kind = request.kind,
                nodeId = request.nodeId,
                status = ClipboardStatus.Failed,
                detail = UiText.Resource(R.string.runtime_control_channel_not_connected),
            )
            return false
        }
        clipboardTimeoutJob = scope.launch {
            delay(CLIPBOARD_TIMEOUT_MILLIS)
            val pending = clipboardRequest
            if (pending != null && pending.tag == request.tag) {
                clipboardRequest = null
                _clipboardState.value = ClipboardTransfer(
                    kind = pending.kind,
                    nodeId = pending.nodeId,
                    status = ClipboardStatus.Failed,
                    detail = if (pending.kind == ClipboardKind.Fetch) {
                        UiText.Resource(R.string.runtime_clipboard_fetch_timeout)
                    } else {
                        UiText.Resource(R.string.runtime_clipboard_send_unconfirmed)
                    },
                )
            }
        }
        return true
    }

    private fun handleClipboardMessage(message: ClipMessage) {
        val pending = clipboardRequest
        if (pending == null) {
            if (message.type == "getclip" && message.data != null) {
                _clipboardState.value = ClipboardTransfer(
                    kind = ClipboardKind.Fetch,
                    nodeId = "",
                    text = message.data,
                    status = ClipboardStatus.Success,
                    detail = UiText.Resource(R.string.runtime_clipboard_received),
                )
            }
            return
        }
        val matchesKind = when (pending.kind) {
            ClipboardKind.Fetch -> message.type == "getclip"
            ClipboardKind.Send -> message.type == "setclip"
        }
        if (!matchesKind) return
        clipboardTimeoutJob?.cancel()
        clipboardRequest = null
        _clipboardState.value = when {
            message.success == false -> ClipboardTransfer(
                kind = pending.kind,
                nodeId = pending.nodeId,
                status = ClipboardStatus.Failed,
                detail = UiText.Resource(R.string.runtime_clipboard_rejected),
            )

            pending.kind == ClipboardKind.Fetch -> {
                val text = message.data
                if (text == null) {
                    ClipboardTransfer(
                        kind = pending.kind,
                        nodeId = pending.nodeId,
                        status = ClipboardStatus.Failed,
                        detail = UiText.Resource(R.string.runtime_clipboard_empty_response),
                    )
                } else {
                    ClipboardTransfer(
                        kind = pending.kind,
                        nodeId = pending.nodeId,
                        text = text,
                        status = ClipboardStatus.Success,
                        detail = UiText.resource(R.string.runtime_clipboard_received_chars, text.length),
                    )
                }
            }

            else -> ClipboardTransfer(
                kind = pending.kind,
                nodeId = pending.nodeId,
                text = pending.text,
                status = ClipboardStatus.Success,
                detail = UiText.Resource(R.string.runtime_clipboard_sent),
            )
        }
    }

    // endregion

    override fun sendRemoteKey(remoteKeyCode: Int, down: Boolean, extended: Boolean): Boolean {
        if (amtOwnsDesktop) return amtDesktop.sendRemoteKey(remoteKeyCode, down, extended)
        return relay.sendRemoteKey(remoteKeyCode, down, extended)
    }

    override fun sendUnicodeText(text: String): Int {
        val sent = if (amtOwnsDesktop) amtDesktop.sendUnicodeText(text) else relay.sendUnicodeText(text)
        if (BuildConfig.DEBUG && sent > 0) {
            Log.d(TAG, "Forwarded $sent unicode key events to the remote session")
        }
        return sent
    }

    override fun sendCtrlAltDel(): Boolean = if (amtOwnsDesktop) amtDesktop.sendCtrlAltDel() else relay.sendCtrlAltDel()

    override fun sendMouseMove(x: Int, y: Int): Boolean =
        if (amtOwnsDesktop) amtDesktop.sendMouseMove(x, y) else relay.sendMouseMove(x, y)

    override fun sendMouseButton(x: Int, y: Int, button: MouseButton, down: Boolean): Boolean {
        if (amtOwnsDesktop) return amtDesktop.sendMouseButton(x, y, button, down)
        return relay.sendMouseButton(x, y, button, down)
    }

    override fun sendMouseClick(x: Int, y: Int, button: MouseButton): Boolean =
        if (amtOwnsDesktop) amtDesktop.sendMouseClick(x, y, button) else relay.sendMouseClick(x, y, button)

    override fun sendMouseDoubleClick(x: Int, y: Int): Boolean =
        if (amtOwnsDesktop) amtDesktop.sendMouseDoubleClick(x, y) else relay.sendDoubleClick(x, y)

    /** Intel AMT keeps the double tap it had before issue 61 (the interface default). */
    override fun sendMouseSecondClick(x: Int, y: Int, first: Pair<Int, Int>?): Pair<Int, Int>? =
        if (amtOwnsDesktop) amtDesktop.sendMouseSecondClick(x, y, first) else relay.sendMouseSecondClick(x, y, first)

    override fun sendMouseScroll(x: Int, y: Int, delta: Float): Boolean {
        if (amtOwnsDesktop) return amtDesktop.sendMouseScroll(x, y, delta)
        return relay.sendMouseScroll(x, y, delta)
    }

    private fun openControlSocket(cancelPrevious: Boolean = false) {
        if (networkLossPending) {
            waitingForNetwork = true
            return
        }
        signInPreparation?.let { pending ->
            val accessKey = pending.accessKey ?: return
            if (!networkAvailable) { waitForNetwork(); return }
            val opened = pending.operation.whileCurrent {
                fun open(): Boolean {
                    if (!signInWasExplicit && !allowsAutomaticSignIn()) return false
                    signInPreparation = null
                    openControlSocket(cancelPrevious)
                    return true
                }
                secureVault.whileSignInRecordsCurrent(pending.saved, accessKey, ::open)
            }
            if (opened != true) cancelPreparingSignIn(pending.source)
            return
        }
        val profile = profileCredentialOperation
        if (profile == null) openControlSocketForProfile(cancelPrevious)
        else profile.whileCurrent { openControlSocketForProfile(cancelPrevious) }
    }

    private fun openControlSocketForProfile(cancelPrevious: Boolean) {
        if (!canDispatchControlSignIn()) return
        val request = controlRequest(sessionToken) ?: return
        disconnectControl(manual = true, cancelSocket = cancelPrevious)
        sessionCredentialOperation = CredentialOperation(profileCredentialOperation)
        manualClose = false
        if (!networkAvailable) { waitForNetwork(); return }
        explicitAttemptPending = false
        chatControlNetworkRevision = chatNetworkRevision
        waitingForNetwork = false
        _clientState.update {
            it.copy(connectionState = ConnectionState.Connecting, message = UiText.Resource(R.string.runtime_opening_control_channel))
        }
        controlSocket = socketFactory.newWebSocket(request, controlListenerForCurrentSession())
    }

    // An explicit gesture permits the first dispatch. Automatic retry is restored only
    // for an accepted in-memory session or after the recovery restriction is lifted.
    private fun canDispatchControlSignIn(): Boolean =
        (chatSignInRejection == null || explicitAttemptPending && sessionToken != null) && canResumeControl()

    private fun canResumeControl(): Boolean =
        explicitAttemptPending || !_clientState.value.requiresSignIn || allowsAutomaticSignIn()

    private fun controlRequest(token: String?, isolated: Boolean = false, passwordOverride: String? = null): Request? {
        val url = baseUrl ?: return null
        val username = sessionUsername ?: return null
        val password = passwordOverride ?: sessionPassword ?: return null
        return Request.Builder()
            .url(MeshControlEndpoint.url(url, sessionLoginKey))
            .header(HEADER_MESH_AUTH, MeshAuth.headerValue(username, password, token))
            .tag(ControlCookieScope::class.java, ControlCookieScope(url.toString(), username, isolated))
            .build()
    }

    /** Control callbacks and profile/trust changes share the owner's Main scope. A late TLS result
     * must not authenticate, persist credentials or display a failure in a replacement session. */
    private fun controlListenerForCurrentSession(): WebSocketListener {
        val generation = sessionGeneration.get()
        val transport = okHttpClient
        val listener = ControlListener(tlsTransport.rememberedTrust, chatNetworkRevision)
        val eventOrder = Mutex()
        fun dispatch(action: suspend () -> Unit) {
            scope.launch {
                eventOrder.withLock {
                    if (generation == sessionGeneration.get() && transport === okHttpClient) action()
                }
            }
        }
        return object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) = dispatch { listener.onOpen(webSocket, response) }
            override fun onMessage(webSocket: WebSocket, text: String) = dispatch { listener.onFrame(webSocket, text) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = dispatch { listener.onFailure(webSocket, t, response) }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) = dispatch { listener.onClosing(webSocket, code, reason) }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dispatch { listener.onClosed(webSocket, code, reason) }
        }
    }

    private fun disconnectControl(manual: Boolean, cancelSocket: Boolean = false) {
        cancelControlHandoffCheck()
        sessionCredentialOperation.cancel()
        signInPreparation?.operation?.cancel()
        signInPreparation?.job?.cancel()
        signInPreparation = null
        cancelMembershipChecks()
        eventRefresh.cancel()
        awaitingRememberCookie = false
        controlRequests.disconnected()
        taskToolsBroker.disconnected()
        closeAdditionalRelays()
        relay.onControlLost()
        if (manual) manualClose = true
        synchronized(phoneInfoLock) {
            controlConnected = false
            deviceReadRevisions.clear()
            nodesPager.reset()
            externalNodes?.disconnected()
            externalNodes = null
            externalNodesRestoreEvents = false
            externalAmtObservation = null
            externalEventsResponseId = null
            nodesExternalBusy = false
            deferredNodes = null
            nodesWatchdog.complete()
            nodesTimeout?.cancel()
            nodesRefreshJob?.cancel()
            _clientState.update { it.copy(socketConnected = false, devicesCurrent = false, resolvingDeviceIds = emptySet(),
                devicePage = it.devicePage.copy(loading = false),
                devices = it.devices.map { device -> device.copy(remoteInput = PhoneRemoteInput.Unknown) }) }
            phoneInfoRequests.clear()
            syncPhoneDesktop()
        }
        controlReconnectJob?.cancel()
        controlReconnectJob = null
        authCookieJob?.cancel()
        authCookieJob = null
        val previous = controlSocket
        controlSocket = null
        if (cancelSocket) previous?.cancel() else previous?.close(1000, "control closed")
    }

    private fun requestControlSnapshot() {
        sendControlJson(MeshControlMessages.serverInfo())
        sendAmtObservedMeshes()
        requestNodes()
        sendControlJson(MeshControlMessages.authCookie())
    }

    private fun sendControlJson(json: JSONObject): Boolean {
        return controlSocket?.send(json.toString()) == true
    }

    private fun reconnectControl(@StringRes reasonRes: Int, networkFailure: Boolean = false) {
        if (singleAttempt || manualClose || authRejected || certificateRejected || !canDispatchControlSignIn()) return
        val backoff = controlRetry.nextDelay(networkFailure)
        if (backoff == null) {
            waitingForNetwork = false
            _clientState.update {
                it.copy(
                    connectionState = ConnectionState.Failed,
                    message = UiText.Resource(R.string.runtime_reconnect_exhausted),
                )
            }
            return
        }
        waitingForNetwork = networkFailure || networkLossPending
        _clientState.update {
            it.copy(
                connectionState = ConnectionState.Reconnecting,
                message = if (networkFailure) UiText.Resource(R.string.reliability_waiting_network) else UiText.resource(
                    reasonRes,
                    backoff / 1000,
                    controlRetry.serverRetries,
                    ConnectionRetryPolicy.MAX_SERVER_RETRIES,
                ),
            )
        }
        controlReconnectJob?.cancel()
        // No polling when Android reports no default network. DNS/connect failures on an
        // available network still get bounded backoff, since no new callback may arrive.
        if (!networkAvailable || networkLossPending) { controlReconnectJob = null; return }
        controlReconnectJob = scope.launch {
            delay(backoff)
            if (manualClose || authRejected || certificateRejected) return@launch
            openControlSocket()
        }
    }

    private fun mergeNodes(
        incoming: List<MeshDevice>,
        replaceAll: Boolean,
    ): List<MeshDevice> {
        val state = _clientState.value
        val merged = if (replaceAll) {
            DeviceListPolicy.retainSnapshot(incoming, state.devices, additionalRelays.map { it.nodeId }.toSet() + chatDeviceIds.values +
                listOfNotNull(desktopState.value.device?.nodeId) + state.resolvingDeviceIds, selectedDeviceId,
                state.devicePage.serverLimited, state.devicesCurrent)
        } else {
            val byId = state.devices.associateBy { it.nodeId }.toMutableMap()
            incoming.forEach { device ->
                val existing = byId[device.nodeId]
                byId[device.nodeId] = if (existing == null) device else mergeDevice(existing, device)
            }
            byId.values.toList()
        }
        val resolved = MeshControlParser.resolveRights(
            devices = merged,
            groups = state.groups,
            userId = state.userId,
            siteAdmin = state.userId != null && isSiteAdmin,
            userGroupIds = userGroupIds,
            manageAllDeviceGroups = _clientState.value.serverCapabilities.manageAllDeviceGroups,
            removeRights = userRemoveRights,
        )
        return sortDevices(resolved)
    }

    private var isSiteAdmin = false
    private var userRemoveRights: Int? = null
    private var userGroupIds: Set<String> = emptySet()

    /** Keeps fields the server does not resend (for example `agent` on `changenode`). */
    private fun mergeDevice(existing: MeshDevice, incoming: MeshDevice): MeshDevice {
        return incoming.copy(
            name = incoming.name.takeUnless { it == incoming.nodeId } ?: existing.name,
            meshId = incoming.meshId.ifBlank { existing.meshId },
            meshName = incoming.meshName.ifBlank { existing.meshName },
            icon = if (incoming.icon != 0) incoming.icon else existing.icon,
            osDescription = incoming.osDescription.ifBlank { existing.osDescription },
            ipAddress = incoming.ipAddress.ifBlank { existing.ipAddress },
            mtype = if (incoming.mtype != 0) incoming.mtype else existing.mtype,
            agentId = incoming.agentId ?: existing.agentId,
            agentVersion = incoming.agentVersion ?: existing.agentVersion,
            agentCore = incoming.agentCore ?: existing.agentCore,
            agentCaps = incoming.agentCaps ?: existing.agentCaps,
            rights = incoming.rights ?: existing.rights,
            host = incoming.host ?: existing.host,
            sshPort = incoming.sshPort ?: existing.sshPort,
            rightsByUser = incoming.rightsByUser,
            relayNodeId = incoming.relayNodeId ?: existing.relayNodeId,
            conn = if (incoming.connectivityKnown) incoming.conn else existing.conn,
            connectivityKnown = incoming.connectivityKnown || existing.connectivityKnown,
            battery = when {
                incoming.connectivityKnown && incoming.conn and 1 == 0 -> null
                incoming.sessionsKnown -> incoming.battery
                else -> existing.battery
            },
            sessionsKnown = incoming.sessionsKnown || existing.sessionsKnown,
            windowsSecurity = existing.windowsSecurity.updatedBy(incoming.windowsSecurity),
            lastBootMillis = if (incoming.lastBootKnown) incoming.lastBootMillis else existing.lastBootMillis,
            lastBootKnown = incoming.lastBootKnown || existing.lastBootKnown,
            intelAmt = ru.papajon.meshcentralmobile.mesh.amt.IntelAmtInfo.merge(existing.intelAmt, incoming.intelAmt),
            remoteInput = existing.remoteInput.takeUnless { incoming.connectivityKnown && incoming.conn and 1 == 0 }
                ?: PhoneRemoteInput.Unknown,
        )
    }

    private fun applyGroups(groups: List<MeshGroup>, fresh: Boolean = false) {
        val state = _clientState.value
        val groupGrants = MeshControlParser.resolveRights(
            groups.map { MeshDevice("", it.id, "") }, groups, state.userId, isSiteAdmin,
            userGroupIds, state.serverCapabilities.manageAllDeviceGroups, userRemoveRights,
        ).associate { it.meshId to it.rights }
        val named = groups.map { it.copy(rights = groupGrants[it.id]) }
        val namesById = named.associateBy { it.id }
        val devices = MeshControlParser.resolveRights(
            devices = state.devices,
            groups = named,
            userId = state.userId,
            siteAdmin = isSiteAdmin,
            userGroupIds = userGroupIds,
            manageAllDeviceGroups = _clientState.value.serverCapabilities.manageAllDeviceGroups,
            removeRights = userRemoveRights,
        ).map { device ->
            device.copy(meshName = namesById[device.meshId]?.name ?: device.meshName)
        }.sortedWith(DeviceListUpdates.comparator)
        _clientState.update {
            it.copy(groups = named, devices = devices,
                clipboardRights = if (fresh) it.clipboardRights.copy(meshesCurrent = true, uncertainMeshes = emptySet())
                    else it.clipboardRights)
        }
        syncPhoneDesktop()
    }

    private fun handleNodeEvent(event: MeshNodeEvent) = synchronized(phoneInfoLock) {
        val previous = when (event) {
            is MeshNodeEvent.NodeChanged -> _clientState.value.devices.firstOrNull { it.nodeId == event.device.nodeId }
            is MeshNodeEvent.NodeAdded -> _clientState.value.devices.firstOrNull { it.nodeId == event.device.nodeId }
            else -> null
        }
        val reconcile = DeviceListPolicy.refreshForEvent(_clientState.value.devicePage, event, previous)
        taskToolsBroker.nodeEvent(event)
        when (event) {
            is MeshNodeEvent.DeviceSessions -> _clientState.update { state ->
                state.copy(devices = state.devices.map { device ->
                    if (device.nodeId == event.nodeId) device.copy(
                        battery = event.battery.takeUnless { device.connectivityKnown && device.conn and 1 == 0 },
                        sessionsKnown = true,
                    ) else device
                })
            }
            is MeshNodeEvent.NodeConnected -> {
                val state = _clientState.value
                val device = state.devices.firstOrNull { it.nodeId == event.nodeId }
                if (device != null) {
                    val updated = device.copy(conn = event.conn, pwr = event.pwr, connectivityKnown = true,
                        remoteInput = device.remoteInput.takeIf { device.conn and 1 != 0 && event.conn and 1 != 0 }
                            ?: PhoneRemoteInput.Unknown,
                        battery = device.battery.takeIf { event.conn and 1 != 0 })
                    _clientState.update { it.copy(devices = DeviceListUpdates.upsert(it.devices, updated)) }
                }
            }

            is MeshNodeEvent.NodeChanged -> upsertDevice(event.device)
            is MeshNodeEvent.NodeAdded -> {
                deviceReadRevisions.invalidate(event.device.nodeId)
                if (!_clientState.value.devicePage.serverLimited || _clientState.value.devicePage.completeSnapshot) upsertDevice(event.device)
                refreshDevicePageSoon()
            }
            is MeshNodeEvent.NodeRemoved -> {
                deviceReadRevisions.invalidate(event.nodeId)
                membershipChecks.remove(event.nodeId)
                val devices = _clientState.value.devices.filterNot { it.nodeId == event.nodeId }
                _clientState.update { state ->
                    val page = state.devicePage
                    val ids = page.nodeIds.orEmpty() - event.nodeId
                    state.copy(devices = devices, devicePage = if (page.completeSnapshot)
                        page.copy(nodeIds = ids, totalCount = ids.size, returnedCount = ids.size) else page)
                }
            }

            is MeshNodeEvent.MeshChanged -> {
                if (event.nodeId != null && event.meshId != null) {
                    _clientState.value.devices.firstOrNull { it.nodeId == event.nodeId }?.let { moved ->
                        upsertDevice(moved.copy(meshId = event.meshId,
                            meshName = _clientState.value.groups.firstOrNull { it.id == event.meshId }?.name ?: event.meshId))
                    }
                }
                if (event.meshId != null) eventRefresh.request()
            }
            is MeshNodeEvent.MeshDeleted -> eventRefresh.request()
        }
        val named = when (event) {
            is MeshNodeEvent.NodeAdded -> event.device
            is MeshNodeEvent.NodeChanged -> event.device
            else -> null
        }?.takeIf { it.name != it.nodeId }
        named?.let { membershipChecks.observeName(it.nodeId, it.name) }
        if (DeviceListPolicy.membershipCandidate(_clientState.value.devicePage,event,previous)) {
            val changed = when(event) {
                is MeshNodeEvent.NodeAdded -> event.device
                is MeshNodeEvent.NodeChanged -> event.device.takeIf { it.name != it.nodeId && it.name != previous?.name }
                else -> null
            }
            if(changed!=null) refreshFilteredSnapshotNode(changed)
        }
        if (reconcile) refreshDevicePageSoon()
        val invalidated = when (event) {
            is MeshNodeEvent.NodeConnected -> event.nodeId
            is MeshNodeEvent.NodeRemoved -> event.nodeId
            is MeshNodeEvent.NodeChanged -> event.device.nodeId.takeIf { event.device.connectivityKnown && event.device.conn and 1 == 0 }
            else -> null
        }
        if (invalidated != null) {
            phoneInfoRequests.remove(invalidated)
            updatePhoneInput(invalidated, PhoneRemoteInput.Unknown)
            if (event is MeshNodeEvent.NodeConnected && event.conn and 1 != 0 &&
                desktopState.value.device?.nodeId == invalidated) refreshPhoneInput(invalidated)
        }
        syncPhoneDesktop()
    }

    private fun upsertDevice(device: MeshDevice, addressed: Boolean = false) {
        _clientState.update { state ->
            val existing = state.devices.firstOrNull { it.nodeId == device.nodeId }
            if (!addressed && existing == null && state.devicePage.serverLimited &&
                (!state.devicePage.completeSnapshot || !DeviceListPolicy.admits(state.devicePage, device))) return@update state
            val merged = if (existing != null) mergeDevice(existing, device) else device
            val withRights = MeshControlParser.resolveRights(
                devices = listOf(merged),
                groups = state.groups,
                userId = state.userId,
                siteAdmin = isSiteAdmin,
                userGroupIds = userGroupIds,
                manageAllDeviceGroups = state.serverCapabilities.manageAllDeviceGroups,
                removeRights = userRemoveRights,
            ).first().let { resolved ->
                resolved.copy(meshName = state.groups.firstOrNull { it.id == resolved.meshId }?.name ?: resolved.meshName)
            }
            state.copy(devices = DeviceListUpdates.upsert(state.devices, withRights),
                devicePage = if (addressed) state.devicePage else DeviceListPolicy.snapshotMembership(state.devicePage, withRights))
        }
    }

    private fun sortDevices(devices: List<MeshDevice>): List<MeshDevice> {
        return devices.sortedWith(DeviceListUpdates.comparator)
    }

    private inner class ControlListener(
        private val rememberedTrust: RememberedDeviceTrust?,
        private val openedOnNetworkRevision: Long,
    ) : WebSocketListener() {
        private var opened = false
        private var closing = false
        override fun onOpen(webSocket: WebSocket, response: Response) {
            if (controlSocket !== webSocket) return
            opened = true
            controlConnected = true
            // MeshCentral checks credentials only after the upgrade, so an open socket does not
            // restore the retry budget; `userinfo` does.
            _clientState.update {
                it.copy(
                    connectionState = ConnectionState.Authenticated,
                    message = UiText.Resource(R.string.runtime_control_authorized),
                    socketConnected = true,
                    clipboardRights = ClipboardRights(),
                    lastError = null,
                )
            }
            requestControlSnapshot()
        }

        suspend fun onFrame(webSocket: WebSocket, text: String) {
            if (controlSocket !== webSocket || closing) return
            val frame = ru.papajon.meshcentralmobile.mesh.control.ControlFrameDecoder.decode(text) ?: return
            val tag = frame.optText("tag")
            if (frame.optText("action") == "meshes" && tag.startsWith(CONTROL_HANDOFF_TAG_PREFIX)) {
                val check = controlHandoffCheck
                if (check != null && check.socket === webSocket && check.tag == tag && frame.optJSONArray("meshes") != null) {
                    cancelControlHandoffCheck()
                }
                return
            }
            if (acceptNodesControl(frame)) return
            val change = frame.takeIf { it.optText("action") == "event" }?.optJSONObject("event")
            if (change?.optText("action") == "sysinfohash") refreshPhoneInput(change.optText("nodeid"))
            taskToolsBroker.accept(frame)
            val consumed = controlRequests.accept(frame)
            // Targeted verification replies have their own consumers, including after a timeout.
            if (ru.papajon.meshcentralmobile.mesh.control.ControlRequestBroker.isIsolatedSnapshot(frame)) return
            when (val event = MeshControlParser.parse(frame, text.length)) {
                is ServerInfo -> {
                    synchronized(phoneInfoLock) {
                        amtConnection.serverInfo(event.capabilities)
                        observedAmtTarget()?.let {
                            val revision = it.revision
                            it.serverInfo(event.capabilities)
                            amtEvidenceChanged(it, revision)
                        }
                    }
                    nodesPager.configureLimit(event.capabilities.maxDeviceView)
                    _clientState.update {
                        it.copy(serverName = event.name ?: it.serverName, serverCapabilities = event.capabilities,
                            clipboardRights = it.clipboardRights.copy(serverKnown = event.capabilities.amtGlobalPolicyKnown))
                    }
                    applyGroups(_clientState.value.groups)
                }

                is UserInfo -> {
                    // Acceptance consumes the code even if the socket changes while saving.
                    val shouldRemember = rememberDeviceRequested && MeshAuth.isVerificationCode(sessionToken)
                    val answeredChatSignIn = chatSignInRejection != null && MeshAuth.isVerificationCode(sessionToken)
                    val rememberRevision = rememberedDeviceRevision.get()
                    rememberDeviceRequested = false
                    sessionToken = null
                    // Acceptance is the only place that persists a sign-in. Preserve callback
                    // ordering and discard results from a replaced socket or a signed-out profile.
                    val generation = sessionGeneration.get()
                    val operation = sessionCredentialOperation
                    val user = sessionUsername
                    val pass = sessionPassword
                    val server = baseUrl?.toString()
                    val expected = sessionCredentialRecord
                    val challenge = explicitSignInChallenge()
                    val explicit = signInWasExplicit
                    val saveFailed = if (user != null && pass != null && server != null && expected != null) {
                        val saved = withContext(Dispatchers.IO) {
                            try {
                                secureVault.saveAcceptedCredentials(user, pass, server, expected, operation, challenge, explicit) {
                                    generation == sessionGeneration.get()
                                }
                            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                throw cancelled
                            } catch (_: Exception) {
                                null
                            }
                        }
                        if (generation != sessionGeneration.get() || controlSocket !== webSocket ||
                            operation.whileCurrent { true } == null
                        ) return
                        if (saved != null) sessionCredentialRecord = saved
                        saved == null && !singleAttempt
                    } else false
                    val completedChatSignIn = answeredChatSignIn && event.userId != null
                    if (completedChatSignIn) chatSignInRejection = null
                    if (event.userId != null) synchronized(phoneInfoLock) {
                        val first = amtConnection.login == null
                        val owner = amtConnection.login?.userId
                        if (owner == null || owner == event.userId) amtConnection.userInfo(event)
                        observedAmtTarget()?.let { target ->
                            if (target.owner != event.userId) {
                                if (target === amtAccess) endAmtAccess(AmtAccessLoss.SignInRefused)
                                else {
                                    val prompted = amtPromptTarget === target
                                    amtEntry = null
                                    dismissAmtSignIn()
                                    if (prompted) _amtSignInResult.value = AmtSignInResult(target.nodeId, AmtAccessLoss.SignInRefused.reason)
                                }
                            }
                            else {
                                val revision = target.revision
                                if (first) amtConnection.seed(target)
                                else target.event(AmtRightsEvent.Account(event, committed = true))
                                amtEvidenceChanged(target, revision)
                            }
                        }
                    }
                    else synchronized(phoneInfoLock) {
                        amtConnection.login?.let { authenticated ->
                            val invalid = AmtRightsEvent.Account(authenticated.copy(amtRightsValid = false), committed = true)
                            amtConnection.event(invalid)
                            observedAmtTarget()?.let {
                                val revision = it.revision
                                it.event(invalid)
                                amtEvidenceChanged(it, revision)
                            }
                        }
                    }
                    controlRetry.reset()
                    waitingForNetwork = false
                    isSiteAdmin = event.siteAdmin
                    userRemoveRights = event.removeRights
                    userGroupIds = event.userGroupIds
                    _clientState.update { state ->
                        state.copy(
                            userId = event.userId ?: state.userId,
                            clipboardRights = state.clipboardRights.copy(account = event),
                            requiresSignIn = false,
                            twoFactorChallenge = state.twoFactorChallenge.takeUnless { completedChatSignIn },
                            chatVerificationPending = chatSignInRejection != null,
                            agentInstallAllowed = event.agentInstallAllowed,
                            serverName = state.serverName ?: event.name,
                            savedSignInWriteFailed = state.savedSignInWriteFailed || (saveFailed && state.requiresSignIn),
                        )
                    }
                    applyGroups(_clientState.value.groups)
                    if (shouldRemember && rememberedTrust != null && rememberRevision == rememberedDeviceRevision.get()) {
                        operation.whileCurrent {
                            awaitingRememberCookie = sendControlJson(MeshControlMessages.twoFactorCookie())
                        }
                    }
                    sendAmtObservedMeshes()
                    if (DeviceListPolicy.needsInitialSnapshot(nodesPager.pending, _clientState.value.devicesCurrent)) requestNodes()
                }

                is Meshes -> {
                    synchronized(phoneInfoLock) { observeAmtMeshes(amtMeshReads.remove(frame.optText("tag")), frame) }
                    applyGroups(event.groups, fresh = true)
                }

                is Nodes -> synchronized(phoneInfoLock) {
                    val wireResponse = nodesPager.acceptsWireResponse(event)
                    val olderThanRepair = browserCoverageNeedsRepair && browserCoverageRequestRevision != browserCoverageRevision
                    val checksRepair = browserCoverageNeedsRepair && !olderThanRepair && nodesPager.acceptsCurrentIntent(event)
                    val changesCoverage = wireResponse && (!browserCoverageNeedsRepair || checksRepair)
                    val coverage = if (changesCoverage) {
                        val observed = readAmtEventCoverage(frame, event)
                        if (checksRepair && nodesPager.restoringEvents && !restoredAmtEvents(frame, observed))
                            AmtEventCoverage.Unknown else observed
                    } else null
                    if (coverage != null) updateAmtEventCoverage(coverage, reconcile = false)
                    val read = amtBrowserRead?.takeIf { nodesPager.acceptsCorrelatedRows(event, it.target.nodeId) }
                    val result = nodesPager.accept(event)
                    read?.let { read ->
                        if (read.id == event.responseId && read.target === observedAmtTarget() && read.revision == read.target.revision) {
                            val target = read.target
                            observeAmtNode(target, frame, event, addressed = false)
                        }
                    }
                    if (changesCoverage) amtAccess?.let(::applyAmtAccess)
                    if (result.next != null) { sendNodesRequest(result.next); return@synchronized }
                    if (result.failed) {
                        nodesTimeout?.cancel(); nodesWatchdog.complete(); finishNodesFailure()
                        if (wireResponse && olderThanRepair) repairBrowserCoverageWhenIdle()
                        return@synchronized
                    }
                    val incoming = result.devices ?: return@synchronized
                    if (checksRepair && coverage != null && coverage != AmtEventCoverage.Unknown) browserCoverageNeedsRepair = false
                    if (!browserCoverageNeedsRepair) nodesSubscriptionDirty = false
                    nodesTimeout?.cancel()
                    nodesWatchdog.complete()
                    if (deferredNodes == null) result.page?.let { requestedNodes = DeferredNodes(it.filter, it.collecting, it.skip, it.requestedIds) }
                    val devices = mergeNodes(incoming, replaceAll = true)
                    phoneInfoRequests.keys.retainAll(devices.map { it.nodeId }.toSet())
                    taskToolsBroker.nodesSnapshot(incoming)
                    _clientState.update {
                        it.copy(
                            connectionState = if (it.connectionState == ConnectionState.Connecting) {
                                ConnectionState.Authenticated
                            } else {
                                it.connectionState
                            },
                            devices = devices,
                            devicePage = result.page ?: it.devicePage.copy(loading = false),
                            devicesCurrent = true,
                            clipboardRights = it.clipboardRights.copy(uncertainNodes = emptySet()),
                            lastError = null,
                            message = UiText.resource(
                                R.string.runtime_devices_loaded,
                                devices.size,
                                devices.count { device -> device.online },
                            ),
                        )
                    }
                    if (wireResponse && olderThanRepair) repairBrowserCoverageWhenIdle()
                    syncPhoneDesktop()
                    desktopState.value.device?.takeIf { it.isAndroidAgent && it.remoteInput == PhoneRemoteInput.Unknown }
                        ?.let { refreshPhoneInput(it.nodeId) }
                }

                is AuthCookie -> {
                    authCookie = event.cookie
                    synchronized(phoneInfoLock) {
                        amtAuthCookie = event.cookie
                        amtAccess?.let(::applyAmtAccess)
                    }
                    if (openedOnNetworkRevision == chatNetworkRevision) {
                        storeChatRelayCookie(event.cookie, isolated = false)
                    }
                    relayCookie = event.relayCookie
                    relay.updateRelayCredentials(event.cookie, event.relayCookie)
                    relay.onControlAvailable()
                    scheduleAuthCookieRefresh()
                    if (appForeground && pendingDesktopResume && controlConnected) {
                        pendingDesktopResume = false
                        relay.resumeAfterBackground(controlReady = true)
                    }
                }

                is MeshControlEvent.TwoFactorCookie -> {
                    if (awaitingRememberCookie && !_clientState.value.requiresSignIn) {
                        awaitingRememberCookie = false
                        val server = baseUrl?.toString()
                        val user = sessionUsername
                        if (server != null && user != null && event.cookie != null && rememberedTrust != null) {
                            val days = rememberCookieDays
                            val generation = sessionGeneration.get()
                            val revision = rememberedDeviceRevision.get()
                            val operation = CredentialOperation(sessionCredentialOperation, rememberedDeviceMonitor)
                            fun isCurrent() = generation == sessionGeneration.get() && revision == rememberedDeviceRevision.get()
                            val expires = withContext(Dispatchers.IO) {
                                try {
                                    secureVault.rememberedDevice.saveIfCurrent(server, user, event.cookie, days, rememberedTrust,
                                        operation, ::isCurrent)
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    throw cancelled
                                } catch (_: Exception) {
                                    null
                                }
                            }
                            if (expires != null && isCurrent() && controlSocket === webSocket)
                                _clientState.update { it.copy(rememberedDeviceExpiresAt = expires) }
                        }
                    }
                }

                is NodeUpdated -> {
                    synchronized(phoneInfoLock) { handleAmtEvent(event.event, event.amtRights) }
                    _clientState.update { it.copy(clipboardRights = it.clipboardRights.changed(event)) }
                    handleNodeEvent(event.event)
                }

                is ClipMessage -> handleClipboardMessage(event)

                is RoutingResult -> {
                    if (!consumed && event.result != null && !event.result.equals("OK", ignoreCase = true)) {
                        additionalRelays.firstOrNull { it.responseId == event.responseId }?.routingFailed()
                        _clientState.update {
                            it.copy(
                                message = UiText.resource(
                                    R.string.runtime_routing_failed,
                                    UiText.Literal(event.result),
                                ),
                            )
                        }
                    }
                }

                is Close -> handleClose(event)

                is MeshControlEvent.Unknown -> Unit
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            if (controlSocket !== webSocket) return
            cancelControlHandoffCheck()
            eventRefresh.cancel()
            t.serverCertificateFailure()?.let { rejectCertificate(it); return }
            controlRequests.disconnected()
            taskToolsBroker.disconnected()
            val reason = MeshConnectionError.describe(t, response?.code)
            val credentialsRejected = response?.code == 401 || response?.code == 403
            val refusedPrompt = if (credentialsRejected) synchronized(phoneInfoLock) {
                amtPromptTarget?.let { AmtSignInResult(it.nodeId, reason) }
            } else null
            closeAdditionalRelays()
            if (relay.hasActiveSession()) pendingDesktopResume = true
            controlConnected = false
            Log.w(TAG, "Control socket failed: ${t.javaClass.simpleName}")
            // The server already gave its close reason: a broken transport afterwards must neither
            // replace that reason nor retry the rejected credentials.
            if (authRejected) {
                _clientState.update { it.copy(socketConnected = false, devicesCurrent = false) }
                return
            }
            // A rate-limited throwaway refresh must latch without retries. The main client keeps
            // HTTP 429 as an ordinary reconnect: the cookie/remembered-device record is not proof
            // of bad credentials and must survive until the server accepts or rejects the login.
            authRejected = credentialsRejected || (singleAttempt && response?.code == 429)
            if (credentialsRejected) forgetRememberedDevice()
            _clientState.update {
                it.copy(
                    connectionState = ConnectionState.Failed,
                    socketConnected = false,
                    devicesCurrent = false,
                    requiresSignIn = it.requiresSignIn || authRejected,
                    lastError = reason,
                    message = reason,
                )
            }
            if (authRejected) synchronized(phoneInfoLock) {
                refusedPrompt?.let { _amtSignInResult.value = it }
                endAmtAccess(AmtAccessLoss.SignInRefused)
            }
            reconnectControl(R.string.runtime_control_failure_reconnecting,
                ConnectionRetryPolicy.isNetworkFailure(t, response?.code, opened, networkAvailable && !networkLossPending))
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            // MeshCentral's `ws.close()` has no status code (reported as 1005), and OkHttp throws
            // when a reserved code is echoed. Answer with a normal closure instead.
            if (controlSocket === webSocket) {
                cancelControlHandoffCheck()
                closing = true
                amtControlDisconnected()
                webSocket.close(1000, null)
            }
        }

        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
            if (controlSocket !== webSocket) return
            cancelControlHandoffCheck()
            eventRefresh.cancel()
            controlRequests.disconnected()
            taskToolsBroker.disconnected()
            closeAdditionalRelays()
            if (relay.hasActiveSession()) pendingDesktopResume = true
            controlConnected = false
            if (manualClose || authRejected) {
                _clientState.update {
                    it.copy(
                        connectionState = if (manualClose) ConnectionState.Offline else ConnectionState.Failed,
                        socketConnected = false,
                        devicesCurrent = false,
                    )
                }
                return
            }
            _clientState.update {
                it.copy(
                    connectionState = ConnectionState.Failed,
                    socketConnected = false,
                    devicesCurrent = false,
                    lastError = UiText.Resource(R.string.runtime_connection_lost),
                    message = UiText.Resource(R.string.runtime_connection_lost),
                )
            }
            reconnectControl(R.string.runtime_control_closed_reconnecting)
        }
    }

    private fun handleClose(event: Close) {
        val failure = MeshAuthDiagnostics.classify(event.cause, event.message)
        if (failure == MeshAuthFailure.BadCredentials || failure == MeshAuthFailure.TwoFactorRequired) {
            forgetRememberedDevice()
            sessionToken = null
        }
        authRejected = failure != MeshAuthFailure.Unknown || event.cause.equals("noauth", ignoreCase = true)
        if (event.twoFactorChallenge != null && chatSignInRejection != null) chatSignInRejection = event
        val challenge = event.twoFactorChallenge ?: chatSignInRejection?.twoFactorChallenge
        if (challenge != null) rememberCookieDays = challenge.twoFactorCookieDays
        val description = MeshAuthDiagnostics.describe(failure, challenge)
        if (authRejected) synchronized(phoneInfoLock) {
            amtPromptTarget?.let { closeAmtPrompt(it, description) }
            endAmtAccess(if (failure == MeshAuthFailure.SessionLimit) AmtAccessLoss.VerificationFailed(description)
                else AmtAccessLoss.SignInRefused)
        }
        closeAdditionalRelays()
        Log.w(TAG, "Control channel rejected authentication: $failure")
        _clientState.update {
            it.copy(
                connectionState = ConnectionState.Failed,
                socketConnected = false,
                devicesCurrent = false,
                requiresSignIn = it.requiresSignIn || authRejected && failure != MeshAuthFailure.SessionLimit,
                twoFactorChallenge = challenge,
                lastError = description,
                message = description,
            )
        }
        controlSocket?.close(1000, null)
    }

    private fun scheduleAuthCookieRefresh() {
        authCookieJob?.cancel()
        authCookieJob = scope.launch {
            delay(AUTH_COOKIE_REFRESH_MILLIS)
            if (controlConnected) sendControlJson(MeshControlMessages.authCookie())
        }
    }

    private fun nextTag(): String = "android-${System.currentTimeMillis()}"

    private fun String.toHttpUrlOrNullNormalized(): HttpUrl? {
        val candidate = trim()
        if (candidate.isBlank()) return null
        return (if (candidate.endsWith("/")) candidate else "$candidate/").toHttpUrlOrNull()
    }

    private data class ClipboardRequest(
        val kind: ClipboardKind,
        val nodeId: String,
        val tag: String?,
        val text: String? = null,
    )

    companion object {
        private const val AMT_ACCESS_RETRY_MILLIS = 750L
        private const val AMT_ACCESS_DEADLINE_MILLIS = 18_000L

        /** The production socket factory and JVM tests share this request-tag dispatch. */
        internal fun transportFor(request: Request, base: OkHttpClient, control: () -> OkHttpClient): OkHttpClient =
            if (request.tag(ru.papajon.meshcentralmobile.forward.RawTcpTransport::class.java) != null)
                ru.papajon.meshcentralmobile.forward.RawTcpTransport.client(base)
            else control()

        const val HEADER_MESH_AUTH = "x-meshauth"
        private const val TAG = "MeshCentralClient"

        private const val CLIPBOARD_TIMEOUT_MILLIS = 15_000L
        private const val CONTROL_HANDOFF_TIMEOUT_MILLIS = 5_000L
        private const val CHAT_COOKIE_REFRESH_TIMEOUT_MILLIS = 10_000L
        // MeshCentral validates the relay's auth cookie with a 60-minute window.
        private const val CHAT_COOKIE_MAX_AGE_MILLIS = 55 * 60_000L
        internal const val CONTROL_HANDOFF_TAG_PREFIX = "android-handoff-"
        private const val AUTH_COOKIE_REFRESH_MILLIS = 25 * 60 * 1000L
    }
}

/** Two-factor delivery channels MeshCentral can use. */
enum class TwoFactorChannel(val requestToken: String) {
    Email(MeshAuth.REQUEST_EMAIL_TOKEN),
    Sms(MeshAuth.REQUEST_SMS_TOKEN),
    Push(MeshAuth.REQUEST_PUSH_TOKEN),
}
