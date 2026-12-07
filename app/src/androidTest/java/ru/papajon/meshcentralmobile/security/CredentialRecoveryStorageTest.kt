package ru.papajon.meshcentralmobile.security

import android.content.Context
import androidx.test.platform.app.InstrumentationRegistry
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.ProviderException
import java.util.UUID
import javax.crypto.AEADBadTagException

class CredentialRecoveryStorageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "credential-recovery-${UUID.randomUUID()}"
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val vault = SecureVault(context, "fixture", name)
    private val server = "https://recovery.example/"
    private val key = "credentials.fixture"

    @After fun removeFixture() {
        context.deleteSharedPreferences(name)
    }

    @Test fun temporaryKeystoreFailurePreservesTheRecordForRetry() {
        vault.saveCredentials("fixture", "synthetic", server)
        val saved = prefs.getString(key, null)
        val result = vault.restoreCredentials(server) { throw ProviderException() }
        assertSame(SavedSignIn.Unavailable, result)
        assertTrue("The stored ciphertext must survive the provider failure",
            saved != null && prefs.getString(key, null) == saved)
        assertTrue(vault.restoreCredentials(server) is SavedSignIn.Available)
    }

    @Test fun concurrentFreshCredentialsSurviveRecoveryFromAnotherVaultInstance() {
        vault.saveCredentials("old-fixture", "synthetic", server)
        val oldRecord = prefs.getString(key, null)
        val freshUser = "fresh-fixture"
        val writer = SecureVault(context, "fixture", name)
        val recovered = vault.restoreCredentials(server) { encrypted ->
            if (encrypted == oldRecord) {
                writer.saveCredentials(freshUser, "synthetic", server)
                throw AEADBadTagException()
            }
            JSONObject().put("server", server).put("username", freshUser).put("password", "synthetic").toString()
        }
        assertTrue("The recovery must read the replacement record",
            (recovered as? SavedSignIn.Available)?.credentials?.username == freshUser)
        assertTrue("The replacement ciphertext must remain readable",
            writer.getCredentials(server)?.username == freshUser)
    }

    @Test fun unreadableLegacyEntryIsRemovedOnlyByTheDefaultProfile() {
        prefs.edit().putString("credentials", "{").commit()
        assertSame(SavedSignIn.Missing, vault.restoreCredentials(server))
        assertTrue(prefs.contains("credentials"))
        val defaultVault = SecureVault(context, "default", name)
        assertSame(SavedSignIn.Unreadable, defaultVault.restoreCredentials(server))
        assertFalse(prefs.contains("credentials"))
        assertSame(SavedSignIn.Missing, defaultVault.restoreCredentials(server))
    }

    @Test fun backgroundReadDoesNotRemoveDamagedDataBeforeForegroundCanExplainIt() {
        prefs.edit().putString(key, "{").commit()
        val reader = SecureVault(context, "fixture", name, readOnly = true)
        assertSame(SavedSignIn.Unreadable, reader.restoreCredentials(server))
        assertTrue(prefs.contains(key))
        assertSame(SavedSignIn.Unreadable, vault.restoreCredentials(server))
        assertFalse(prefs.contains(key))
    }
}
