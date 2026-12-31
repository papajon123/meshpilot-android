package ru.papajon.meshcentralmobile.ui.screens

import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.input.NativeRemoteInputSink
import ru.papajon.meshcentralmobile.mesh.*
import ru.papajon.meshcentralmobile.mesh.MouseButton
import ru.papajon.meshcentralmobile.model.ConnectionState
import ru.papajon.meshcentralmobile.model.RemoteControlMode
import ru.papajon.meshcentralmobile.security.SecureVault
import ru.papajon.meshcentralmobile.ui.screens.session.*
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

class PhoneRemoteControlUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val phone = MeshDevice("node//phone", "mesh//fixture", "Fixture phone", conn = 1, agentId = 14,
        rights = 8, remoteInput = PhoneRemoteInput.Enabled)
    private fun state(device: MeshDevice = phone) = RemoteDesktopState(device = device,
        connectionState = ConnectionState.Connected, handshakeComplete = true)

    @Test fun agentNoticeIsPlainTextAlongsideLocalViewOnlyReasonAndLiveCanvas() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val client = MeshCentralClient(SecureVault(compose.activity, "phone-notice-fixture"), scope)
        try {
            val current = client.desktopState as MutableStateFlow<RemoteDesktopState>
            val notice = "View only: <b>Remote touch</b> was declined."
            current.value = state(phone.copy(remoteInput = PhoneRemoteInput.Unknown)).copy(
                framebuffer = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888),
                remoteWidth = 100, remoteHeight = 200)
            compose.setContent { MeshCentralMobileTheme {
                RemoteDesktopScreen(client, {}, {}, shortcutProfileId = "phone-notice-fixture")
            } }
            compose.onNodeWithTag("phone_control_canvas").assertIsDisplayed()
            compose.onNodeWithTag("phone_view_only").assertIsDisplayed()
            compose.onNodeWithTag("phone_control_panel").assertDoesNotExist()
            screenshot("phone-before-notice")
            compose.runOnIdle { current.value = current.value.copy(phoneAgentNotice = notice) }
            compose.onNodeWithText(notice).assertIsDisplayed()
            compose.onNodeWithTag("phone_view_only").assertIsDisplayed()
            compose.onNodeWithTag("phone_control_canvas").assertIsDisplayed()
            compose.onNodeWithTag("phone_control_panel").assertDoesNotExist()
            screenshot("phone-agent-notice")
            compose.runOnIdle { current.value = current.value.copy(device = phone) }
            compose.onNodeWithText(notice).assertIsDisplayed()
            compose.onNodeWithTag("phone_control_panel").assertIsDisplayed()
            compose.runOnIdle { current.value = current.value.copy(phoneAgentNotice = null) }
            compose.onNodeWithText(notice).assertDoesNotExist()
            compose.onNodeWithTag("phone_control_canvas").assertIsDisplayed()
        } finally {
            client.close()
            scope.cancel()
        }
    }

    @Test fun landscapeNoticeBeforeFirstFrame() = checkNoticeLayout(landscape = true, live = false)
    @Test fun landscapeNoticeWithFrame() = checkNoticeLayout(landscape = true, live = true)
    @Test fun portraitNoticeBeforeFirstFrame() = checkNoticeLayout(landscape = false, live = false)
    @Test fun portraitNoticeWithFrame() = checkNoticeLayout(landscape = false, live = true)

    private fun checkNoticeLayout(landscape: Boolean, live: Boolean) {
        val orientation = if (landscape) Configuration.ORIENTATION_LANDSCAPE else Configuration.ORIENTATION_PORTRAIT
        compose.runOnUiThread {
            compose.activity.requestedOrientation = if (landscape) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        }
        compose.waitUntil(5000) { compose.activity.resources.configuration.orientation == orientation }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        val client = MeshCentralClient(SecureVault(compose.activity, "phone-layout-fixture"), scope)
        try {
            val current = client.desktopState as MutableStateFlow<RemoteDesktopState>
            val reason = "Denied"
            val notice = "Waiting…\nPaused\nTry again\nControl request:\n$reason"
            val scale = mutableFloatStateOf(1f)
            val frame = Bitmap.createBitmap(100, 200, Bitmap.Config.ARGB_8888).apply { eraseColor(android.graphics.Color.GREEN) }
            current.value = state(phone.copy(remoteInput = PhoneRemoteInput.Disabled)).copy(
                phoneAgentNotice = notice, framebuffer = if (live) frame else null, remoteWidth = 100, remoteHeight = 200)
            compose.setContent {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale.floatValue)) {
                    MeshCentralMobileTheme {
                        Box(Modifier.safeDrawingPadding().size(if (landscape) 520.dp else 320.dp, if (landscape) 260.dp else 440.dp)) {
                            RemoteDesktopScreen(client, {}, {}, shortcutProfileId = "phone-layout-fixture")
                        }
                    }
                }
            }
            fun action(id: Int): SemanticsNodeInteraction {
                val label = compose.activity.getString(id)
                return compose.onNode((hasText(label) or hasContentDescription(label)) and hasClickAction())
            }
            for (font in listOf(1f, 2f)) {
                compose.runOnIdle { scale.floatValue = font }
                val canvas = compose.onNodeWithTag("phone_control_canvas")
                val warning = compose.onNodeWithText(compose.activity.getString(R.string.phone_control_disabled), useUnmergedTree = true)
                val agent = compose.onNodeWithText(notice, useUnmergedTree = true)
                val fit = action(R.string.common_action_fit_to_screen)
                val more = action(R.string.session_dock_more)
                compose.waitForIdle()
                screenshot("notice-${if (landscape) "wide" else "narrow"}-${if (live) "frame" else "waiting"}-$font")
                val viewport = canvas.fetchSemanticsNode().boundsInRoot
                val minSize = with(compose.density) { 48.dp.toPx() - 1 }
                assertTrue("Canvas squeezed to $viewport", viewport.height >= minSize && viewport.width >= minSize)
                val bounds = listOf(canvas, warning, agent, fit, more).map { it.assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
                bounds.forEachIndexed { index, rect ->
                    assertFalse("Overlapping regions: $bounds", bounds.take(index).any { it.overlaps(rect) })
                }
                for (text in listOf(warning, agent)) {
                    val visible = text.fetchSemanticsNode().boundsInRoot
                    val line = with(compose.density) { (16.dp * font).toPx() }
                    assertTrue("No readable line: $visible", visible.height >= line - 1)
                }
                listOf(fit, more).forEach {
                    val target = it.assertIsEnabled().fetchSemanticsNode().boundsInRoot
                    assertTrue("Clipped action: $target", target.width >= minSize && target.height >= minSize)
                }
                if (live) {
                    val image = canvas.captureToImage().toPixelMap()
                    assertEquals(Color.Green, image[image.width / 2, image.height / 2])
                } else {
                    val card = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and
                        hasAnyDescendant(hasText(compose.activity.getString(R.string.common_action_close))))
                    val region = card.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
                    assertEquals("Connection card outside canvas", region, region.intersect(viewport))
                    val close = action(R.string.common_action_close).performScrollTo().assertIsDisplayed()
                    assertTrue("Connection card covers the notice", viewport.contains(close.fetchSemanticsNode().boundsInRoot.center))
                }
            }
            // At 200% both messages overflow. Each must scroll without moving the other or the canvas.
            for (text in listOf(compose.activity.getString(R.string.phone_control_disabled), notice)) {
                val scroll = compose.onNode(hasScrollAction() and (hasText(text) or hasAnyDescendant(hasText(text))))
                val range = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
                assertTrue("Expected overflowing text: $text", range.maxValue() > 0)
                scroll.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, range.maxValue()) }
                compose.waitForIdle()
                assertEquals(range.maxValue(), range.value(), 1f)
            }
            val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
            val message = compose.onNode(hasText(notice) and hasAnyAncestor(polite), useUnmergedTree = true)
            val layouts = mutableListOf<TextLayoutResult>()
            message.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            val lastLine = layout.lineCount - 1
            assertFalse("Last line ellipsized", layout.isLineEllipsized(lastLine))
            assertEquals("Notice truncated before $reason", notice.length, layout.getLineEnd(lastLine, visibleEnd = true))
            // Semantics can expose even ellipsized text. Check the actual glyphs against the clipped node.
            val node = message.fetchSemanticsNode()
            for (offset in notice.length - reason.length until notice.length) {
                val glyph = layout.getBoundingBox(offset).translate(node.positionInRoot)
                assertEquals("Hidden character at $offset", glyph, glyph.intersect(node.boundsInRoot))
            }
            screenshot("notice-end-${if (landscape) "wide" else "narrow"}-${if (live) "frame" else "waiting"}")
            compose.runOnIdle { current.value = current.value.copy(device = phone) }
            compose.onNodeWithTag("phone_view_only").assertDoesNotExist()
            compose.onNodeWithTag("phone_control_Back").assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("phone_control_text").performScrollTo().assertIsDisplayed().assertIsEnabled()
            compose.onNodeWithTag("phone_control_canvas").assertHeightIsAtLeast(48.dp)
            action(R.string.common_action_fit_to_screen).performTouchInput { click() }
            action(R.string.session_dock_more).performTouchInput { click() }
            compose.onNodeWithText(compose.activity.getString(R.string.session_options_title)).assertIsDisplayed()
        } finally {
            client.close()
            scope.cancel()
        }
    }

    @Test fun panelRequiresEnabledCapabilityAndCurrentUnrestrictedSession() {
        val current = mutableStateOf(state())
        compose.setContent { MeshCentralMobileTheme { PhoneControlPanel(current.value, Sink()) } }
        compose.onNodeWithTag("phone_control_panel").assertIsDisplayed()
        for (unavailable in listOf(state(phone.copy(remoteInput = PhoneRemoteInput.Unknown)),
            state(phone.copy(remoteInput = PhoneRemoteInput.Disabled)), state(phone.copy(remoteInput = PhoneRemoteInput.Unsupported)),
            state(phone.copy(rights = 256)), state(phone.copy(rights = 264)), state(phone.copy(rights = null)),
            state(phone.copy(agentId = 3)), state().copy(viewOnly = true), state().copy(handshakeComplete = false),
            state().copy(connectionState = ConnectionState.Reconnecting))) {
            compose.runOnIdle { current.value = unavailable }
            compose.onNodeWithTag("phone_control_panel").assertDoesNotExist()
        }
    }

    @Test fun viewOnlyReasonsAreSpecificAndDisappearForEnabledPhoneAndComputer() {
        val current = mutableStateOf(phone.copy(remoteInput = PhoneRemoteInput.Unknown))
        compose.setContent { MeshCentralMobileTheme { PhoneViewOnlyNotice(current.value) } }
        for ((capability, text) in listOf(PhoneRemoteInput.Unknown to R.string.phone_control_unknown,
            PhoneRemoteInput.Disabled to R.string.phone_control_disabled, PhoneRemoteInput.Unsupported to R.string.phone_control_unsupported)) {
            compose.runOnIdle { current.value = phone.copy(remoteInput = capability) }
            compose.onNodeWithText(compose.activity.getString(text)).assertIsDisplayed()
        }
        compose.runOnIdle { current.value = phone.copy(rights = 264) }
        compose.onNodeWithText(compose.activity.getString(R.string.phone_control_no_permission)).assertIsDisplayed()
        compose.runOnIdle { current.value = phone }
        compose.onNodeWithTag("phone_view_only").assertDoesNotExist()
        compose.runOnIdle { current.value = phone.copy(agentId = 3) }
        compose.onNodeWithTag("phone_view_only").assertDoesNotExist()
    }

    @Test fun labelledButtonsSendNavigationAndUnicodeTextAndRevocationClearsDraft() {
        val input = Sink()
        val current = mutableStateOf(state())
        compose.setContent { MeshCentralMobileTheme {
            Box(Modifier.safeDrawingPadding().widthIn(max = 360.dp)) { PhoneControlPanel(current.value, input) }
        } }
        screenshot("phone-control-panel")
        PhoneNavigationKey.entries.forEach { compose.onNodeWithTag("phone_control_${it.name}").performClick() }
        compose.runOnIdle { assertEquals(listOf(27, 36, 120, 121, 122).flatMap { listOf(it to true, it to false) }, input.keys) }
        compose.onNodeWithTag("phone_control_text").performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.phone_control_text_hint)).assertIsDisplayed()
        compose.onNodeWithTag("phone_control_text_field").performTextInput("Привет 😀")
        screenshot("phone-control-text")
        androidx.test.espresso.Espresso.closeSoftKeyboard()
        compose.onNodeWithTag("phone_control_send").performClick()
        compose.runOnIdle { assertEquals(listOf("Привет 😀"), input.texts) }
        compose.onNodeWithTag("phone_control_text").performClick()
        compose.onNodeWithTag("phone_control_text_field").performTextInput("unsent")
        compose.runOnIdle { current.value = state(phone.copy(rights = 256)) }
        compose.onNodeWithTag("phone_control_send").assertDoesNotExist()
        compose.runOnIdle { current.value = state() }
        compose.onNodeWithTag("phone_control_text").performClick()
        compose.onNodeWithTag("phone_control_text_field").assert(hasText("unsent").not())
    }

    @Test fun computerKeepsItsKeyboardPointerAndClipboardDock() {
        compose.setContent { MeshCentralMobileTheme {
            Column { PhoneControlPanel(state(phone.copy(agentId = 3)), Sink())
                SessionDock(state(phone.copy(agentId = 3)), RemoteControlMode.Trackpad, false, false, {}, {}, {}, {}, {}, {}) }
        } }
        compose.onNodeWithTag("phone_control_panel").assertDoesNotExist()
        for (label in listOf(R.string.session_dock_typing, R.string.session_dock_keys, R.string.session_dock_clipboard)) {
            compose.onNodeWithContentDescription(compose.activity.getString(label)).assertIsDisplayed()
        }
    }

    @Test fun twoFingerPinchNeverSendsPointerOrKeys() {
        val input = Sink()
        canvas(input)
        compose.onNodeWithTag("phone_control_canvas").performTouchInput {
            down(0, Offset(center.x - 20, center.y))
            advanceEventTime(80)
            down(1, Offset(center.x + 20, center.y))
            moveTo(0, Offset(center.x - 80, center.y))
            moveTo(1, Offset(center.x + 80, center.y))
            up(0); up(1)
        }
        compose.runOnIdle { assertTrue(input.mouse.isEmpty()); assertTrue(input.keys.isEmpty()) }
    }

    @Test fun directTapHoldAndSwipeSendLeftPointerEvenWhenComputerModeIsTrackpad() {
        val input = Sink()
        canvas(input)
        val node = compose.onNodeWithTag("phone_control_canvas")
        node.performTouchInput { click(center) }
        compose.waitUntil(3000) { input.mouse.count { it == "up" } == 1 }
        node.performTouchInput { longClick(center, durationMillis = 650) }
        compose.waitUntil(4000) { input.mouse.count { it == "up" } == 2 }
        node.performTouchInput { swipe(center, Offset(center.x, center.y / 2), durationMillis = 320) }
        compose.waitUntil(4000) { input.mouse.count { it == "up" } == 3 }
        compose.runOnIdle { assertEquals(3, input.mouse.count { it == "down" }); assertTrue(input.mouse.contains("move")) }
    }

    private fun canvas(input: Sink) {
        val frame = Bitmap.createBitmap(400, 800, Bitmap.Config.ARGB_8888)
        compose.setContent { MeshCentralMobileTheme {
            var zoom by remember { mutableStateOf(1f) }
            var x by remember { mutableStateOf(0f) }; var y by remember { mutableStateOf(0f) }
            SessionCanvas(state().copy(framebuffer = frame, remoteWidth = 400, remoteHeight = 800),
                RemoteControlMode.Trackpad, false, {}, zoom, x, y, { z, px, py -> zoom = z; x = px; y = py }, {},
                inputSink = input, modifier = Modifier.size(200.dp, 400.dp))
        } }
    }

    private fun screenshot(name: String) {
        val directory = File(InstrumentationRegistry.getInstrumentation().targetContext.getExternalFilesDir(null), "phone-control-evidence").apply { mkdirs() }
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private class Sink : NativeRemoteInputSink {
        val keys = CopyOnWriteArrayList<Pair<Int, Boolean>>()
        val texts = CopyOnWriteArrayList<String>()
        val mouse = CopyOnWriteArrayList<String>()
        override fun sendRemoteKey(remoteKeyCode: Int, down: Boolean, extended: Boolean): Boolean { keys += remoteKeyCode to down; return true }
        override fun sendUnicodeText(text: String): Int { texts += text; return text.length * 2 }
        override fun sendMouseButton(x: Int, y: Int, button: MouseButton, down: Boolean): Boolean {
            assertEquals(MouseButton.Left, button); mouse += if (down) "down" else "up"; return true
        }
        override fun sendMouseMove(x: Int, y: Int): Boolean { mouse += "move"; return true }
        override fun sendCtrlAltDel() = error("computer shortcut on phone")
        override fun sendMouseClick(x: Int, y: Int, button: MouseButton) = error("computer click on phone")
        override fun sendMouseDoubleClick(x: Int, y: Int) = error("computer double click on phone")
        override fun sendMouseScroll(x: Int, y: Int, delta: Float) = error("computer scroll on phone")
    }
}
