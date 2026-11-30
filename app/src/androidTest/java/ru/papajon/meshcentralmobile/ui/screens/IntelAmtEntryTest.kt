package ru.papajon.meshcentralmobile.ui.screens

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshRights
import ru.papajon.meshcentralmobile.mesh.MeshServerCapabilities
import ru.papajon.meshcentralmobile.mesh.amt.IntelAmtInfo
import ru.papajon.meshcentralmobile.ui.DeviceTab
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme

/** The Intel AMT entry: present only for Intel AMT devices, and every unavailable state says why. */
class IntelAmtEntryTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val activated = IntelAmtInfo(state = 2, flags = 2, version = "16.1.25", sku = 16392, tls = 0, user = "admin")

    private fun show(amt: IntelAmtInfo?, conn: Int = 1 or 4, rights: Int = MeshRights.FULL, onSelect: (DeviceTab) -> Unit = {}) {
        compose.setContent {
            MeshCentralMobileTheme {
                DeviceScreen(
                    MeshDevice("node//amt-fixture", "mesh//fixture", "Workstation", conn = conn, agentId = 3, mtype = 2,
                        osDescription = "Windows 11", agentCaps = 15, connectivityKnown = true, rights = rights, intelAmt = amt),
                    MeshServerCapabilities(), true, DeviceTab.Overview,
                    onSelect = onSelect, onBack = {}, onWebPanel = {}, sessionContent = {},
                )
            }
        }
    }

    private fun text(id: Int) = compose.activity.getString(id)

    @Test fun reachableActivatedAmtOffersTheEntry() {
        var selected: DeviceTab? = null
        show(activated, onSelect = { selected = it })
        compose.onNodeWithTag("device-tab-IntelAmt").assertIsEnabled()
        compose.onNodeWithTag("device-tool-IntelAmt").performScrollTo().assertIsEnabled()
            .assertTextContains(text(R.string.amt_reason_available)).performClick()
        assertEquals(DeviceTab.IntelAmt, selected)
    }

    @Test fun deviceWithoutAmtHasNoEntry() {
        show(amt = null)
        compose.onNodeWithTag("device-tab-IntelAmt").assertDoesNotExist()
        compose.onNodeWithTag("device-tool-IntelAmt").assertDoesNotExist()
    }

    @Test fun amtNotConnectedIsExplained() = unavailable(activated, conn = 1, reason = R.string.amt_reason_not_connected)

    @Test fun amtNotActivatedIsExplained() = unavailable(activated.copy(state = 0), reason = R.string.amt_reason_not_activated)

    @Test fun missingServerCredentialsAreExplained() = unavailable(activated.copy(user = ""), reason = R.string.amt_reason_no_credentials)

    @Test fun editionWithoutKvmIsExplained() = unavailable(activated.copy(sku = 16), reason = R.string.amt_reason_no_kvm)

    @Test fun noAmtRightIsExplained() =
        unavailable(activated, rights = MeshRights.REMOTE_CONTROL or MeshRights.NO_AMT, reason = R.string.amt_reason_denied)

    private fun unavailable(amt: IntelAmtInfo, conn: Int = 1 or 4, rights: Int = MeshRights.FULL, reason: Int) {
        show(amt, conn, rights)
        compose.onNodeWithTag("device-tab-IntelAmt").assertIsNotEnabled()
        compose.onNodeWithTag("device-tool-IntelAmt").performScrollTo().assertIsNotEnabled().assertTextContains(text(reason))
        // The agent desktop stays independent of Intel AMT.
        compose.onNodeWithTag("device-tab-Desktop").assertIsEnabled()
    }
}
