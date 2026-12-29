package ru.papajon.meshcentralmobile.security

import android.content.Context
import android.util.Base64
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.isDisplayed
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import ru.papajon.meshcentralmobile.MainActivity
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import ru.papajon.meshcentralmobile.workspace.ConnectionWorkspace

class CredentialRecoveryStartupTest {
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun startupWithCorruptCredentialsOpensSignInAndPreservesOtherProfile() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val settings = SettingsRepository(context)
        val originalId = settings.activeProfile.id
        val affected = settings.createProfile("Recovery fixture", "https://recovery.example/", true)
        val other = settings.createProfile("Other fixture", "https://other.example/", true)
        val prefs = context.getSharedPreferences("secure_vault", Context.MODE_PRIVATE)
        val damagedKey = "credentials.${affected.id}"
        val otherKey = "credentials.${other.id}"
        val affectedVault = SecureVault(context, affected.id)
        val otherVault = SecureVault(context, other.id)
        try {
            affectedVault.saveCredentials("fixture", "synthetic", affected.serverUrl)
            affectedVault.saveLoginKey(affected.serverUrl, "synthetic-access")
            otherVault.saveCredentials("other-fixture", "synthetic", other.serverUrl)
            val intactRecord = prefs.getString(otherKey, null)
            val envelope = JSONObject(checkNotNull(prefs.getString(damagedKey, null)))
            val ciphertext = Base64.decode(envelope.getString("ciphertext"), Base64.NO_WRAP)
            ciphertext[0] = (ciphertext[0].toInt() xor 1).toByte()
            envelope.put("ciphertext", Base64.encodeToString(ciphertext, Base64.NO_WRAP))
            assertTrue(prefs.edit().putString(damagedKey, envelope.toString()).commit())
            instrumentation.runOnMainSync {
                settings.activateProfile(affected.id)
                ConnectionWorkspace.existing()?.switchProfile(affected.id)
            }

            ActivityScenario.launch(MainActivity::class.java).use {
                val notice = context.getString(R.string.login_saved_sign_in_unreadable)
                compose.waitUntil(10_000) {
                    compose.onNodeWithText(notice).isDisplayed()
                }
                compose.onNodeWithText(context.getString(R.string.login_username)).assertIsDisplayed()
                // The software keyboard can leave the password field below the visible part of the form.
                compose.onNodeWithText(context.getString(R.string.login_password))
                    .performScrollTo().assertIsDisplayed()
                assertFalse("The damaged record must be removed", prefs.contains(damagedKey))
                assertEquals(affected, SettingsRepository(context).activeProfile)
                assertTrue("The affected profile must retain its server access setting",
                    affectedVault.getLoginKey(affected.serverUrl) == "synthetic-access")
                assertTrue("The other profile must retain its encrypted record",
                    intactRecord != null && prefs.getString(otherKey, null) == intactRecord)
                assertTrue("The other profile can still read its credentials",
                    otherVault.getCredentials(other.serverUrl)?.username == "other-fixture")
            }

            ActivityScenario.launch(MainActivity::class.java).use {
                compose.onNodeWithText(context.getString(R.string.login_username)).assertIsDisplayed()
                val notice = context.getString(R.string.login_saved_sign_in_unreadable)
                compose.waitUntil(10_000) { compose.onNodeWithText(notice).isDisplayed() }
                assertFalse(prefs.contains(damagedKey))
                affectedVault.saveCredentials("replacement", "synthetic", affected.serverUrl)
                val replacement = context.getString(R.string.login_saved_credentials, "replacement")
                compose.waitUntil(10_000) { compose.onAllNodesWithText(replacement).fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText(notice).assertDoesNotExist()
            }
        } finally {
            instrumentation.runOnMainSync {
                settings.activateProfile(originalId)
                ConnectionWorkspace.existing()?.switchProfile(originalId)
                settings.removeProfile(affected.id)
                settings.removeProfile(other.id)
            }
            affectedVault.clearCredentials()
            affectedVault.clearLoginKey()
            otherVault.clearCredentials()
            prefs.edit().remove("migrated.$damagedKey").remove("migrated.$otherKey").apply()
        }
    }
}
