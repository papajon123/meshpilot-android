package ru.papajon.meshcentralmobile.mesh

import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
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
            client(role) { client, _ ->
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
                val fetching = client.fetchClipboardFromRemote(device)
                val read = result(ClipboardKind.Fetch).outcome("seed-$row")
                publish("read", read)
                check(fetching && read != "failed")
                stage = "verify node and rights"
                val current = online(client, role)
                stage = "write clipboard"
                val sending = client.sendClipboardToRemote(current, "write-$row")
                publish("write", result(ClipboardKind.Send).outcome(""))
                check(sending)
            }
        }
    }

    private fun ClipboardTransfer.outcome(seed: String): String {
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
}
