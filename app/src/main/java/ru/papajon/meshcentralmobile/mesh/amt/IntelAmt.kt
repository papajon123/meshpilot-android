// SPDX-License-Identifier: Apache-2.0
// MeshCentral protocol adaptation (Ylian Saint-Hilaire and contributors).
// Modified for Kotlin/Android; see NOTICE and docs/PROTOCOL.md.
package ru.papajon.meshcentralmobile.mesh.amt

import org.json.JSONObject
import ru.papajon.meshcentralmobile.json.optText
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.mesh.MeshRights

/**
 * The `node.intelamt` object of a MeshCentral device, as the server sends it to a browser.
 *
 * Verified against MeshCentral 1.3.2 `webserver.js` (`CloneSafeNode`) and `views/default.handlebars`:
 * the administrator password never leaves the server; a stored password is replaced by `pass: 1`.
 * This class therefore holds no secret: [user] is the AMT account name the server will use.
 */
data class IntelAmtInfo(
    /** 0 = not activated (pre-provisioning), 1 = in provisioning, 2 = activated. */
    val state: Int? = null,
    /** 2 = Client Control Mode, 4 = Admin Control Mode. */
    val flags: Int? = null,
    val version: String? = null,
    /** Firmware SKU bit field; bit 8 is KVM, bit 16 is "Standard Manageability" (no KVM). */
    val sku: Int? = null,
    /** 1 when the server must use TLS for a local-network (not CIRA) connection. */
    val tls: Int? = null,
    /** The AMT account name stored on the server, or blank when none is stored. */
    val user: String? = null,
) {
    val activated: Boolean get() = state == STATE_ACTIVATED
    val credentialsStored: Boolean get() = !user.isNullOrBlank()
    val clientControlMode: Boolean get() = flags != null && flags and FLAG_CCM != 0

    companion object {
        const val STATE_ACTIVATED = 2
        const val FLAG_CCM = 2
        const val SKU_KVM = 8

        /** Parses `node.intelamt`; null when the server reports no Intel AMT for the device. */
        fun parse(json: JSONObject?): IntelAmtInfo? {
            if (json == null) return null
            fun int(name: String): Int? = (json.opt(name) as? Number)?.toInt()
            return IntelAmtInfo(
                state = int("state"),
                flags = int("flags"),
                version = json.optText("ver").takeIf { it.isNotBlank() },
                sku = int("sku"),
                tls = int("tls"),
                // A partial `changenode` may omit the user; it is merged with the earlier snapshot.
                user = if (json.has("user")) json.optText("user").take(MAX_USER) else null,
            )
        }

        /** A partial update keeps fields the server did not resend. */
        fun merge(existing: IntelAmtInfo?, incoming: IntelAmtInfo?): IntelAmtInfo? {
            if (incoming == null) return existing
            if (existing == null) return incoming
            return IntelAmtInfo(
                state = incoming.state ?: existing.state,
                flags = incoming.flags ?: existing.flags,
                version = incoming.version ?: existing.version,
                sku = incoming.sku ?: existing.sku,
                tls = incoming.tls ?: existing.tls,
                user = incoming.user ?: existing.user,
            )
        }

        private const val MAX_USER = 64
    }
}

/** Connectivity bits in `node.conn` (MeshCentral `GetConnectivityState`). */
object MeshConnectivity {
    const val AGENT = 1
    const val CIRA = 2
    const val AMT_LOCAL = 4
    const val RELAY = 8
}

/** Why the Intel AMT remote desktop can or cannot be opened, in the order a user can act on it. */
enum class AmtKvmAvailability {
    Available,
    /** The account lacks remote control, or the group forbids desktop or Intel AMT. */
    Denied,
    NotActivated,
    /** The firmware edition or reported version does not offer KVM (web panel rule). */
    NoKvm,
    /** The server has no Intel AMT account for this device; the web panel asks for one first. */
    NoCredentials,
    /** Neither a CIRA connection nor a local-network route to Intel AMT is up right now. */
    NotConnected,
    ;

    val canConnect: Boolean get() = this == Available
}

object IntelAmtPolicy {
    /**
     * Mirrors the web panel "HW Connect" button (`default.handlebars`, `deskUpdateButtons`) and the
     * server checks in `handleRelayWebSocket`: remote control (8) is required; without full rights
     * "No Intel AMT" (0x800) and "No desktop" (0x10000) deny it. Unknown rights leave it to the server.
     */
    fun kvm(device: MeshDevice): AmtKvmAvailability? {
        val amt = device.intelAmt ?: return null
        val rights = device.rights
        if (rights != null && rights != MeshRights.FULL) {
            if (rights and MeshRights.REMOTE_CONTROL == 0 || rights and MeshRights.NO_AMT != 0 ||
                rights and MeshRights.NO_DESKTOP != 0) return AmtKvmAvailability.Denied
        }
        if (!amt.activated) return AmtKvmAvailability.NotActivated
        // An Intel AMT-only device (mtype 1) does not report version/SKU through an agent.
        if (device.mtype != MTYPE_AMT_ONLY) {
            if (amt.version == null) return AmtKvmAvailability.NoKvm
            if (amt.sku != null && amt.sku and IntelAmtInfo.SKU_KVM == 0) return AmtKvmAvailability.NoKvm
        }
        if (!amt.credentialsStored) return AmtKvmAvailability.NoCredentials
        if (!routable(device)) return AmtKvmAvailability.NotConnected
        return AmtKvmAvailability.Available
    }

    /** CIRA (2) or a local AMT route (4); the relay refuses anything else ("No routing possible"). */
    fun routable(device: MeshDevice): Boolean =
        device.conn and (MeshConnectivity.CIRA or MeshConnectivity.AMT_LOCAL) != 0

    /** View-only and limited-input grants open the screen without sending keyboard or pointer input. */
    fun inputAllowed(device: MeshDevice): Boolean {
        val rights = device.rights ?: return true
        if (rights == MeshRights.FULL) return true
        return rights and MeshRights.REMOTE_CONTROL != 0 &&
            rights and (MeshRights.REMOTE_VIEW or MeshRights.DESKTOP_LIMITED_INPUT) == 0
    }

    /**
     * The web panel opens the TLS redirection port only when the device is reached on the local
     * network (`conn == 4`) and `intelamt.tls == 1`. Over CIRA the server picks the port itself.
     */
    fun redirectionPort(device: MeshDevice): Pair<Int, Int> {
        val tls = device.conn == MeshConnectivity.AMT_LOCAL && device.intelAmt?.tls == 1
        return if (tls) PORT_REDIRECTION_TLS to 1 else PORT_REDIRECTION to 0
    }

    const val MTYPE_AMT_ONLY = 1
    const val PORT_REDIRECTION = 16994
    const val PORT_REDIRECTION_TLS = 16995
}
