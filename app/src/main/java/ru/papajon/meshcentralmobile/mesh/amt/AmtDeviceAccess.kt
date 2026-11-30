package ru.papajon.meshcentralmobile.mesh.amt

import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.MeshClientState
import ru.papajon.meshcentralmobile.mesh.MeshDevice

/**
 * What the client knows right now about the signed-in user's access to a device.
 *
 * MeshCentral checks rights only when the hardware relay is opened, so an open Intel AMT stream is
 * never closed by the server when access is lost; the client ends it on a [Lost] answer. A list that
 * is not current is [Unknown] and proves nothing either way.
 */
sealed interface AmtDeviceAccess {
    /** Listed in the current, rights-resolved device list. */
    data class Current(val device: MeshDevice) : AmtDeviceAccess

    /** The list is loading or the control channel is reconnecting: nothing is confirmed. */
    data object Unknown : AmtDeviceAccess

    /** Confirmed: the control channel refused the session, or the device left the current list. */
    data class Lost(val reason: UiText) : AmtDeviceAccess

    companion object {
        /**
         * A current list already keeps the devices of open sessions across paging and filtering
         * ([ru.papajon.meshcentralmobile.mesh.DeviceListPolicy.retainSnapshot]); such a device leaves
         * it only on `removenode`, an addressed read that finds no device, or a complete snapshot
         * without it. Agent relays treat the same absence as the end of their session.
         */
        fun of(state: MeshClientState, nodeId: String): AmtDeviceAccess = when {
            state.requiresSignIn -> Lost(UiText.Resource(R.string.relay_sign_in_required))
            !state.devicesCurrent -> Unknown
            else -> state.devices.firstOrNull { it.nodeId == nodeId }?.let(::Current)
                ?: Lost(UiText.Resource(R.string.device_missing))
        }
    }
}
