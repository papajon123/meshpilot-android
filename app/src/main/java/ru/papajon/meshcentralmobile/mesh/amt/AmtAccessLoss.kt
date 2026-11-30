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
 * empty selection and a partial page can all lack a device the user can still reach. Such a list
 * only stops input ([currentDevice]); a later list update never reopens a session ended here.
 */
sealed interface AmtAccessLoss {
    val reason: UiText
    fun covers(nodeId: String): Boolean

    /** The server's `removenode`, or an addressed read that the server answered without the device. */
    data class Removed(val nodeId: String) : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.device_missing)
        override fun covers(nodeId: String) = nodeId == this.nodeId
    }

    /** A complete, unfiltered device list from the server ([confirmsAbsence]) that lacks the device. */
    data class AbsentFromCompleteList(val listed: Set<String>) : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.device_missing)
        override fun covers(nodeId: String) = nodeId !in listed
    }

    /** The control channel explicitly refused the session (its close reason, or HTTP 401/403). */
    data object SignInRefused : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.relay_sign_in_required)
        override fun covers(nodeId: String) = true
    }

    companion object {
        /**
         * True for a server answer that lists every device the user can reach: no name filter, no ID
         * selection, and either no page limit, all pages collected, or a first page shorter than the
         * limit. A locally built empty selection has requested IDs and never qualifies.
         */
        fun confirmsAbsence(page: DevicePage): Boolean = page.requestedIds == null && page.filter.isEmpty() &&
            !page.localSearch && (page.limit == null || page.collecting || (page.skip == 0 && page.returnedCount < page.limit))

        /**
         * The device as the current, rights-resolved list knows it, for admission and input; null while
         * the list is not current, a sign-in is required, or the device is not listed. Null never ends
         * a session by itself.
         */
        fun currentDevice(state: MeshClientState, nodeId: String): MeshDevice? =
            state.takeIf { it.devicesCurrent && !it.requiresSignIn }?.devices?.firstOrNull { it.nodeId == nodeId }
    }
}
