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

        /**
         * A `changenode` that carries `intelamt` updates it as the web panel does
         * (`default.handlebars`, node change handler): absent state, flags, version, SKU and TLS keep
         * their values, but an absent `user` deletes it. The Intel AMT manager removes the stored
         * account by deleting `intelamt.user` (`amtmanager.js`), so keeping the old name would offer a
         * session the server can no longer authenticate.
         */
        fun merge(existing: IntelAmtInfo?, incoming: IntelAmtInfo?): IntelAmtInfo? {
            if (incoming == null) return existing
            if (existing == null) return incoming
            return IntelAmtInfo(
                state = incoming.state ?: existing.state,
                flags = incoming.flags ?: existing.flags,
                version = incoming.version ?: existing.version,
                sku = incoming.sku ?: existing.sku,
                tls = incoming.tls ?: existing.tls,
                user = incoming.user,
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
        if (accessDenied(device)) return AmtKvmAvailability.Denied
        if (!amt.activated) return AmtKvmAvailability.NotActivated
        // A reported SKU without the KVM bit rules KVM out on every device. An agent-managed device
        // also needs the version (web panel "HW Connect"); an agentless Intel AMT device may report
        // neither, and the web panel still shows its desktop when the SKU is unknown.
        if (amt.sku != null && amt.sku and IntelAmtInfo.SKU_KVM == 0) return AmtKvmAvailability.NoKvm
        if (!agentless(device) && amt.version == null) return AmtKvmAvailability.NoKvm
        if (!amt.credentialsStored) return AmtKvmAvailability.NoCredentials
        if (!routable(device)) return AmtKvmAvailability.NotConnected
        return AmtKvmAvailability.Available
    }

    /**
     * The rights refusal shared by admission and live input: without full rights, no remote control
     * (8), "no Intel AMT" (0x800) or "no desktop" (0x10000). Unknown rights are not a confirmed denial.
     */
    fun accessDenied(device: MeshDevice): Boolean {
        val rights = device.rights ?: return false
        if (rights == MeshRights.FULL) return false
        return rights and MeshRights.REMOTE_CONTROL == 0 || rights and MeshRights.NO_AMT != 0 ||
            rights and MeshRights.NO_DESKTOP != 0
    }

    /** CIRA (2) or a local AMT route (4); the relay refuses anything else ("No routing possible"). */
    fun routable(device: MeshDevice): Boolean =
        device.conn and (MeshConnectivity.CIRA or MeshConnectivity.AMT_LOCAL) != 0

    /** `agent == null` in the web panel: an Intel AMT-only device without a Mesh Agent. */
    fun agentless(device: MeshDevice): Boolean = device.mtype == MTYPE_AMT_ONLY || device.agentId == null

    /**
     * The web panel's `inputAllowed` (`default.handlebars`, `deskUpdateButtons`): no input when the
     * domain makes the desktop view-only (`features2 & 0x2000`, `webserver.js`
     * `getDomainUserFeatures`), otherwise full rights or remote control without "remote view only"
     * (256) and "limited input" (4096). The server's Intel AMT relay does not enforce view-only, so
     * this check is the only one; unknown rights or features therefore allow no input.
     */
    fun inputAllowed(device: MeshDevice?, features2: Long?): Boolean {
        if (device == null || features2 == null || features2 and FEATURE2_DESKTOP_VIEW_ONLY != 0L) return false
        val rights = device.rights ?: return false
        if (rights == MeshRights.FULL) return true
        if (accessDenied(device)) return false
        return rights and MeshRights.REMOTE_CONTROL != 0 &&
            rights and (MeshRights.REMOTE_VIEW or MeshRights.DESKTOP_LIMITED_INPUT) == 0
    }

    const val FEATURE2_AMT_MANAGER = 0x1L
    const val FEATURE2_DESKTOP_VIEW_ONLY = 0x2000L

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
