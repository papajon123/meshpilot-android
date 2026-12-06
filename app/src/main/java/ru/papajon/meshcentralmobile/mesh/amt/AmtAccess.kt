package ru.papajon.meshcentralmobile.mesh.amt

import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.UserInfo
import ru.papajon.meshcentralmobile.mesh.MeshControlParser.restrictRights
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshGroup
import ru.papajon.meshcentralmobile.mesh.MeshRights
import ru.papajon.meshcentralmobile.mesh.MeshServerCapabilities

sealed interface AmtRightsEvent {
    val committed: Boolean
    data class Account(val user: UserInfo, override val committed: Boolean) : AmtRightsEvent
    data class Mesh(val id: String, val links: Map<String, Int>?, override val committed: Boolean) : AmtRightsEvent
    data class Group(val id: String, val links: Map<String, Int>?, override val committed: Boolean) : AmtRightsEvent
    data class GroupDeleted(val id: String, override val committed: Boolean) : AmtRightsEvent
    data class Node(val device: MeshDevice, val completeLinks: Boolean, override val committed: Boolean) : AmtRightsEvent
}

internal sealed interface AmtAccess {
    data object Pending : AmtAccess
    data object Denied : AmtAccess
    data class Allowed(val device: MeshDevice, val input: Boolean) : AmtAccess
}

/**
 * Evidence for one desktop target. The owner serializes changes and fences asynchronous reads by
 * control-socket generation and [revision]. Device-browser rows only signal a conflicting group.
 */
internal class AmtAccessState(val owner: String, val nodeId: String) {
    var revision = 0L
        private set
    var establishedGroup: String? = null
        private set
    var verifiedBySeparateSignIn = false
        private set
    private var login: UserInfo? = null
    private var account: UserInfo? = null
    private var expectedAccount: UserInfo? = null
    private var accountEvent: UserInfo? = null
    private var server: MeshServerCapabilities? = null
    private var node: MeshDevice? = null
    private var mesh: Map<String, Int>? = null
    private var moveDestination: String? = null
    private val meshEvents = mutableMapOf<String, Map<String, Int>>()
    private var nodeEvent: Map<String, Int>? = null
    private val groupEvents = mutableMapOf<String, Map<String, Int>>()
    private val deletedGroups = mutableSetOf<String>()
    private val deletedMeshes = mutableSetOf<String>()

    fun disconnected() {
        revision++
        login = null
        account = null
        expectedAccount = null
        accountEvent = null
        server = null
        node = null
        mesh = null
        moveDestination = null
        verifiedBySeparateSignIn = false
        meshEvents.clear()
        nodeEvent = null
        groupEvents.clear()
    }

    fun signedIn(user: UserInfo) {
        login = user
        if (account == null) account = user
    }

    fun serverInfo(info: MeshServerCapabilities) { server = info }

    fun moved(destination: String?) {
        if (destination != null && destination == establishedGroup) return
        revision++
        establishedGroup = destination
        moveDestination = destination
        node = null
        nodeEvent = null
        mesh = null
    }

    fun observeBrowserGroup(group: String) {
        // A pre-move page may still show the old group. Only the addressed read can settle the move.
        if (group.isNotBlank() && establishedGroup != null && group != establishedGroup && moveDestination == null) moved(null)
    }

    fun meshDeleted(id: String) {
        if ((establishedGroup == null || establishedGroup == id) && deletedMeshes.add(id)) revision++
    }

    val groupWasDeleted: Boolean get() = establishedGroup in deletedMeshes

    fun connected(conn: Int) {
        if (node?.conn == conn) return
        node = node?.copy(conn = conn)
        revision++
    }

    private fun UserInfo.project(group: String? = establishedGroup) = AccountProjection(
        siteAdmin, removeRights, group?.let(links::get), links[nodeId],
        userGroupIds - deletedGroups, if (siteAdmin) links.keys else emptySet(),
    )

    private data class AccountProjection(
        val admin: Boolean, val removeRights: Int?, val mesh: Int?, val node: Int?,
        val groups: Set<String>, val globalLinks: Set<String>,
    )

    fun event(event: AmtRightsEvent) {
        when (event) {
            is AmtRightsEvent.Account -> {
                if (event.user.userId != owner) return
                if (!event.committed) {
                    if (!changesAccount(event.user)) return
                    expectedAccount = event.user
                } else {
                    val changed = changesAccount(event.user) || expectedAccount != null
                    val removed = account?.userGroupIds.orEmpty() - event.user.userGroupIds
                    removed.forEach(groupEvents::remove)
                    if ((event.user.userGroupIds - deletedGroups - account?.userGroupIds.orEmpty()).isNotEmpty()) {
                        node = null
                        mesh = null
                    }
                    account = event.user // Keep the full record, including links for a later move.
                    expectedAccount = null
                    if (!changed) return
                    accountEvent = event.user
                }
            }
            is AmtRightsEvent.Mesh -> {
                if (establishedGroup != null && event.id != establishedGroup) return
                val next = event.links?.relevant()
                if (next != null && next == mesh?.relevant() &&
                    meshEvents[event.id]?.relevant()?.let { next == it } != false) return
                if (event.links != null) meshEvents[event.id] = event.links
                if (event.id == establishedGroup) mesh = event.links.takeIf { event.committed }
            }
            is AmtRightsEvent.Group -> {
                if (event.id in deletedGroups) return
                val member = event.id in account?.userGroupIds.orEmpty()
                if (!member && owner !in event.links.orEmpty()) return
                val next = event.links
                val group = establishedGroup
                val matches = next != null && (owner in next) == member &&
                    (group == null || next[group] == mesh?.get(event.id)) && next[nodeId] == node?.rightsByUser?.get(event.id)
                val sameEvent = next != null && groupEvents[event.id]?.let {
                    (owner in it) == (owner in next) && (group == null || it[group] == next[group]) && it[nodeId] == next[nodeId]
                } == true
                if (next != null) groupEvents[event.id] = next
                if (matches && (sameEvent || event.committed)) return
                // Refresh both reverse links. An uncommitted notification cannot grant access.
                node = null
                mesh = null
            }
            is AmtRightsEvent.GroupDeleted -> {
                if (account?.let { event.id !in it.userGroupIds } == true || event.id in deletedGroups) return
                if (!event.committed) {
                    expectedAccount = account?.let { it.copy(userGroupIds = it.userGroupIds - event.id, links = it.links - event.id) }
                } else {
                    deletedGroups += event.id
                    groupEvents.remove(event.id)
                }
            }
            is AmtRightsEvent.Node -> {
                if (event.device.nodeId != nodeId) return
                val destination = event.device.meshId.takeIf { it.isNotBlank() }
                if (destination != null && destination != establishedGroup) {
                    if (moveDestination != null) return
                    moved(if (event.committed) destination else null)
                }
                val previous = node
                val links = event.device.rightsByUser.takeIf { event.completeLinks }
                if (links != null && links.relevant() != previous?.rightsByUser?.relevant()) nodeEvent = links
                if (previous != null) {
                    node = previous.copy(
                        rightsByUser = links ?: previous.rightsByUser,
                        conn = if (event.device.connectivityKnown) event.device.conn else previous.conn,
                        intelAmt = IntelAmtInfo.merge(previous.intelAmt, event.device.intelAmt),
                    ).takeIf { event.committed || it == previous }
                }
                if (previous == node && (links == null || links.relevant() == previous?.rightsByUser?.relevant())) return
            }
        }
        revision++
    }

    private fun changesAccount(user: UserInfo): Boolean =
        account?.project() != user.project() || (establishedGroup == null &&
            account?.links?.filterKeys { it.startsWith("mesh/") } != user.links.filterKeys { it.startsWith("mesh/") })

    private fun Map<String, Int>.relevant(user: UserInfo? = account): Map<String, Int> =
        filterKeys { it == owner || it in user?.userGroupIds.orEmpty() && it !in deletedGroups }

    fun needsFreshSignIn(): Boolean {
        val user = account ?: return false
        if (expectedAccount != null) return true
        if (user.siteAdmin && (login?.siteAdmin != true || login?.links?.keys != user.links.keys ||
                user.links.keys.any { it in deletedGroups })) return true
        if (groupEvents.any { (id, links) -> (owner in links) != (id in user.userGroupIds) }) return true
        return node?.let { it.rightsByUser[owner] != user.links[nodeId] } == true ||
            mesh?.let { it[owner] != user.links[establishedGroup] } == true
    }

    /** A complete addressed record and full mesh listing from one request round. */
    fun snapshot(device: MeshDevice, groups: List<MeshGroup>) {
        installSnapshot(device, matchingMeshLinks(device, groups, account) ?: return)
    }

    private fun matchingMeshLinks(device: MeshDevice, groups: List<MeshGroup>, user: UserInfo?): Map<String, Int>? {
        if (device.nodeId != nodeId || !device.meshId.startsWith("mesh/") ||
            moveDestination?.let { it != device.meshId } == true) return null
        val links = groups.firstOrNull { it.id == device.meshId }?.rightsByUser.orEmpty()
        if (nodeEvent?.relevant(user)?.let { it != device.rightsByUser.relevant(user) } == true ||
            meshEvents[device.meshId]?.relevant(user)?.let { it != links.relevant(user) } == true) return null
        return links
    }

    private fun installSnapshot(device: MeshDevice, links: Map<String, Int>) {
        establishedGroup = device.meshId
        moveDestination = null
        node = device
        mesh = links
        revision++
    }

    fun freshSignIn(user: UserInfo, info: MeshServerCapabilities, device: MeshDevice, groups: List<MeshGroup>) {
        val group = device.meshId
        if (user.userId != owner || info.features2 == null ||
            (expectedAccount ?: accountEvent)?.project(group)?.let { it != user.project(group) } == true ||
            user.siteAdmin && user.links.keys.any { it in deletedGroups }) return
        val links = matchingMeshLinks(device, groups, user) ?: return
        if (device.rightsByUser[owner] != user.links[nodeId] || links[owner] != user.links[group] ||
            groupEvents.any { (id, value) -> (owner in value) != (id in user.userGroupIds) } ||
            !groupLinksAgree(user.userGroupIds - deletedGroups, device, links)) return

        expectedAccount = null
        accountEvent = null
        login = user
        account = user
        server = info
        verifiedBySeparateSignIn = true
        installSnapshot(device, links)
    }

    private fun groupLinksAgree(memberships: Set<String>, device: MeshDevice, links: Map<String, Int>): Boolean =
        memberships.none { id ->
            groupEvents[id]?.let { it[device.meshId] != links[id] || it[nodeId] != device.rightsByUser[id] } == true
        }

    fun access(): AmtAccess {
        val user = account ?: return AmtAccess.Pending
        if (user.userId != owner) return AmtAccess.Denied
        val group = establishedGroup
        if (groupWasDeleted) return AmtAccess.Denied
        // These account restrictions apply even to FULL, independent of all other grants.
        if (expectedAccount == null &&
            (user.removeRights ?: 0) and (MeshRights.REMOTE_CONTROL or MeshRights.NO_DESKTOP) != 0) return AmtAccess.Denied
        val current = node ?: return AmtAccess.Pending
        val meshLinks = mesh ?: return AmtAccess.Pending
        val capabilities = server ?: return AmtAccess.Pending
        if (needsFreshSignIn()) return AmtAccess.Pending
        val features = capabilities.features2 ?: return AmtAccess.Pending
        val memberships = user.userGroupIds - deletedGroups
        if (!groupLinksAgree(memberships, current, meshLinks)) return AmtAccess.Pending
        val global = user.siteAdmin && capabilities.manageAllDeviceGroups &&
            group?.startsWith("mesh/${owner.split('/').getOrNull(1)}/") == true
        // MeshCentral 1.3.2 GetMeshRights applies removeRights before GetNodeRights adds the
        // direct node and user-group contributions. FULL at either stage short-circuits that stage.
        val meshRights = restrictRights(
            if (global) MeshRights.FULL else memberships.fold(user.links[group] ?: 0) { rights, id -> rights or (meshLinks[id] ?: 0) },
            user.removeRights,
        )
        val directRights = meshRights or (user.links[nodeId] ?: 0)
        val all = if (directRights == MeshRights.FULL) directRights else memberships.fold(directRights) { rights, id ->
            rights or (current.rightsByUser[id] ?: 0)
        }
        val resolved = current.copy(rights = restrictRights(all, user.removeRights))
        if (IntelAmtPolicy.accessDenied(resolved)) return AmtAccess.Denied
        return AmtAccess.Allowed(resolved, IntelAmtPolicy.inputAllowed(resolved, features))
    }
}
