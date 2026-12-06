package ru.papajon.meshcentralmobile.mesh.amt

import kotlinx.coroutines.CompletableDeferred
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent
import ru.papajon.meshcentralmobile.mesh.MeshControlMessages
import ru.papajon.meshcentralmobile.mesh.MeshControlParser
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshGroup
import ru.papajon.meshcentralmobile.mesh.MeshNodeEvent
import ru.papajon.meshcentralmobile.mesh.MeshServerCapabilities
import ru.papajon.meshcentralmobile.mesh.control.ControlFrameDecoder
import ru.papajon.meshcentralmobile.mesh.control.ControlReplyPolicy
import java.util.UUID

internal data class AmtSignedInSnapshot(
    val user: MeshControlEvent.UserInfo,
    val server: MeshServerCapabilities,
    val device: MeshDevice,
    val groups: List<MeshGroup>,
)

internal fun JSONObject.amtMeshes(tag: String? = null): List<MeshGroup>? {
    val array = optJSONArray("meshes") ?: return null
    if (tag != null && optString("tag") != tag || ControlReplyPolicy.failure("meshes", this) != null) return null
    val groups = (MeshControlParser.parse(this) as? MeshControlEvent.Meshes)?.groups ?: return null
    if (groups.size != array.length() || groups.map { it.id }.toSet().size != groups.size) return null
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
    return nodes.devices.singleOrNull { it.nodeId == nodeId && it.meshId.startsWith("mesh/") }
}

/**
 * The server computes manageAllDeviceGroups for the initial sign-in. If the account evidence needs
 * refreshing, read all contributions on one short-lived sign-in, leaving the shared control socket
 * and its Agent sessions intact. No one-time code is reused here.
 */
internal suspend fun readAmtSignedInSnapshot(
    factory: WebSocket.Factory, request: Request, owner: String, nodeId: String, establishedGroup: String?,
): AmtSignedInSnapshot? {
    val result = CompletableDeferred<AmtSignedInSnapshot?>()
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
                "serverinfo" -> server = (MeshControlParser.parse(frame) as? MeshControlEvent.ServerInfo)?.capabilities
                "userinfo" -> {
                    user = MeshControlParser.parse(frame) as? MeshControlEvent.UserInfo
                    if (user?.userId != owner) { result.complete(null); return }
                }
                "meshes" -> frame.amtMeshes(tag)?.let { groups = it }
                "nodes" -> if (frame.optString("responseid") == tag) {
                    device = frame.amtAddressedDevice(nodeId)
                    if (device == null) { result.complete(null); return }
                }
                // A concurrent rights event makes the in-flight snapshot ambiguous. The primary
                // socket also receives events independently and fences late probe results.
                "close", "event" -> {
                    val update = MeshControlParser.parse(frame) as? MeshControlEvent.NodeUpdated
                    if (update == null || concernsTarget(update)) {
                        result.complete(null)
                        return
                    }
                }
            }
            val signedIn = user ?: return
            val info = server ?: return
            if (!requested) {
                requested = true
                if (!webSocket.send(MeshControlMessages.meshes().put("tag", tag).toString()) ||
                    !webSocket.send(MeshControlMessages.nodes(tag, 0, null, "").put("id", nodeId).toString())) result.complete(null)
            }
            val node = device ?: return
            val meshes = groups ?: return
            result.complete(AmtSignedInSnapshot(signedIn, info, node, meshes))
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
                is AmtRightsEvent.Account -> rights.user.userId == owner
                is AmtRightsEvent.Mesh -> couldAffectMesh(rights.id)
                is AmtRightsEvent.Node -> rights.device.nodeId == nodeId
                is AmtRightsEvent.Group -> user?.let { rights.id in it.userGroupIds } != false || owner in rights.links.orEmpty()
                is AmtRightsEvent.GroupDeleted -> user?.let { rights.id in it.userGroupIds } != false
                null -> false
            }
        }

        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { result.complete(null) }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { result.complete(null) }
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { result.complete(null) }
    })
    try {
        return result.await()
    } finally {
        socket.cancel()
    }
}
