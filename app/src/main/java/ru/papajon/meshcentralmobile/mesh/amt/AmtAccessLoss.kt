package ru.papajon.meshcentralmobile.mesh.amt

import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText

/**
 * An explicit signal from the server that access to the computer is gone, which ends an open Intel
 * AMT desktop at once and for good ([AmtDesktopSession.onAccessLost]).
 *
 * MeshCentral checks rights only when the hardware relay opens, so it never closes an open stream
 * when access is lost; the client does, on one of these signals, where it receives it. They never
 * depend on the device list: a stale, loading or refreshed list neither causes nor prevents them.
 */
sealed interface AmtAccessLoss {
    val reason: UiText
    fun covers(nodeId: String): Boolean

    /** The server's `removenode` event for the device. */
    data class Removed(val nodeId: String) : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.device_missing)
        override fun covers(nodeId: String) = nodeId == this.nodeId
    }

    /** The control channel explicitly refused authorization and the client requires a new sign-in. */
    data object SignInRefused : AmtAccessLoss {
        override val reason: UiText get() = UiText.Resource(R.string.relay_sign_in_required)
        override fun covers(nodeId: String) = true
    }
}
