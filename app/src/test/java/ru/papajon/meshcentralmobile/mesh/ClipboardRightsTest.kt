package ru.papajon.meshcentralmobile.mesh

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipboardRightsTest {
    private val owner = "user//fixture"
    private val user = MeshControlEvent.UserInfo(owner, "Fixture", false)
    private val node = MeshDevice("node//one", "mesh//one", "First")
    private val group = MeshGroup(node.meshId, "Group", rightsByUser = mapOf(owner to MeshRights.REMOTE_VIEW))
    private val evidence = ClipboardRights(account = user, serverKnown = true, meshesCurrent = true)
    private val current = MeshClientState(
        userId = owner, requiresSignIn = false, socketConnected = true, devicesCurrent = true,
        devices = listOf(node), groups = listOf(group), clipboardRights = evidence,
    )

    private fun MeshClientState.restricted(id: String = node.nodeId) = clipboardWriteRestricted(id)

    @Test fun writeRequiresControlWithoutViewOnlyExceptForFullRights() {
        fun restricted(mask: Int) = current.copy(groups = listOf(group.copy(rightsByUser = mapOf(owner to mask)))).restricted()
        assertTrue(restricted(0))
        assertTrue(restricted(MeshRights.WAKE_DEVICE))
        assertTrue(restricted(MeshRights.REMOTE_VIEW))
        assertTrue(restricted(MeshRights.REMOTE_CONTROL or MeshRights.REMOTE_VIEW))
        assertFalse(restricted(MeshRights.FULL))
        assertFalse(restricted(MeshRights.REMOTE_CONTROL))
        assertFalse(restricted(MeshRights.REMOTE_CONTROL or MeshRights.DESKTOP_LIMITED_INPUT))
    }

    @Test fun directAndInheritedGrantsCombineForJustTheRequestedNode() {
        val member = user.copy(userGroupIds = setOf("ugrp//team"))
        val second = node.copy(nodeId = "node//two", rightsByUser = mapOf(owner to MeshRights.FULL))
        val state = current.copy(
            groups = listOf(group.copy(rightsByUser = mapOf("ugrp//team" to MeshRights.REMOTE_VIEW))),
            devices = listOf(node.copy(rightsByUser = mapOf(owner to MeshRights.REMOTE_CONTROL)), second),
            clipboardRights = evidence.copy(account = member),
        )
        assertTrue(state.restricted())
        assertFalse(state.restricted(second.nodeId))
        assertFalse(state.restricted("node//missing"))
    }

    @Test fun directOnlyNodeCanBeAbsentFromTheMeshList() {
        val viewer = node.copy(rightsByUser = mapOf(owner to MeshRights.REMOTE_VIEW))
        val direct = current.copy(devices = listOf(viewer), groups = emptyList())
        assertFalse(direct.restricted())
        val account = user.copy(links = mapOf(node.nodeId to MeshRights.REMOTE_VIEW))
        assertTrue(direct.copy(clipboardRights = evidence.copy(account = account)).restricted())
        assertFalse(direct.copy(clipboardRights = evidence.copy(account = account.copy(
            links = account.links + (node.meshId to MeshRights.FULL),
        ))).restricted())
    }

    @Test fun globalAdminAndUserRestrictionsUseTheEffectiveMask() {
        val admin = current.copy(clipboardRights = evidence.copy(account = user.copy(siteAdmin = true)))
        assertTrue(admin.restricted())
        assertFalse(admin.copy(clipboardRights = admin.clipboardRights.copy(serverKnown = false)).restricted())
        val global = admin.copy(serverCapabilities = MeshServerCapabilities(manageAllDeviceGroups = true))
        assertFalse(global.restricted())
        assertTrue(global.copy(clipboardRights = evidence.copy(account = user.copy(
            siteAdmin = true, removeRights = MeshRights.REMOTE_CONTROL,
        ))).restricted())
    }

    @Test fun staleOrIncompleteEvidenceIsNotARestriction() {
        assertFalse(current.copy(devicesCurrent = false).restricted())
        assertFalse(current.copy(socketConnected = false).restricted())
        assertFalse(current.copy(requiresSignIn = true).restricted())
        assertFalse(current.copy(userId = "user//other").restricted())
        assertFalse(current.copy(clipboardRights = ClipboardRights()).restricted())
        assertFalse(current.copy(clipboardRights = evidence.copy(meshesCurrent = false)).restricted())
        assertFalse(current.copy(devicePage = DevicePage(limit = 1, nodeIds = setOf("node//two"))).restricted())
        assertFalse(current.copy(groups = emptyList()).restricted())
        assertFalse(current.copy(groups = listOf(group.copy(rightsByUser = emptyMap())),
            devices = listOf(node.copy(rights = MeshRights.NONE))).restricted())
        assertFalse(current.copy(devices = listOf(node.copy(amtMalformedLinks = setOf(owner)))).restricted())
        assertFalse(current.copy(clipboardRights = evidence.copy(account = user.copy(amtRightsValid = false))).restricted())
        assertFalse(current.copy(clipboardRights = evidence.copy(account = user.copy(
            links = mapOf(node.nodeId to MeshRights.FULL),
        ))).restricted())
    }

    @Test fun eventsInvalidateUncertainEvidenceAndApplyCommittedAccountChanges() {
        fun changed(frame: String): MeshClientState {
            val update = MeshControlParser.parse("""{"action":"event","event":$frame}""") as MeshControlEvent.NodeUpdated
            return current.copy(clipboardRights = evidence.changed(update))
        }
        assertFalse(changed("""{"action":"changenode","node":{"_id":"node//one","name":"Edited"}}""").restricted())
        assertTrue(changed("""{"action":"changenode","node":{"_id":"node//two","name":"Edited"}}""").restricted())
        assertFalse(changed("""{"action":"meshchange","meshid":"mesh//one"}""").restricted())
        assertTrue(changed("""{"action":"meshchange","meshid":"mesh//two"}""").restricted())
        assertFalse(changed("""{"action":"accountchange","account":{"_id":"user//fixture"},"noact":1}""").restricted())
        assertTrue(changed("""{"action":"accountchange","account":{"_id":"user//other"},"noact":1}""").restricted())
        val limited = changed("""{"action":"accountchange","account":{"_id":"user//fixture","removeRights":8}}""")
        assertTrue(limited.copy(groups = listOf(group.copy(rightsByUser = mapOf(owner to 8)))).restricted())
    }
}
