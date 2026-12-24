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
        val mode = InstrumentationRegistry.getArguments().getString("inputMode") ?: "desktop"
        val marker = when (mode) {
            "desktop" -> "meshpilot133"
            "unicode" -> "éж"
            "keys" -> "keypilot133"
            else -> error("Unknown desktop control")
        }
        scenario {
            client("owner") { client, _ ->
                stage = "verify node and rights"
                val device = online(client, "owner")
                stage = "receive desktop marker"
                client.connectDesktop(device)
                try {
                    val original = client.desktopState.first { state ->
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
                    publish(mode, "frame")
                    stage = "check empty focused X11 field"
                    val ready = withContext(Dispatchers.IO) { read("ready-$mode").getBoolean("ready") }
                    if (!ready) publish(mode, "target-unavailable")
                    check(ready)
                    stage = "send desktop text"
                    fun checkConnection() {
                        val connected = client.desktopState.value.sameInputSession(original)
                        if (!connected) publish(mode, "disconnected")
                        check(connected)
                    }
                    checkConnection()
                    if (mode == "keys") {
                        for (char in marker) {
                            val key = char.uppercaseChar().code
                            check(client.sendRemoteKey(key, true))
                            check(client.sendRemoteKey(key, false))
                        }
                    } else {
                        check(client.sendUnicodeText(marker) == marker.length * 2)
                    }
                    publish(mode, "queued")
                    stage = "wait for focused X11 field"
                    // The fixture waits up to eight seconds for the X11 entry, independently of KVM.
                    val matched = withTimeout(12_000) {
                        withContext(Dispatchers.IO) { read(mode).getBoolean("matched") }
                    }
                    checkConnection()
                    publish(mode, if (matched) "matched" else "timeout")
                    check(matched)
                } finally {
                    client.disconnectDesktop()
                }
            }
        }
    }

    private fun publish(mode: String, event: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("comparison", "x11-owner $mode $event")
        })
    }
}

// openRelay clears the framebuffer even when the node and retry count stay the same.
// A fixed-size X11 display keeps the same bitmap across ordinary frame updates.
internal fun RemoteDesktopState.sameInputSession(original: RemoteDesktopState): Boolean =
    original.inputEnabled && inputEnabled && device?.nodeId == original.device?.nodeId &&
        original.hasFrame && hasFrame && framebuffer === original.framebuffer && attempt == original.attempt
