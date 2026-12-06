package ru.papajon.meshcentralmobile.mesh.amt

import org.junit.Assert.*
import org.junit.Test
import ru.papajon.meshcentralmobile.mesh.MeshControlEvent.UserInfo
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshGroup
import ru.papajon.meshcentralmobile.mesh.MeshRights
import ru.papajon.meshcentralmobile.mesh.MeshServerCapabilities

class AmtAccessStateTest {
    private val owner = "user//operator"
    private val id = "node//workstation"
    private val mesh = "mesh//workstations"
    private val other = "mesh//moved"
    private val crew = "ugrp//operators"
    private val reserve = "ugrp//reserve"
    private val remote = MeshRights.REMOTE_CONTROL
    private val view = MeshRights.REMOTE_VIEW
    private val info = MeshServerCapabilities(features2 = 0)
    private val node = MeshDevice(id, mesh, "Workstation", conn = MeshConnectivity.AMT_LOCAL, mtype = 1,
        intelAmt = IntelAmtInfo(state = 2, sku = IntelAmtInfo.SKU_KVM, user = "admin"))

    private fun user(links: Map<String, Int> = emptyMap(), admin: Boolean = false, restrict: Int? = null) =
        UserInfo(owner, "Operator", admin, links.keys.filter { it.startsWith("ugrp/") }.toSet(), restrict, links = links)

    private fun groups(links: Map<String, Int>, group: String = mesh) = listOf(MeshGroup(group, group, rightsByUser = links))

    private fun ready(user: UserInfo, device: MeshDevice, groups: List<MeshGroup>, capabilities: MeshServerCapabilities = info) =
        AmtAccessState(owner, id).apply { signedIn(user); serverInfo(capabilities); snapshot(device, groups) }

    private fun AmtAccessState.inputAllowed() = (access() as AmtAccess.Allowed).input

    @Test fun allArrivalOrdersRequireAccountServerAndTheCompleteTargetRound() {
        val parts: List<AmtAccessState.() -> Unit> = listOf(
            { signedIn(user(mapOf(id to remote))) },
            { serverInfo(info) },
            { snapshot(node.copy(rightsByUser = mapOf(owner to remote)), emptyList()) },
        )
        for (first in parts.indices) for (second in parts.indices.filter { it != first }) {
            val access = AmtAccessState(owner, id)
            parts[first](access)
            assertEquals(AmtAccess.Pending, access.access())
            parts[second](access)
            assertEquals(AmtAccess.Pending, access.access())
            parts[3 - first - second](access)
            assertTrue(access.inputAllowed())
        }
    }

    @Test fun reconnectNeverCombinesANewDirectLinkWithTheFormerMeshGrant() {
        val access = ready(user(mapOf(mesh to MeshRights.FULL)), node, groups(mapOf(owner to MeshRights.FULL)))
        assertTrue(access.inputAllowed())
        access.disconnected()
        access.signedIn(user(mapOf(id to view)))
        access.serverInfo(info)
        assertEquals(AmtAccess.Pending, access.access())
        access.snapshot(node.copy(rightsByUser = mapOf(owner to view)), emptyList())
        assertEquals(AmtAccess.Denied, access.access())
    }

    @Test fun freshGroupRestrictionsApplyEvenWithDirectRemoteControl() {
        val access = ready(user(mapOf(id to remote, mesh to view)), node.copy(rightsByUser = mapOf(owner to remote)),
            groups(mapOf(owner to view)))
        assertFalse(access.inputAllowed())
    }

    @Test fun groupFullIsRestrictedBeforeNodeRightsAreAdded() {
        val access = ready(user(mapOf(mesh to MeshRights.FULL, id to MeshRights.NO_AMT), restrict = 0),
            node.copy(rightsByUser = mapOf(owner to MeshRights.NO_AMT)), groups(mapOf(owner to MeshRights.FULL)))
        assertEquals(AmtAccess.Denied, access.access())
    }

    @Test fun primaryAndIsolatedSignInApplyTheSameMaskIncludingExplicitZero() {
        val device = node.copy(rightsByUser = mapOf(crew to view))
        val groups = groups(mapOf(owner to MeshRights.FULL))
        val grants = mapOf(mesh to MeshRights.FULL, crew to 0)
        for (mask in listOf(null, 0, view, remote)) {
            val account = user(grants, restrict = mask)
            val connection = AmtConnectionRights().apply { userInfo(account); serverInfo(info) }
            fun desktop() = AmtAccessState(owner, id).also(connection::seed).apply { snapshot(device, groups) }
            val first = desktop()
            val primary = first.access()
            when (mask) {
                null -> assertTrue(first.inputAllowed())
                remote -> assertEquals(AmtAccess.Denied, primary)
                else -> assertFalse(first.inputAllowed())
            }
            if (primary is AmtAccess.Allowed) first.appliedAccess(primary)
            assertEquals("isolated mask $mask", primary, first.freshSignIn(account, info, device, groups))
            assertEquals("reopened mask $mask", primary, desktop().access())
        }
    }

    @Test fun anExplicitZeroOnEitherConnectionPreservesViewOnlyAcrossDesktops() {
        val device = node.copy(rightsByUser = mapOf(crew to view))
        val grants = mapOf(mesh to MeshRights.FULL, crew to 0)
        val groups = groups(mapOf(owner to MeshRights.FULL))
        for ((primaryMask, isolatedMask) in listOf(null to 0, 0 to null)) {
            val primary = user(grants, restrict = primaryMask)
            val isolated = user(grants, restrict = isolatedMask)
            fun connection(account: UserInfo) = AmtConnectionRights().apply { userInfo(account); serverInfo(info) }
            fun desktop(control: AmtConnectionRights) =
                AmtAccessState(owner, id).also(control::seed).apply { snapshot(device, groups) }
            val control = connection(primary)
            val first = desktop(control)
            first.appliedAccess(first.access() as AmtAccess.Allowed)
            assertFalse((first.freshSignIn(isolated, info, device, groups) as AmtAccess.Allowed).input)
            assertFalse(desktop(control).inputAllowed())
            assertTrue(desktop(connection(user(grants))).inputAllowed())
        }
    }

    @Test fun aFullAccountChangeReplacesMissingLinksButAnUnrelatedOrEqualAccountPreservesInput() {
        val direct = node.copy(rightsByUser = mapOf(owner to remote))
        val user = user(mapOf(id to remote))
        val access = ready(user, direct, emptyList())
        val revision = access.revision
        access.event(AmtRightsEvent.Account(user.copy(name = "Renamed"), true))
        access.event(AmtRightsEvent.Account(user.copy(userId = "user//another", links = emptyMap()), true))
        assertEquals(revision, access.revision)
        assertTrue(access.inputAllowed())
        access.event(AmtRightsEvent.Account(user(), true))
        assertEquals(AmtAccess.Pending, access.access())
        access.snapshot(node, emptyList())
        assertEquals(AmtAccess.Denied, access.access())
    }

    @Test fun meshChangesWithEqualProjectionPreserveAccessAndConflictsDoNotApply() {
        val account = user(mapOf(mesh to remote, id to remote))
        val direct = node.copy(rightsByUser = mapOf(owner to remote))
        val access = ready(account, direct, groups(mapOf(owner to remote)))
        val revision = access.revision
        access.event(AmtRightsEvent.Mesh(mesh, mapOf(owner to remote, "user//another" to view), true))
        access.event(AmtRightsEvent.Mesh(other, null, true))
        assertEquals(revision, access.revision)
        assertTrue(access.inputAllowed())
        access.event(AmtRightsEvent.Mesh(mesh, mapOf(owner to (remote or view)), true))
        assertEquals(AmtAccess.Pending, access.access())
        access.snapshot(direct, groups(mapOf(owner to remote))) // a read still showing the older grant
        assertEquals(AmtAccess.Pending, access.access())
        access.event(AmtRightsEvent.Account(account.copy(links = mapOf(mesh to (remote or view), id to remote)), true))
        assertFalse(access.inputAllowed())
    }

    @Test fun deletingOneMembershipLeavesAnIndependentGrantAndDeletingTheLastEndsAccess() {
        val access = ready(user(mapOf(crew to 0, reserve to 0)),
            node.copy(rightsByUser = mapOf(crew to remote, reserve to remote)), emptyList())
        assertTrue(access.inputAllowed())
        access.event(AmtRightsEvent.GroupDeleted(crew, true))
        assertTrue(access.inputAllowed())
        access.event(AmtRightsEvent.GroupDeleted(reserve, true))
        assertEquals(AmtAccess.Denied, access.access())
    }

    @Test fun userGroupChangesRequireTheCurrentLinksFromBothSides() {
        val access = ready(user(mapOf(crew to 0)), node.copy(rightsByUser = mapOf(crew to remote)), emptyList())
        val links = mapOf(owner to 0, id to (remote or view))
        access.event(AmtRightsEvent.Group(crew, links, true))
        assertEquals(AmtAccess.Pending, access.access())
        access.snapshot(node.copy(rightsByUser = mapOf(crew to remote)), emptyList())
        assertEquals(AmtAccess.Pending, access.access())
        access.snapshot(node.copy(rightsByUser = mapOf(crew to (remote or view))), emptyList())
        assertFalse(access.inputAllowed())
    }

    @Test fun aMembershipChangeCanInvalidateGlobalAdminUntilANewSignIn() {
        val admin = user(mapOf(crew to 0), admin = true)
        val changed = user(admin = true)
        val access = ready(admin, node, emptyList(), info.copy(manageAllDeviceGroups = true))
        assertTrue(access.inputAllowed())
        access.event(AmtRightsEvent.Account(changed, true))
        assertTrue(access.needsFreshSignIn())
        assertEquals(AmtAccess.Pending, access.access())
        assertEquals(AmtAccess.Pending,
            access.freshSignIn(changed, info.copy(manageAllDeviceGroups = true), node, emptyList()))
        assertEquals(AmtAccess.Denied, access.freshSignIn(changed, info, node, emptyList()))
    }

    @Test fun explicitRestrictionsApplyEvenWhenTargetEvidenceIsUnavailable() {
        val access = ready(user(mapOf(crew to 0)), node, groups(mapOf(crew to MeshRights.FULL)))
        access.event(AmtRightsEvent.Mesh(mesh, null, true))
        assertEquals(AmtAccess.Pending, access.access())
        access.event(AmtRightsEvent.Account(user(mapOf(crew to 0), restrict = remote), true))
        assertEquals(AmtAccess.Denied, access.access())
    }

    @Test fun aFreshSignInWithOlderAccountRightsCannotUndoANewerChange() {
        val device = node.copy(rightsByUser = mapOf(owner to remote))
        val initial = user(mapOf(id to remote))
        val access = ready(initial, device, emptyList())
        val restricted = user(restrict = view)
        access.event(AmtRightsEvent.Account(restricted, true))
        assertTrue(access.needsFreshSignIn())
        assertEquals(AmtAccess.Pending, access.freshSignIn(initial, info, device, emptyList()))
        assertEquals(AmtAccess.Pending, access.access())
        assertEquals(AmtAccess.Denied, access.freshSignIn(restricted, info, node, emptyList()))
    }

    @Test fun aRejectedProofCannotReplaceThePrimarySocketsEvidence() {
        val account = user(mapOf(mesh to remote))
        val groups = groups(mapOf(owner to remote))
        val access = ready(account, node, groups, info.copy(features2 = IntelAmtPolicy.FEATURE2_DESKTOP_VIEW_ONLY))
        access.event(AmtRightsEvent.Mesh(mesh, null, true))
        val revision = access.revision
        access.freshSignIn(account, info, node.copy(rightsByUser = mapOf(owner to view)), groups)
        assertEquals(revision, access.revision)
        assertFalse(access.verifiedBySeparateSignIn)
        access.snapshot(node, groups)
        assertFalse(access.inputAllowed())
    }

    @Test fun aNewSocketCanConfirmASecondMoveMissedDuringTheDisconnect() {
        val account = user(mapOf(crew to 0))
        val access = ready(account, node, groups(mapOf(crew to remote)))
        access.moved(other)
        access.disconnected()
        access.signedIn(account)
        access.serverInfo(info)
        val current = "mesh//after-reconnect"
        access.snapshot(node.copy(meshId = current), groups(mapOf(crew to remote), current))
        assertEquals(current, access.establishedGroup)
        assertTrue(access.inputAllowed())
    }

    @Test fun aMoveRequiresPositiveAddressedEvidenceOfTheDestination() {
        val access = ready(user(mapOf(crew to 0)), node, groups(mapOf(crew to remote)))
        access.moved(other)
        access.meshDeleted(mesh)
        access.snapshot(node, groups(mapOf(crew to remote)))
        assertEquals(AmtAccess.Pending, access.access())
        assertEquals(other, access.establishedGroup)
        access.snapshot(node.copy(meshId = other), groups(mapOf(crew to (remote or view)), other))
        assertFalse(access.inputAllowed())
    }

    @Test fun aContradictingBrowserRowMakesMembershipAmbiguousUntilActivelyResolved() {
        val access = ready(user(mapOf(crew to 0)), node, groups(mapOf(crew to remote)))
        access.observeBrowserGroup(other)
        access.meshDeleted(mesh)
        assertNull(access.establishedGroup)
        assertEquals(AmtAccess.Pending, access.access())
        access.snapshot(node.copy(meshId = other), groups(mapOf(crew to remote), other))
        assertTrue(access.inputAllowed())
    }

    @Test fun aPartialNodeEventPreservesLinksAndTheFinalRightsChangeCanRemoveThem() {
        val access = ready(user(mapOf(crew to 0)), node.copy(rightsByUser = mapOf(crew to remote)), emptyList())
        access.event(AmtRightsEvent.Node(MeshDevice(id, mesh, "Renamed", connectivityKnown = false), false, true))
        assertTrue(access.inputAllowed())
        access.event(AmtRightsEvent.Node(node, true, true))
        assertEquals(AmtAccess.Denied, access.access())
    }

    @Test fun fullMeshAndPositiveNodeReadsUpdateOnlyRelevantContributions() {
        val access = ready(user(mapOf(crew to 0)), node.copy(rightsByUser = mapOf(crew to remote)), emptyList())
        val start = access.revision
        access.observeNode(node.copy(name = "Renamed", rightsByUser = mapOf(crew to remote, "user//other" to view)), false)
        assertEquals(start, access.revision)
        assertTrue(access.inputAllowed())
        access.observeMeshes(groups(mapOf(crew to view)))
        assertFalse(access.inputAllowed())
        access.observeNode(node.copy(rightsByUser = mapOf(crew to remote), amtMalformedLinks = setOf(crew)), true)
        assertEquals(AmtAccess.Pending, access.access())
        access.observeNode(node.copy(rightsByUser = mapOf(crew to remote)), true)
        assertFalse(access.inputAllowed())
    }

    @Test fun membershipDeletionAppliesEvenIfNoDesktopWasOpenWhenItArrived() {
        val connection = AmtConnectionRights()
        connection.userInfo(user(mapOf(crew to 0)))
        connection.serverInfo(info)
        connection.event(AmtRightsEvent.GroupDeleted(crew, true))
        val access = AmtAccessState(owner, id)
        connection.seed(access)
        access.snapshot(node.copy(rightsByUser = mapOf(crew to remote)), emptyList())
        assertEquals(AmtAccess.Denied, access.access())
    }

    @Test fun unknownInputPolicyAndSeparateSignInDoNotLiftKnownViewOnly() {
        val account = user(mapOf(mesh to remote))
        val groups = groups(mapOf(owner to remote))
        val access = ready(account, node, groups, info.copy(features2 = null))
        assertFalse(access.inputAllowed())
        access.serverInfo(info.copy(features2 = IntelAmtPolicy.FEATURE2_DESKTOP_VIEW_ONLY))
        access.freshSignIn(account, info, node, groups)
        assertTrue(access.verifiedBySeparateSignIn)
        assertFalse(access.inputAllowed())
        access.serverInfo(info)
        assertFalse(access.inputAllowed())
        access.snapshot(node, groups)
        assertTrue(access.inputAllowed())
    }

    @Test fun anIsolatedProofCanConfirmViewingWithoutEnablingInputOnTheOpenSession() {
        val account = user(mapOf(crew to 0))
        val access = ready(account, node, groups(mapOf(crew to (remote or view))))
        access.appliedAccess(access.access() as AmtAccess.Allowed)
        access.event(AmtRightsEvent.Mesh(mesh, null, true))
        access.freshSignIn(account, info, node, groups(mapOf(crew to remote)))
        assertTrue(access.verifiedBySeparateSignIn)
        assertFalse(access.inputAllowed())
    }

    @Test fun anUnacceptedProofCannotBorrowAnEarlierAccessDecision() {
        val account = user(mapOf(mesh to remote))
        val groups = groups(mapOf(owner to remote))
        val access = ready(account, node, groups)
        assertTrue(access.inputAllowed())
        assertEquals(AmtAccess.Pending, access.freshSignIn(account, info, node.copy(nodeId = "node//other"), groups))
        assertTrue(access.inputAllowed())
        assertFalse(access.verifiedBySeparateSignIn)
    }

    @Test fun unchangedFirstGroupRecordAndPartialMetadataKeepConfirmedMembership() {
        val account = user(mapOf(crew to 0))
        val direct = node.copy(rightsByUser = mapOf(crew to remote))
        val access = ready(account, direct, emptyList())
        val revision = access.revision
        access.event(AmtRightsEvent.Group(crew, mapOf(owner to 0, id to remote), false))
        access.event(AmtRightsEvent.Group(crew, null, true))
        assertEquals(revision, access.revision)
        assertTrue(access.inputAllowed())
        access.event(AmtRightsEvent.Group(crew, emptyMap(), true))
        access.event(AmtRightsEvent.Group(crew, null, true))
        access.snapshot(direct, emptyList())
        assertEquals(AmtAccess.Pending, access.access())
    }

    @Test fun aMalformedMembershipIdentifyingTheOwnerSurvivesPartialUpdatesBeforeOpen() {
        val account = user(mapOf(mesh to remote))
        val connection = AmtConnectionRights()
        connection.userInfo(account)
        connection.serverInfo(info)
        connection.event(AmtRightsEvent.Group(crew, emptyMap(), true, malformed = setOf(owner)))
        connection.event(AmtRightsEvent.Group(crew, null, true))
        val access = AmtAccessState(owner, id)
        connection.seed(access)
        val groups = groups(mapOf(owner to remote))
        access.snapshot(node, groups)
        assertEquals(AmtAccess.Pending, access.access())
        assertTrue(access.needsFreshSignIn())
        access.event(AmtRightsEvent.Group(crew, emptyMap(), committed = false))
        assertEquals(AmtAccess.Pending, access.access())
        assertTrue(access.freshSignIn(account, info, node, groups) is AmtAccess.Allowed)
    }

    @Test fun aCompletePrimaryRoundAfterReconnectReevaluatesTheInputRestriction() {
        val account = user(mapOf(mesh to remote))
        val groups = groups(mapOf(owner to remote))
        val access = ready(account, node, groups, info.copy(features2 = IntelAmtPolicy.FEATURE2_DESKTOP_VIEW_ONLY))
        access.appliedAccess(access.access() as AmtAccess.Allowed)
        access.freshSignIn(account, info, node, groups)
        assertFalse(access.inputAllowed())
        access.disconnected()
        access.serverInfo(info)
        access.signedIn(account)
        access.freshSignIn(account, info, node, groups)
        assertFalse(access.inputAllowed())
        access.snapshot(node, groups)
        assertTrue(access.inputAllowed())
    }

    @Test fun aSeparateRestrictionSurvivesOlderMainPolicyUntilTheNextPrimaryConnection() {
        val account = user(mapOf(mesh to (remote or view)), admin = true)
        val groups = groups(mapOf(owner to (remote or view)))
        val global = info.copy(manageAllDeviceGroups = true)
        val access = ready(account, node, groups, global)
        access.appliedAccess(access.access() as AmtAccess.Allowed)
        assertTrue(access.inputAllowed())
        assertFalse((access.freshSignIn(account, info, node, groups) as AmtAccess.Allowed).input)
        access.snapshot(node, groups)
        assertFalse(access.inputAllowed())
        access.disconnected()
        access.signedIn(account)
        access.serverInfo(global)
        access.snapshot(node, groups)
        assertTrue(access.inputAllowed())
    }

    @Test fun incompleteRowsCannotReplaceAnExplicitMoveDestination() {
        val access = ready(user(mapOf(crew to 0)), node, groups(mapOf(crew to remote)))
        access.moved(other)
        access.uncertainNode()
        access.observeNode(node.copy(meshId = other, amtMalformedLinks = setOf(crew)), addressed = true)
        access.snapshot(node, groups(mapOf(crew to remote)))
        assertEquals(other, access.establishedGroup)
        assertEquals(AmtAccess.Pending, access.access())
        access.snapshot(node.copy(meshId = other), groups(mapOf(crew to remote), other))
        assertTrue(access.inputAllowed())
    }
    @Test fun ambiguousMembershipSurvivesReopeningUntilCommittedEvidenceAgrees() {
        val account = user(mapOf(crew to 0))
        val device = node.copy(rightsByUser = mapOf(crew to remote))
        val connection = AmtConnectionRights().apply { userInfo(account); serverInfo(info) }
        fun desktop() = AmtAccessState(owner, id).also(connection::seed).apply { snapshot(device, emptyList()) }
        val first = desktop()
        fun publish(target: AmtAccessState, event: AmtRightsEvent.Group) {
            connection.event(event)
            target.event(event)
        }
        val equal = mapOf(owner to 0, id to remote)
        val initialRevision = first.revision
        publish(first, AmtRightsEvent.Group(crew, equal, committed = false))
        assertEquals(initialRevision, first.revision)
        assertTrue(first.inputAllowed())
        publish(first, AmtRightsEvent.Group(crew, emptyMap(), committed = true))
        publish(first, AmtRightsEvent.Group(crew, null, committed = true))
        publish(first, AmtRightsEvent.Group(crew, equal, committed = false))
        first.snapshot(device, emptyList())
        assertEquals(AmtAccess.Pending, first.access())
        val reopened = desktop()
        assertEquals(AmtAccess.Pending, reopened.access())
        publish(reopened, AmtRightsEvent.Group(crew, equal, committed = true))
        reopened.snapshot(device, emptyList())
        assertTrue(reopened.inputAllowed())
        assertTrue(desktop().inputAllowed())
    }

    @Test fun isolatedRestrictionsOutliveTheDesktopAndDeviceInputRemainsTargeted() {
        val second = node.copy(nodeId = "node//second")
        val outside = node.copy(nodeId = "node//outside", meshId = other)
        val account = user(mapOf(mesh to remote, id to (remote or view)), admin = true)
        val primary = info.copy(manageAllDeviceGroups = true)
        val groups = groups(mapOf(owner to remote))
        val restricted = node.copy(rightsByUser = mapOf(owner to (remote or view)))
        val connection = AmtConnectionRights().apply { userInfo(account); serverInfo(primary) }
        fun desktop(current: AmtConnectionRights, device: MeshDevice) = AmtAccessState(owner, device.nodeId)
            .also(current::seed).apply { snapshot(device, groups) }
        val first = desktop(connection, restricted)
        first.appliedAccess(first.access() as AmtAccess.Allowed)
        assertFalse((first.freshSignIn(account, info, restricted, groups) as AmtAccess.Allowed).input)
        val updated = user(mapOf(mesh to remote, id to remote), admin = true)
        connection.userInfo(updated)
        assertFalse(desktop(connection, node.copy(rightsByUser = mapOf(owner to remote))).inputAllowed())
        assertTrue(desktop(connection, second).inputAllowed())
        assertEquals(AmtAccess.Denied, desktop(connection, outside).access())
        val next = AmtConnectionRights().apply { userInfo(updated); serverInfo(primary) }
        assertTrue(desktop(next, outside).inputAllowed())
    }

    @Test fun restoringCoverageRequiresACompleteReadEvenWhenTheListShowsTheTargetAgain() {
        val account = user(mapOf(mesh to remote))
        val groups = groups(mapOf(owner to remote))
        val access = ready(account, node, groups)
        assertTrue(access.inputAllowed())
        access.eventCoverage(false)
        assertEquals(AmtAccess.Pending, access.access())
        access.eventCoverage(true)
        access.observeNode(node, addressed = false)
        assertEquals(AmtAccess.Pending, access.access())
        access.snapshot(node, groups)
        assertTrue(access.inputAllowed())
    }

    @Test fun missingCoverageNeverDefersAnAlreadyConfirmedDenial() {
        val access = ready(user(mapOf(mesh to remote)), node, groups(mapOf(owner to remote)))
        access.eventCoveragePending()
        access.eventCoverage(false)
        access.event(AmtRightsEvent.Account(user(), committed = true))
        access.snapshot(node, emptyList())
        assertEquals(AmtAccess.Denied, access.access())
    }

    @Test fun provisionalAccountMembershipDisagreementSurvivesReopening() {
        val account = user(mapOf(mesh to remote, crew to 0))
        val groups = groups(mapOf(owner to remote))
        val connection = AmtConnectionRights().apply { userInfo(account); serverInfo(info) }
        connection.event(AmtRightsEvent.Account(user(mapOf(mesh to remote)), committed = false))
        connection.event(AmtRightsEvent.Account(account, committed = false))
        val access = AmtAccessState(owner, id).also(connection::seed)
        access.snapshot(node, groups)
        assertEquals(AmtAccess.Pending, access.access())
        assertTrue(access.needsFreshSignIn())
        connection.userInfo(account)
        access.event(AmtRightsEvent.Account(account, committed = true))
        assertTrue(access.inputAllowed())
    }

    @Test fun anAcceptedSignInPublishesNewMembershipForExistingAndReopenedDesktops() {
        val primary = user(mapOf(mesh to remote, crew to 0))
        val changed = user(mapOf(mesh to remote, reserve to 0))
        val groups = groups(mapOf(owner to remote))
        val device = node.copy(rightsByUser = mapOf(reserve to view))
        fun desktop(connection: AmtConnectionRights) = AmtAccessState(owner, id).also(connection::seed)
            .apply { snapshot(device, groups) }
        val connection = AmtConnectionRights().apply { userInfo(primary); serverInfo(info) }
        val first = desktop(connection)
        val other = desktop(connection)
        assertTrue(first.inputAllowed())
        assertTrue(other.inputAllowed())
        val update = AmtRightsEvent.Account(changed, committed = false)
        connection.event(update)
        first.event(update)
        assertEquals(AmtAccess.Pending, first.access())
        assertFalse((first.freshSignIn(changed, info, device, groups) as AmtAccess.Allowed).input)
        assertEquals(AmtAccess.Pending, other.access())
        other.snapshot(device, groups)
        assertFalse(other.inputAllowed())
        val reopened = desktop(connection)
        assertFalse(reopened.inputAllowed())
        reopened.snapshot(device, groups)
        assertFalse(reopened.inputAllowed())
        assertFalse(reopened.needsFreshSignIn())
        val replacement = AmtConnectionRights().apply { userInfo(primary); serverInfo(info) }
        assertTrue(desktop(replacement).inputAllowed())
    }

    @Test fun eachCoverageLossInvalidatesTheVersionAndRestoringCoverageRequiresAnotherSnapshot() {
        val account = user(mapOf(mesh to remote))
        val groups = groups(mapOf(owner to remote))
        val access = ready(account, node, groups)
        val before = access.revision
        access.eventCoveragePending()
        assertEquals(before, access.revision)
        access.eventCoverage(false)
        val lost = access.revision
        assertTrue(lost > before)
        access.eventCoverage(true)
        assertEquals(lost, access.revision)
        assertEquals(AmtAccess.Pending, access.access())
        access.eventCoverage(false)
        assertTrue(access.revision > lost)
        access.eventCoverage(true)
        access.snapshot(node, groups)
        assertTrue(access.inputAllowed())
    }

    @Test fun anIsolatedAccountRestrictionPersistsAcrossDesktopsUntilThePrimaryConfirmsANewPolicy() {
        val primary = user(mapOf(mesh to remote, crew to 0))
        val denied = user(mapOf(mesh to remote), restrict = remote)
        val groups = groups(mapOf(owner to remote))
        val connection = AmtConnectionRights().apply { userInfo(primary); serverInfo(info) }
        fun desktop(current: AmtConnectionRights) = AmtAccessState(owner, id).also(current::seed)
            .apply { snapshot(node, groups) }
        val first = desktop(connection)
        val invalid = AmtRightsEvent.Account(primary.copy(amtRightsValid = false), committed = false)
        connection.event(invalid)
        first.event(invalid)
        assertEquals(AmtAccess.Pending, first.access())
        assertEquals(AmtAccess.Pending, first.freshSignIn(denied.copy(amtRightsValid = false), info, node, groups))
        assertEquals(AmtAccess.Pending, desktop(connection).access())
        assertEquals(AmtAccess.Denied, first.freshSignIn(denied, info, node, groups))
        val reopened = desktop(connection)
        assertEquals(AmtAccess.Denied, reopened.access())
        assertEquals(AmtAccess.Denied, reopened.freshSignIn(primary, info, node, groups))
        assertEquals(AmtAccess.Denied, desktop(connection).access())
        connection.userInfo(primary)
        assertTrue(desktop(connection).inputAllowed())
        val next = AmtConnectionRights().apply { userInfo(primary); serverInfo(info) }
        assertTrue(desktop(next).inputAllowed())
    }

    @Test fun aConfirmedAdministratorDowngradeAndARevokedLinkBelongToTheAccount() {
        val primary = user(mapOf(mesh to remote), admin = true)
        val downgraded = user()
        val global = info.copy(manageAllDeviceGroups = true)
        val connection = AmtConnectionRights().apply { userInfo(primary); serverInfo(global) }
        fun desktop() = AmtAccessState(owner, id).also(connection::seed)
        val first = desktop().apply { snapshot(node, groups(mapOf(owner to remote))) }
        assertTrue(first.inputAllowed())
        val incomplete = AmtRightsEvent.Account(primary.copy(amtRightsValid = false), committed = false)
        connection.event(incomplete)
        first.event(incomplete)
        assertEquals(AmtAccess.Denied, first.freshSignIn(downgraded, global, node, emptyList()))
        val reopened = desktop().apply { snapshot(node, emptyList()) }
        assertEquals(AmtAccess.Denied, reopened.access())
        assertEquals(AmtAccess.Pending, reopened.freshSignIn(primary, global, node, groups(mapOf(owner to remote))))
        assertEquals(AmtAccess.Denied, reopened.access())
        connection.userInfo(primary)
        assertTrue(desktop().apply { snapshot(node, groups(mapOf(owner to remote))) }.inputAllowed())
    }

    @Test fun provisionalDirectDisagreementSurvivesReopeningOnlyForTheAffectedTarget() {
        val primary = user(mapOf(mesh to remote, id to remote))
        val groups = groups(mapOf(owner to remote))
        val connection = AmtConnectionRights().apply { userInfo(primary); serverInfo(info) }
        connection.event(AmtRightsEvent.Account(user(mapOf(mesh to remote)), committed = false))
        connection.event(AmtRightsEvent.Account(primary, committed = false))
        val current = node.copy(rightsByUser = mapOf(owner to remote))
        val reopened = AmtAccessState(owner, id).also(connection::seed).apply { snapshot(current, groups) }
        val otherDevice = node.copy(nodeId = "node//other")
        val other = AmtAccessState(owner, otherDevice.nodeId).also(connection::seed).apply { snapshot(otherDevice, groups) }
        assertEquals(AmtAccess.Pending, reopened.access())
        assertTrue(other.inputAllowed())
        connection.userInfo(primary)
        assertTrue(reopened.inputAllowed())
    }

    @Test fun isolatedSignInDoesNotResolveAnotherTargetsDirectNodeOrMeshLink() {
        val secondNode = "node//second"
        val second = node.copy(nodeId = secondNode, meshId = other)
        val firstNode = node.copy(rightsByUser = mapOf(owner to remote))
        val primary = user(mapOf(id to remote))
        for (secondLink in listOf(secondNode, other)) {
            val control = AmtConnectionRights().apply { userInfo(primary); serverInfo(info) }
            fun desktop(device: MeshDevice, groups: List<MeshGroup> = emptyList()) =
                AmtAccessState(owner, device.nodeId).also(control::seed).apply { snapshot(device, groups) }
            val first = desktop(firstNode)
            first.appliedAccess(first.access() as AmtAccess.Allowed)
            val changed = user(primary.links + (secondLink to (remote or view)))
            val preview = AmtRightsEvent.Account(changed, committed = false)
            control.event(preview)
            first.event(preview)
            assertTrue(first.inputAllowed())
            assertTrue((first.freshSignIn(changed, info, firstNode, emptyList()) as AmtAccess.Allowed).input)
            val reopened = desktop(second)
            assertTrue(reopened.needsFreshSignIn())
            assertEquals(AmtAccess.Pending, reopened.access())
            val updatedNode = if (secondLink == secondNode) second.copy(rightsByUser = mapOf(owner to (remote or view))) else second
            val updatedGroups = if (secondLink == other) groups(mapOf(owner to (remote or view)), other) else emptyList()
            assertEquals(AmtAccess.Pending, reopened.freshSignIn(changed, info, updatedNode, updatedGroups))
            control.userInfo(changed)
            assertFalse(desktop(updatedNode, updatedGroups).inputAllowed())
        }
    }

    @Test fun isolatedMeshConfirmationIsScopedEvenWhenTwoNodesShareTheMesh() {
        val second = node.copy(nodeId = "node//second")
        val restricted = user(mapOf(mesh to (remote or view)))
        val updated = user(mapOf(mesh to remote))
        val oldGroups = groups(mapOf(owner to (remote or view)))
        val newGroups = groups(mapOf(owner to remote))
        val control = AmtConnectionRights().apply { userInfo(restricted); serverInfo(info) }
        fun desktop(device: MeshDevice, groups: List<MeshGroup>) =
            AmtAccessState(owner, device.nodeId).also(control::seed).apply { snapshot(device, groups) }
        val first = desktop(node, oldGroups)
        first.appliedAccess(first.access() as AmtAccess.Allowed)
        val preview = AmtRightsEvent.Account(updated, committed = false)
        control.event(preview)
        first.event(preview)
        first.snapshot(node, newGroups)
        assertFalse((first.freshSignIn(updated, info, node, newGroups) as AmtAccess.Allowed).input)
        assertTrue(desktop(node, newGroups).inputAllowed())

        val sibling = desktop(second, emptyList())
        assertTrue(sibling.needsFreshSignIn())
        assertEquals(AmtAccess.Pending, sibling.freshSignIn(updated, info, second, newGroups))
        sibling.snapshot(second, newGroups)
        sibling.eventCoverage(false)
        sibling.eventCoverage(true)
        assertEquals(AmtAccess.Pending, sibling.freshSignIn(updated, info, second, newGroups))
        sibling.snapshot(second, newGroups)
        assertFalse((sibling.freshSignIn(updated, info, second, newGroups) as AmtAccess.Allowed).input)
        assertTrue(desktop(second, newGroups).inputAllowed())
    }

    @Test fun anAccountRecordWithAnUnreadableDirectLinkRetainsOtherTargetsUncertainty() {
        val second = node.copy(nodeId = "node//second")
        val account = user(mapOf(mesh to remote, second.nodeId to remote))
        val groups = groups(mapOf(owner to remote))
        val control = AmtConnectionRights().apply { userInfo(account); serverInfo(info) }
        fun desktop(device: MeshDevice) =
            AmtAccessState(owner, device.nodeId).also(control::seed).apply { snapshot(device, groups) }
        val first = desktop(node)
        val badLink = AmtRightsEvent.Account(account.copy(amtRightsValid = false, amtMalformedLinks = setOf(second.nodeId)),
            committed = false)
        control.event(badLink)
        first.event(badLink)
        assertEquals(AmtAccess.Pending, first.access())
        assertTrue(first.freshSignIn(account, info, node, groups) is AmtAccess.Allowed)
        val current = second.copy(rightsByUser = mapOf(owner to remote))
        val sibling = desktop(current)
        assertEquals(AmtAccess.Pending, sibling.access())
        assertTrue(sibling.freshSignIn(account, info, current, groups) is AmtAccess.Allowed)
        assertTrue(desktop(current).inputAllowed())
    }

    @Test fun aChangedMeshLinkObservedByOneDesktopMakesTheSharedPrimaryLinkUncertain() {
        val second = node.copy(nodeId = "node//second")
        val primary = user(mapOf(mesh to remote))
        val restricted = user(mapOf(mesh to (remote or view)))
        val oldGroups = groups(mapOf(owner to remote))
        val newGroups = groups(mapOf(owner to (remote or view)))
        val control = AmtConnectionRights().apply { userInfo(primary); serverInfo(info) }
        fun desktop(device: MeshDevice, groups: List<MeshGroup>) =
            AmtAccessState(owner, device.nodeId).also(control::seed).apply { snapshot(device, groups) }
        val first = desktop(node, oldGroups)
        assertFalse((first.freshSignIn(restricted, info, node, newGroups) as AmtAccess.Allowed).input)
        assertFalse(desktop(node, newGroups).inputAllowed())
        val sibling = desktop(second, oldGroups)
        assertEquals(AmtAccess.Pending, sibling.access())
        control.userInfo(restricted)
        assertFalse(desktop(second, newGroups).inputAllowed())
    }

    @Test fun aCurrentPrimaryReadWithUnconfirmedViewingTakesPrecedenceOverSavedGrants() {
        val granted = user(mapOf(mesh to remote))
        val allowedGroups = groups(mapOf(owner to remote))
        val limitedGroups = groups(mapOf(owner to view))
        val control = AmtConnectionRights().apply { userInfo(granted); serverInfo(info) }
        fun desktop() = AmtAccessState(owner, id).also(control::seed)
        val first = desktop().apply { snapshot(node, allowedGroups) }
        first.appliedAccess(first.access() as AmtAccess.Allowed)
        assertTrue(first.freshSignIn(granted, info, node, allowedGroups) is AmtAccess.Allowed)
        first.snapshot(node, limitedGroups)
        assertEquals(AmtAccess.Pending, first.access())
        assertEquals(AmtAccess.Pending, first.freshSignIn(granted, info, node, allowedGroups))
        assertEquals(AmtAccess.Pending, desktop().apply { snapshot(node, limitedGroups) }.access())

        val restricted = user(mapOf(mesh to view))
        control.userInfo(restricted)
        assertEquals(AmtAccess.Denied, desktop().apply { snapshot(node, limitedGroups) }.access())
    }

    @Test fun aConfirmedCurrentViewKeepsTheStricterInputModeInEitherSource() {
        val full = user(mapOf(mesh to remote))
        val viewOnly = user(mapOf(mesh to (remote or view)))
        val fullGroups = groups(mapOf(owner to remote))
        val viewGroups = groups(mapOf(owner to (remote or view)))
        for ((main, probe) in listOf(viewOnly to full, full to viewOnly)) {
            val control = AmtConnectionRights().apply { userInfo(full); serverInfo(info) }
            fun desktop() = AmtAccessState(owner, id).also(control::seed)
            val first = desktop().apply { snapshot(node, fullGroups) }
            first.appliedAccess(first.access() as AmtAccess.Allowed)
            if (main == viewOnly) {
                val preview = AmtRightsEvent.Account(viewOnly, committed = false)
                control.event(preview)
                first.event(preview)
            }
            first.snapshot(node, if (main == full) fullGroups else viewGroups)
            val accepted = first.freshSignIn(probe, info, node, if (probe == full) fullGroups else viewGroups)
            assertFalse((accepted as AmtAccess.Allowed).input)
            assertFalse(first.inputAllowed())
            assertFalse(desktop().apply { snapshot(node, viewGroups) }.inputAllowed())
            first.disconnected()
            first.signedIn(full)
            first.serverInfo(info)
            first.snapshot(node, fullGroups)
            assertTrue(first.inputAllowed())
        }
    }

}
