package ru.papajon.meshcentralmobile.mesh.amt

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.DesktopTransport
import ru.papajon.meshcentralmobile.mesh.MeshCentralClient
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshRights
import ru.papajon.meshcentralmobile.mesh.sendDesktopFrame
import ru.papajon.meshcentralmobile.model.ConnectionState
import ru.papajon.meshcentralmobile.security.SecureVault
import ru.papajon.meshcentralmobile.workspace.ConnectionWorkspace
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit

/**
 * Explicit loss of access to an Intel AMT computer, end to end through [MeshCentralClient]: a synthetic
 * MeshCentral control channel with a device list, and a hardware relay that streams a real Android
 * bitmap. The server's `removenode`, `deletemesh` of the device's group and an explicit sign-in refusal end
 * the session whatever the list state.
 */
class AmtAccessLossClientTest {
    @Test fun removalEndsAnOpenStreamAndReleasesTheSlotOnce() = fixture { f ->
        val relay = f.stream()
        f.event("removenode")
        f.assertEnded(relay, R.string.device_missing)
    }

    @Test fun removalEndsTheSessionWhileTheListIsStillLoading() = fixture { f ->
        val relay = f.stream()
        f.holdNodes = true
        f.dropControl() // the reconnected list is not answered: devicesCurrent stays false
        await { f.controlOpens.get() == 2 && f.held.isNotEmpty() && !f.client.clientState.value.devicesCurrent }
        assertFalse(relay.closed)
        f.event("removenode")
        f.assertEnded(relay, R.string.device_missing)
    }

    @Test fun aDeviceRemovedAndAddedBackInOneBurstStaysEnded() = fixture { f ->
        val relay = f.stream()
        f.event("removenode")
        f.event("addnode")
        f.assertEnded(relay, R.string.device_missing)
        // A paged list reads the page again for an added device, as the visible device list does.
        f.client.refreshDevices()
        await { f.client.clientState.value.devices.any { it.nodeId == NODE } }
        assertEquals(1, f.failures.size)
        // Retry of the ended session opens nothing; a new open of the listed device does.
        f.client.reconnectDesktop()
        Thread.sleep(300)
        assertEquals(1, f.relays.size)
        assertNotNull(f.client.connectAmtDesktop(f.listed()))
        await { f.relays.size == 2 }
    }

    @Test fun anExplicitSignInRefusalEndsTheSession() = fixture { f ->
        val relay = f.stream()
        f.control!!.send("""{"action":"close","cause":"noauth"}""")
        f.assertEnded(relay, R.string.relay_sign_in_required)
    }

    @Test fun removalWhileTheRelayIsOpeningEndsIt() = fixture { f ->
        f.streamOnOpen = false
        assertNotNull(f.client.connectAmtDesktop(f.listed()))
        await { f.relays.size == 1 }
        val relay = f.relays.single()
        f.event("removenode")
        await { relay.closed }
        await { f.failures.size == 1 }
        assertEquals(UiText.Resource(R.string.device_missing), f.failures.single().reason)
        assertEquals(ConnectionState.Failed, f.client.desktopState.value.connectionState)
    }

    @Test fun deletingTheGroupEndsTheStreamWithEveryAnswerHeld() = fixture { f ->
        val relay = f.stream()
        f.holdNodes = true
        f.event("deletemesh")
        f.event("deletemesh")
        f.assertEnded(relay, R.string.device_missing)
        // The held answers arrive late, still listing the device: neither they nor Retry reopen anything.
        // Wait for a real held request and a new value from the subsequent list, not a flag that was
        // already true before the group deletion.
        await { f.held.isNotEmpty() }
        f.devices[NODE] = f.node(NODE, "Workstation updated")
        f.release()
        await { f.client.clientState.value.devicesCurrent &&
            f.client.clientState.value.devices.any { it.nodeId == NODE && it.name == "Workstation updated" } &&
            f.client.eventSnapshotRefreshIdle }
        f.client.reconnectDesktop()
        Thread.sleep(300)
        assertEquals(1, f.relays.size)
        assertEquals(1, f.failures.size)
    }

    @Test fun deletingTheGroupEndsAStreamOpenedThroughDirectDeviceRights() = fixture(direct = true) { f ->
        val relay = f.stream()
        f.holdNodes = true
        f.event("deletemesh")
        f.assertEnded(relay, R.string.device_missing)
    }

    @Test fun theFormerGroupAfterReconnectOnlyTriggersVerification() = fixture { f ->
        f.streamOnOpen = false
        assertNotNull(f.client.connectAmtDesktop(f.listed()))
        await { f.relays.size == 1 }
        val relay = f.relays.single()
        f.holdNodes = true
        f.dropControl()
        await { f.controlOpens.get() == 2 && f.held.isNotEmpty() && !f.client.clientState.value.devicesCurrent }
        f.devices[NODE] = f.node(NODE, "Moved").put("meshid", OTHER)
        f.event("deletemesh")
        assertFalse(relay.closed)
        assertFalse(f.client.sendMouseMove(4, 5))
        f.release()
        await { f.addressedRequests.get() >= 2 && f.listed().meshId == OTHER }
        // Deleting the newly established group is still terminal.
        await { !f.client.desktopState.value.viewOnly }
        f.event("deletemesh", OTHER)
        f.assertEnded(relay, R.string.device_missing)
    }

    @Test fun deletingAnotherOrTheFormerGroupLeavesTheStream() = fixture { f ->
        val relay = f.stream()
        f.event("deletemesh", "mesh//unrelated")
        // The server moves the device to the other group, then deletes its former group.
        f.devices[NODE] = f.node(NODE, "Workstation").put("meshid", OTHER)
        f.event("nodemeshchange")
        await { f.listed().meshId == OTHER }
        f.event("deletemesh", MESH)
        // The new group must be confirmed before allowing input again.
        await { !f.client.desktopState.value.viewOnly && f.client.desktopState.value.framebuffer != null }
        assertFalse(relay.closed)
        assertTrue(f.failures.isEmpty())
        assertFalse(f.client.desktopState.value.viewOnly)
        f.event("deletemesh", OTHER)
        f.assertEnded(relay, R.string.device_missing)
    }

    @Test fun anEqualAccountChangeAndASingleListGapPreserveTheStream() = fixture { f ->
        val relay = f.stream()
        f.holdAddressed = true
        f.sendAccount(f.account().put("name", "Renamed"))
        f.devices.remove(NODE)
        f.client.refreshDevices()
        await { f.client.clientState.value.devicePage.returnedCount == 0 }
        assertFalse(relay.closed)
        assertNotNull(f.client.desktopState.value.framebuffer)
        assertTrue(f.client.sendMouseMove(4, 5))
        assertTrue(f.held.isEmpty())
    }

    @Test fun anUncertainChangeHidesFramesAndReleasesInputUntilViewOnlyIsConfirmed() = fixture { f ->
        val relay = f.stream()
        assertTrue(f.client.sendRemoteKey(0x41, true, false))
        await { relay.input.any { it[0].toInt() == 4 && it[1].toInt() == 1 } }
        f.holdAddressed = true
        f.moveDevice()
        await { f.client.desktopState.value.framebuffer == null && f.client.desktopState.value.viewOnly }
        await { relay.input.any { it[0].toInt() == 4 && it[1].toInt() == 0 } }
        assertFalse(f.client.sendMouseMove(4, 5))
        assertFalse(f.client.sendRemoteKey(0x42, true, false))
        assertFalse(f.client.requestRemoteRefresh())
        f.client.setAppLocked(true)
        f.client.setAppLocked(false)
        assertNull(f.client.desktopState.value.framebuffer)
        await { f.held.any { it.optString("id") == NODE } }
        val restricted = (MeshRights.REMOTE_CONTROL or MeshRights.REMOTE_VIEW).toLong()
        f.meshGrants[OTHER] = restricted
        f.sendAccount(f.account())
        f.release()
        await { f.client.desktopState.value.framebuffer != null }
        assertTrue(f.client.desktopState.value.viewOnly)
        assertFalse(f.client.sendMouseMove(4, 5))
        assertFalse(relay.closed)
    }

    @Test fun agentReplacementResetsCaptureOnlyAfterAcceptance() = runBlocking {
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
        val workspace = withContext(Dispatchers.Main) { ConnectionWorkspace.get(app) }
        val original = workspace.profileId
        val window = Any()
        withContext(Dispatchers.Main) {
            workspace.switchProfile("amt-capture-test")
            workspace.appLock.onWindowStarted(window, false)
        }
        val client = workspace.client
        val f = Fixture(client, workspace.scope, direct = false, global = false, limit = LIMIT)
        f.devices[NODE] = f.node(NODE, "Workstation")
        f.server.start()
        try {
            client.login(f.server.url("/").toString(), "lab", "synthetic-password", rememberDevice = false)
            await { client.clientState.value.devicesCurrent && f.listed().intelAmt != null }
            val session = withContext(Dispatchers.Main) {
                assertTrue(workspace.connectAmtDesktop(f.listed()))
                requireNotNull(workspace.selectedSession).also { it.hardwareKeyboardCapture.value = false }
            }
            await { client.desktopState.value.hasFrame }
            val relay = f.relays.single()
            val accepted = withContext(Dispatchers.Main) {
                // Retry invalidates control before it clears devicesCurrent. Run inline when AMT
                // hides its frame, while the workspace still sees the previous device list.
                val attempt = async(Dispatchers.Unconfined) {
                    client.desktopState.first { it.framebuffer == null }
                    assertTrue(client.clientState.value.devicesCurrent)
                    val result = workspace.connectDesktop(f.listed())
                    assertEquals(UiText.Resource(R.string.runtime_sign_in_before_desktop), client.clientState.value.message)
                    result
                }
                client.retryConnection()
                withTimeout(5_000) { attempt.await() }
            }
            await { f.controlOpens.get() == 2 && client.clientState.value.devicesCurrent && client.desktopState.value.hasFrame }
            assertEquals(DesktopTransport.IntelAmt, client.desktopState.value.transport)
            assertFalse(relay.closed)
            assertSame(relay, f.relays.single())
            withContext(Dispatchers.Main) {
                assertSame(session, workspace.selectedSession)
                assertFalse("Restored AMT must keep capture off", session.hardwareKeyboardCapture.value)
                assertFalse(accepted)
                assertTrue(workspace.connectDesktop(f.listed()))
            }
            await { relay.closed && client.desktopState.value.hasFrame }
            assertEquals(DesktopTransport.Agent, client.desktopState.value.transport)
            withContext(Dispatchers.Main) {
                assertTrue(requireNotNull(workspace.selectedSession).hardwareKeyboardCapture.value)
            }
        } finally {
            withContext(Dispatchers.Main) {
                client.logout(true)
                workspace.appLock.onWindowStopped(window)
                workspace.switchProfile(original)
            }
            f.server.shutdown()
        }
    }

    @Test fun reconnectWaitsForACorrelatedAddressedAnswerAndRetriesAnEmptyResult() = fixture { f ->
        val relay = f.stream()
        f.emptyAddressed.set(1)
        f.holdAddressed = true
        f.dropControl()
        await { f.controlOpens.get() == 2 && f.client.desktopState.value.framebuffer == null }
        assertFalse(f.client.sendRemoteKey(0x41, true, false))
        await { f.held.any { it.optString("id") == NODE } }
        f.release()
        await { f.addressedRequests.get() >= 3 && f.client.desktopState.value.framebuffer != null }
        assertTrue(f.client.sendMouseMove(4, 5))
        assertFalse(relay.closed)
    }

    @Test fun aConfirmedAccountRestrictionWinsAgainstInFlightPositiveReplies() = fixture { f ->
        val relay = f.stream()
        f.holdAddressed = true
        f.moveDevice()
        await { f.held.any { it.optString("id") == NODE } }
        f.sendAccount(f.account().put("removeRights", MeshRights.REMOTE_CONTROL))
        f.assertEnded(relay, R.string.amt_reason_denied)
        f.release()
        f.client.reconnectDesktop()
        assertFalse(f.client.sendMouseMove(4, 5))
        assertEquals(1, f.relays.size)
    }

    @Test fun unresolvedAccessExpiresAndALateReplyDoesNotReopenTheSession() = fixture { f ->
        val relay = f.stream()
        f.holdAddressed = true
        f.moveDevice()
        await { f.client.desktopState.value.framebuffer == null }
        await(timeoutMillis = 22_000) { relay.closed }
        f.assertEnded(relay, R.string.amt_error_access_unconfirmed)
        f.devices[NODE] = f.node(NODE, "Available to the browser").put("meshid", OTHER)
        f.client.refreshDevices()
        await { f.listed().name == "Available to the browser" }
        assertTrue(f.held.isNotEmpty())
        f.release()
        f.client.reconnectDesktop()
        assertEquals(1, f.relays.size)
        assertFalse(f.client.sendMouseMove(4, 5))
    }

    @Test fun aUsableAddressedResponseCanArriveAfterFourSeconds() = fixture { f ->
        val relay = f.stream()
        f.holdAddressed = true
        f.moveDevice()
        await { f.held.any { it.optString("id") == NODE } && f.client.desktopState.value.framebuffer == null }
        val requests = f.addressedRequests.get()
        Thread.sleep(4_300)
        assertEquals(requests, f.addressedRequests.get())
        f.release()
        await { f.client.desktopState.value.framebuffer != null }
        assertFalse(relay.closed)
        assertTrue(f.client.sendMouseMove(4, 5))
    }

    @Test fun updatedServerAndUserInfoChangeAnOpenSession() = fixture { f ->
        val relay = f.stream()
        f.control!!.send("""{"action":"serverinfo","serverinfo":{"maxdeviceview":50,"features2":8192}}""")
        await { f.client.desktopState.value.viewOnly }
        assertNotNull(f.client.desktopState.value.framebuffer)
        assertFalse(f.client.sendMouseMove(4, 5))
        f.control!!.send("""{"action":"serverinfo","serverinfo":{"maxdeviceview":50}}""")
        await { f.client.clientState.value.serverCapabilities.features2 == null }
        assertTrue(f.client.desktopState.value.viewOnly)
        assertNotNull(f.client.desktopState.value.framebuffer)
        f.control!!.send("""{"action":"serverinfo","serverinfo":{"maxdeviceview":50,"features2":0}}""")
        await { !f.client.desktopState.value.viewOnly }
        f.control!!.send(JSONObject().put("action", "userinfo").put("userinfo",
            f.account().put("removeRights", MeshRights.REMOTE_CONTROL)).toString())
        f.assertEnded(relay, R.string.amt_reason_denied)
    }

    @Test fun ordinaryAndAddressedPositiveRowsCanInvalidateAndRefreshNodeRights() = fixture(direct = true) { f ->
        val relay = f.stream()
        f.devices[NODE] = f.node(NODE, "Unreadable").put("links",
            JSONObject().put(USER, JSONObject().put("rights", "invalid")))
        f.client.refreshDevices()
        await { f.listed().name == "Unreadable" && f.client.desktopState.value.framebuffer == null }
        assertFalse(f.client.sendMouseMove(4, 5))
        f.devices[NODE] = f.node(NODE, "Fresh addressed device")
        val observed = runBlocking { f.client.resolveDevice(NODE, refresh = true, timeoutMillis = 8_000) }
        assertEquals("Fresh addressed device", observed?.name)
        await { f.client.desktopState.value.framebuffer != null }
        assertTrue(f.client.sendMouseMove(4, 5))
        assertFalse(relay.closed)
    }

    @Test fun extraSignInCanAskForTwoFactorAndAcceptOneCodeWithoutReplacingPrimary() = fixture(global = true) { f ->
        val relay = f.stream()
        val primary = f.control
        f.probeClose = """{"action":"close","cause":"noauth","msg":"tokenrequired","email2fa":true}"""
        f.expectProbe.set(true)
        val account = f.accountWithMeshAccess()
        f.sendAccount(account)
        await { f.client.amtSignInPrompt.value?.challenge?.email == true && relay.closed }
        assertTrue(f.client.clientState.value.socketConnected)
        assertTrue(f.control === primary)
        f.probeClose = null
        f.probeAccount = account
        f.expectProbe.set(true)
        f.client.submitAmtSignIn(null, "123456")
        await { f.client.amtSignInPrompt.value == null }
        assertEquals(UiText.Resource(R.string.login_status_authenticated), f.client.amtSignInResult.value?.reason)
        assertEquals(listOf(false, true), f.probeHasCode.toList())
        assertEquals(1, f.relays.size)
        assertNotNull(f.client.connectAmtDesktop(f.listed()))
        await { f.relays.size == 2 && f.client.desktopState.value.framebuffer != null }
        assertTrue(f.client.desktopState.value.viewOnly)
        assertEquals(2, f.probeOpens.get())
        assertTrue(f.control === primary)
    }

    @Test fun manualTwoFactorCanReadTheMissingPrimaryPairAfterTheDesktopEnds() = fixture(limit = 1) { f ->
        f.requestTwoFactorWithChangedMeshRights()
        f.holdRestoration = true
        f.client.submitAmtSignIn(null, "123456")
        await { f.held.any { it.optString("responseid").endsWith("-events") } }
        assertTrue(f.client.amtSignInPrompt.value?.busy == true)
        assertNull(f.client.amtSignInResult.value)
        assertEquals(1, f.relays.size)
        f.release()
        await { f.client.amtSignInPrompt.value == null && f.client.amtSignInResult.value != null }
        assertEquals(UiText.Resource(R.string.login_status_authenticated), f.client.amtSignInResult.value?.reason)
        assertEquals(listOf(false, true), f.probeHasCode.toList())
        f.stream(viewOnly = true)
        assertEquals(2, f.relays.size)
        assertEquals(1, f.controlOpens.get())
    }

    @Test fun manualTwoFactorTimesOutWaitingForThePrimaryPairAndReleasesBrowsing() = fixture(limit = 1) { f ->
        f.requestTwoFactorWithChangedMeshRights()
        f.holdRestoration = true
        val startedAt = android.os.SystemClock.elapsedRealtime()
        f.client.submitAmtSignIn(null, "123456")
        await { f.held.any { it.optString("responseid").endsWith("-events") } }
        val late = f.held.first { it.optString("responseid").endsWith("-events") }
        f.devices[NODE] = f.node(NODE, "Browse after verification")
        f.client.searchDevices("Browse after verification", collectAll = false)
        await(timeoutMillis = 22_000) {
            f.client.amtSignInPrompt.value?.let {
                !it.busy && it.reason == UiText.Resource(R.string.amt_error_access_unconfirmed)
            } == true
        }
        val elapsed = android.os.SystemClock.elapsedRealtime() - startedAt
        assertTrue("The held primary read ended after only ${elapsed} ms", elapsed >= 17_000)
        await { f.listed().name == "Browse after verification" }
        f.deliver(late)
        assertNull(f.client.amtSignInResult.value)
        assertEquals(listOf(false, true), f.probeHasCode.toList())
        assertEquals(1, f.relays.size)
    }

    @Test fun dismissingManualTwoFactorReleasesItsPendingPrimaryRead() = fixture(limit = 1) { f ->
        f.requestTwoFactorWithChangedMeshRights()
        f.holdRestoration = true
        f.client.submitAmtSignIn(null, "123456")
        await { f.held.any { it.optString("responseid").endsWith("-events") } }
        val late = f.held.first { it.optString("responseid").endsWith("-events") }
        f.client.dismissAmtSignIn()
        f.devices[NODE] = f.node(NODE, "Browse after dismissal")
        f.client.searchDevices("Browse after dismissal", collectAll = false)
        await { f.listed().name == "Browse after dismissal" }
        f.deliver(late)
        assertNull(f.client.amtSignInPrompt.value)
        assertNull(f.client.amtSignInResult.value)
        assertEquals(listOf(false, true), f.probeHasCode.toList())
        assertEquals(1, f.relays.size)
    }

    @Test fun terminalManualSignInResultsCloseThePromptAndAreReportedOnce() = fixture(global = true) { f ->
        f.stream()
        f.probeClose = """{"action":"close","cause":"noauth","msg":"tokenrequired"}"""
        f.expectProbe.set(true)
        f.sendAccount(f.accountWithMeshAccess())
        await { f.client.amtSignInPrompt.value?.challenge != null }
        // A bad password can be corrected; the policy refusal on the following request is terminal.
        f.probeClose = """{"action":"close","cause":"noauth","msg":"noauth-2a"}"""
        f.expectProbe.set(true)
        f.client.submitAmtSignIn(null, "123456")
        await { f.client.amtSignInPrompt.value?.passwordRequired == true && f.client.amtSignInPrompt.value?.busy == false }
        assertNull(f.client.amtSignInResult.value)
        f.probeClose = """{"action":"close","cause":"notools"}"""
        f.expectProbe.set(true)
        f.client.submitAmtSignIn("synthetic-corrected-password", null)
        await { f.client.amtSignInResult.value != null }
        assertNull(f.client.amtSignInPrompt.value)
        val result = checkNotNull(f.client.amtSignInResult.value)
        assertEquals(NODE, result.nodeId)
        assertEquals(UiText.Resource(R.string.runtime_auth_tools_disabled), f.client.consumeAmtSignInResult(result))
        assertNull(f.client.consumeAmtSignInResult(result))
        assertTrue(f.client.clientState.value.socketConnected)
        assertEquals(1, f.relays.size)
    }

    @Test fun manualSignInAsAnotherAccountCannotAuthorizeReopening() = fixture(global = true) { f ->
        f.stream()
        f.probeClose = """{"action":"close","cause":"noauth","msg":"tokenrequired"}"""
        f.expectProbe.set(true)
        val account = f.accountWithMeshAccess()
        f.sendAccount(account)
        await { f.client.amtSignInPrompt.value?.challenge != null }
        f.probeClose = null
        f.probeAccount = account.put("_id", "user//different")
        f.expectProbe.set(true)
        f.client.submitAmtSignIn(null, "123456")
        await { f.client.amtSignInResult.value?.reason == UiText.Resource(R.string.relay_sign_in_required) }
        assertNull(f.client.amtSignInPrompt.value)
        assertFalse(f.client.sendMouseMove(4, 5))
        assertEquals(1, f.relays.size)
        assertTrue(f.client.clientState.value.socketConnected)
    }

    @Test fun aTemporaryAdditionalSignInFailureCanRetryWithoutAnOtp() = fixture(global = true) { f ->
        val relay = f.stream()
        val primary = f.control
        val account = f.accountWithMeshAccess()
        f.probeAccount = account
        f.temporaryProbes.set(1)
        f.expectProbe.set(true)
        f.sendAccount(account)
        await { f.probeOpens.get() == 2 && f.client.desktopState.value.framebuffer != null && f.client.desktopState.value.viewOnly }
        assertEquals(listOf(false, false), f.probeHasCode.toList())
        assertFalse(relay.closed)
        assertTrue(f.control === primary)
    }

    @Test fun aDisputedLinkIsReconciledWhenPrimaryMeshesArriveFirst() = reconcilePrimaryAndSignIn(meshesFirst = true)

    @Test fun aDisputedLinkIsReconciledWhenTheAddressedNodeArrivesFirst() = reconcilePrimaryAndSignIn(meshesFirst = false)

    private fun reconcilePrimaryAndSignIn(meshesFirst: Boolean) = fixture { f ->
        val relay = f.stream()
        val primary = f.control
        f.meshGrants[MESH] = (MeshRights.REMOTE_CONTROL or MeshRights.REMOTE_VIEW).toLong()
        val account = f.account()
        f.probeAccount = account
        f.expectProbe.set(true)
        f.holdAddressed = true
        f.holdProofMeshes = true
        f.sendEvent(JSONObject().put("action", "accountchange").put("account", account).put("noact", 1))
        await { f.held.any(f::proofMeshes) && f.held.any { it.optString("id") == NODE } }
        val mesh = f.held.first(f::proofMeshes)
        val node = f.held.first { it.optString("id") == NODE }
        assertNull(f.client.desktopState.value.framebuffer)
        f.deliver(if (meshesFirst) mesh else node)
        assertEquals(0, f.probeOpens.get())
        f.holdAddressed = false
        f.holdProofMeshes = false
        f.deliver(if (meshesFirst) node else mesh)
        await { f.probeOpens.get() == 1 && f.client.desktopState.value.framebuffer != null }
        assertTrue(f.client.desktopState.value.viewOnly)
        assertFalse(f.client.sendMouseMove(4, 5))
        assertFalse(relay.closed)
        assertTrue(f.control === primary)
    }

    @Test fun aSignInThatNeedsAControlReadCanBeConfirmedAfterThatRead() = fixture { f ->
        f.meshGrants[MESH] = (MeshRights.REMOTE_CONTROL or MeshRights.REMOTE_VIEW).toLong()
        val restricted = f.account()
        f.sendAccount(restricted)
        f.devices[NODE] = f.node(NODE, "View-only workstation")
        f.client.refreshDevices()
        await { f.listed().name == "View-only workstation" }
        val relay = f.stream(viewOnly = true)

        f.meshGrants[MESH] = MeshRights.REMOTE_CONTROL.toLong()
        f.probeAccount = f.account()
        f.expectProbe.set(true)
        f.expectFollowUpProbe.set(true)
        f.holdProofMeshes = true
        f.sendAccount(restricted.put("removeRights", "unknown"))
        await { f.probeOpens.get() == 1 && f.held.any(f::proofMeshes) }
        assertNull(f.client.desktopState.value.framebuffer)
        f.holdProofMeshes = false
        f.deliver(f.held.first(f::proofMeshes))
        await { f.probeOpens.get() == 2 && f.client.desktopState.value.framebuffer != null }
        assertEquals(listOf(false, false), f.probeHasCode.toList())
        assertEquals(1, f.controlOpens.get())
        assertTrue(f.client.desktopState.value.viewOnly)
        assertFalse(relay.closed)
    }

    @Test fun changedPrimaryEvidenceAllowsTheRemainingSignInAfterAnUnresolvedPair() = fixture { f ->
        val relay = f.stream()
        val viewOnly = (MeshRights.REMOTE_CONTROL or MeshRights.REMOTE_VIEW).toLong()
        f.meshGrants[MESH] = viewOnly
        val account = f.account()
        f.probeAccount = account
        f.probeMeshGrants = f.meshGrants.toMap()
        f.meshGrants[MESH] = MeshRights.REMOTE_VIEW.toLong()
        f.holdProofMeshes = true
        f.expectProbe.set(true)
        f.expectFollowUpProbe.set(true)
        f.sendEvent(JSONObject().put("action", "accountchange").put("account", account).put("noact", 1))

        await { f.held.any(f::proofMeshes) }
        f.deliver(f.held.first(f::proofMeshes))
        await { f.probeOpens.get() == 1 && f.held.any(f::proofMeshes) }
        f.deliver(f.held.first(f::proofMeshes)) // Re-reading the same permissions does not spend the remaining attempt.
        await { f.held.any(f::proofMeshes) }
        assertEquals(1, f.probeOpens.get())
        assertNull(f.client.desktopState.value.framebuffer)
        f.meshGrants[MESH] = viewOnly
        f.holdProofMeshes = false
        f.deliver(f.held.first(f::proofMeshes))

        await { f.probeOpens.get() == 2 && f.client.desktopState.value.framebuffer != null }
        assertEquals(listOf(false, false), f.probeHasCode.toList())
        assertTrue(f.client.desktopState.value.viewOnly)
        assertFalse(relay.closed)
    }

    @Test fun addressedReadWaitsForTheEventSubscriptionAtPageSizeOne() = fixture(limit = 1) { f ->
        val relay = f.stream()
        f.holdRestoration = true
        f.moveDevice()
        await { f.held.any { it.optString("responseid").endsWith("-events") } }
        assertNull(f.client.desktopState.value.framebuffer)
        assertFalse(f.client.sendMouseMove(4, 5))
        f.client.refreshDevices()
        f.release()
        await { f.client.desktopState.value.framebuffer != null && f.listed().meshId == OTHER }
        assertTrue(f.client.sendMouseMove(4, 5))
        assertFalse(relay.closed)
    }

    @Test fun closingDuringSubscriptionRestoreReleasesTheBrowserQueue() = fixture(limit = 1) { f ->
        val relay = f.stream()
        f.holdRestoration = true
        f.moveDevice()
        await { f.held.any { it.optString("responseid").endsWith("-events") } }
        f.client.disconnectDesktop()
        f.devices[NODE] = f.node(NODE, "Browser after cancellation").put("meshid", OTHER)
        f.client.refreshDevices()
        await { relay.closed && f.listed().name == "Browser after cancellation" }
        f.release()
        assertFalse(f.client.sendMouseMove(4, 5))
        assertEquals(1, f.relays.size)
    }


    @Test fun ordinaryOneRowNavigationRechecksTheOffPageDesktopAndKeepsTheBrowserRequest() = fixture(limit = 1) { f ->
        val relay = f.stream()
        f.devices[SECOND] = f.node(SECOND, "Second row")
        f.client.refreshDevices()
        await { f.client.clientState.value.devicePage.hasNext }
        f.holdRestoration = true
        f.client.changeDevicePage(forward = true)
        await { f.client.clientState.value.devicePage.skip == 1 && f.held.any { it.optString("responseid").endsWith("-events") } }
        assertNull(f.client.desktopState.value.framebuffer)
        assertFalse(f.client.sendMouseMove(4, 5))
        f.client.refreshDevices() // Queued behind the reset and allowed to replace coverage again.
        f.release()
        await { f.client.clientState.value.devicePage.skip == 1 && f.client.desktopState.value.framebuffer != null && f.covers(NODE) }
        assertTrue(f.client.clientState.value.devicePage.nodeIds.orEmpty().contains(SECOND))
        assertFalse(relay.closed)
        f.event("removenode")
        f.assertEnded(relay, R.string.device_missing)
    }


    @Test fun aCompletePairFromBeforeTheCoverageLossCannotRestoreTheDesktop() = fixture(limit = 1) { f ->
        val relay = f.stream()
        f.devices[SECOND] = f.node(SECOND, "Second row")
        f.client.refreshDevices()
        await { f.client.clientState.value.devicePage.hasNext }
        val resets = f.subscriptionResets.get()
        f.holdProofMeshes = true
        f.moveDevice()
        await { f.held.any(f::proofMeshes) && f.subscriptionResets.get() > resets }
        val stale = f.held.first(f::proofMeshes)
        f.client.changeDevicePage(forward = true)
        await { f.client.clientState.value.devicePage.skip == 1 }
        f.client.changeDevicePage(forward = false)
        await { f.client.clientState.value.devicePage.skip == 0 }
        f.deliver(stale)
        f.devices[NODE] = f.node(NODE, "Current page").put("meshid", OTHER)
        f.client.refreshDevices()
        await { f.listed().name == "Current page" && f.held.any(f::proofMeshes) }
        assertNull(f.client.desktopState.value.framebuffer)
        assertFalse(f.client.sendMouseMove(4, 5))
        f.release()
        await { f.client.desktopState.value.framebuffer != null }
        assertTrue(f.client.sendMouseMove(4, 5))
        assertFalse(relay.closed)
    }

    @Test fun aSafeAddressedReadKeepsTheDesktopAndAnUntrackedCallbackRequiresNewProof() = fixture(limit = 1) { f ->
        val relay = f.stream()
        f.holdAddressed = true
        val lookup = f.scope.async { f.client.resolveDevice(NODE, refresh = true, timeoutMillis = 8_000) }
        await { f.held.any { it.optString("id") == NODE } }
        val completedRequest = f.held.first { it.optString("id") == NODE }
        assertNotNull(f.client.desktopState.value.framebuffer)
        assertTrue(f.client.sendMouseMove(4, 5))
        f.release()
        assertEquals(NODE, runBlocking { lookup.await() }?.nodeId)
        f.holdProofMeshes = true
        val resets = f.subscriptionResets.get()
        f.deliver(completedRequest)
        await { f.held.any(f::proofMeshes) && f.subscriptionResets.get() > resets }
        assertNull(f.client.desktopState.value.framebuffer)
        assertFalse(f.client.sendMouseMove(4, 5))
        f.release()
        await { f.client.desktopState.value.framebuffer != null }
        assertFalse(relay.closed)
    }

    @Test fun aCoverageLossInvalidatesThePendingManualProof() = fixture(global = true, limit = 1) { f ->
        f.stream()
        f.devices[SECOND] = f.node(SECOND, "Second row")
        f.client.refreshDevices()
        await { f.client.clientState.value.devicePage.hasNext }
        f.probeClose = """{"action":"close","cause":"noauth","msg":"tokenrequired"}"""
        f.expectProbe.set(true)
        val account = f.accountWithMeshAccess()
        f.sendAccount(account)
        await { f.client.amtSignInPrompt.value?.challenge != null }
        f.probeClose = null
        f.probeAccount = account
        f.holdProbeMeshes = true
        f.expectProbe.set(true)
        f.client.submitAmtSignIn(null, "123456")
        await { f.probeAwaitingMeshes.get() && f.client.amtSignInPrompt.value?.busy == true }
        f.client.changeDevicePage(forward = true)
        await { f.client.clientState.value.devicePage.skip == 1 && f.client.amtSignInPrompt.value?.busy == false }
        assertEquals(UiText.Resource(R.string.amt_error_access_unconfirmed), f.client.amtSignInPrompt.value?.reason)
        assertNull(f.client.amtSignInResult.value)
        assertEquals(listOf(false, true), f.probeHasCode.toList())
    }


    @Test fun delayedAddressedCallbacksQueueOnePageRepairForTheLatestIntent() = fixture(limit = 1) { f ->
        val relay = f.stream()
        f.holdAddressed = true
        val lookup = f.scope.async { f.client.resolveDevice(NODE, refresh = true, timeoutMillis = 8_000) }
        await { f.held.any { it.optString("id") == NODE } }
        val addressed = f.held.first { it.optString("id") == NODE }
        f.release()
        assertEquals(NODE, runBlocking { lookup.await() }?.nodeId)
        f.holdBrowserPage = true
        f.client.refreshDevices()
        await { f.held.any(f::browserPage) }
        val firstPage = f.held.first(f::browserPage)
        f.deliver(addressed)
        f.deliver(addressed)
        f.deliver(firstPage)
        await { f.held.any(f::browserPage) }
        val repair = f.held.first(f::browserPage)
        assertTrue(repair.optString("responseid") != firstPage.optString("responseid"))
        assertEquals(firstPage.optInt("skip"), repair.optInt("skip"))
        assertEquals(firstPage.optString("filter"), repair.optString("filter"))
        f.client.searchDevices("Workstation", collectAll = false)
        f.deliver(addressed)
        f.deliver(addressed)
        f.deliver(repair)
        await { f.held.any(f::browserPage) }
        val latest = f.held.single(f::browserPage)
        assertEquals("workstation", latest.optString("filter"))
        assertTrue(latest.optString("responseid") != repair.optString("responseid"))
        assertNull(f.client.desktopState.value.framebuffer)
        f.release()
        await { f.client.clientState.value.devicePage.filter == "workstation" && f.client.desktopState.value.framebuffer != null }
        assertTrue(f.client.sendMouseMove(4, 5))
        assertFalse(relay.closed)
    }

    @Test fun aConfirmedAccountRefusalStillAppliesToTheNextDesktopOnTheSameSocket() = fixture { f ->
        val relay = f.stream()
        val primary = f.control
        f.probeAccount = f.account().put("removeRights", MeshRights.REMOTE_CONTROL)
        f.expectProbe.set(true)
        f.sendAccount(f.account().put("removeRights", "unknown"))
        f.assertEnded(relay, R.string.amt_reason_denied)
        assertEquals(1, f.probeOpens.get())
        assertNotNull(f.client.connectAmtDesktop(f.listed()))
        await { f.client.desktopState.value.connectionState == ConnectionState.Failed }
        assertNull(f.client.desktopState.value.framebuffer)
        assertEquals(1, f.relays.size)
        assertTrue(f.control === primary)
        f.sendAccount(f.account())
        f.devices[NODE] = f.node(NODE, "Current account")
        f.client.refreshDevices()
        await { f.listed().name == "Current account" }
        f.stream()
        assertEquals(2, f.relays.size)
    }

    @Test fun aConfirmedZeroMaskKeepsTheDesktopViewOnlyOnTheSameConnection() = fixture { f ->
        val view = JSONObject().put("rights", MeshRights.REMOTE_VIEW)
        val account = f.account().apply { getJSONObject("links").put(NODE, view) }
        f.devices[NODE] = f.node(NODE, "View-only workstation")
            .put("links", JSONObject().put(USER, view))
        f.sendAccount(account)
        f.client.refreshDevices()
        await { f.listed().name == "View-only workstation" }
        val first = f.stream()

        f.probeAccount = f.account().apply { getJSONObject("links").put(NODE, view) }.put("removeRights", 0)
        f.expectProbe.set(true)
        f.sendAccount(account.put("removeRights", "unknown"))
        await { f.probeOpens.get() == 1 && f.client.desktopState.value.framebuffer != null && f.client.desktopState.value.viewOnly }
        assertFalse(f.client.sendMouseMove(4, 5))
        assertFalse(first.closed)
        f.client.disconnectDesktop()
        await { first.closed }
        assertTrue(f.stream(viewOnly = true) !== first)
        assertEquals(1, f.controlOpens.get())
        assertEquals(1, f.probeOpens.get())
    }

    @Test fun aNewDesktopOnTheSameConnectionRetainsConfirmedViewOnly() = fixture(global = true) { f ->
        val first = f.stream()
        val primary = f.control
        val account = f.accountWithMeshAccess(MeshRights.REMOTE_CONTROL or MeshRights.REMOTE_VIEW)
        f.probeAccount = account
        f.expectProbe.set(true)
        f.sendAccount(account)
        await { f.probeOpens.get() == 1 && f.client.desktopState.value.framebuffer != null && f.client.desktopState.value.viewOnly }
        f.client.disconnectDesktop()
        await { first.closed }
        assertTrue(f.stream(viewOnly = true) !== first)
        assertEquals(2, f.relays.size)
        assertEquals(1, f.probeOpens.get())
        assertTrue(f.control === primary)
    }

    @Test fun sessionLimitIsAFinalProofRefusalWithItsOwnReason() = fixture(global = true) { f ->
        val relay = f.stream()
        f.probeClose = """{"action":"stopped","msg":"Session count exceed"}"""
        f.expectProbe.set(true)
        f.sendAccount(f.accountWithMeshAccess())
        f.assertEnded(relay, R.string.runtime_auth_session_limit)
        assertEquals(1, f.probeOpens.get())
        assertNull(f.client.amtSignInPrompt.value)
        assertTrue(f.client.clientState.value.socketConnected)
    }

    @Test fun committedPrimaryAccountRestrictionClosesAManualPrompt() = fixture(global = true) { f ->
        f.stream()
        f.probeClose = """{"action":"close","cause":"noauth","msg":"tokenrequired"}"""
        f.expectProbe.set(true)
        val account = f.accountWithMeshAccess()
        f.sendAccount(account)
        await { f.client.amtSignInPrompt.value?.challenge != null }
        f.control!!.send(JSONObject().put("action", "userinfo").put("userinfo",
            account.put("removeRights", MeshRights.REMOTE_CONTROL)).toString())
        await { f.client.amtSignInResult.value != null }
        assertEquals(UiText.Resource(R.string.amt_reason_denied), f.client.amtSignInResult.value?.reason)
        assertNull(f.client.amtSignInPrompt.value)
        assertEquals(1, f.probeOpens.get())
    }

    @Test fun changedGlobalAdminMembershipIsCheckedOnAFreshSignIn() = fixture(global = true) { f ->
        val relay = f.stream()
        val primary = f.control
        f.expectProbe.set(true)
        f.sendAccount(f.account().put("links", JSONObject()))
        await { f.client.desktopState.value.framebuffer == null }
        f.assertEnded(relay, R.string.amt_reason_denied)
        assertEquals(1, f.probeOpens.get())
        assertTrue(f.control === primary)
        assertTrue(f.client.clientState.value.socketConnected)
    }

    @Test fun switchingAccountsClearsAPendingCheckAndItsLateAnswers() = fixture { f ->
        val relay = f.stream()
        f.holdAddressed = true
        f.moveDevice()
        await { f.held.any { it.optString("id") == NODE } }
        f.client.login(f.server.url("/").toString(), "another", "synthetic-password")
        await { relay.closed && f.client.desktopState.value.transport != DesktopTransport.IntelAmt }
        await { f.controlOpens.get() == 2 }
        f.release()
        assertTrue(f.failures.isEmpty())
        assertFalse(f.client.sendMouseMove(4, 5))
    }

    private class Relay(val socket: WebSocket) {
        @Volatile var closed = false
        val input = CopyOnWriteArrayList<ByteString>()
    }

    private class Fixture(val client: MeshCentralClient, val scope: CoroutineScope, val direct: Boolean,
        val global: Boolean, val limit: Int) {
        val server = MockWebServer()
        @Volatile var control: WebSocket? = null
        val controlOpens = java.util.concurrent.atomic.AtomicInteger()
        val probeOpens = java.util.concurrent.atomic.AtomicInteger()
        val expectProbe = java.util.concurrent.atomic.AtomicBoolean()
        val expectFollowUpProbe = java.util.concurrent.atomic.AtomicBoolean()
        @Volatile var holdNodes = false
        @Volatile var holdAddressed = false
        @Volatile var probeClose: String? = null
        @Volatile var probeAccount: JSONObject? = null
        @Volatile var probeMeshGrants: Map<String, Long>? = null
        @Volatile var holdRestoration = false
        @Volatile var holdBrowserPage = false
        @Volatile var holdProofMeshes = false
        @Volatile var holdProbeMeshes = false
        val probeAwaitingMeshes = java.util.concurrent.atomic.AtomicBoolean()
        val subscriptionResets = java.util.concurrent.atomic.AtomicInteger()
        @Volatile private var visibleNodes: Set<String>? = null
        fun covers(id: String) = visibleNodes?.contains(id) ?: true
        val temporaryProbes = java.util.concurrent.atomic.AtomicInteger()
        val probeHasCode = CopyOnWriteArrayList<Boolean>()
        val emptyAddressed = java.util.concurrent.atomic.AtomicInteger()
        val addressedRequests = java.util.concurrent.atomic.AtomicInteger()
        @Volatile var streamOnOpen = true
        val held = CopyOnWriteArrayList<JSONObject>()
        val relays = CopyOnWriteArrayList<Relay>()
        val failures = CopyOnWriteArrayList<AmtSessionFailure>()
        /** The server's devices, in its order. */
        val devices = java.util.Collections.synchronizedMap(LinkedHashMap<String, JSONObject>())
        val meshGrants = java.util.concurrent.ConcurrentHashMap(
            if (global) emptyMap() else mapOf(MESH to 0xFFFFFFFFL, OTHER to 0xFFFFFFFFL),
        )

        private fun links() = JSONObject().put(USER, JSONObject().put("rights", 0xFFFFFFFFL))
        /** With [direct], the account's rights are on the device itself and its groups grant nothing. */
        fun node(id: String, name: String) = JSONObject().put("_id", id).put("name", name).put("meshid", MESH).put("conn", 5)
            .put("mtype", 2).put("agent", JSONObject().put("id", 3).put("caps", 15))
            .put("intelamt", JSONObject().put("state", 2).put("ver", "16.1.25").put("sku", 16392).put("tls", 0).put("user", "admin"))
            .apply { if (direct) put("links", links()) }
        private fun meshes(request: JSONObject? = null, probe: Boolean = false) =
            JSONObject().put("action", "meshes").put("meshes", JSONArray().apply {
                val grants = if (probe) probeMeshGrants ?: meshGrants else meshGrants
                if (!direct) grants.forEach { (id, rights) ->
                    put(JSONObject().put("_id", id).put("name", id).put("mtype", 2)
                        .put("links", JSONObject().put(USER, JSONObject().put("rights", rights))))
                }
            }).apply {
                request?.optString("tag")?.takeIf { it.isNotBlank() }?.let { put("tag", it) }
            }.toString()

        fun account() = JSONObject().put("_id", USER).put("name", "lab").put("links", JSONObject().apply {
            if (direct) put(NODE, JSONObject().put("rights", 0xFFFFFFFFL))
            else if (global) put("ugrp//administrators", JSONObject().put("rights", 0))
            else meshGrants.forEach { (id, rights) -> put(id, JSONObject().put("rights", rights)) }
        }).apply { if (global) put("siteadmin", 0xFFFFFFFFL) }

        fun sendAccount(account: JSONObject) = sendEvent(JSONObject().put("action", "accountchange")
            .put("userid", "user//administrator").put("account", account))

        fun requestTwoFactorWithChangedMeshRights() {
            meshGrants[MESH] = (MeshRights.REMOTE_CONTROL or MeshRights.REMOTE_VIEW).toLong()
            val restricted = account()
            sendAccount(restricted)
            devices[NODE] = node(NODE, "View-only workstation")
            client.refreshDevices()
            await { listed().name == "View-only workstation" }
            val first = stream(viewOnly = true)
            meshGrants[MESH] = MeshRights.REMOTE_CONTROL.toLong()
            probeClose = """{"action":"close","cause":"noauth","msg":"tokenrequired","email2fa":true}"""
            expectProbe.set(true)
            sendAccount(restricted.put("removeRights", "unknown"))
            await { client.amtSignInPrompt.value?.challenge?.email == true && first.closed }
            control!!.send("""{"action":"serverinfo","serverinfo":{"maxdeviceview":$limit,"features2":8192}}""")
            await { client.clientState.value.serverCapabilities.features2 == 8192L }
            probeClose = null
            probeAccount = account()
            expectProbe.set(true)
        }

        fun accountWithMeshAccess(rights: Int = MeshRights.REMOTE_CONTROL): JSONObject {
            meshGrants[MESH] = rights.toLong()
            return account().put("links", JSONObject().put(MESH, JSONObject().put("rights", rights)))
        }

        fun sendEvent(event: JSONObject) = control!!.send(JSONObject().put("action", "event").put("event", event).toString())

        fun listed(): MeshDevice = client.clientState.value.devices.first { it.nodeId == NODE }
        fun event(action: String, mesh: String = MESH) = control!!.send(JSONObject().put("action", "event").put("event", when (action) {
            "removenode" -> JSONObject().put("action", "removenode").put("nodeid", NODE)
            "deletemesh" -> JSONObject().put("action", "deletemesh").put("meshid", mesh).put("name", mesh).put("mtype", 2)
            "nodemeshchange" -> JSONObject().put("action", "nodemeshchange").put("nodeid", NODE).put("oldMeshId", MESH)
                .put("newMeshId", OTHER).put("node", devices.getValue(NODE))
            else -> JSONObject().put("action", action).put("node", node(NODE, "Workstation"))
        }).toString())

        fun moveDevice() {
            devices[NODE] = node(NODE, "Moved").put("meshid", OTHER)
            event("nodemeshchange")
        }

        fun dropControl() { control!!.close(1000, null) }

        fun browserPage(request: JSONObject) = request.optString("action") == "nodes" &&
            request.optString("responseid").startsWith("android-nodes-")

        fun proofMeshes(request: JSONObject) = request.optString("action") == "meshes" &&
            request.optString("tag").startsWith("android-snapshot-rpc-")

        fun deliver(request: JSONObject) {
            held.remove(request)
            control!!.send(if (request.optString("action") == "meshes") meshes(request) else answer(request))
        }

        /** Answers the held requests late, in order. */
        fun release() {
            holdNodes = false
            holdAddressed = false
            holdRestoration = false
            holdBrowserPage = false
            holdProofMeshes = false
            held.forEach(::deliver)
        }

        private fun answer(request: JSONObject, onPrimary: Boolean = true): String {
            val id = request.optString("id").takeIf { it.isNotEmpty() }
            val skip = request.optInt("skip")
            val filter = request.optString("filter")
            val all = if (id == NODE && emptyAddressed.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) emptyList()
                else synchronized(devices) { devices.values.toList() }.filter {
                    (id == null || it.getString("_id") == id) && it.getString("name").contains(filter, ignoreCase = true)
                }
            val page = all.drop(skip).take(limit)
            if (onPrimary) {
                visibleNodes = page.map { it.getString("_id") }.toSet().takeUnless { skip == 0 && page.size < limit }
                if (request.optString("responseid").endsWith("-events")) subscriptionResets.incrementAndGet()
            }
            return JSONObject().put("action", "nodes").put("responseid", request.optString("responseid")).put("skip", skip)
                .put("limit", limit).put("filter", filter).put("totalcount", all.size)
                .put("nodes", JSONObject().apply {
                    page.groupBy { it.getString("meshid") }.forEach { (mesh, nodes) -> put(mesh, JSONArray(nodes)) }
                }).toString()
        }

        init {
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.requestUrl?.encodedPath == "/meshrelay.ashx") {
                        return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            override fun onOpen(webSocket: WebSocket, response: Response) { webSocket.send("c") }
                            override fun onMessage(webSocket: WebSocket, text: String) {
                                if (text == "2") webSocket.sendDesktopFrame()
                            }
                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                        })
                    }
                    if (request.requestUrl?.encodedPath == "/webrelay.ashx") {
                        assertEquals("2", request.requestUrl?.queryParameter("p"))
                        assertEquals(NODE, request.requestUrl?.queryParameter("host"))
                        return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                            private lateinit var relay: Relay
                            override fun onOpen(webSocket: WebSocket, response: Response) {
                                relay = Relay(webSocket).also { relays += it }
                                if (streamOnOpen) handshake.forEach { webSocket.send(it.toByteString()) }
                            }
                            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                                if (bytes.size == 8 && bytes[0].toInt() == 4 || bytes.size == 6 && bytes[0].toInt() == 5) relay.input += bytes
                            }
                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { relay.closed = true; webSocket.close(1000, null) }
                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { relay.closed = true }
                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { relay.closed = true }
                        })
                    }
                    return MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            val probe = expectProbe.compareAndSet(true, false)
                            if (probe) {
                                probeOpens.incrementAndGet()
                                if (expectFollowUpProbe.compareAndSet(true, false)) expectProbe.set(true)
                                probeHasCode += request.getHeader("x-meshauth").orEmpty().count { it == ',' } == 2
                                if (temporaryProbes.getAndUpdate { (it - 1).coerceAtLeast(0) } > 0) {
                                    expectProbe.set(true)
                                    webSocket.close(1000, null)
                                    return
                                }
                                probeClose?.let { webSocket.send(it); return }
                            } else {
                                control = webSocket
                                controlOpens.incrementAndGet()
                            }
                            webSocket.send("""{"action":"serverinfo","serverinfo":{"maxdeviceview":$limit,
                                "features2":0,"manageAllDeviceGroups":${global && !probe}}}""")
                            val user = if (probe) probeAccount ?: account().apply { remove("links") } else account()
                            webSocket.send(JSONObject().put("action", "userinfo").put("userinfo", user).toString())
                            webSocket.send(meshes(probe = probe))
                            webSocket.send("""{"action":"authcookie","cookie":"synthetic-cookie"}""")
                        }
                        override fun onMessage(webSocket: WebSocket, text: String) {
                            val message = JSONObject(text)
                            when (message.optString("action")) {
                                "nodes" -> {
                                    val id = message.optString("id")
                                    if (id == NODE) addressedRequests.incrementAndGet()
                                    if (holdNodes && !id.startsWith("android-events-") || holdAddressed && id == NODE ||
                                        holdRestoration && message.optString("responseid").endsWith("-events") ||
                                        holdBrowserPage && browserPage(message)) held += message
                                    else webSocket.send(answer(message, onPrimary = webSocket === control))
                                }
                                "meshes" -> when {
                                    webSocket !== control && holdProbeMeshes -> probeAwaitingMeshes.set(true)
                                    holdNodes || holdProofMeshes && proofMeshes(message) -> held += message
                                    else -> webSocket.send(meshes(message, probe = webSocket !== control))
                                }
                            }
                        }
                        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(1000, null) }
                    })
                }
            }
        }

        /** Opens the Intel AMT desktop and waits for a drawn frame in a real bitmap. */
        fun stream(viewOnly: Boolean = false): Relay {
            assertNotNull(client.connectAmtDesktop(listed()))
            await { client.desktopState.value.connectionState == ConnectionState.Connected && client.desktopState.value.framebuffer != null }
            assertEquals(DesktopTransport.IntelAmt, client.desktopState.value.transport)
            assertEquals(viewOnly, client.desktopState.value.viewOnly)
            return relays.last()
        }

        /**
         * Relay closed by the client, frame gone from the shared state, reason shown, and exactly one
         * failure that the workspace's slot watcher ([awaitAmtTerminalFailure]) accepts.
         */
        fun assertEnded(relay: Relay, reason: Int) {
            val since = failures.firstOrNull()?.generation ?: 1L
            val slot = scope.async { awaitAmtTerminalFailure(client.amtFailures, NODE, since) }
            await { relay.closed }
            await { failures.isNotEmpty() && slot.isCompleted }
            val desktop = client.desktopState.value
            assertEquals(ConnectionState.Failed, desktop.connectionState)
            assertNull("The last frame must not stay on screen", desktop.framebuffer)
            assertFalse(desktop.handshakeComplete)
            assertEquals(UiText.Resource(reason), desktop.message)
            Thread.sleep(500) // later list updates and duplicate signals must not report again
            assertEquals(listOf(UiText.Resource(reason)), failures.map { it.reason })
            assertTrue("No relay may stay open or be reopened", relays.all { it.closed })
        }
    }

    private fun fixture(direct: Boolean = false, global: Boolean = false, limit: Int = LIMIT, block: (Fixture) -> Unit) {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(name: String, mode: Int) = super.getSharedPreferences("amt-access-$name", mode)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val vault = SecureVault(isolated)
        val client = MeshCentralClient(vault, scope)
        val f = Fixture(client, scope, direct, global, limit)
        f.devices[NODE] = f.node(NODE, "Workstation")
        scope.launch(Dispatchers.Unconfined) { client.amtFailures.collect { f.failures += it } }
        f.server.start()
        try {
            client.login(f.server.url("/").toString(), "lab", "synthetic-password")
            await { client.clientState.value.devicesCurrent && client.clientState.value.serverCapabilities.features2 != null &&
                runCatching { f.listed().intelAmt != null }.getOrDefault(false) }
            block(f)
        } finally { client.close(); scope.cancel(); vault.clearCredentials(); f.server.shutdown() }
    }

    companion object {
        private const val NODE = "node//amt"
        private const val SECOND = "node//second"
        private const val MESH = "mesh//lab"
        private const val OTHER = "mesh//other"
        private const val USER = "user//lab"
        private const val LIMIT = 50

        private fun be16(v: Int) = byteArrayOf((v shr 8).toByte(), v.toByte())
        private fun be32(v: Int) = byteArrayOf((v shr 24).toByte(), (v shr 16).toByte(), (v shr 8).toByte(), v.toByte())
        private fun le32(v: Int) = byteArrayOf(v.toByte(), (v shr 8).toByte(), (v shr 16).toByte(), (v shr 24).toByte())
        private fun bytes(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }
        private fun lp(s: String) = byteArrayOf(s.length.toByte()) + s.toByteArray()
        private fun rect(x: Int, y: Int, w: Int, h: Int, e: Int) = be16(x) + be16(y) + be16(w) + be16(h) + be32(e)

        /** Intel AMT redirection, digest authentication, KVM start, RFB setup and one 64x32 frame. */
        private val handshake: List<ByteArray> = run {
            val challenge = lp("Digest:0") + lp("n") + lp("auth")
            val red = bytes(1, 0x00, 0xF8)
            val tile = bytes(0) + bytes(red.size, 0, red.size.inv() and 0xff, 0xff) + red
            listOf(
                bytes(0x11, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
                bytes(0x14, 0, 0, 0, 0) + le32(1) + bytes(4),
                bytes(0x14, 1, 0, 0, 4) + le32(challenge.size) + challenge,
                bytes(0x14, 0, 0, 0, 4) + le32(0),
                bytes(0x41, 0, 0, 0, 0, 0, 0, 0) + "RFB 003.008\n".toByteArray(),
                bytes(1, 1),
                bytes(0, 0, 0, 0),
                be16(64) + be16(32) + bytes(16, 16, 0, 1) + be16(31) + be16(63) + be16(31) + bytes(11, 5, 0, 0, 0, 0) + be32(0),
                bytes(0, 0) + be16(1) + rect(0, 0, 64, 32, 16) + be32(tile.size) + tile,
            )
        }

        private fun await(timeoutMillis: Long = 8000, condition: () -> Boolean) {
            val end = System.currentTimeMillis() + timeoutMillis
            while (!condition() && System.currentTimeMillis() < end) Thread.sleep(20)
            assertTrue("Fixture did not reach the expected state", condition())
        }
    }
}
