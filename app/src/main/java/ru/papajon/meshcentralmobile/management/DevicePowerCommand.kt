package ru.papajon.meshcentralmobile.management

import org.json.JSONArray
import org.json.JSONObject
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshRights
import ru.papajon.meshcentralmobile.mesh.amt.IntelAmtPolicy

object DevicePowerCommand {
    /**
     * [amtManager] is `features2 & 1` from `serverinfo`: the server only executes Intel AMT power
     * actions (`amtpoweraction`, `amtmanager.js`) when its Intel AMT manager runs, yet `meshuser.js`
     * answers `ok` either way. Intel AMT actions are therefore offered only when the bit is reported set.
     */
    fun available(device: MeshDevice, current: Boolean, amtManager: Boolean? = null): Set<DevicePowerAction> = buildSet {
        val rights = device.rights ?: return@buildSet
        if (!current || device.isAndroidAgent || !device.connectivityKnown) return@buildSet
        if (device.isMeshAgent) {
            if (rights and MeshRights.WAKE_DEVICE != 0 && device.conn and 1 == 0) add(DevicePowerAction.Wake)
            if (rights and MeshRights.RESET_OFF != 0 && device.conn and 1 != 0) {
                add(DevicePowerAction.Restart); add(DevicePowerAction.Shutdown)
                add(DevicePowerAction.Sleep)
            }
        }
        addAll(amtActions(device, rights, amtManager))
    }

    /**
     * Web panel `deviceActionFunction`: an activated Intel AMT reached over CIRA or the local network;
     * power on needs Wake (64), the others Reset/Off (0x40000). `meshuser.js` also refuses them with
     * "No Intel AMT" (0x800) unless the account has full rights.
     */
    private fun amtActions(device: MeshDevice, rights: Int, amtManager: Boolean?): Set<DevicePowerAction> = buildSet {
        val amt = device.intelAmt ?: return@buildSet
        if (amtManager != true || !amt.activated || !IntelAmtPolicy.routable(device)) return@buildSet
        if (rights != MeshRights.FULL && rights and MeshRights.NO_AMT != 0) return@buildSet
        if (rights and MeshRights.WAKE_DEVICE != 0) add(DevicePowerAction.AmtPowerOn)
        if (rights and MeshRights.RESET_OFF != 0) {
            add(DevicePowerAction.AmtReset); add(DevicePowerAction.AmtPowerOff); add(DevicePowerAction.AmtResetToBios)
        }
    }

    fun create(device: MeshDevice, current: Boolean, action: DevicePowerAction, amtManager: Boolean? = null): JSONObject {
        require(action in available(device, current, amtManager))
        return JSONObject().put("action", if (action == DevicePowerAction.Wake) "wakedevices" else "poweraction")
            .put("nodeids", JSONArray().put(device.nodeId)).apply {
                if (action != DevicePowerAction.Wake) put("actiontype", actionType(action))
            }
    }

    /** `poweraction.actiontype`: 2-4 for the agent; 300 + the Intel AMT power state for Intel AMT. */
    fun actionType(action: DevicePowerAction): Int = when (action) {
        DevicePowerAction.Shutdown -> 2
        DevicePowerAction.Restart -> 3
        DevicePowerAction.Sleep -> 4
        DevicePowerAction.AmtPowerOn -> 302
        DevicePowerAction.AmtPowerOff -> 308
        DevicePowerAction.AmtReset -> 310
        DevicePowerAction.AmtResetToBios -> 312
        DevicePowerAction.Wake -> error("Wake uses wakedevices")
    }
}
