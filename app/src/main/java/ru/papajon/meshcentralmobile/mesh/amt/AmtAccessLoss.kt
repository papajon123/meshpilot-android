package ru.papajon.meshcentralmobile.mesh.amt

import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.DevicePage
import ru.papajon.meshcentralmobile.mesh.MeshClientState
import ru.papajon.meshcentralmobile.mesh.MeshDevice

/**
 * The only signals that end an Intel AMT desktop because access to the computer is gone.
 *
 * MeshCentral checks rights only when the hardware relay opens, so the server never closes an open
 * stream when access is lost; the client does, on one of these confirmed signals, at the moment it
 * receives it. The device list alone confirms nothing: a timed-out or reconnecting list, a locally
 * empty selection, a partial page, a database error that MeshCentral answers with an ordinary empty
 * list, and pages collected while devices shift can all lack a device the user can still reach. Such
 * a list only stops input ([currentDevice]); a complete one without the device is a reason for the
 * addressed check ([warrantsCheck]), whose confirmed answer arrives as [Removed]. A later list update
 * never reopens a session ended here.
 */
sealed interface AmtAccessLoss {
    val reason: UiText
    fun covers(nodeId: String): Boolean

    /**
     * The server's `removenode`, or the client's addressed check: two reads by ID, a second apart, that
     * both came back without the device (a single empty answer may be a database error).
     */
    data class Removed(val nodeId: String) : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.device_missing)
        override fun covers(nodeId: String) = nodeId == this.nodeId
    }

    /** The control channel explicitly refused the session (its close reason, or HTTP 401/403). */
    data object SignInRefused : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.relay_sign_in_required)
        override fun covers(nodeId: String) = true
    }

    companion object {
        /**
         * True for a server answer meant to list every device the user can reach: no name filter, no ID
         * selection, and either no page limit, all pages collected, or a first page shorter than the
         * limit. Its lack of a device is only a reason to check by ID, never a confirmation. A locally
         * built empty selection has requested IDs and never qualifies.
         */
        fun warrantsCheck(page: DevicePage): Boolean = page.requestedIds == null && page.filter.isEmpty() &&
            !page.localSearch && (page.limit == null || page.collecting || (page.skip == 0 && page.returnedCount < page.limit))

        /**
         * The device whose access and rights are known, for admission, input and rights decisions; null
         * means unknown: the list is not current, a sign-in is required, the device is not listed, or the
         * current control socket has not confirmed it in the group it is listed in now
         * ([MeshClientState.confirmedDeviceGroups]). Unknown keeps a session alive and view-only: its
         * resolved rights may be a default `NONE`, so they never deny or permit anything. Null never ends
         * a session by itself.
         */
        fun currentDevice(state: MeshClientState, nodeId: String): MeshDevice? =
            state.takeIf { it.devicesCurrent && !it.requiresSignIn }?.devices
                ?.firstOrNull { it.nodeId == nodeId && state.confirmedDeviceGroups[nodeId] == it.meshId }
    }
}
