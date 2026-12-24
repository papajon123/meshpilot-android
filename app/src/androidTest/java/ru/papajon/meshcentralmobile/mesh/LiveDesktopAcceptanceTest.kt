package ru.papajon.meshcentralmobile.mesh

import android.graphics.Color
import android.os.Bundle
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.Assume.assumeTrue
import org.junit.Test

/** Only the disposable X11 session can confirm the text that reached the focused entry. */
class LiveDesktopAcceptanceTest : IsolatedControlTest() {
    @Test fun x11Owner() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("desktopComparison") == "isolated")
        scenario {
            client("owner") { client, _ ->
                stage = "verify node and rights"
                val device = online(client, "owner")
                stage = "receive desktop marker"
                client.connectDesktop(device)
                try {
                    client.desktopState.first { state ->
                        val frame = state.framebuffer ?: return@first false
                        if (state.device?.nodeId != device.nodeId || !state.hasFrame || state.frameVersion <= 0L) {
                            return@first false
                        }
                        // Sample both halves well away from text, cursor and JPEG tile boundaries.
                        val left = frame.getPixel(frame.width / 4, frame.height / 3)
                        val right = frame.getPixel(3 * frame.width / 4, frame.height / 3)
                        Color.red(left) > 180 && Color.green(left) < 80 && Color.blue(left) < 80 &&
                            Color.red(right) < 80 && Color.green(right) < 80 && Color.blue(right) > 180
                    }
                    publish("frame")
                    stage = "send desktop text"
                    check(client.desktopState.value.inputEnabled)
                    val marker = "meshpilot133"
                    check(client.sendUnicodeText(marker) == marker.length * 2)
                    publish("queued")
                    stage = "wait for focused X11 field"
                    // The fixture waits up to eight seconds for the X11 entry, independently of KVM.
                    val matched = withTimeout(12_000) {
                        withContext(Dispatchers.IO) { read("desktop").getBoolean("matched") }
                    }
                    publish(if (matched) "matched" else "timeout")
                    check(matched)
                } finally {
                    client.disconnectDesktop()
                }
            }
        }
    }

    private fun publish(event: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("comparison", "x11-owner desktop $event")
        })
    }
}
