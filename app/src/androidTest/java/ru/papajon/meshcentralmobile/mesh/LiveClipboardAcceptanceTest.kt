package ru.papajon.meshcentralmobile.mesh

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assume.assumeTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText

/** Each case runs once. Only the host can verify whether an acknowledged write changed X11. */
class LiveClipboardAcceptanceTest : IsolatedControlTest() {
    @Test fun headlessViewer() = compare("headless", "viewer")
    @Test fun headlessOwner() = compare("headless", "owner")
    @Test fun x11Viewer() = compare("x11", "viewer")
    @Test fun x11Owner() = compare("x11", "owner")

    private fun compare(display: String, role: String) {
        assumeTrue(InstrumentationRegistry.getArguments().getString("clipboardComparison") == "isolated")
        scenario {
            val row = "$display-$role"
            client(role) { client, scope ->
                stage = "verify node and rights"
                val device = online(client, role)
                suspend fun result(kind: ClipboardKind): ClipboardTransfer {
                    val transfer = requireNotNull(client.clipboardState.first {
                        it != null && it.status != ClipboardStatus.Pending
                    })
                    check(transfer.nodeId == device.nodeId && transfer.kind == kind)
                    return transfer
                }
                fun publish(operation: String, outcome: String) {
                    InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                        putString("comparison", "$row $operation $outcome")
                    })
                }
                stage = "read clipboard"
                // On Main.immediate with control callbacks. StateFlow can conflate updates, so
                // absence of an observed readiness gap is not proof of socket identity.
                var gap = false
                val monitor = scope.launch {
                    client.clientState.collect {
                        if (!it.socketConnected || it.requiresSignIn || !it.devicesCurrent) gap = true
                    }
                }
                val before = client.clientState.value.clipboardEvidence(device.nodeId)
                val fetching = client.fetchClipboardFromRemote(device)
                val read = result(ClipboardKind.Fetch).comparisonOutcome(fetching, "seed-$row")
                publish("read", read)
                check(fetching && read != "failed")
                stage = "verify node and rights"
                val current = online(client, role)
                stage = "write clipboard"
                val atWrite = client.clientState.value.clipboardEvidence(current.nodeId)
                val sending = client.sendClipboardToRemote(current, "write-$row")
                monitor.cancel()
                val continuity = if (gap) "gap" else "no-gap-seen"
                val queue = if (sending) "queued" else "not-queued"
                publish("decision", "$before $atWrite $continuity $queue")
                publish("write", result(ClipboardKind.Send).comparisonOutcome(sending))
                check(sending)
            }
        }
    }
}

/** First visible gap in the fixture's evidence. Only the real send result proves a local stop. */
internal fun MeshClientState.clipboardEvidence(nodeId: String): String {
    if (!socketConnected || requiresSignIn || !devicesCurrent) return "not-ready"
    if (clipboardWriteRestricted(nodeId)) return "restricted"
    val account = clipboardRights.account ?: return "account-missing"
    val device = devices.singleOrNull { it.nodeId == nodeId } ?: return "node-missing"
    return when {
        account.userId == null || account.userId != userId || !account.amtRightsValid -> "account-invalid"
        !clipboardRights.meshesCurrent -> "groups-stale"
        nodeId in clipboardRights.uncertainNodes -> "node-uncertain"
        devicePage.nodeIds?.contains(nodeId) == false -> "node-missing"
        account.siteAdmin && !clipboardRights.serverKnown -> "policy-unknown"
        device.meshId.isBlank() || device.meshId in clipboardRights.uncertainMeshes -> "mesh-uncertain"
        device.rights == MeshRights.REMOTE_VIEW -> "view-unresolved"
        else -> "no-stop"
    }
}

internal fun ClipboardTransfer.comparisonOutcome(started: Boolean, seed: String = ""): String {
    // Only the client's synchronous pre-send guard establishes a local restriction.
    if (!started) {
        return if (kind == ClipboardKind.Send && status == ClipboardStatus.Failed &&
            detail == UiText.Resource(R.string.session_clipboard_write_restricted)
        ) "local-restricted" else "failed"
    }
    if (status == ClipboardStatus.Success && kind == ClipboardKind.Send) return "acknowledged"
    if (isUsableRead()) return when (text) {
        "" -> "empty"
        seed -> "exact"
        else -> "different"
    }
    return when ((detail as? UiText.Resource)?.id) {
        R.string.runtime_clipboard_fetch_timeout -> "timeout"
        R.string.runtime_clipboard_send_unconfirmed -> "unconfirmed"
        R.string.runtime_clipboard_rejected -> "rejected"
        R.string.runtime_capability_no_permission -> "denied"
        R.string.runtime_clipboard_empty_response -> "missing"
        else -> "failed"
    }
}
