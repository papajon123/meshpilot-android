package ru.papajon.meshcentralmobile.terminal

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.text.InputType
import android.util.Log
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager
import android.view.KeyEvent
import android.view.KeyCharacterMap
import android.view.InputDevice
import android.webkit.WebView
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.runtime.key
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.ui.unit.dp
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import org.json.JSONTokener
import org.json.JSONObject
import org.json.JSONArray
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TestName
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.mesh.session.*
import ru.papajon.meshcentralmobile.ui.screens.TerminalScreen
import ru.papajon.meshcentralmobile.ui.theme.MeshCentralMobileTheme
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

/** Real bundled WebView, with a synthetic in-memory relay. No live server or account. */
class TerminalRendererTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    @get:Rule val testName = TestName()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var relay = FakeRelay()
    private lateinit var controller: TerminalController
    private lateinit var renderer: TerminalWebRenderer
    private var providerMajor: Int? = null
    private lateinit var providerReport: JSONObject
    private var capturedEditorType = InputType.TYPE_NULL
    private var capturedConnectionClass: String? = null
    private var capturedSelectionKnown = false
    private var capturedSelectionStart = -1
    private var capturedSelectionEnd = -1
    private var capturedConnectionIdentity: Int? = null
    private var reportedDomEvents = 0

    @Before fun recordRealWebViewProvider() {
        val provider = runCatching { WebView.getCurrentWebViewPackage() }.getOrNull()
        providerMajor = provider?.versionName?.let { version ->
            Regex("^(\\d+)(?:\\.|$)").find(version)?.groupValues?.get(1)?.toIntOrNull()
        }
        // Chromium 80 is only the syntax floor for ?. and ??. We have not certified version 80
        // itself; every provider at/above this floor still has to pass the unchanged happy tests.
        providerReport = JSONObject().put("test", testName.methodName).put("androidApi", Build.VERSION.SDK_INT)
            .put("providerPackage", provider?.packageName ?: JSONObject.NULL)
            .put("providerVersion", provider?.versionName ?: JSONObject.NULL)
            .put("providerMajor", providerMajor ?: JSONObject.NULL)
            .put("syntaxMinimumMajor", 80).put("version80Certified", false)
            .put("keyboardFixture", keyboardFixtureState())
        recordProviderDecision("detected")
    }

    private fun recordProviderDecision(decision: String, elapsedMillis: Long? = null) {
        providerReport.put("decision", decision)
        elapsedMillis?.let { providerReport.put("elapsedMillis", it) }
        // Only public system-package/version metadata: no terminal data, URL, account or credential.
        File(compose.activity.cacheDir, "terminal-webview-${testName.methodName}.json")
            .writeText(providerReport.toString(2))
        if (decision != "ime_evidence_recorded") {
            val summary = JSONObject(providerReport.toString()).apply { remove("imeChecks") }
            Log.i("TerminalWebViewTest", summary.toString())
        }
    }

    private fun requireHappyPathProvider() {
        val knownLegacySyntax = providerMajor?.let { it < 80 } == true
        val skip = Build.VERSION.SDK_INT < 35 && knownLegacySyntax
        recordProviderDecision(if (skip) "skip_known_legacy_syntax_on_older_android" else "run_required_happy_path")
        Assume.assumeFalse(
            "Real WebView ${providerReport.optString("providerPackage")} ${providerReport.optString("providerVersion")} " +
                "is below Chromium 80 syntax support on API ${Build.VERSION.SDK_INT}; covered by legacy error-path test",
            skip,
        )
        // Unknown/null versions and API >= 35 never qualify for this skip.
    }

    @After fun cleanup() {
        compose.runOnIdle { if (::controller.isInitialized) controller.close(); scope.cancel() }
    }

    private fun setup(connectionFactory: (() -> RelayConnection?)? = null) {
        requireHappyPathProvider()
        compose.runOnIdle {
            controller = TerminalController(relay, scope, connectionFactory = connectionFactory)
            renderer = requireNotNull(controller.renderer(compose.activity))
            controller.connect()
        }
        compose.setContent { AndroidView(factory = renderer::createHost, onRelease = renderer::releaseHost, modifier = Modifier.fillMaxSize()) }
        awaitTerminalPage()
    }

    private fun awaitTerminalPage() {
        compose.waitUntil(15000) {
            var loaded = false
            compose.runOnUiThread {
                loaded = renderer.view.url == "https://terminal.meshcentral.invalid/index.html" && renderer.view.progress == 100
            }
            // A JS evaluation submitted during the initial navigation can be discarded.
            // Keep the existing readiness deadline, but first wait for the real page load.
            loaded && evaluate("typeof window.meshTerminal") == "object"
        }
    }

    private fun evaluate(script: String): String {
        var result = ""
        val done = CountDownLatch(1)
        compose.runOnUiThread { renderer.view.evaluateJavascript(script) {
            result = runCatching { JSONTokener(it).nextValue().toString() }.getOrDefault("")
            done.countDown()
        } }
        assertTrue("JavaScript callback completed", done.await(5, TimeUnit.SECONDS))
        return result
    }

    private fun installImeEventProbe() {
        evaluate("""
            window.terminalTestImeEvents=[];
            ['focusin','focusout','beforeinput','input','compositionstart','compositionupdate','compositionend','keydown','keypress','keyup'].forEach(type =>
              document.addEventListener(type, event => {
                if(window.terminalTestImeEvents.length<40) window.terminalTestImeEvents.push({
                  type:event.type,at:Math.round(performance.now()),inputType:event.inputType,
                  dataLength:event.data?.length,composing:event.isComposing,keyCode:event.keyCode,
                  code:event.code,shift:event.shiftKey,ctrl:event.ctrlKey,alt:event.altKey,
                  targetIsTextarea:event.target?.tagName==='TEXTAREA'});
              },true)); true
        """.trimIndent())
    }

    private fun nativeImeState(): JSONObject {
        lateinit var result: JSONObject
        compose.runOnIdle {
            val view = renderer.view
            val imm = compose.activity.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
            result = JSONObject().put("attached", view.isAttachedToWindow).put("nativeFocus", view.hasFocus())
                .put("viewHeight", view.height).put("rootHeight", view.rootView.height)
                .put("imeHeight", ViewCompat.getRootWindowInsets(view)?.getInsets(WindowInsetsCompat.Type.ime())?.bottom)
                .put("windowFocus", view.hasWindowFocus()).put("activityFocusMatches", compose.activity.currentFocus === view)
                .put("nativeTextEditor", view.onCheckIsTextEditor()).put("immActiveForView", imm.isActive(view))
                .put("imeVisible", ViewCompat.getRootWindowInsets(view)?.isVisible(WindowInsetsCompat.Type.ime()) == true)
                .put("layoutPending", view.isLayoutRequested || view.rootView.isLayoutRequested)
                .put("controllerReady", controller.state.value.ready)
                .put("capturedEditorType", capturedEditorType).put("capturedSelectionKnown", capturedSelectionKnown)
                .put("capturedSelectionStart", capturedSelectionStart).put("capturedSelectionEnd", capturedSelectionEnd)
                .put("capturedConnectionIdentity", capturedConnectionIdentity ?: JSONObject.NULL)
                .put("capturedConnectionClass", capturedConnectionClass ?: JSONObject.NULL)
                .put("keyboardFixture", keyboardFixtureState())
        }
        return result
    }

    private fun keyboardFixtureState(): JSONObject {
        val configuration = compose.activity.resources.configuration
        val keyboards = JSONArray()
        InputDevice.getDeviceIds().forEach { id ->
            val device = InputDevice.getDevice(id)
            if (device != null && device.supportsSource(InputDevice.SOURCE_KEYBOARD)) {
                // Do not record device names, descriptors or Bluetooth addresses.
                keyboards.put(JSONObject().put("id", id).put("sources", device.sources)
                    .put("keyboardType", device.keyboardType).put("isVirtual", device.isVirtual))
            }
        }
        return JSONObject().put("keyboard", configuration.keyboard).put("keyboardHidden", configuration.keyboardHidden)
            .put("hardKeyboardHidden", configuration.hardKeyboardHidden).put("keyboardDevices", keyboards)
    }

    private fun recordImeEvidence(stage: String, logFailure: Boolean = false) {
        val native = nativeImeState()
        native.put("stage", stage).put("uptimeMillis", SystemClock.uptimeMillis())
        native.put("dom", JSONObject(evaluate("""
            (() => {const field=document.activeElement.tagName==='TEXTAREA'?document.activeElement:document.querySelector('.xterm-helper-textarea');
              const rect=field?.getBoundingClientRect();const style=field?getComputedStyle(field):null;
              return JSON.stringify({focused:document.hasFocus(),activeIsTextarea:document.activeElement.tagName==='TEXTAREA',
                disabled:document.activeElement.disabled===true,readOnly:document.activeElement.readOnly===true,
                textareaLength:field?.value.length,selectionStart:field?.selectionStart,selectionEnd:field?.selectionEnd,
                selectionDirection:field?.selectionDirection,caretRect:rect?{x:rect.x,y:rect.y,width:rect.width,height:rect.height}:null,
                opacity:style?.opacity,visibility:style?.visibility,display:style?.display,
                events:window.terminalTestImeEvents||[]});})()
        """.trimIndent())))
        val received = relay.binary.flatMap { it.toList() }.toByteArray()
        native.put("receivedFrames", relay.binary.size).put("receivedBytes", received.size)
            .put("suffixIsLowerA", received.lastOrNull() == 'a'.code.toByte())
            .put("suffixIsUpperA", received.lastOrNull() == 'A'.code.toByte())
            .put("exactExpectedLowercaseFixture", received.contentEquals("中文a".toByteArray(Charsets.UTF_8)))
        val checks = providerReport.optJSONArray("imeChecks") ?: JSONArray().also { providerReport.put("imeChecks", it) }
        checks.put(native)
        recordProviderDecision("ime_evidence_recorded")
        if (!logFailure) return
        // AGP can uninstall the app after the suite. Keep the same safe evidence in archived
        // per-test logcat; separate event records avoid Android's per-log-entry size truncation.
        val summary = JSONObject(native.toString())
        val dom = summary.getJSONObject("dom")
        val events = dom.getJSONArray("events")
        dom.remove("events")
        summary.put("test", testName.methodName).put("eventCount", events.length())
        Log.i("TerminalImeEvidence", summary.toString())
        while (reportedDomEvents < events.length()) {
            val index = reportedDomEvents++
            val event = JSONObject(events.getJSONObject(index).toString()).put("test", testName.methodName)
                .put("stage", stage).put("eventIndex", index)
            Log.i("TerminalImeEvent", event.toString())
        }
    }

    /** Waits for Android's native editor/served view, not just Chromium's earlier DOM focus event. */
    private fun readyInputConnection(stage: String, requestFocus: Boolean = true): InputConnection {
        var ready: InputConnection? = null
        if (requestFocus) compose.runOnIdle { renderer.focus() } // One focus request; no input or keyboard retry.
        try {
            compose.waitUntil(5000) {
                if (evaluate("document.hasFocus() && document.activeElement.tagName==='TEXTAREA' && !document.activeElement.disabled && !document.activeElement.readOnly") != "true") {
                    false
                } else {
                    val snapshot = nativeImeState()
                    val nativeReady = snapshot.getBoolean("attached") && snapshot.getBoolean("nativeFocus") &&
                        snapshot.getBoolean("windowFocus") && snapshot.getBoolean("nativeTextEditor") &&
                        snapshot.getBoolean("immActiveForView") && snapshot.getBoolean("imeVisible") &&
                        !snapshot.getBoolean("layoutPending") && snapshot.getBoolean("controllerReady")
                    if (nativeReady) compose.runOnIdle {
                        val editor = EditorInfo()
                        val connection = renderer.view.onCreateInputConnection(editor)
                        capturedEditorType = editor.inputType
                        capturedSelectionKnown = editor.initialSelStart >= 0 && editor.initialSelEnd >= 0
                        capturedSelectionStart = editor.initialSelStart
                        capturedSelectionEnd = editor.initialSelEnd
                        capturedConnectionClass = connection?.javaClass?.simpleName
                        capturedConnectionIdentity = connection?.let { System.identityHashCode(it) }
                        if (connection != null && (editor.inputType and InputType.TYPE_MASK_CLASS) == InputType.TYPE_CLASS_TEXT && capturedSelectionKnown) {
                            ready = connection
                        }
                    }
                    ready != null
                }
            }
        } catch (failure: Throwable) {
            recordImeEvidence("$stage-readiness-failed", logFailure = true)
            throw failure
        }
        recordImeEvidence("$stage-input-connection-ready")
        assertEquals("The native editor must be paint-transparent and must not intercept terminal touches", "true", evaluate("""
            (() => {const s=getComputedStyle(document.querySelector('.xterm-helper-textarea'));
              return s.opacity==='1' && s.pointerEvents==='none' && s.outlineStyle==='none' &&
                [s.color,s.backgroundColor,s.caretColor].every(color=>color==='rgba(0, 0, 0, 0)');})()
        """.trimIndent()))
        return requireNotNull(ready)
    }

    @Test fun ansiUtf8SelectionAndOscClipboardIsolation() {
        setup()
        val clipboard = compose.activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        compose.runOnIdle { clipboard.setPrimaryClip(ClipData.newPlainText("test", "unchanged")) }
        val stream = "abc\r\u001b[2KZ你好\u001b]52;c;Y2hhbmdlZA==\u0007".toByteArray(Charsets.UTF_8)
        stream.forEach { relay.frames.trySend(RelayFrame.Binary(byteArrayOf(it))) }
        compose.waitUntil(10000) {
            evaluate("window.meshTerminal.selectAll();window.meshTerminal.selection().trim()") == "Z你好"
        }
        compose.runOnIdle {
            assertEquals("unchanged", clipboard.primaryClip?.getItemAt(0)?.text?.toString())
            renderer.copySelection("test")
        }
        compose.waitUntil(5000) { clipboard.primaryClip?.getItemAt(0)?.text?.toString()?.trim() == "Z你好" }
        assertTrue(relay.texts.any { it.contains("termsize") })
    }

    @Test fun favoriteDialogResizeKeepsPromptAndEchoOnTheSameLineWithoutEnter() {
        requireHappyPathProvider()
        var height by mutableStateOf(400.dp)
        compose.runOnIdle {
            controller = TerminalController(relay, scope)
            renderer = requireNotNull(controller.renderer(compose.activity))
            controller.connect()
        }
        compose.setContent { AndroidView(factory = renderer::createHost, onRelease = renderer::releaseHost,
            modifier = Modifier.fillMaxWidth().height(height)) }
        compose.waitUntil(15000) { evaluate("typeof window.meshTerminal") == "object" }
        relay.frames.trySend(RelayFrame.Binary("\u001b[10;1Hbench$ ".toByteArray()))
        compose.waitUntil(5000) { evaluate("window.meshTerminal.selectAll();window.meshTerminal.selection().trim()") == "bench$" }
        val sizes = relay.texts.size
        compose.runOnIdle { renderer.inputDialog(true) }
        evaluate("true")
        compose.runOnIdle { height = 100.dp }
        compose.waitForIdle()
        evaluate("new Promise(resolve=>requestAnimationFrame(()=>requestAnimationFrame(resolve)))")
        Thread.sleep(300) // Let ResizeObserver deliver the synthetic dialog IME size.
        assertEquals("The dialog IME must not resize the remote grid", sizes, relay.texts.size)
        compose.runOnIdle { assertTrue(controller.insertFavorite("echo fixture")); height = 400.dp }
        compose.waitForIdle()
        compose.runOnIdle { renderer.inputDialog(false) }
        Thread.sleep(400)
        // Windows console redraws at its remembered absolute cursor. It must still align with
        // the prompt after a short dialog viewport, not appear on a separate line below it.
        relay.frames.trySend(RelayFrame.Binary("\u001b[10;8Hecho fixture".toByteArray()))
        compose.waitUntil(5000) { evaluate("window.meshTerminal.selectAll();window.meshTerminal.selection().trim()") == "bench$ echo fixture" }
        assertEquals("echo fixture", relay.binary.flatMap { it.toList() }.toByteArray().toString(Charsets.UTF_8))
        assertEquals(sizes, relay.texts.size)
        compose.runOnIdle { renderer.key("\r") }
        compose.waitUntil(5000) { relay.binary.sumOf { it.size } == "echo fixture\r".length }
        assertEquals("echo fixture\r", relay.binary.flatMap { it.toList() }.toByteArray().toString(Charsets.UTF_8))
        compose.runOnIdle { height = 300.dp }
        compose.waitUntil(5000) { relay.texts.size > sizes }
        assertEquals("Resizing must resume after the dialog; input must not be replayed", "echo fixture\r",
            relay.binary.flatMap { it.toList() }.toByteArray().toString(Charsets.UTF_8))
    }

    @Test fun extraKeysSendOnceToDisplayedTerminalAndKeepControlAndFocus() {
        requireHappyPathProvider()
        compose.runOnIdle {
            controller = TerminalController(relay, scope)
            renderer = requireNotNull(controller.renderer(compose.activity))
        }
        compose.setContent { MeshCentralMobileTheme { TerminalScreen(controller, onBack = {}) } }
        awaitTerminalPage()
        fun button(id: Int) = compose.onNodeWithText(compose.activity.getString(id))
        fun more() = compose.onNodeWithContentDescription(compose.activity.getString(R.string.terminal_extra_keys))
        val expected = mutableListOf<String>()
        fun sent(sequence: String) {
            expected.add(sequence)
            compose.waitUntil(5000) { relay.binary.size >= expected.size }
            assertEquals(expected, relay.binary.map { it.decodeToString() })
        }
        button(R.string.terminal_ctrl).performScrollTo().performClick()
        val keys = listOf("Home", "End", compose.activity.getString(R.string.terminal_page_up),
            compose.activity.getString(R.string.terminal_page_down), "Delete") + (1..12).map { "F$it" }
        val codes = listOf("[H", "[F", "[5~", "[6~", "[3~", "OP", "OQ", "OR", "OS",
            "[15~", "[17~", "[18~", "[19~", "[20~", "[21~", "[23~", "[24~")
        for ((key, code) in keys.zip(codes)) {
            more().performScrollTo().assertIsDisplayed().performClick()
            compose.onNodeWithContentDescription(key).performScrollTo().assertIsDisplayed().performClick()
            sent("\u001b$code")
        }
        compose.waitUntil(5000) { evaluate("document.activeElement.tagName") == "TEXTAREA" }
        compose.runOnIdle { renderer.key("c") }
        sent("\u0003")
        button(R.string.terminal_ctrl).performScrollTo().performClick()
        compose.runOnIdle { renderer.key("c") }
        sent("c")
        relay.frames.trySend(RelayFrame.Binary("\u001b[?1hREADY".toByteArray()))
        compose.waitUntil(5000) { evaluate("window.meshTerminal.selectAll();window.meshTerminal.selection()").contains("READY") }
        more().performScrollTo().performClick()
        compose.onNodeWithContentDescription("Home").performClick()
        sent("\u001bOH")
        more().performClick()
        button(R.string.terminal_cancel).performScrollTo().performClick()
        compose.runOnIdle { relay.close() }
        more().assertIsNotEnabled()
        assertEquals(expected, relay.binary.map { it.decodeToString() })
    }

    @Test fun actualInputConnectionCommitsCjkOnceAndDisconnectBlocksKeys() {
        setup()
        installImeEventProbe()
        val input = readyInputConnection("direct-commit")
        compose.runOnIdle {
            assertNotNull("WebView exposes the terminal IME input connection", input)
            assertTrue(input.commitText("你好", 1))
        }
        try { compose.waitUntil(5000) { relay.binary.isNotEmpty() } }
        catch (failure: Throwable) { recordImeEvidence("direct-commit-failed", logFailure = true); throw failure }
        recordImeEvidence("after-direct-commit")
        compose.runOnIdle {
            assertEquals("你好", relay.binary.flatMap { it.toList() }.toByteArray().toString(Charsets.UTF_8))
            renderer.setControl(true)
            renderer.key("c")
        }
        compose.waitUntil(5000) { relay.binary.any { it.contentEquals(byteArrayOf(3)) } }
        val count = relay.binary.size
        compose.runOnIdle { relay.close(); renderer.key("\r") }
        evaluate("true") // barrier after the key script
        compose.runOnIdle { assertEquals(count, relay.binary.size) }
    }

    @Test fun directImeInputEventsAreSingleAcrossSentinelTaskOrdering() {
        setup()
        installImeEventProbe()
        readyInputConnection("sentinel-ordering")
        // A controlled DOM regression complements the real InputConnection test above. Android's
        // native dispatch cannot deterministically force a JS timer between keydown229 and input.
        // Both orderings must work, including a repeated identical character and native deletion.
        fun dispatch(before: String, after: String, data: String?, sentinel: Boolean, drainBeforeInput: Boolean) {
            val dataJson = data?.let(JSONObject::quote) ?: "null"
            evaluate("""
                (() => {
                  window.terminalTestSequenceDone=false;
                  const field=document.querySelector('.xterm-helper-textarea');
                  field.value=${JSONObject.quote(before)};
                  const key=type=>field.dispatchEvent(new KeyboardEvent(type,
                    {key:'Process',keyCode:229,which:229,bubbles:true}));
                  if ($sentinel) key('keydown');
                  const insert=()=>{
                    const options={bubbles:true,inputType:${JSONObject.quote(if (data == null) "deleteContentBackward" else "insertText")},data:$dataJson};
                    field.dispatchEvent(new InputEvent('beforeinput',options));
                    field.value=${JSONObject.quote(after)};
                    field.dispatchEvent(new InputEvent('input',options));
                    if ($sentinel) key('keyup');
                    setTimeout(()=>setTimeout(()=>window.terminalTestSequenceDone=true,0),0);
                  };
                  if ($drainBeforeInput) setTimeout(insert,0); else insert();
                  return true;
                })()
            """.trimIndent())
            compose.waitUntil(5000) { evaluate("window.terminalTestSequenceDone") == "true" }
        }
        var expected = ""
        listOf(Triple("无", false, false), Triple("早", true, true), Triple("晚", true, false),
            Triple("晚", true, true)).forEach { (text, sentinel, drain) ->
            dispatch("", text, text, sentinel, drain)
            expected += text
            compose.waitUntil(5000) { relay.binary.sumOf { it.size } >= expected.toByteArray(Charsets.UTF_8).size }
            compose.runOnIdle {
                assertEquals("One insert per input event, sentinel=$sentinel timerBeforeInput=$drain", expected,
                    relay.binary.flatMap { it.toList() }.toByteArray().toString(Charsets.UTF_8))
            }
        }
        dispatch("xy", "x", null, sentinel = true, drainBeforeInput = true)
        expected += '\u007f'
        compose.waitUntil(5000) { relay.binary.sumOf { it.size } >= expected.toByteArray(Charsets.UTF_8).size }
        compose.runOnIdle {
            assertEquals(expected, relay.binary.flatMap { it.toList() }.toByteArray().toString(Charsets.UTF_8))
        }
    }

    private fun commitAndVerifyCjkComposition(input: InputConnection) {
        compose.runOnIdle {
            assertTrue(input.setComposingText("中", 1))
            assertTrue(input.setComposingText("中文", 1))
            assertTrue(input.commitText("中文", 1))
        }
        compose.waitUntil(5000) { relay.binary.isNotEmpty() }
        evaluate("true")
        compose.runOnIdle {
            assertEquals("中文", relay.binary.flatMap { it.toList() }.toByteArray().toString(Charsets.UTF_8))
        }
    }

    private fun verifySingleKeyAfterComposition(stage: String) {
        try { compose.waitUntil(5000) { relay.binary.flatMap { it.toList() }.toByteArray().toString(Charsets.UTF_8).endsWith("a") } }
        catch (failure: Throwable) { recordImeEvidence("$stage-failed", logFailure = true); throw failure }
        recordImeEvidence(stage)
        evaluate("true")
        compose.runOnIdle {
            assertEquals("中文a", relay.binary.flatMap { it.toList() }.toByteArray().toString(Charsets.UTF_8))
        }
    }

    @Test fun compositionAndImeKeyEventStaySingleWithAccessibleOutputEnabled() {
        setup()
        installImeEventProbe()
        val input = readyInputConnection("composition")
        assertEquals("true", evaluate("document.querySelector('.xterm-accessibility') !== null"))
        commitAndVerifyCjkComposition(input)
        val flags = KeyEvent.FLAG_SOFT_KEYBOARD
        providerReport.put("injection", JSONObject().put("api", "InputConnection.sendKeyEvent")
            .put("deviceId", KeyCharacterMap.VIRTUAL_KEYBOARD).put("source", InputDevice.SOURCE_KEYBOARD)
            .put("keyCode", KeyEvent.KEYCODE_A).put("metaState", 0).put("flags", flags).put("pairCount", 1)
            .put("physicalKeyboardVerified", false))
        recordProviderDecision("run_ime_key_event_acceptance")
        recordImeEvidence("before-single-ime-key-a")
        // This is the documented IME -> connected editor key-event API, not hardware injection.
        // The ordinary text path is covered by commitText above. No JS or direct View dispatch.
        compose.runOnIdle {
            val downTime = SystemClock.uptimeMillis()
            val down = KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A,
                0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD)
            val up = KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A,
                0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, flags, InputDevice.SOURCE_KEYBOARD)
            providerReport.getJSONObject("injection").put("downUnicodeChar", down.unicodeChar).put("upUnicodeChar", up.unicodeChar)
                .put("downTime", downTime).put("downAction", down.action).put("upAction", up.action)
            Log.i("TerminalImeKey", providerReport.getJSONObject("injection").toString())
            assertTrue(input.sendKeyEvent(down))
            assertTrue(input.sendKeyEvent(up))
        }
        verifySingleKeyAfterComposition("after-single-ime-key-a")
    }

    @Test fun systemKeyEventsReachTerminalAfterComposition() {
        setup()
        installImeEventProbe()
        val input = readyInputConnection("system-key")
        commitAndVerifyCjkComposition(input)
        providerReport.put("injection", JSONObject().put("api", "Instrumentation.sendKeyDownUpSync")
            .put("deviceId", KeyCharacterMap.VIRTUAL_KEYBOARD).put("source", InputDevice.SOURCE_KEYBOARD)
            .put("keyCode", KeyEvent.KEYCODE_A).put("metaState", 0).put("pairCount", 1)
            .put("physicalKeyboardVerified", false))
        recordProviderDecision("run_system_key_event_acceptance")
        recordImeEvidence("before-single-virtual-system-key-a")
        // AOSP InputDispatcher replaces normal injected device IDs with VIRTUAL_KEYBOARD_ID.
        // This verifies the synthetic system route, not a physical Bluetooth keyboard.
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(KeyEvent.KEYCODE_A)
        verifySingleKeyAfterComposition("after-single-virtual-system-key-a")
    }

    @Test fun multilineCompositionAndFollowingPlainInputArriveOnce() {
        setup()
        val editor = readyInputConnection("multiline-composition")
        installImeEventProbe()
        // Keep the keyboard from reacting to the temporary composing range between IME calls.
        editor.onEditorThread {
            assertTrue(beginBatchEdit())
            try {
                assertTrue(setComposingText("n", 1))
                assertTrue(commitText("a\nb", 1))
                assertTrue(commitText("z", 1))
            } finally {
                endBatchEdit()
            }
        }
        compose.waitUntil(5000) {
            evaluate("terminalTestImeEvents.some(e => e.type === 'input' && e.inputType === 'insertText')") == "true"
        }
        val order = evaluate("terminalTestImeEvents.map(e => e.type + (e.dataLength ?? '-')).join(',')")
        Log.i("TerminalImeEvent", "Multiline commit, events=$order")
        compose.runOnIdle {
            assertEquals(order, listOf(0x61, 0x0a, 0x62, 0x7a), relay.inputBytes())
        }
    }

    @Test fun bundledXtermKeepsEditingAfterArrowAndIgnoresAnUnrelatedEnd() {
        setup()
        readyInputConnection("continued-composition")
        // Force both event orderings on the bundled xterm, including its deferred reads.
        // Native IMEs do not provide a way to dispatch an arbitrary compositionend payload.
        assertEquals("true", evaluate("""
            (() => {
              const field = document.activeElement;
              const signal = (type, data) => field.dispatchEvent(new CompositionEvent(type, {data, bubbles:true}));
              const edit = data => {
                signal('compositionupdate', data);
                field.value = data;
                field.dispatchEvent(new InputEvent('input',
                  {inputType:'insertCompositionText', data, isComposing:true, bubbles:true}));
              };
              signal('compositionstart', '');
              edit('n');
              for (const type of ['keydown', 'keyup']) field.dispatchEvent(new KeyboardEvent(type,
                {key:'ArrowLeft', code:'ArrowLeft', keyCode:37, isComposing:true, bubbles:true}));
              edit('你');
              signal('compositionend', '你');
              signal('compositionstart', '');
              edit('旧');
              meshTerminal.resetHostInput();
              meshTerminal.focus();
              signal('compositionstart', '');
              edit('新');
              signal('compositionend', '旧');
              edit('新稿');
              signal('compositionend', '新稿');
              setTimeout(() => window.terminalTestSequenceDone = true, 0);
              return true;
            })()
        """.trimIndent()))
        val expected = "n\u001b[D你新稿".toByteArray().map { it.toInt() and 0xff }
        compose.waitUntil(5000) { evaluate("window.terminalTestSequenceDone") == "true" && relay.inputBytes().size >= expected.size }
        compose.runOnIdle { assertEquals(expected, relay.inputBytes()) }
    }

    @Test fun finishingOldInputConnectionAfterNewDraftCannotReplayOldText() {
        val fresh = FakeRelay()
        setup { fresh }
        relay.startShell("history-old")
        val old = readyInputConnection("before-late-finish")
        installImeEventProbe()
        old.onEditorThread { assertTrue(beginBatchEdit()) }
        try {
            old.onEditorThread { assertTrue(setComposingText("旧", 1)) }
            compose.waitUntil(5000) { evaluate("document.activeElement.value") == "旧" }
            assertEquals("false", evaluate("terminalTestImeEvents.some(e => e.type === 'compositionend')"))
            compose.runOnIdle {
                controller.disconnect()
                assertTrue(controller.reconnect("fresh shell"))
            }
            fresh.startShell("history-new")
            compose.waitUntil(10000) { controller.state.value.ready && evaluate("meshTerminal.sessionSerial") == "1" }
        } finally {
            old.onEditorThread { endBatchEdit() }
        }
        val current = readyInputConnection("after-late-finish-reconnect")
        current.onEditorThread { assertTrue(beginBatchEdit()) }
        try {
            current.onEditorThread { assertTrue(setComposingText("新稿", 1)) }
            compose.waitUntil(5000) { evaluate("document.activeElement.value") == "新稿" }
            // WebView may reuse the connection or reject a stale handle. In either
            // case only the new draft may be finished, exactly once.
            old.onEditorThread { finishComposingText() }
            current.onEditorThread { assertTrue(finishComposingText()) }
        } finally {
            current.onEditorThread { endBatchEdit() }
        }
        compose.waitUntil(5000) { fresh.inputBytes().isNotEmpty() }
        val order = evaluate("terminalTestImeEvents.map(e => e.type + (e.dataLength ?? '')).join(',')")
        Log.i("TerminalImeEvent", "Late finish, same connection=${old === current}, events=$order")
        compose.runOnIdle {
            assertEquals(order, emptyList<Int>(), relay.inputBytes())
            assertEquals(order, "新稿".toByteArray().map { it.toInt() and 0xff }, fresh.inputBytes())
        }
    }

    @Test fun agentDiscardsUnfinishedCompositionOnReconnect() =
        checkCompositionReconnect(RelayProtocol.AgentTerminal)

    @Test fun sshDiscardsUnfinishedCompositionOnReconnect() =
        checkCompositionReconnect(RelayProtocol.SshTerminal)

    @Test fun agentKeepsCommittedCompositionOnlyOnOldRelay() =
        checkCompositionReconnect(RelayProtocol.AgentTerminal, commitBeforeDisconnect = true)

    @Test fun sshKeepsCommittedCompositionOnlyOnOldRelay() =
        checkCompositionReconnect(RelayProtocol.SshTerminal, commitBeforeDisconnect = true)

    // WebView can serve the editor on a dedicated IME thread. Run the batch there, leaving
    // the UI thread free to process WebView callbacks (including endBatchEdit's state query).
    private fun InputConnection.onEditorThread(action: InputConnection.() -> Unit) {
        val task = FutureTask<Unit> { action() }
        assertTrue((handler ?: renderer.view.handler).post(task))
        task.get(5, TimeUnit.SECONDS)
    }

    private fun checkCompositionReconnect(protocol: RelayProtocol, commitBeforeDisconnect: Boolean = false) {
        relay = FakeRelay(protocol)
        val fresh = FakeRelay(protocol)
        setup { fresh }
        relay.startShell("history-old")
        compose.waitUntil(5000) { controller.state.value.ready }
        val oldEditor = readyInputConnection("before-disconnect")
        installImeEventProbe()
        // Observe the actual disable boundary. A snapshot before runOnIdle alone leaves a
        // window in which the keyboard can finish the composition while the relay is live.
        evaluate("""
            (() => {
              const disable = meshTerminal.enable;
              meshTerminal.enable = (enabled, epoch) => {
                if (!enabled) {
                  meshTerminal.enable = disable;
                  terminalTestImeEvents.push({type:'disable',targetIsTextarea:document.activeElement.tagName==='TEXTAREA'});
                }
                disable(enabled, epoch);
              };
            })()
        """.trimIndent())
        val expectedOld = if (commitBeforeDisconnect) "中".toByteArray().map { it.toInt() and 0xff } else emptyList()
        // The test acts as an IME alongside the visible system keyboard. Keep selection
        // updates private to this edit until disconnect so the keyboard cannot react to
        // an unfamiliar composing range by finishing it. DOM events still run normally.
        oldEditor.onEditorThread { assertTrue(beginBatchEdit()) }
        try {
            oldEditor.onEditorThread { assertTrue(setComposingText("中", 1)) }
            compose.waitUntil(5000) {
                evaluate("document.activeElement.value.endsWith('中') && terminalTestImeEvents.some(e => e.type === 'compositionstart')") == "true"
            }
            assertEquals("false", evaluate("terminalTestImeEvents.some(e => e.type === 'compositionend')"))
            if (commitBeforeDisconnect) {
                oldEditor.onEditorThread { assertTrue(finishComposingText()) }
                compose.waitUntil(5000) { relay.inputBytes().isNotEmpty() }
            }
            // In the unfinished cases neither commitText nor finishComposingText is called.
            compose.runOnIdle {
                assertEquals(expectedOld, relay.inputBytes())
                controller.disconnect()
                assertTrue(controller.reconnect("fresh shell"))
            }
            fresh.startShell("history-new")
            compose.waitUntil(10000) { controller.state.value.ready && evaluate("window.meshTerminal.sessionSerial") == "1" }
            val order = evaluate("terminalTestImeEvents.map(e => e.type).join(',')")
            Log.i("TerminalImeEvent", "${testName.methodName}: $order")
            assertEquals(order, "true", evaluate("""
                (() => {
                  const events = terminalTestImeEvents;
                  const boundary = events.findIndex(e => e.type === 'disable');
                  return boundary > 0 && events[boundary].targetIsTextarea &&
                    events.slice(0,boundary).some(e => e.type === 'input' && e.composing) &&
                    events.slice(0,boundary).some(e => e.type === 'compositionend') === $commitBeforeDisconnect &&
                    events.findIndex(e => e.type === 'focusout') > boundary;
                })()
            """.trimIndent()))
        } finally {
            oldEditor.onEditorThread { endBatchEdit() }
        }
        val editor = readyInputConnection("after-disconnect")
        assertEquals("", evaluate("document.activeElement.value"))
        compose.runOnIdle {
            assertTrue(editor.commitText("c", 1))
            assertTrue(editor.commitText("d", 1))
        }
        compose.waitUntil(5000) { fresh.inputBytes().size >= 2 }
        assertEquals(listOf(0x63, 0x64), fresh.inputBytes())

        // A new composition must still commit exactly once, on both transports.
        compose.runOnIdle {
            assertTrue(editor.setComposingText("中", 1))
            assertTrue(editor.commitText("中文", 1))
        }
        val expected = "cd中文".toByteArray().map { it.toInt() and 0xff }
        compose.waitUntil(5000) { fresh.inputBytes().size >= expected.size }
        evaluate("true")
        compose.runOnIdle {
            assertEquals(expectedOld, relay.inputBytes())
            assertEquals(expected, fresh.inputBytes())
        }
    }

    @Test fun agentControlFollowsTheVisibleTerminal() = checkControlTransitions(RelayProtocol.AgentTerminal)

    @Test fun sshControlFollowsTheVisibleTerminal() = checkControlTransitions(RelayProtocol.SshTerminal)

    private fun checkControlTransitions(protocol: RelayProtocol) {
        requireHappyPathProvider()
        relay = FakeRelay(protocol)
        val other = FakeRelay(protocol)
        val fresh = FakeRelay(protocol)
        val tabB = TerminalController(other, scope)
        controller = TerminalController(relay, scope, connectionFactory = { fresh })
        var visible by mutableStateOf<TerminalController?>(controller)
        fun showScreen() = compose.activityRule.scenario.onActivity { activity ->
            activity.enableEdgeToEdge()
            @Suppress("DEPRECATION") // Match MainActivity in the manifest.
            activity.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            activity.setContent {
                MeshCentralMobileTheme {
                    visible?.let { tab ->
                        key(tab) { TerminalScreen(tab, onBack = { visible = null }, modifier = Modifier.safeDrawingPadding()) }
                    }
                }
            }
        }
        fun button(id: Int) = compose.onNodeWithText(compose.activity.getString(id))
        fun ctrl() = button(R.string.terminal_ctrl)
        fun arm() {
            ctrl().assertIsNotSelected().performScrollTo().performClick().assertIsSelected()
            compose.waitUntil(5000) { evaluate("document.activeElement.tagName") == "TEXTAREA" }
        }
        fun checkInput(stage: String, target: FakeRelay, expected: List<Int>) {
            // Semantics clicks can otherwise run before the rotated window can accept touches.
            compose.waitUntil(5000) { compose.runOnUiThread { renderer.view.isShown && renderer.view.hasWindowFocus() } }
            ctrl().assertIsNotSelected()
            button(R.string.terminal_keyboard).performScrollTo().performClick()
            val editor = readyInputConnection(stage, requestFocus = false)
            compose.runOnIdle { assertTrue(editor.commitText("c", 1)) }
            compose.waitUntil(5000) { target.inputBytes().size >= expected.size }
            evaluate("true") // Drain the submitted input before checking both relays.
            compose.runOnIdle {
                assertTrue("Editor must remain visible after $stage", renderer.view.height > 0)
                assertSame(renderer, controller.renderer(compose.activity))
                assertEquals(stage, expected, target.inputBytes())
                assertEquals(stage, emptyList<Int>(), other.inputBytes())
                assertEquals(1, target.connects)
                assertEquals(1, other.connects)
                assertTrue(controller.state.value.ready && tabB.state.value.ready)
            }
            assertTrue(stage, evaluate("window.meshTerminal.selectAll();window.meshTerminal.selection()").contains("history-A"))
            evaluate("window.meshTerminal.clearSelection()")
        }
        try {
            compose.runOnIdle {
                renderer = requireNotNull(controller.renderer(compose.activity))
                tabB.connect()
            }
            showScreen()
            awaitTerminalPage()
            relay.startShell("history-A")
            other.startShell("history-B")
            compose.waitUntil(5000) { controller.state.value.ready && tabB.state.value.ready }
            compose.waitUntil(5000) {
                evaluate("window.meshTerminal.selectAll();window.meshTerminal.selection()").contains("history-A")
            }
            evaluate("window.meshTerminal.clearSelection()")

            arm()
            compose.runOnIdle { renderer.key("c") }
            compose.waitUntil(5000) { relay.inputBytes().isNotEmpty() }
            assertEquals(listOf(0x03), relay.inputBytes())
            button(R.string.terminal_back).performClick()
            compose.runOnIdle { assertFalse(renderer.view.isAttachedToWindow); visible = controller }
            checkInput("overview", relay, listOf(0x03, 0x63))

            arm()
            compose.runOnIdle { visible = tabB }
            ctrl().assertIsNotSelected()
            compose.runOnIdle {
                assertFalse(renderer.view.isAttachedToWindow)
                assertTrue(requireNotNull(tabB.renderer(compose.activity)).view.isAttachedToWindow)
                visible = controller
            }
            checkInput("A-B-A", relay, listOf(0x03, 0x63, 0x63))

            arm()
            val old = compose.activity
            val portrait = old.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            val monitor = instrumentation.addMonitor(ComponentActivity::class.java.name, null, false)
            try {
                compose.runOnUiThread {
                    old.requestedOrientation = if (portrait) ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                        else ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                }
                val rotated = requireNotNull(monitor.waitForActivityWithTimeout(10000))
                assertNotSame(old, rotated)
                assertEquals(!portrait, rotated.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT)
            } finally {
                instrumentation.removeMonitor(monitor)
            }
            showScreen()
            checkInput("rotation", relay, listOf(0x03, 0x63, 0x63, 0x63))

            arm()
            val previousEpoch = controller.rendererEpoch
            compose.runOnIdle {
                controller.disconnect()
                assertTrue(controller.reconnect("fresh shell"))
            }
            fresh.startShell("history-new")
            compose.waitUntil(10000) { controller.state.value.ready && evaluate("window.meshTerminal.sessionSerial") == "1" }
            evaluate("window.meshTerminal.key('x',$previousEpoch);TerminalBridge.input('y',$previousEpoch)")
            checkInput("reconnect", fresh, listOf(0x63))
            assertEquals(listOf(0x03, 0x63, 0x63, 0x63), relay.inputBytes())
        } finally {
            compose.runOnIdle { tabB.close() }
        }
    }

    @Test fun detachReattachKeepsTheSameTerminalAndNeverResendsInput() {
        requireHappyPathProvider()
        var visible by mutableStateOf(true)
        compose.runOnIdle {
            controller = TerminalController(relay, scope)
            renderer = requireNotNull(controller.renderer(compose.activity))
            controller.connect()
        }
        compose.setContent { if (visible) AndroidView(factory = renderer::createHost, onRelease = renderer::releaseHost, modifier = Modifier.fillMaxSize()) }
        awaitTerminalPage()
        relay.frames.trySend(RelayFrame.Binary("retained".toByteArray()))
        compose.waitUntil(5000) { evaluate("window.meshTerminal.selectAll();window.meshTerminal.selection().trim()") == "retained" }
        compose.runOnIdle { controller.sendInput("once\r"); visible = false }
        compose.waitForIdle()
        compose.runOnIdle { visible = true; controller.connect() }
        compose.waitForIdle()
        assertEquals("retained", evaluate("window.meshTerminal.selectAll();window.meshTerminal.selection().trim()"))
        assertEquals(1, relay.connects)
        assertEquals(1, relay.binary.size)
    }

    @Test fun realLegacyProviderShowsUpdateInstructionWithinTwentySeconds() {
        val knownModern = providerMajor?.let { it >= 80 } == true
        recordProviderDecision(if (knownModern) "skip_legacy_error_path_on_modern_provider" else "run_real_legacy_error_path")
        Assume.assumeFalse(
            "Legacy error-path test requires a real WebView below Chromium 80; detected " +
                "${providerReport.optString("providerPackage")} ${providerReport.optString("providerVersion")}",
            knownModern,
        )
        // An unknown version cannot prove either compatibility or a real legacy-provider fixture.
        assertNotNull("Cannot verify the real legacy WebView fixture: provider version is unknown", providerMajor)
        val startedAt = SystemClock.elapsedRealtime()
        compose.runOnIdle { controller = TerminalController(relay, scope) }
        compose.setContent {
            MeshCentralMobileTheme { TerminalScreen(controller, onBack = {}) }
        }
        compose.waitUntil(19_000) { controller.state.value.phase == RelayPhase.Failed }
        compose.runOnIdle {
            assertEquals(UiText.Resource(R.string.terminal_webview_update_required), controller.state.value.message)
            assertFalse(controller.state.value.ready)
            assertEquals(RelayPhase.Closed, relay.state.value.phase)
        }
        compose.onNodeWithText(compose.activity.getString(R.string.terminal_webview_update_required)).assertIsDisplayed()
        val elapsed = SystemClock.elapsedRealtime() - startedAt
        recordProviderDecision("legacy_update_instruction_visible", elapsed)
        assertTrue("Legacy provider must show the exact update instruction within 20 seconds (elapsed=$elapsed)", elapsed <= 20_000)
    }

    private class FakeRelay(override val protocol: RelayProtocol = RelayProtocol.AgentTerminal) : RelayConnection {
        fun startShell(history: String) {
            if (protocol == RelayProtocol.SshTerminal) {
                check(frames.trySend(RelayFrame.Text("c")).isSuccess)
                check(frames.trySend(RelayFrame.Text("~$history")).isSuccess)
            } else check(frames.trySend(RelayFrame.Binary(history.toByteArray())).isSuccess)
        }

        fun inputBytes(): List<Int> {
            val payloads = texts.filter { it.startsWith("~") }.map { it.substring(1).toByteArray() }
            if (protocol == RelayProtocol.SshTerminal) assertTrue(binary.isEmpty()) else assertTrue(payloads.isEmpty())
            return (binary + payloads).flatMap { bytes -> bytes.map { it.toInt() and 0xff } }
        }

        override val state = MutableStateFlow(RelayStatus())
        val frames = Channel<RelayFrame>(1024)
        override val incoming = frames.receiveAsFlow()
        val texts = java.util.concurrent.CopyOnWriteArrayList<String>()
        val binary = java.util.concurrent.CopyOnWriteArrayList<ByteArray>()
        var connects = 0
        override fun connect() { connects++; state.value = RelayStatus(RelayPhase.Connected) }
        override fun sendText(value: String) = (state.value.phase == RelayPhase.Connected).also { if (it) texts.add(value) }
        override fun sendBinary(value: ByteArray) = (state.value.phase == RelayPhase.Connected).also { if (it) binary.add(value) }
        override fun close() { state.value = RelayStatus(RelayPhase.Closed) }
    }
}
