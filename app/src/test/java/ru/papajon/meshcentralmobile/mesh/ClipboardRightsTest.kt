package ru.papajon.meshcentralmobile.mesh

import org.junit.Assert.assertEquals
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

    @Test fun committedChangeAfterNoactOnlyRestoresTheCurrentAccount() {
        val control = current.copy(groups = listOf(group.copy(rightsByUser = mapOf(owner to MeshRights.REMOTE_CONTROL))))
        fun MeshClientState.changed(id: String, noact: Int): MeshClientState {
            val update = MeshControlParser.parse("""{"action":"event","event":{"action":"accountchange",
                "account":{"_id":"$id","removeRights":8},"noact":$noact}}""") as MeshControlEvent.NodeUpdated
            return copy(clipboardRights = clipboardRights.changed(update))
        }
        val pending = control.changed(owner, 1)
        assertFalse(pending.restricted())
        val unrelated = pending.changed("user//other", 0)
        assertFalse(unrelated.restricted())
        assertTrue(unrelated.changed(owner, 0).restricted())
        assertFalse(control.copy(clipboardRights = ClipboardRights()).changed(owner, 0).restricted())
    }

    @Test fun directUserGroupNodeGrantDoesNotRequireAMeshEntry() {
        val team = "ugrp//team"
        val viewer = node.copy(rightsByUser = mapOf(team to MeshRights.REMOTE_VIEW))
        val direct = current.copy(devices = listOf(viewer), groups = emptyList())
        assertFalse(direct.restricted())
        val member = user.copy(userGroupIds = setOf(team), links = mapOf(team to 1))
        val state = direct.copy(clipboardRights = evidence.copy(account = member))
        assertTrue(state.restricted())
        assertFalse(state.copy(devices = listOf(node.copy(rightsByUser = mapOf(team to MeshRights.REMOTE_CONTROL)))).restricted())
        assertFalse(state.copy(clipboardRights = evidence.copy(account = member.copy(
            links = member.links + (node.meshId to MeshRights.FULL),
        ))).restricted())
    }

    @Test fun globalAdminWithoutLinksCanBeRestrictedToViewing() {
        val admin = user.copy(siteAdmin = true, removeRights = MeshRights.REMOTE_VIEW)
        val global = current.copy(
            groups = listOf(group.copy(rightsByUser = emptyMap())),
            serverCapabilities = MeshServerCapabilities(manageAllDeviceGroups = true),
            clipboardRights = evidence.copy(account = admin),
        )
        assertEquals(2015727, MeshControlParser.restrictRights(MeshRights.FULL, admin.removeRights))
        assertTrue(global.restricted())
        assertFalse(global.copy(clipboardRights = evidence.copy(account = admin.copy(removeRights = null))).restricted())
        assertFalse(global.copy(serverCapabilities = MeshServerCapabilities(manageAllDeviceGroups = false)).restricted())
        assertFalse(global.copy(clipboardRights = global.clipboardRights.copy(serverKnown = false)).restricted())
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

    @Test fun lastNodeEvidenceMattersEvenWhenDisplayedRightsStayViewOnly() {
        val viewer = current.copy(devices = listOf(node.copy(rights = MeshRights.REMOTE_VIEW)))
        fun MeshClientState.update(links: String): MeshClientState {
            val event = MeshControlParser.parse("""{"action":"event","event":{"action":"changenode",
                "node":{"_id":"node//one","meshid":"mesh//one","name":"First"$links}}}""") as MeshControlEvent.NodeUpdated
            return copy(clipboardRights = clipboardRights.changed(event))
        }
        val complete = ""","links":{}"""
        val stale = viewer.update(complete).update("")
        val restored = viewer.update("").update(complete)
        assertEquals(stale.devices.single().rights, restored.devices.single().rights)
        assertFalse(stale.restricted())
        assertTrue(restored.restricted())
    }

    @Test fun retainedViewOnlyRowsCannotRestoreEvidenceOnANewSocket() {
        val retained = current.copy(devices = listOf(node.copy(rights = MeshRights.REMOTE_VIEW)),
            clipboardRights = ClipboardRights())
        assertFalse(retained.restricted())
        val accountFirst = retained.copy(clipboardRights = ClipboardRights(account = user))
        val meshesFirst = retained.copy(clipboardRights = ClipboardRights(meshesCurrent = true))
        assertFalse(accountFirst.restricted())
        assertFalse(meshesFirst.restricted())
        assertTrue(accountFirst.copy(clipboardRights = accountFirst.clipboardRights.copy(meshesCurrent = true)).restricted())
        assertTrue(meshesFirst.copy(clipboardRights = meshesFirst.clipboardRights.copy(account = user)).restricted())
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
