package ru.papajon.meshcentralmobile.mesh.amt

import kotlinx.coroutines.CompletableDeferred
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent
import ru.papajon.meshcentralmobile.mesh.MeshAuthDiagnostics
import ru.papajon.meshcentralmobile.mesh.MeshAuthFailure
import ru.papajon.meshcentralmobile.mesh.MeshControlMessages
import ru.papajon.meshcentralmobile.mesh.MeshControlParser
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshGroup
import ru.papajon.meshcentralmobile.mesh.MeshNodeEvent
import ru.papajon.meshcentralmobile.mesh.MeshServerCapabilities
import ru.papajon.meshcentralmobile.mesh.TwoFactorChallenge
import ru.papajon.meshcentralmobile.mesh.control.ControlFrameDecoder
import ru.papajon.meshcentralmobile.mesh.control.ControlReplyPolicy
import ru.papajon.meshcentralmobile.mesh.tls.ServerCertificateFailure
import ru.papajon.meshcentralmobile.mesh.tls.serverCertificateFailure
import java.util.UUID

internal data class AmtSignedInSnapshot(
    val user: MeshControlEvent.UserInfo,
    val server: MeshServerCapabilities,
    val device: MeshDevice,
    val groups: List<MeshGroup>,
)

internal sealed interface AmtProofOutcome {
    data class Confirmed(val snapshot: AmtSignedInSnapshot) : AmtProofOutcome
    data class Challenge(val challenge: TwoFactorChallenge) : AmtProofOutcome
    data class Rejected(val failure: MeshAuthFailure, val retryable: Boolean = failure == MeshAuthFailure.BadCredentials) : AmtProofOutcome
    data class Revoked(val loss: AmtAccessLoss) : AmtProofOutcome
    data class Trust(val failure: ServerCertificateFailure) : AmtProofOutcome
    data object IdentityChanged : AmtProofOutcome
    data object Unavailable : AmtProofOutcome
}

internal fun JSONObject.amtMeshes(tag: String? = null): List<MeshGroup>? {
    val array = optJSONArray("meshes") ?: return null
    if (tag != null && optString("tag") != tag || ControlReplyPolicy.failure("meshes", this) != null) return null
    val groups = (MeshControlParser.parse(this) as? MeshControlEvent.Meshes)?.groups ?: return null
    if (groups.size != array.length() || groups.any { !it.id.startsWith("mesh/") } ||
        groups.map { it.id }.toSet().size != groups.size) return null
    if ((0 until array.length()).any { i ->
            val mesh = array.optJSONObject(i)
            mesh == null || !mesh.isNull("links") && mesh.optJSONObject("links") == null
        }) return null
    return groups
}

internal fun JSONObject.amtAddressedDevice(nodeId: String): MeshDevice? {
    val nodes = MeshControlParser.parse(this) as? MeshControlEvent.Nodes ?: return null
    if (has("skip") && (opt("skip") as? Number)?.toDouble() != 0.0 || !nodes.filter.isNullOrBlank() ||
        ControlReplyPolicy.failure("nodes", this) != null) return null
    return amtNode(nodes, nodeId)
}

internal fun JSONObject.amtNode(nodes: MeshControlEvent.Nodes, nodeId: String): MeshDevice? {
    if (ControlReplyPolicy.failure("nodes", this) != null) return null
    val device = nodes.devices.singleOrNull { it.nodeId == nodeId }?.takeIf { it.meshId.startsWith("mesh/") } ?: return null
    // Both the enclosing group and the returned record identify the device's current group.
    optJSONObject("nodes")?.let { groups ->
        val enclosing = groups.keys().asSequence().filter { it.startsWith("mesh/") }.filter { id ->
            groups.optJSONArray(id)?.let { arr -> (0 until arr.length()).any { arr.optJSONObject(it)?.opt("_id") == nodeId } } == true
        }.toList()
        if (enclosing.isNotEmpty() && enclosing.singleOrNull() != device.meshId) return null
    }
    return device
}

/**
 * The server computes manageAllDeviceGroups for the initial sign-in. If the account evidence needs
 * refreshing, read all contributions on one short-lived sign-in, leaving the shared control socket
 * and its Agent sessions intact. No one-time code is reused here.
 */
internal suspend fun readAmtSignedInSnapshot(
    factory: WebSocket.Factory, request: Request, owner: String, nodeId: String, establishedGroup: String?,
): AmtProofOutcome {
    val result = CompletableDeferred<AmtProofOutcome>()
    val tag = "android-amt-${UUID.randomUUID()}"
    val socket = factory.newWebSocket(request, object : WebSocketListener() {
        private var user: MeshControlEvent.UserInfo? = null
        private var server: MeshServerCapabilities? = null
        private var device: MeshDevice? = null
        private var groups: List<MeshGroup>? = null
        private var requested = false

        override fun onMessage(webSocket: WebSocket, text: String) {
            val frame = ControlFrameDecoder.decode(text) ?: return
            when (frame.optString("action")) {
                "serverinfo" -> if (frame.optJSONObject("serverinfo") != null) {
                    server = (MeshControlParser.parse(frame) as? MeshControlEvent.ServerInfo)?.capabilities
                }
                "userinfo" -> {
                    user = MeshControlParser.parse(frame) as? MeshControlEvent.UserInfo
                    if (user?.userId != owner) { result.complete(AmtProofOutcome.IdentityChanged); return }
                    if (user?.amtRightsValid != true) { result.complete(AmtProofOutcome.Unavailable); return }
                }
                "meshes" -> if (frame.optString("tag") == tag) {
                    groups = frame.amtMeshes(tag)
                    if (groups == null) { result.complete(AmtProofOutcome.Unavailable); return }
                }
                "nodes" -> if (frame.optString("responseid") == tag) {
                    device = frame.amtAddressedDevice(nodeId)
                    if (device == null) { result.complete(AmtProofOutcome.Unavailable); return }
                }
                // A concurrent rights event makes the in-flight snapshot ambiguous. The primary
                // socket also receives events independently and fences late probe results.
                "close", "stopped" -> {
                    val close = MeshControlParser.parse(frame) as? MeshControlEvent.Close ?: return
                    val failure = MeshAuthDiagnostics.classify(close.cause, close.message)
                    result.complete(when {
                        close.twoFactorChallenge != null -> AmtProofOutcome.Challenge(close.twoFactorChallenge)
                        failure != MeshAuthFailure.Unknown -> AmtProofOutcome.Rejected(failure)
                        else -> AmtProofOutcome.Unavailable
                    })
                    return
                }
                "event" -> {
                    val update = MeshControlParser.parse(frame) as? MeshControlEvent.NodeUpdated ?: return
                    if (concernsTarget(update)) {
                        val loss = if (user?.userId == owner) when (val event = update.event) {
                            is MeshNodeEvent.NodeRemoved -> AmtAccessLoss.Removed(event.nodeId)
                            is MeshNodeEvent.MeshDeleted -> device?.takeIf { it.meshId == event.meshId }
                                ?.let { AmtAccessLoss.GroupDeleted(event.meshId) }
                            else -> null
                        } else null
                        result.complete(loss?.let { AmtProofOutcome.Revoked(it) } ?: AmtProofOutcome.Unavailable)
                        return
                    }
                }
            }
            val signedIn = user ?: return
            val info = server ?: return
            if (!requested) {
                requested = true
                if (!webSocket.send(MeshControlMessages.meshes().put("tag", tag).toString()) ||
                    !webSocket.send(MeshControlMessages.nodes(tag, 0, null, "").put("id", nodeId).toString())) {
                    result.complete(AmtProofOutcome.Unavailable)
                }
            }
            val node = device ?: return
            val meshes = groups ?: return
            result.complete(AmtProofOutcome.Confirmed(AmtSignedInSnapshot(signedIn, info, node, meshes)))
        }

        private fun concernsTarget(update: MeshControlEvent.NodeUpdated): Boolean {
            val group = device?.meshId ?: establishedGroup
            fun couldAffectMesh(id: String) = group == null || group == id
            when (val event = update.event) {
                is MeshNodeEvent.NodeRemoved -> return event.nodeId == nodeId
                is MeshNodeEvent.MeshDeleted -> return couldAffectMesh(event.meshId)
                is MeshNodeEvent.MeshChanged -> if (event.nodeId == nodeId) return true
                else -> Unit
            }
            return when (val rights = update.amtRights) {
                is AmtRightsEvent.Account -> rights.concerns(owner)
                is AmtRightsEvent.Mesh -> couldAffectMesh(rights.id)
                is AmtRightsEvent.Node -> rights.device.nodeId == nodeId
                is AmtRightsEvent.Group -> rights.concerns(owner, user?.let { rights.id in it.userGroupIds } != false)
                is AmtRightsEvent.GroupDeleted -> user?.let { rights.id in it.userGroupIds } != false
                null -> false
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
            val trust = t.serverCertificateFailure()
            result.complete(when {
                trust != null -> AmtProofOutcome.Trust(trust)
                response?.code == 401 -> AmtProofOutcome.Rejected(MeshAuthFailure.BadCredentials)
                response?.code == 403 -> AmtProofOutcome.Rejected(MeshAuthFailure.Unknown, retryable = false)
                else -> AmtProofOutcome.Unavailable
            })
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { result.complete(AmtProofOutcome.Unavailable) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { result.complete(AmtProofOutcome.Unavailable) }
    })
    try {
        return result.await()
    } finally {
        socket.cancel()
    }
}

data class AmtSignInPrompt(
    val nodeId: String,
    val reason: ru.papajon.meshcentralmobile.localization.UiText,
    val challenge: TwoFactorChallenge? = null,
    val passwordRequired: Boolean = false,
    val busy: Boolean = false,
)

data class AmtSignInResult(val nodeId: String, val reason: ru.papajon.meshcentralmobile.localization.UiText)
