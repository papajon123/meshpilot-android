package ru.papajon.meshcentralmobile.integration

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Application
import android.app.UiAutomation
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.MainActivity
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.mesh.MeshDevice
import ru.papajon.meshcentralmobile.security.SecureVault
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import ru.papajon.meshcentralmobile.workspace.ConnectionWorkspace

/** Exercises a real launcher pin and its home-screen click, not an empty pinned-shortcut list. */
class PinnedShortcutPrivacyTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun hiddenPinnedShortcutStillOpensThePinGate() = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val manager = requireNotNull(context.getSystemService(ShortcutManager::class.java))
        assertTrue("Acceptance requires a launcher with pin support", manager.isRequestPinShortcutSupported)
        val settings = SettingsRepository(context)
        val original = settings.activeProfile.id
        val oldHide = settings.getSettings().hideDevicesWhenLocked
        val vault = SecureVault(context)
        assertFalse("Dedicated test fixture must begin without a PIN", vault.hasPin())
        val profile = settings.createProfile("Pinned fixture", "https://pinned.example.invalid/", true)
        val workspace = withContext(Dispatchers.Main) { ConnectionWorkspace.get(context.applicationContext as Application) }
        val host = ActivityScenario.launch(ComponentActivity::class.java)
        var opened: android.app.Activity? = null
        val automation = instrumentation.uiAutomation
        val originalFlags = automation.serviceInfo.flags
        val monitor = instrumentation.addMonitor(MainActivity::class.java.name, null, false)
        try {
            withContext(Dispatchers.Main) { settings.activateProfile(profile.id); workspace.switchProfile(profile.id) }
            LauncherCoordinator.awaitIdle()
            val device = MeshDevice("node//pinned-fixture", "mesh//fixture", "Private fixture device", conn = 1)
            val snapshot = LauncherStore(context).publish(profile.id,
                LauncherStore.scope(profile.id, profile.serverUrl, "user//fixture"), listOf(device), setOf(device.nodeId), listOf(device.nodeId))
            val token = snapshot.devices.single().token
            val id = DeviceShortcuts.PREFIX + token
            automation.serviceInfo = automation.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                    AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
            }
            host.onActivity {
                val shortcut = ShortcutInfo.Builder(context, id)
                    .setShortLabel(device.name).setLongLabel(device.name).setRank(0)
                    .setIcon(Icon.createWithResource(context, R.drawable.ic_launcher))
                    .setIntent(DeviceShortcuts.intent(context, token)).build()
                assertTrue(manager.requestPinShortcut(shortcut, null))
            }
            val launcherPackage = confirmPin(automation)
            compose.waitUntil(15_000) { manager.pinnedShortcuts.any { it.id == id } }

            // ShortcutManager can report a pin before Launcher3 has bound the workspace item.
            // Wait for that item before changing its label, otherwise the queued add can win.
            assertTrue(automation.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            compose.waitUntil(10_000) {
                val root = automation.launcherRoot(launcherPackage) ?: return@waitUntil false
                val visible = root.findAccessibilityNodeInfosByText(device.name).any { it.isVisibleToUser }
                if (!visible) {
                    // New shortcuts can land on the second home page.
                    root.findAccessibilityNodeInfosByViewId("$launcherPackage:id/workspace")
                        .firstOrNull { it.isScrollable }?.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
                }
                visible
            }
            vault.savePin("1357")
            settings.updateHideDevicesWhenLocked(true)
            withContext(Dispatchers.Main) { workspace.appLock.lockNow() }
            LauncherCoordinator.awaitIdle()
            val pinned = manager.pinnedShortcuts.single { it.id == id }
            val generic = context.getString(R.string.integration_private_device)
            assertTrue("A valid hidden pin must remain clickable", pinned.isEnabled)
            assertEquals(generic, pinned.shortLabel.toString())
            assertEquals(generic, pinned.longLabel.toString())
            assertEquals(token, DeviceShortcuts.token(pinned.intent!!))

            val clickDeadline = SystemClock.uptimeMillis() + 10_000
            var clicked = false
            while (!clicked && SystemClock.uptimeMillis() < clickDeadline) {
                val root = automation.launcherRoot(launcherPackage)
                if (root != null) {
                    if (root.findAccessibilityNodeInfosByText(generic).isNotEmpty()) capture(context, "round2-pinned-home.png")
                    clicked = clickMatching(root) { it.text?.toString() == generic || it.contentDescription?.toString() == generic }
                }
                if (!clicked) SystemClock.sleep(100)
            }
            assertTrue("Click the real generic shortcut on the home screen", clicked)
            opened = instrumentation.waitForMonitorWithTimeout(monitor, 10_000)
            assertNotNull("Pinned shortcut must open MainActivity", opened)
            compose.onNodeWithText(context.getString(R.string.app_name)).assertIsDisplayed()
            compose.onNodeWithText(context.getString(R.string.lock_subtitle)).assertIsDisplayed()
            capture(context, "round2-pinned-lock.png")
            assertNull(workspace.selectedDeviceId)
            assertEquals(token, workspace.launcherDestination)
            LauncherCoordinator.clear(context, profile.id).join()
            assertFalse("Revoking a real pinned token must disable the shortcut",
                manager.pinnedShortcuts.single { it.id == id }.isEnabled)
            val unavailable = context.getString(R.string.integration_unavailable)
            assertEquals(unavailable, manager.pinnedShortcuts.single { it.id == id }.disabledMessage.toString())
            DeviceShortcuts.sync(context, hidden = true)
            DeviceShortcuts.sync(context, hidden = false)
            assertEquals("Privacy transitions must preserve the revocation reason", unavailable,
                manager.pinnedShortcuts.single { it.id == id }.disabledMessage.toString())
        } finally {
            opened?.let { activity -> instrumentation.runOnMainSync { activity.finish() } }
            instrumentation.removeMonitor(monitor)
            host.close()
            vault.clearPin()
            withContext(Dispatchers.Main) {
                workspace.cancelPendingDestinations()
                workspace.appLock.refreshLockRequirement()
                workspace.switchProfile(original)
                settings.activateProfile(original)
                settings.removeProfile(profile.id)
                settings.updateHideDevicesWhenLocked(oldHide)
            }
            LauncherCoordinator.clear(context, profile.id).join()
            LauncherPrivacy.resetForTests()
            automation.serviceInfo = automation.serviceInfo.apply { flags = originalFlags }
        }
    }

    private fun confirmPin(automation: UiAutomation): String {
        // On API 35 the app can resolve CATEGORY_HOME to Settings. Use the actual focused
        // pin activity and only click its own window. Neither Launcher3 button has a view ID.
        val oracle = SystemFocusOracle(automation)
        val add = Regex("add (automatically|to home screen)", RegexOption.IGNORE_CASE)
        val deadline = SystemClock.uptimeMillis() + 15_000
        while (SystemClock.uptimeMillis() < deadline) {
            val focus = oracle.readSnapshot().preferredComponent
            if (focus?.activityName?.endsWith(".AddItemActivity") == true) {
                val root = automation.launcherRoot(focus.packageName)
                if (root != null && clickMatching(root) {
                        it.className == "android.widget.Button" && it.text?.toString()?.trim()?.matches(add) == true
                    }) return focus.packageName
            }
            SystemClock.sleep(100)
        }
        throw AssertionError("Launcher did not present a clickable pin confirmation")
    }

    private fun UiAutomation.launcherRoot(launcherPackage: String): AccessibilityNodeInfo? =
        windows.firstOrNull { it.isFocused }?.root?.takeIf { it.packageName?.toString() == launcherPackage }

    private fun clickMatching(node: AccessibilityNodeInfo, matches: (AccessibilityNodeInfo) -> Boolean): Boolean {
        if (node.isVisibleToUser && matches(node)) {
            var target: AccessibilityNodeInfo? = node
            repeat(3) {
                if (target?.isClickable == true && target?.isEnabled == true)
                    return target!!.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                target = target?.parent
            }
        }
        for (index in 0 until node.childCount) {
            val child = node.getChild(index) ?: continue
            if (clickMatching(child, matches)) return true
        }
        return false
    }

    private fun capture(context: android.content.Context, name: String) {
        val bitmap = InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot() ?: return
        java.io.File(context.filesDir, name).outputStream().use {
            bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
        }
        bitmap.recycle()
    }
}
