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
                stage = "read clipboard"
                check(client.fetchClipboardFromRemote(device))
                val read = result(ClipboardKind.Fetch).outcome("seed-$row")
                stage = "write clipboard"
                check(client.sendClipboardToRemote(device, "write-$row"))
                val write = result(ClipboardKind.Send).outcome("")
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                    putString("comparison", "$row $read $write")
                })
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
