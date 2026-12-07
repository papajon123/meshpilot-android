package ru.papajon.meshcentralmobile.security

import android.content.Context
import android.content.ContextWrapper
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.papajon.meshcentralmobile.settings.AppLockController
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import java.security.ProviderException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.AEADBadTagException
import javax.crypto.KeyGenerator

class CredentialRecoveryStorageTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val name = "credential-recovery-${UUID.randomUUID()}"
    private val prefs = context.getSharedPreferences(name, Context.MODE_PRIVATE)
    private val vault = SecureVault(context, "fixture", name)
    private val server = "https://recovery.example/"
    private val key = "credentials.fixture"

    @After fun removeFixture() {
        context.deleteSharedPreferences(name)
        context.deleteSharedPreferences("$name-settings")
    }

    @Test fun malformedMigrationMarkerKeepsLegacyRecord() {
        SecureVault(context, preferencesName = name).saveCredentials("legacy-fixture", "synthetic", server)
        val saved = prefs.getString("credentials", null)
        assertTrue(prefs.edit().putString("migrated.credentials.default", "fixture").commit())
        assertSame(SavedSignIn.Unavailable, SecureVault(context, "default", name).restoreCredentials(server))
        assertTrue(saved != null && prefs.getString("credentials", null) == saved)
        assertFalse(prefs.contains("credentials.default"))
    }

    @Test fun pinReadFailureLeavesTheAppLocked() {
        assertTrue(prefs.edit().putString("pin", "{").commit())
        runBlocking(Dispatchers.Main) {
            val lock = AppLockController(SettingsRepository(context, "$name-settings"), vault)
            lock.onWindowStarted(this, inPip = false)
            assertFalse(lock.unlockWithPinAsync("1234"))
            assertTrue(lock.isLocked)
            lock.onWindowStopped(this)
        }
        assertTrue(prefs.contains("pin"))
    }

    @Test fun pinProviderFailureRetainsTheRecordAndAllowsLaterVerification() {
        val material = KeyGenerator.getInstance("AES").generateKey()
        val unavailable = java.util.concurrent.atomic.AtomicBoolean(false)
        val keys = VaultKeyAccess({
            if (unavailable.get()) throw ProviderException()
            material
        }, { error("Unexpected key creation") }, false)
        val pinVault = SecureVault(context, null, name, false, keys)
        pinVault.savePin("1234")
        val saved = prefs.getString("pin", null)
        runBlocking(Dispatchers.Main) {
            val lock = AppLockController(SettingsRepository(context, "$name-settings"), pinVault)
            lock.onWindowStarted(this, inPip = false)
            unavailable.set(true)
            assertFalse(lock.unlockWithPinAsync("1234"))
            assertTrue(lock.isLocked)
            unavailable.set(false)
            assertTrue(lock.unlockWithPinAsync("1234"))
            lock.onWindowStopped(this)
        }
        assertTrue(saved != null && prefs.getString("pin", null) == saved)
    }

    @Test fun uncertainLegacyLookupDoesNotReplaceTheKeyForAnotherProfileOrPin() {
        val keyMaterial = KeyGenerator.getInstance("AES").generateKey()
        val originalKeys = VaultKeyAccess({ keyMaterial }, { error("Unexpected key creation") }, false)
        val otherVault = SecureVault(context, "other", name, false, originalKeys)
        otherVault.saveCredentials("other-fixture", "synthetic", server)
        otherVault.savePin("1234")
        val before = prefs.all
        var creationAttempted = false
        val uncertainKeys = VaultKeyAccess({ null }, { creationAttempted = true; keyMaterial }, false)
        val affected = SecureVault(context, "fixture", name, false, uncertainKeys)
        assertTrue(runCatching { affected.saveCredentials("fixture", "synthetic", server) }.isFailure)
        assertFalse("An uncertain lookup must not invoke generation over the shared alias", creationAttempted)
        assertTrue("The encrypted records must remain byte-for-byte identical", prefs.all == before)
        assertTrue(otherVault.getCredentials(server)?.username == "other-fixture")
        assertTrue(otherVault.verifyPin("1234"))
    }

    @Test fun firstUseCanCreateAKeyWhenNoProtectedRecordsExist() {
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(prefsName: String, mode: Int) = prefs
        }
        val material = KeyGenerator.getInstance("AES").generateKey()
        var created = false
        val keys = VaultKeyAccess({ material.takeIf { created } }, { created = true; material }, false)
        val firstVault = SecureVault(isolated, "fixture", name, false, keys)
        firstVault.saveCredentials("fixture", "synthetic", server)
        assertTrue(created)
        assertTrue(firstVault.getCredentials(server)?.username == "fixture")
    }

    @Test fun cancelledReadLeavesRecoveryNoticeUntilFreshCredentialsReplaceIt() = runBlocking {
        prefs.edit().putString(key, "fixture").commit()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val lookup = launch(Dispatchers.Default) {
            withContext(Dispatchers.IO) {
                vault.restoreCredentials(server) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    throw AEADBadTagException()
                }
            }
        }
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS))
            lookup.cancel()
        } finally {
            release.countDown()
        }
        lookup.join()
        val renewed = SecureVault(context, "fixture", name)
        assertFalse(prefs.contains(key))
        assertSame(SavedSignIn.Unreadable, renewed.restoreCredentials(server))
        assertSame(SavedSignIn.Missing, renewed.restoreCredentials("https://other.example/"))
        renewed.saveCredentials("replacement", "synthetic", server)
        assertTrue(renewed.restoreCredentials(server) is SavedSignIn.Available)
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
        assertSame(SavedSignIn.Unreadable, defaultVault.restoreCredentials(server))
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
