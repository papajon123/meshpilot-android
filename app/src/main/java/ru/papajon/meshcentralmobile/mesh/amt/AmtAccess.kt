package ru.papajon.meshcentralmobile.mesh.amt

import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.UserInfo
import ru.papajon.meshcentralmobile.mesh.MeshControlParser.restrictRights
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshGroup
import ru.papajon.meshcentralmobile.mesh.MeshRights
import ru.papajon.meshcentralmobile.mesh.MeshServerCapabilities

sealed interface AmtRightsEvent {
    val committed: Boolean
    data class Account(val user: UserInfo, override val committed: Boolean) : AmtRightsEvent {
        fun concerns(owner: String) = user.userId == null || user.userId == owner
    }
    data class Mesh(val id: String, val links: Map<String, Int>?, override val committed: Boolean,
        val malformed: Set<String>? = emptySet()) : AmtRightsEvent
    data class Group(val id: String, val links: Map<String, Int>?, override val committed: Boolean,
        val malformed: Set<String>? = emptySet()) : AmtRightsEvent {
        fun concerns(owner: String, member: Boolean): Boolean =
            member || owner in links.orEmpty() || owner in malformed.orEmpty()
    }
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
    private var evidenceRevision = 0L
    val revision: Long get() = evidenceRevision + connection.membershipRevision
    var establishedGroup: String? = null
        private set
    var verifiedBySeparateSignIn = false
        private set
    private var login: UserInfo? = null
    private var primaryAccount: UserInfo? = null
    private var accountRecord: UserInfo? = null
    private val account get() = connection.withAccount(accountRecord)
    private var accountPreview: Pair<UserInfo, Long>? = null
    private val expectedAccount get() = accountPreview?.takeIf { it.second == connection.accountProofVersion }?.first
    private var accountEvent: UserInfo? = null
    private var server: MeshServerCapabilities? = null
    private var separateServer: MeshServerCapabilities? = null
    private var primaryInput: AmtAccess.Allowed? = null
    private var connection = AmtConnectionPolicy()
    private var connectionBound = false
    var eventsCovered = true
        private set
    private var needsCoverageSnapshot = false
    private var snapshotMembershipVersion = 0L
    var eventsCoveragePending = false
        private set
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
        evidenceRevision++
        login = null
        primaryAccount = null
        accountRecord = null
        accountPreview = null
        snapshotMembershipVersion = 0L
        accountEvent = null
        server = null
        separateServer = null
        primaryInput = null
        connection = AmtConnectionPolicy()
        connectionBound = false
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

    fun bind(policy: AmtConnectionPolicy) {
        connection = policy
        connectionBound = true
    }

    fun eventCoveragePending() { eventsCoveragePending = true }

    fun eventCoverage(covered: Boolean) {
        eventsCoveragePending = false
        if (!covered) {
            needsCoverageSnapshot = true
            evidenceRevision++
        }
        eventsCovered = covered
    }

    fun signedIn(user: UserInfo) {
        login = user
        if (accountRecord == null) accountRecord = user
        if (primaryAccount == null) primaryAccount = user
        if (!connectionBound) connection.account(user, committed = true)
    }

    fun serverInfo(info: MeshServerCapabilities) {
        val previous = server
        server = info
        val inputChanged = previous?.features2.viewOnly() != info.features2.viewOnly()
        val globalChanged = previous?.manageAllDeviceGroups != info.manageAllDeviceGroups ||
            previous?.amtGlobalPolicyKnown != info.amtGlobalPolicyKnown
        if (inputChanged || globalChanged) {
            evidenceRevision++
        }
    }

    private fun Long?.viewOnly(): Boolean? = this?.let { it and IntelAmtPolicy.FEATURE2_DESKTOP_VIEW_ONLY != 0L }

    fun moved(destination: String?) {
        if (destination != null && destination == establishedGroup) return
        evidenceRevision++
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
        if (addressed && valid) moveDestination = null
        if (previous?.rightsByUser?.relevant() != node?.rightsByUser?.relevant() ||
            previous?.meshId != node?.meshId) evidenceRevision++
    }

    fun uncertainNode() {
        if (moveDestination == null) moved(null)
        else if (node != null) {
            node = null
            evidenceRevision++
        }
    }

    fun appliedAccess(decision: AmtAccess.Allowed) {
        if (!verifiedBySeparateSignIn) primaryInput = decision
    }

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
        if (mesh?.relevant() != accepted?.relevant()) evidenceRevision++
        mesh = accepted
    }

    fun meshDeleted(id: String) {
        if ((establishedGroup == null || establishedGroup == id) && deletedMeshes.add(id)) evidenceRevision++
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
                if (!event.concerns(owner)) return
                if (!connectionBound) connection.account(event.user, event.committed)
                if (!event.user.amtRightsValid) {
                    // Preserve the last complete record while the shared account dispute blocks admission.
                    evidenceRevision++
                    return
                }
                if (!event.committed) {
                    if (!changesAccount(event.user, account)) return
                    accountPreview = event.user to connection.accountProofVersion
                } else {
                    val changed = changesAccount(event.user, accountRecord) || expectedAccount != null
                    if ((event.user.userGroupIds - deletedGroups - accountRecord?.userGroupIds.orEmpty()).isNotEmpty()) {
                        node = null
                        mesh = null
                    }
                    accountRecord = event.user // Keep the full record, including links for a later move.
                    primaryAccount = event.user
                    accountPreview = null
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
                val member = event.id in account?.userGroupIds.orEmpty() ||
                    event.id in connection.withAccount(primaryAccount)?.userGroupIds.orEmpty()
                if (!event.concerns(owner, member || event.id in groupEvents || event.id in uncertainGroups) &&
                    !connection.observedMembership(event.id)) return
                if (!connectionBound) connection.group(event, owner, account)
                val group = establishedGroup
                if (event.malformed.orEmpty().any { it == nodeId || it == group }) {
                    if (uncertainGroups.add(event.id)) evidenceRevision++
                    return
                }
                val next = event.links?.takeIf { event.malformed != null && owner !in event.malformed } ?: return
                val matches = node != null && mesh != null && (owner in next) == (event.id in account?.userGroupIds.orEmpty()) &&
                    (group == null || next[group] == mesh?.get(event.id)) && next[nodeId] == node?.rightsByUser?.get(event.id)
                val sameEvent = groupEvents[event.id]?.let {
                    (owner in it) == (owner in next) && (group == null || it[group] == next[group]) && it[nodeId] == next[nodeId]
                } == true
                val resolved = event.committed && uncertainGroups.remove(event.id)
                groupEvents[event.id] = next
                if (matches || sameEvent && !resolved) {
                    if (resolved) evidenceRevision++
                    return
                }
                // Refresh both reverse links. An uncommitted notification cannot grant access.
                node = null
                mesh = null
            }
            is AmtRightsEvent.GroupDeleted -> {
                if (event.id in deletedGroups) return
                val relevant = account?.let { event.id in it.userGroupIds } != false || event.id in groupEvents
                if (!event.committed) {
                    if (!relevant) return
                    if (!connectionBound) connection.uncertainGroup(event.id)
                    accountPreview = account?.let {
                        it.copy(userGroupIds = it.userGroupIds - event.id, links = it.links - event.id) to connection.accountProofVersion
                    }
                } else {
                    deletedGroups += event.id
                    if (!connectionBound) connection.groupDeleted(event.id)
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
                    if (node != null) evidenceRevision++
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
        evidenceRevision++
    }

    private fun changesAccount(user: UserInfo, previous: UserInfo?): Boolean =
        previous?.amtRightsValid != true || previous.project() != user.project() || (establishedGroup == null &&
            previous.links.filterKeys { it.startsWith("mesh/") } != user.links.filterKeys { it.startsWith("mesh/") })

    private fun Map<String, Int>.relevant(user: UserInfo? = account): Map<String, Int> =
        filterKeys { it == owner || it in user?.userGroupIds.orEmpty() && it !in deletedGroups }

    private fun usableLinks(malformed: Set<String>?, user: UserInfo? = account): Boolean =
        malformed?.none { it == owner || it in user?.userGroupIds.orEmpty() && it !in deletedGroups } == true

    fun needsFreshSignIn(): Boolean {
        val user = account ?: return false
        if (!user.amtRightsValid || expectedAccount != null || uncertainGroups.isNotEmpty() || connection.membershipUnconfirmed ||
            connection.directLinksUnconfirmed(establishedGroup, nodeId)) return true
        if (!verifiedBySeparateSignIn && !connection.globalWithheld && primaryGlobal(user) == null) return true
        if (!connection.membershipAgrees(user)) return true
        return node?.let { it.rightsByUser[owner] != user.links[nodeId] } == true ||
            mesh?.let { it[owner] != user.links[establishedGroup] } == true
    }

    /** A complete addressed record and full mesh listing from one request round. */
    fun snapshot(device: MeshDevice, groups: List<MeshGroup>) {
        val user = connection.withAccount(primaryAccount)
        if (user?.amtRightsValid == false) return
        val links = matchingMeshLinks(device, groups, user) ?: return
        if (verifiedBySeparateSignIn && (expectedAccount != null || uncertainGroups.isNotEmpty() ||
                user == null || !collaborates(user, device, links) || !connection.globalWithheld && primaryGlobal(user) == null)) return
        accountRecord = primaryAccount
        separateServer = null
        verifiedBySeparateSignIn = false
        installSnapshot(device, links)
    }

    private fun matchingMeshLinks(device: MeshDevice, groups: List<MeshGroup>, user: UserInfo?): Map<String, Int>? {
        if (device.nodeId != nodeId || !device.meshId.startsWith("mesh/") || !usableLinks(device.amtMalformedLinks, user) ||
            moveDestination?.let { it != device.meshId } == true) return null
        val group = groups.firstOrNull { it.id == device.meshId }
        if (group != null && !usableLinks(group.amtMalformedLinks, user)) return null
        if (user == null && (device.amtMalformedLinks?.isNotEmpty() != false ||
                group != null && group.amtMalformedLinks?.isNotEmpty() != false)) return null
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
        if (eventsCovered && !eventsCoveragePending) needsCoverageSnapshot = false
        snapshotMembershipVersion = connection.membershipVersion
        evidenceRevision++
    }

    /** Returns the decision of this proof. A rejected candidate leaves the current evidence intact. */
    fun freshSignIn(user: UserInfo, info: MeshServerCapabilities, device: MeshDevice, groups: List<MeshGroup>): AmtAccess {
        val group = device.meshId
        val expected = expectedAccount ?: connection.withAccount(accountEvent)?.takeUnless {
            connection.accountUnconfirmed || connection.directLinksUnconfirmed(group, nodeId)
        }
        if (user.userId != owner || !user.amtRightsValid || user.siteAdmin && !info.amtGlobalPolicyKnown ||
            expected?.project(group)?.let { it != user.project(group) } == true ||
            user.siteAdmin && user.links.keys.any { it in deletedGroups }) return AmtAccess.Pending
        val links = matchingMeshLinks(device, groups, user) ?: return AmtAccess.Pending
        if (!collaborates(user, device, links)) return AmtAccess.Pending
        val confirmed = connection.restrictAccountProof(user)
        val decision = resolve(confirmed, device, links, info)
        if (decision == AmtAccess.Pending || decision is AmtAccess.Allowed && !primaryAgreesWithProofLinks(confirmed, group))
            return AmtAccess.Pending
        connection.confirmAccount(confirmed)
        connection.restrict(info, decision as? AmtAccess.Allowed)
        if (decision !is AmtAccess.Allowed) return decision

        accountPreview = null
        accountEvent = null
        accountRecord = confirmed
        separateServer = info
        uncertainGroups.clear()
        verifiedBySeparateSignIn = true
        installSnapshot(device, links)
        return decision
    }

    private fun primaryAgreesWithProofLinks(user: UserInfo, group: String): Boolean {
        val primary = primaryAccount?.takeIf { it.amtRightsValid }
        val current = account
        val corroborated = !verifiedBySeparateSignIn && node?.meshId == group && mesh != null
        return listOf(nodeId to node?.rightsByUser?.get(owner), group to mesh?.get(owner)).all { (id, observed) ->
            val proof = user.links[id] ?: 0
            val known = (current ?: primary)?.links?.get(id) ?: 0
            val restrictions = MeshRights.REMOTE_VIEW or MeshRights.NO_DESKTOP or MeshRights.NO_AMT or MeshRights.DESKTOP_LIMITED_INPUT
            val expands = when {
                proof == known || known == MeshRights.FULL -> false
                proof == MeshRights.FULL -> true
                else -> (proof and MeshRights.REMOTE_CONTROL and known.inv()) != 0 ||
                    (known and restrictions and proof.inv()) != 0
            }
            !expands || corroborated && user.links[id] == observed
        }
    }

    private fun collaborates(user: UserInfo, device: MeshDevice, links: Map<String, Int>): Boolean =
        device.rightsByUser[owner] == user.links[nodeId] && links[owner] == user.links[device.meshId] &&
            connection.membershipAgrees(user) &&
            groupLinksAgree(user.userGroupIds - deletedGroups, device, links)

    private fun primaryGlobal(user: UserInfo): Boolean? {
        if (!user.siteAdmin) return false
        val info = server?.takeIf { it.amtGlobalPolicyKnown } ?: return null
        if (login?.siteAdmin != true || login?.links?.keys != user.links.keys ||
            user.links.keys.any { it in deletedGroups }) return null
        return info.manageAllDeviceGroups
    }

    private fun groupLinksAgree(memberships: Set<String>, device: MeshDevice, links: Map<String, Int>): Boolean =
        memberships.none { id ->
            groupEvents[id]?.let { it[device.meshId] != links[id] || it[nodeId] != device.rightsByUser[id] } == true
        }

    fun access(): AmtAccess {
        val user = account ?: return AmtAccess.Pending
        if (user.userId != owner) return AmtAccess.Denied
        if (groupWasDeleted) return AmtAccess.Denied
        // These account restrictions apply even to FULL, independent of all other grants.
        if (user.amtRightsValid && expectedAccount == null &&
            (user.removeRights ?: 0) and (MeshRights.REMOTE_CONTROL or MeshRights.NO_DESKTOP) != 0) return AmtAccess.Denied
        val current = node ?: return AmtAccess.Pending
        val meshLinks = mesh ?: return AmtAccess.Pending
        if (server == null || needsFreshSignIn() || snapshotMembershipVersion != connection.membershipVersion)
            return AmtAccess.Pending
        val decision = resolve(user, current, meshLinks, separateServer)
        if (decision is AmtAccess.Allowed && (!eventsCovered || eventsCoveragePending || needsCoverageSnapshot)) return AmtAccess.Pending
        return decision
    }

    private fun resolve(user: UserInfo, current: MeshDevice, meshLinks: Map<String, Int>, separate: MeshServerCapabilities?): AmtAccess {
        val group = current.meshId
        if (group in deletedMeshes) return AmtAccess.Denied
        val primary = server ?: return AmtAccess.Pending
        val memberships = user.userGroupIds - deletedGroups
        if (!groupLinksAgree(memberships, current, meshLinks)) return AmtAccess.Pending
        val global = if (connection.globalWithheld || separate?.manageAllDeviceGroups == false) false else primaryGlobal(user)
        val scopedGlobal = global == true && group.startsWith("mesh/${owner.split('/').getOrNull(1)}/")
        // MeshCentral 1.3.2 GetMeshRights applies removeRights before GetNodeRights adds the
        // direct node and user-group contributions. FULL at either stage short-circuits that stage.
        val meshRights = restrictRights(
            if (scopedGlobal) MeshRights.FULL else memberships.fold(user.links[group] ?: 0) { rights, id -> rights or (meshLinks[id] ?: 0) },
            user.removeRights,
        )
        val directRights = meshRights or (user.links[nodeId] ?: 0)
        val all = if (directRights == MeshRights.FULL) directRights else memberships.fold(directRights) { rights, id ->
            rights or (current.rightsByUser[id] ?: 0)
        }
        val resolved = current.copy(rights = restrictRights(all, user.removeRights))
        if (IntelAmtPolicy.accessDenied(resolved)) {
            if ((user.removeRights ?: 0) and (MeshRights.REMOTE_CONTROL or MeshRights.NO_DESKTOP) != 0) return AmtAccess.Denied
            return if (global == null) AmtAccess.Pending else AmtAccess.Denied
        }
        val proofInput = separate == null || IntelAmtPolicy.inputAllowed(resolved, separate.features2) &&
            primaryInput?.let { it.input && it.device.meshId == group && it.device.rights == resolved.rights } == true
        return AmtAccess.Allowed(resolved,
            !connection.inputWithheld(nodeId) && proofInput && IntelAmtPolicy.inputAllowed(resolved, primary.features2))
    }
}

/** Facts scoped to a single authenticated control connection, shared by successive desktops. */
internal class AmtConnectionPolicy {
    private data class Membership(var reported: Boolean? = null, var disputed: Boolean = false)
    private val memberships = mutableMapOf<String, Membership>()
    /** The complete permission record established by a primary update or a compatible signed-in proof. */
    private data class AccountRights(val userId: String?, val siteAdmin: Boolean, val removeRights: Int?,
        val groups: Set<String>, val links: Map<String, Int>) {
        fun groupLinks() = links.filterKeys { it.startsWith("ugrp/") }
    }
    private var confirmedAccountRights: AccountRights? = null
    private val disputedDirectLinks = mutableSetOf<String>()
    var membershipVersion = 0L
        private set
    var accountProofVersion = 0L
        private set
    var accountUnconfirmed = false
        private set
    var membershipRevision = 0L
        private set
    val membershipUnconfirmed get() = accountUnconfirmed || memberships.values.any { it.disputed }
    var globalWithheld = false
        private set
    private var domainInputWithheld = false
    private val deviceInputWithheld = mutableSetOf<String>()

    fun observedMembership(id: String) = id in memberships

    fun directLinksUnconfirmed(group: String?, node: String) = group in disputedDirectLinks || node in disputedDirectLinks

    fun membershipAgrees(account: UserInfo) = memberships.all { (id, membership) ->
        membership.reported?.let { it == (id in account.userGroupIds) } != false
    }

    fun withAccount(user: UserInfo?): UserInfo? {
        val confirmed = confirmedAccountRights?.takeIf { user?.userId == it.userId } ?: return user
        return user?.copy(siteAdmin = confirmed.siteAdmin, removeRights = confirmed.removeRights,
            userGroupIds = confirmed.groups, links = confirmed.links, amtRightsValid = true)
    }

    fun restrictAccountProof(user: UserInfo): UserInfo {
        val previous = confirmedAccountRights?.takeIf { it.userId == user.userId } ?: return user
        val mask = (user.removeRights ?: 0) or (previous.removeRights ?: 0)
        return user.copy(siteAdmin = user.siteAdmin && previous.siteAdmin, removeRights = mask.takeIf { it != 0 })
    }

    fun group(event: AmtRightsEvent.Group, owner: String, account: UserInfo?) {
        val current = withAccount(account)?.let { event.id in it.userGroupIds }
        if (!event.concerns(owner, current == true || observedMembership(event.id))) return
        if (event.malformed == null || owner in event.malformed) {
            setDisputed(memberships.getOrPut(event.id, ::Membership), true)
            return
        }
        val links = event.links ?: return
        val membership = memberships.getOrPut(event.id, ::Membership)
        val reported = owner in links
        membership.reported = reported
        if (current != null && current != reported) setDisputed(membership, true)
        else if (event.committed && current == reported) setDisputed(membership, false)
    }

    fun account(user: UserInfo, committed: Boolean) {
        if (!user.amtRightsValid) {
            setAccountDisputed(true)
            return
        }
        if (!committed) {
            val previous = confirmedAccountRights ?: return
            if (previous.groups != user.userGroupIds || previous.siteAdmin != user.siteAdmin ||
                previous.removeRights != user.removeRights || previous.siteAdmin && previous.links.keys != user.links.keys ||
                previous.groupLinks() != user.links.filterKeys { it.startsWith("ugrp/") }) setAccountDisputed(true)
            val changedDirectLinks = (previous.links.keys + user.links.keys).filter {
                (it.startsWith("node/") || it.startsWith("mesh/")) && previous.links[it] != user.links[it]
            }
            if (disputedDirectLinks.addAll(changedDirectLinks)) membershipRevision++
            return
        }
        recordAccount(user)
        clearAccountDisputes()
        memberships.forEach { (id, membership) ->
            if (membership.reported?.let { it != (id in user.userGroupIds) } == true) setDisputed(membership, true)
        }
    }

    fun uncertainGroup(id: String) = setDisputed(memberships.getOrPut(id, ::Membership), true)

    fun groupDeleted(id: String) {
        if (memberships.remove(id)?.disputed == true) membershipRevision++
    }

    fun confirmAccount(user: UserInfo) {
        recordAccount(user)
        accountProofVersion++
        membershipRevision++
        clearAccountDisputes()
        memberships.values.forEach { setDisputed(it, false) }
    }

    private fun recordAccount(user: UserInfo) {
        val latest = AccountRights(user.userId, user.siteAdmin, user.removeRights, user.userGroupIds.toSet(), user.links.toMap())
        confirmedAccountRights?.let { previous ->
            if (previous != latest) membershipRevision++
            if (previous.groups != latest.groups || previous.userId != latest.userId ||
                previous.groupLinks() != latest.groupLinks()) membershipVersion++
        }
        confirmedAccountRights = latest
    }

    private fun clearAccountDisputes() {
        setAccountDisputed(false)
        if (disputedDirectLinks.isNotEmpty()) {
            disputedDirectLinks.clear()
            membershipRevision++
        }
    }

    private fun setAccountDisputed(disputed: Boolean) {
        if (accountUnconfirmed == disputed) return
        accountUnconfirmed = disputed
        membershipRevision++
    }

    private fun setDisputed(membership: Membership, disputed: Boolean) {
        if (membership.disputed == disputed) return
        membership.disputed = disputed
        membershipRevision++
    }

    fun restrict(server: MeshServerCapabilities, decision: AmtAccess.Allowed?) {
        globalWithheld = globalWithheld || server.amtGlobalPolicyKnown && !server.manageAllDeviceGroups
        domainInputWithheld = domainInputWithheld || server.features2?.let {
            it and IntelAmtPolicy.FEATURE2_DESKTOP_VIEW_ONLY != 0L
        } == true
        if (decision != null && !IntelAmtPolicy.inputAllowed(decision.device, 0))
            deviceInputWithheld += decision.device.nodeId
    }

    fun inputWithheld(nodeId: String) = domainInputWithheld || nodeId in deviceInputWithheld
}

/** Account-side evidence outlives individual desktops and is replaced with the control socket. */
internal class AmtConnectionRights {
    private val policy = AmtConnectionPolicy()
    var login: UserInfo? = null
        private set
    var server: MeshServerCapabilities? = null
        private set
    private var account: UserInfo? = null
    private val events = linkedMapOf<Pair<String, Boolean>, AmtRightsEvent>()
    private var accountPreviewProofVersion = 0L

    fun serverInfo(info: MeshServerCapabilities) { server = info }

    fun userInfo(user: UserInfo) {
        if (login == null) login = user
        if (account == null) {
            account = user
            policy.account(user, committed = true)
        } else event(AmtRightsEvent.Account(user, committed = true))
    }

    fun event(event: AmtRightsEvent) {
        val key = when (event) {
            is AmtRightsEvent.Account -> {
                if (!event.concerns(login?.userId ?: return)) return
                policy.account(event.user, event.committed)
                if (event.committed && event.user.amtRightsValid) {
                    account = event.user
                    events.remove("" to false)
                } else accountPreviewProofVersion = policy.accountProofVersion
                "" to (event.committed && event.user.amtRightsValid)
            }
            is AmtRightsEvent.Group -> {
                val owner = login?.userId ?: return
                val member = event.id in policy.withAccount(account)?.userGroupIds.orEmpty() ||
                    event.id to true in events || event.id to false in events
                if (!event.concerns(owner, member)) return
                if ((events[event.id to true] as? AmtRightsEvent.GroupDeleted)?.committed == true) return
                policy.group(event, owner, account)
                if (event.malformed?.isEmpty() != true) event.id to false
                else {
                    if (event.links == null) return
                    if (event.committed) events.remove(event.id to false)
                    event.id to true
                }
            }
            is AmtRightsEvent.GroupDeleted -> {
                if (!event.committed && event.id !in policy.withAccount(account)?.userGroupIds.orEmpty() && event.id to true !in events) return
                if (event.committed) {
                    events.remove(event.id to false)
                    policy.groupDeleted(event.id)
                } else policy.uncertainGroup(event.id)
                event.id to true
            }
            else -> return
        }
        events.remove(key)
        events[key] = event
    }

    fun seed(target: AmtAccessState) {
        target.bind(policy)
        login?.let(target::signedIn)
        server?.let(target::serverInfo)
        for ((key, event) in events) {
            if (key == ("" to false) && accountPreviewProofVersion != policy.accountProofVersion) continue
            target.event(event)
        }
    }
}
