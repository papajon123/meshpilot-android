package ru.papajon.meshcentralmobile.mesh

import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.UserInfo
import ru.papajon.meshcentralmobile.mesh.amt.AmtRightsEvent

/** Evidence for this control socket only. Device lists and session objects can survive reconnects. */
data class ClipboardRights(
    val account: UserInfo? = null,
    val serverKnown: Boolean = false,
    val meshesCurrent: Boolean = false,
    val uncertainNodes: Set<String> = emptySet(),
    val uncertainMeshes: Set<String> = emptySet(),
) {
    // Keep the socket owner so a subsequent committed accountchange can restore the evidence.
    private fun invalidateAccount() = copy(account = account?.copy(amtRightsValid = false))

    internal fun changed(update: MeshControlEvent.NodeUpdated): ClipboardRights {
        val owner = account?.userId
        val node = update.event
        return when (val change = update.amtRights) {
            is AmtRightsEvent.Account -> if (owner != null && change.concerns(owner)) {
                if (change.committed && change.user.userId == owner) copy(account = change.user) else invalidateAccount()
            } else this
            is AmtRightsEvent.Group -> if (owner != null && change.concerns(owner, change.id in account.userGroupIds)) {
                invalidateAccount()
            } else this
            is AmtRightsEvent.GroupDeleted -> if (change.id in account?.userGroupIds.orEmpty()) invalidateAccount() else this
            is AmtRightsEvent.Node -> {
                val id = change.device.nodeId
                // A partial changenode can omit a direct grant. Wait for a complete row.
                copy(uncertainNodes = if (change.committed && change.completeLinks) uncertainNodes - id else uncertainNodes + id)
            }
            is AmtRightsEvent.Mesh -> copy(uncertainMeshes = uncertainMeshes + change.id)
            null -> when (node) {
                is MeshNodeEvent.MeshDeleted -> copy(uncertainMeshes = uncertainMeshes + node.meshId)
                is MeshNodeEvent.MeshChanged -> if (node.meshId == null) this
                    else copy(uncertainMeshes = uncertainMeshes + node.meshId)
                else -> this
            }
        }
    }
}

/** Only a conclusive local restriction. Unknown rights leave routing to MeshCentral. */
internal fun MeshClientState.clipboardWriteRestricted(nodeId: String): Boolean {
    val evidence = clipboardRights
    val user = evidence.account ?: return false
    val owner = user.userId ?: return false
    if (!socketConnected || requiresSignIn || !devicesCurrent || owner != userId ||
        !user.amtRightsValid || !evidence.meshesCurrent || nodeId in evidence.uncertainNodes ||
        devicePage.nodeIds?.contains(nodeId) == false) return false
    if (user.siteAdmin && !evidence.serverKnown) return false
    val device = devices.singleOrNull { it.nodeId == nodeId } ?: return false
    if (device.meshId.isBlank() || device.meshId in evidence.uncertainMeshes) return false
    // MeshCentral applies the global administrator grant before looking at any links.
    if (user.siteAdmin && serverCapabilities.manageAllDeviceGroups) {
        return writeRestricted(MeshControlParser.restrictRights(MeshRights.FULL, user.removeRights))
    }
    val matches = groups.filter { it.id == device.meshId }
    if (matches.size > 1) return false
    val group = matches.singleOrNull()
    // GetAllMeshWithRights omits groups reached only through a direct node link.
    // A user group can link to the node directly. Only membership appears on the account.
    if (group == null) {
        if (device.meshId in user.links) return false
        if (nodeId !in user.links && user.userGroupIds.none { it in device.rightsByUser }) return false
    }
    val principals = user.userGroupIds + owner
    fun valid(errors: Set<String>?) = errors != null && errors.none { it in principals }
    if (!valid(device.amtMalformedLinks) || (group != null && !valid(group.amtMalformedLinks))) return false
    // Do not mistake the general resolver's fallback NONE for an explicit zero grant.
    if (principals.none { it in group?.rightsByUser.orEmpty() || it in device.rightsByUser }) return false
    if (user.links[device.meshId]?.let { it != group?.rightsByUser?.get(owner) } == true ||
        user.links[nodeId]?.let { it != device.rightsByUser[owner] } == true) return false

    val rights = MeshControlParser.resolveRights(
        listOf(device), matches, owner, user.siteAdmin, user.userGroupIds,
        serverCapabilities.manageAllDeviceGroups, user.removeRights,
    ).single().rights ?: return false
    return writeRestricted(rights)
}

private fun writeRestricted(rights: Int): Boolean {
    // meshuser.js routeCommandToNode/setclip: FULL bypasses the view-only exclusion.
    return rights != MeshRights.FULL &&
        (rights and MeshRights.REMOTE_CONTROL == 0 || rights and MeshRights.REMOTE_VIEW != 0)
}
