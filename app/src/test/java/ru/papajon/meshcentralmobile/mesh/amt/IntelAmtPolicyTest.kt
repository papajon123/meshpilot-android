package ru.papajon.meshcentralmobile.mesh.amt

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.management.DevicePowerAction
import ru.papajon.meshcentralmobile.management.DevicePowerCommand
import ru.papajon.meshcentralmobile.mesh.MeshControlParser
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshRights
import ru.papajon.meshcentralmobile.mesh.MouseButton

class IntelAmtPolicyTest {
    private val activated = IntelAmtInfo(state = 2, flags = 2, version = "16.1.25", sku = 16392, tls = 0, user = "admin")

    private fun device(conn: Int = 4, rights: Int? = MeshRights.FULL, amt: IntelAmtInfo? = activated, mtype: Int = 2, agent: Int? = 3) =
        MeshDevice("node//amt", "mesh//group", "Workstation", conn = conn, rights = rights, intelAmt = amt, mtype = mtype, agentId = agent)

    @Test fun parsesTheNodeObjectTheServerSends() {
        // CloneSafeNode replaces a stored password with 1; the app never sees the password.
        val node = MeshControlParser.parseNode(JSONObject("""{"_id":"node//amt","meshid":"mesh//group","name":"PC","conn":2,
            "intelamt":{"ver":"16.1.25","state":2,"flags":2,"sku":16392,"tls":0,"user":"admin","pass":1,"host":"192.0.2.10"}}"""), "")!!
        assertEquals(activated, node.intelAmt)
        assertFalse(node.intelAmt.toString().contains("pass"))
        assertNull(MeshControlParser.parseNode(JSONObject("""{"_id":"node//x","conn":1}"""), "")!!.intelAmt)
    }

    @Test fun partialChangeKeepsEarlierFields() {
        val merged = IntelAmtInfo.merge(activated, IntelAmtInfo(state = 2))
        assertEquals(activated, merged)
        assertEquals("", IntelAmtInfo.merge(activated, IntelAmtInfo(user = ""))!!.user)
    }

    @Test fun availabilityFollowsTheWebPanelHardwareConnectRules() {
        assertNull(IntelAmtPolicy.kvm(device(amt = null)))
        assertEquals(AmtKvmAvailability.Available, IntelAmtPolicy.kvm(device(conn = 4)))
        assertEquals(AmtKvmAvailability.Available, IntelAmtPolicy.kvm(device(conn = 2)))
        assertEquals(AmtKvmAvailability.Available, IntelAmtPolicy.kvm(device(rights = null)))
        assertEquals(AmtKvmAvailability.NotConnected, IntelAmtPolicy.kvm(device(conn = 1)))
        assertEquals(AmtKvmAvailability.NotConnected, IntelAmtPolicy.kvm(device(conn = 8)))
        assertEquals(AmtKvmAvailability.NotActivated, IntelAmtPolicy.kvm(device(amt = activated.copy(state = 0))))
        assertEquals(AmtKvmAvailability.NoKvm, IntelAmtPolicy.kvm(device(amt = activated.copy(sku = 16))))
        assertEquals(AmtKvmAvailability.NoKvm, IntelAmtPolicy.kvm(device(amt = activated.copy(version = null))))
        // An Intel AMT-only device (mtype 1) does not need version/SKU.
        assertEquals(AmtKvmAvailability.Available, IntelAmtPolicy.kvm(device(amt = activated.copy(version = null, sku = null), mtype = 1, agent = null)))
        assertEquals(AmtKvmAvailability.NoCredentials, IntelAmtPolicy.kvm(device(amt = activated.copy(user = ""))))
        assertEquals(AmtKvmAvailability.Denied, IntelAmtPolicy.kvm(device(rights = MeshRights.REMOTE_VIEW)))
        assertEquals(AmtKvmAvailability.Denied, IntelAmtPolicy.kvm(device(rights = MeshRights.REMOTE_CONTROL or MeshRights.NO_AMT)))
        assertEquals(AmtKvmAvailability.Denied, IntelAmtPolicy.kvm(device(rights = MeshRights.REMOTE_CONTROL or MeshRights.NO_DESKTOP)))
        assertEquals(AmtKvmAvailability.Available, IntelAmtPolicy.kvm(device(rights = MeshRights.REMOTE_CONTROL)))
    }

    @Test fun limitedGrantsDoNotSendInput() {
        assertTrue(IntelAmtPolicy.inputAllowed(device(rights = MeshRights.REMOTE_CONTROL)))
        assertFalse(IntelAmtPolicy.inputAllowed(device(rights = MeshRights.REMOTE_CONTROL or MeshRights.REMOTE_VIEW)))
        assertFalse(IntelAmtPolicy.inputAllowed(device(rights = MeshRights.REMOTE_CONTROL or MeshRights.DESKTOP_LIMITED_INPUT)))
    }

    @Test fun tlsPortOnlyForTheLocalNetworkWithTls() {
        assertEquals(16994 to 0, IntelAmtPolicy.redirectionPort(device(conn = 2, amt = activated.copy(tls = 1))))
        assertEquals(16995 to 1, IntelAmtPolicy.redirectionPort(device(conn = 4, amt = activated.copy(tls = 1))))
        assertEquals(16994 to 0, IntelAmtPolicy.redirectionPort(device(conn = 4)))
        // The web panel compares conn == 4 exactly; agent + local AMT stays on 16994.
        assertEquals(16994 to 0, IntelAmtPolicy.redirectionPort(device(conn = 5, amt = activated.copy(tls = 1))))
    }

    @Test fun relayUrlMatchesTheWebPanel() {
        val url = AmtKvmConnection.url(okhttp3.HttpUrl.Builder().scheme("https").host("meshcentral.example.com").addPathSegment("").build(),
            "node//abc\$def@", 16994, 0, "cookie+/=")
        assertEquals("wss://meshcentral.example.com/webrelay.ashx?p=2&host=node%2F%2Fabc%24def%40&port=16994&tls=0&serverauth=1&auth=cookie%2B%2F%3D", url)
        val domain = okhttp3.HttpUrl.Builder().scheme("https").host("meshcentral.example.com").addPathSegment("team").addPathSegment("").build()
        assertTrue(AmtKvmConnection.url(domain, "n", 16995, 1, "c", tls1Only = true)
            .startsWith("wss://meshcentral.example.com/team/webrelay.ashx?p=2&host=n&port=16995&tls=1&tls1only=1&serverauth=1"))
    }

    @Test fun inputMessagesMatchAmtDesktop() {
        assertArrayEquals(AmtTestWire.bytes(4, 1, 0, 0, 0, 0, 0xFF, 0x0D), AmtInputEncoder.key(AmtKeysyms.RETURN, true))
        assertArrayEquals(AmtTestWire.bytes(5, 4, 0x01, 0x02, 0x03, 0x04), AmtInputEncoder.pointer(AmtInputEncoder.mask(MouseButton.Right), 0x0102, 0x0304))
        assertArrayEquals(AmtTestWire.bytes(3, 1, 0, 0, 0, 0, 4, 0, 3, 0), AmtInputEncoder.updateRequest(1024, 768))
        val cad = AmtInputEncoder.ctrlAltDel().map { it[1].toInt() to (it.last().toInt() and 0xFF) }
        assertEquals(listOf(1 to 0xE3, 1 to 0xE9, 1 to 0xFF, 0 to 0xFF, 0 to 0xE9, 0 to 0xE3), cad)
    }

    @Test fun virtualKeysBecomeKeysyms() {
        assertEquals('a'.code, AmtKeysyms.fromVirtualKey(0x41, false, shift = false))
        assertEquals('A'.code, AmtKeysyms.fromVirtualKey(0x41, false, shift = true))
        assertEquals(AmtKeysyms.F1 + 11, AmtKeysyms.fromVirtualKey(0x7B, false, false))
        assertEquals(AmtKeysyms.CONTROL_R, AmtKeysyms.fromVirtualKey(0x11, true, false))
        assertEquals(AmtKeysyms.DELETE, AmtKeysyms.fromVirtualKey(0x2E, true, false))
        assertEquals(AmtKeysyms.META_L, AmtKeysyms.fromVirtualKey(0x5B, false, false))
        assertEquals('/'.code, AmtKeysyms.fromVirtualKey(0xBF, false, false))
        assertNull(AmtKeysyms.fromVirtualKey(0xFF, false, false))
        assertEquals(AmtKeysyms.CharKey('A'.code, true), AmtKeysyms.forChar('A'))
        assertEquals(AmtKeysyms.CharKey('?'.code, true), AmtKeysyms.forChar('?'))
        assertEquals(AmtKeysyms.CharKey(0xE9, false), AmtKeysyms.forChar('é'))
        assertEquals(AmtKeysyms.CharKey(AmtKeysyms.RETURN, false), AmtKeysyms.forChar('\n'))
        assertNull(AmtKeysyms.forChar('ж'))
    }

    @Test fun powerActionsUseIntelAmtActionTypes() {
        val online = device(conn = 2, agent = null, mtype = 1)
        assertEquals(setOf(DevicePowerAction.AmtPowerOn, DevicePowerAction.AmtPowerOff, DevicePowerAction.AmtReset, DevicePowerAction.AmtResetToBios),
            DevicePowerCommand.available(online, true))
        assertTrue(DevicePowerCommand.available(online, true, amtManager = false).isEmpty())
        assertEquals(setOf(DevicePowerAction.AmtPowerOn), DevicePowerCommand.available(online.copy(rights = MeshRights.WAKE_DEVICE), true))
        assertTrue(DevicePowerCommand.available(online.copy(rights = MeshRights.RESET_OFF or MeshRights.NO_AMT), true).isEmpty())
        assertTrue(DevicePowerCommand.available(online.copy(conn = 0), true).isEmpty())
        val command = DevicePowerCommand.create(online, true, DevicePowerAction.AmtResetToBios)
        assertEquals("poweraction", command.getString("action"))
        assertEquals(312, command.getInt("actiontype"))
        assertEquals(listOf(302, 308, 310, 312), listOf(DevicePowerAction.AmtPowerOn, DevicePowerAction.AmtPowerOff,
            DevicePowerAction.AmtReset, DevicePowerAction.AmtResetToBios).map(DevicePowerCommand::actionType))
        // An agent with Intel AMT keeps its agent actions alongside the Intel AMT ones.
        val both = DevicePowerCommand.available(device(conn = 1 or 4), true)
        assertTrue(DevicePowerAction.Restart in both && DevicePowerAction.AmtReset in both)
    }
}
