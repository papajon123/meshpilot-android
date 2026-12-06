package ru.papajon.meshcentralmobile.mesh.amt

import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText

/**
 * Ends one Intel AMT desktop instance for good ([AmtDesktopSession.onAccessLost]). The reason can be
 * a server signal, confirmed current rights, or expiration of the access check.
 *
 * MeshCentral checks rights only when the hardware relay opens, so it never closes an open stream
 * when access is lost. The client handles these independently of device browser refreshes.
 */
sealed interface AmtAccessLoss {
    val reason: UiText

    /** [group] is the device group the session's device is established in, or null when that is ambiguous. */
    fun covers(nodeId: String, group: String?): Boolean

    /** The server's `removenode` event for the device. */
    data class Removed(val nodeId: String) : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.device_missing)
        override fun covers(nodeId: String, group: String?) = nodeId == this.nodeId
    }

    /**
     * The server's `deletemesh` event for a device group. It covers the device only in its established
     * group. An ambiguous membership requires an addressed check.
     */
    data class GroupDeleted(val meshId: String) : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.device_missing)
        override fun covers(nodeId: String, group: String?) = group == meshId
    }

    /** The control channel explicitly refused authorization and the client requires a new sign-in. */
    data object SignInRefused : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.relay_sign_in_required)
        override fun covers(nodeId: String, group: String?) = true
    }

    data object RightsDenied : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.amt_reason_denied)
        override fun covers(nodeId: String, group: String?) = true
    }

    data object Unconfirmed : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.amt_error_access_unconfirmed)
        override fun covers(nodeId: String, group: String?) = true
    }

    data class VerificationFailed(override val reason: UiText) : AmtAccessLoss {
        override fun covers(nodeId: String, group: String?) = true
    }
}
