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
    data class Mesh(val id: String, val links: Map<String, Int>?, override val committed: Boolean,
        val malformed: Set<String>? = emptySet()) : AmtRightsEvent
    data class Group(val id: String, val links: Map<String, Int>?, override val committed: Boolean,
        val malformed: Set<String>? = emptySet()) : AmtRightsEvent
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
 * control-socket generation and [revision]. Only a positive row contributes device rights.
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
    private var separateServer: MeshServerCapabilities? = null
    private var lastInput: Boolean? = null
    private var verificationViewOnly = false
    private var node: MeshDevice? = null
    private var mesh: Map<String, Int>? = null
    private var moveDestination: String? = null
    private val meshEvents = mutableMapOf<String, Map<String, Int>>()
    private var nodeEvent: Map<String, Int>? = null
    private val groupEvents = mutableMapOf<String, Map<String, Int>>()
    private val deletedGroups = mutableSetOf<String>()
    private val uncertainGroups = mutableSetOf<String>()
    private val deletedMeshes = mutableSetOf<String>()

    fun disconnected() {
        revision++
        login = null
        account = null
        expectedAccount = null
        accountEvent = null
        server = null
        separateServer = null
        node = null
        mesh = null
        establishedGroup = null
        moveDestination = null
        verifiedBySeparateSignIn = false
        meshEvents.clear()
        nodeEvent = null
        groupEvents.clear()
        uncertainGroups.clear()
        deletedGroups.clear()
        deletedMeshes.clear()
    }

    fun signedIn(user: UserInfo) {
        login = user
        if (account == null) account = user
    }

    fun serverInfo(info: MeshServerCapabilities) {
        val previous = server
        server = info
        val inputChanged = previous?.features2.viewOnly() != info.features2.viewOnly()
        val globalChanged = previous?.manageAllDeviceGroups != info.manageAllDeviceGroups ||
            previous?.amtGlobalPolicyKnown != info.amtGlobalPolicyKnown
        if (inputChanged || globalChanged) {
            separateServer = separateServer?.let {
                it.copy(features2 = if (inputChanged) info.features2 else it.features2,
                    manageAllDeviceGroups = if (globalChanged) info.manageAllDeviceGroups else it.manageAllDeviceGroups,
                    amtGlobalPolicyKnown = if (globalChanged) info.amtGlobalPolicyKnown else it.amtGlobalPolicyKnown)
            }
            revision++
        }
    }

    private fun Long?.viewOnly(): Boolean? = this?.let { it and IntelAmtPolicy.FEATURE2_DESKTOP_VIEW_ONLY != 0L }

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

    fun observeNode(device: MeshDevice, addressed: Boolean) {
        if (device.nodeId != nodeId || !device.meshId.startsWith("mesh/")) return
        if (device.meshId != establishedGroup) {
            if (addressed && (moveDestination == null || moveDestination == device.meshId)) moved(device.meshId)
            else observeBrowserGroup(device.meshId)
        }
        if (device.meshId != establishedGroup || moveDestination?.let { !addressed } == true) return
        val previous = node
        val valid = usableLinks(device.amtMalformedLinks) &&
            nodeEvent?.relevant()?.let { it == device.rightsByUser.relevant() } != false
        node = device.takeIf { valid }
        if (addressed) moveDestination = null
        if (previous?.rightsByUser?.relevant() != node?.rightsByUser?.relevant() ||
            previous?.meshId != node?.meshId) revision++
    }

    fun uncertainNode() {
        moved(null)
    }

    fun appliedInput(allowed: Boolean) { lastInput = allowed }

    fun observeMeshes(groups: List<MeshGroup>?) {
        val group = establishedGroup ?: return
        val current = groups?.firstOrNull { it.id == group }
        val links = when {
            groups == null -> null
            current == null -> emptyMap()
            usableLinks(current.amtMalformedLinks) -> current.rightsByUser
            else -> null
        }
        if (moveDestination != null) return
        val accepted = links?.takeIf { candidate ->
            meshEvents[group]?.relevant()?.let { it == candidate.relevant() } != false
        }
        if (mesh?.relevant() != accepted?.relevant()) revision++
        mesh = accepted
    }

    fun meshDeleted(id: String) {
        if ((establishedGroup == null || establishedGroup == id) && deletedMeshes.add(id)) revision++
    }

    val groupWasDeleted: Boolean get() = establishedGroup in deletedMeshes

    fun connected(conn: Int) {
        node = node?.copy(conn = conn)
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
                if (!event.user.amtRightsValid) {
                    if (account?.amtRightsValid == false) return
                    account = account?.copy(amtRightsValid = false) ?: event.user
                    revision++
                    return
                }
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
                val valid = event.links.takeIf { usableLinks(event.malformed) }
                val next = valid?.relevant()
                if (next != null && next == mesh?.relevant() &&
                    meshEvents[event.id]?.relevant()?.let { next == it } != false) return
                if (valid != null) meshEvents[event.id] = valid
                if (event.id == establishedGroup) mesh = valid.takeIf { event.committed }
            }
            is AmtRightsEvent.Group -> {
                if (event.id in deletedGroups) return
                val member = event.id in account?.userGroupIds.orEmpty()
                if (!member && owner !in event.links.orEmpty()) return
                val group = establishedGroup
                if (event.malformed == null || event.malformed.any { it == owner || it == nodeId || it == group }) {
                    if (uncertainGroups.add(event.id)) revision++
                    return
                }
                uncertainGroups.remove(event.id)
                val next = event.links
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
                if (event.id in deletedGroups) return
                val relevant = account?.let { event.id in it.userGroupIds } != false || event.id in groupEvents
                if (!event.committed) {
                    if (!relevant) return
                    expectedAccount = account?.let { it.copy(userGroupIds = it.userGroupIds - event.id, links = it.links - event.id) }
                } else {
                    deletedGroups += event.id
                    groupEvents.remove(event.id)
                    uncertainGroups.remove(event.id)
                    if (!relevant) return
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
                if (event.completeLinks && !usableLinks(event.device.amtMalformedLinks)) {
                    if (node != null) revision++
                    node = null
                    return
                }
                val links = event.device.rightsByUser.takeIf { event.completeLinks }
                val changed = links != null && links.relevant() != previous?.rightsByUser?.relevant()
                if (changed) nodeEvent = links
                if (previous != null) {
                    node = previous.copy(
                        rightsByUser = links ?: previous.rightsByUser,
                        conn = if (event.device.connectivityKnown) event.device.conn else previous.conn,
                        intelAmt = IntelAmtInfo.merge(previous.intelAmt, event.device.intelAmt),
                    ).takeIf { event.committed || !changed }
                }
                if (!changed) return
            }
        }
        revision++
    }

    private fun changesAccount(user: UserInfo): Boolean =
        account?.amtRightsValid != true || account?.project() != user.project() || (establishedGroup == null &&
            account?.links?.filterKeys { it.startsWith("mesh/") } != user.links.filterKeys { it.startsWith("mesh/") })

    private fun Map<String, Int>.relevant(user: UserInfo? = account): Map<String, Int> =
        filterKeys { it == owner || it in user?.userGroupIds.orEmpty() && it !in deletedGroups }

    private fun usableLinks(malformed: Set<String>?, user: UserInfo? = account): Boolean =
        malformed?.none { it == owner || it in user?.userGroupIds.orEmpty() && it !in deletedGroups } == true

    fun needsFreshSignIn(): Boolean {
        val user = account ?: return false
        if (!user.amtRightsValid || expectedAccount != null || uncertainGroups.isNotEmpty()) return true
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
        if (device.nodeId != nodeId || !device.meshId.startsWith("mesh/") || !usableLinks(device.amtMalformedLinks, user) ||
            moveDestination?.let { it != device.meshId } == true) return null
        val group = groups.firstOrNull { it.id == device.meshId }
        if (group != null && !usableLinks(group.amtMalformedLinks, user)) return null
        val links = group?.rightsByUser.orEmpty()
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
        if (user.userId != owner || !user.amtRightsValid || user.siteAdmin && !info.amtGlobalPolicyKnown ||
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
        separateServer = info
        verificationViewOnly = verificationViewOnly || lastInput == false
        uncertainGroups.clear()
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
        if (user.amtRightsValid && expectedAccount == null &&
            (user.removeRights ?: 0) and (MeshRights.REMOTE_CONTROL or MeshRights.NO_DESKTOP) != 0) return AmtAccess.Denied
        val current = node ?: return AmtAccess.Pending
        val meshLinks = mesh ?: return AmtAccess.Pending
        val capabilities = separateServer ?: server ?: return AmtAccess.Pending
        if (needsFreshSignIn()) return AmtAccess.Pending
        if (user.siteAdmin && !capabilities.amtGlobalPolicyKnown) return AmtAccess.Pending
        val features = capabilities.features2?.takeIf {
            server?.features2.viewOnly() != true && (!verifiedBySeparateSignIn || server?.features2 != null)
        }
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
        return AmtAccess.Allowed(resolved, !verificationViewOnly && IntelAmtPolicy.inputAllowed(resolved, features))
    }
}

/** Account-side evidence outlives individual desktops and is replaced with the control socket. */
internal class AmtConnectionRights {
    var login: UserInfo? = null
        private set
    var server: MeshServerCapabilities? = null
        private set
    private var account: UserInfo? = null
    private val events = linkedMapOf<Pair<String, Boolean>, AmtRightsEvent>()

    fun serverInfo(info: MeshServerCapabilities) { server = info }

    fun userInfo(user: UserInfo) {
        if (login == null) login = user
        if (account == null) account = user
        else event(AmtRightsEvent.Account(user, committed = true))
    }

    fun event(event: AmtRightsEvent) {
        val key = when (event) {
            is AmtRightsEvent.Account -> {
                if (event.user.userId != login?.userId) return
                if (event.committed && event.user.amtRightsValid) {
                    val removed = account?.userGroupIds.orEmpty() - event.user.userGroupIds
                    removed.forEach { id ->
                        if (events[id to true] is AmtRightsEvent.Group) events.remove(id to true)
                    }
                    account = event.user
                    events.remove("" to false)
                }
                "" to (event.committed && event.user.amtRightsValid)
            }
            is AmtRightsEvent.Group -> {
                val owner = login?.userId ?: return
                if (event.id !in account?.userGroupIds.orEmpty() && owner !in event.links.orEmpty()) return
                if (events[event.id to true] is AmtRightsEvent.GroupDeleted) return
                event.id to true
            }
            is AmtRightsEvent.GroupDeleted -> {
                if (!event.committed && event.id !in account?.userGroupIds.orEmpty() && event.id to true !in events) return
                event.id to true
            }
            else -> return
        }
        events.remove(key)
        events[key] = event
    }

    fun seed(target: AmtAccessState) {
        login?.let(target::signedIn)
        server?.let(target::serverInfo)
        events.values.forEach(target::event)
    }
}
