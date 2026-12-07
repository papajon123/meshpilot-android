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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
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

    @Test fun endpointChangesInvalidateRecoveryEvenWhenTheAddressChangesBack() {
        val settings = SettingsRepository(context, "$name-settings")
        val profile = settings.createProfile("Fixture", server, true)
        settings.activateProfile(profile.id)
        val operation = settings.credentialOperation(CredentialOperation(), profile)
        prefs.edit().putString(key, "fixture").commit()
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val recovery = CompletableFuture.supplyAsync {
            vault.restoreCredentials(server, operation) {
                reading.countDown()
                check(release.await(10, TimeUnit.SECONDS))
                throw AEADBadTagException()
            }
        }
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            val newerWindow = SettingsRepository(context, "$name-settings")
            newerWindow.updateServerUrl("https://changed.example/")
            newerWindow.updateServerUrl(server)
        } finally { release.countDown() }
        assertSame(SavedSignIn.Missing, recovery.get(5, TimeUnit.SECONDS))
        assertTrue(prefs.contains(key))
        assertFalse(prefs.contains("recovery.$key"))
    }

    @Test fun closedSaveCannotPublishItsKeyOrSettingsAfterEncryptionFinishes() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val block = AtomicBoolean(false)
        val material = KeyGenerator.getInstance("AES").generateKey()
        val keys = VaultKeyAccess({
            if (block.compareAndSet(true, false)) {
                held.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            material
        }, { error("Unexpected key creation") }, false)
        val first = SecureVault(context, "fixture", name, false, keys)
        val second = SecureVault(context, "fixture", name, false, keys)
        first.saveLoginKey(server, "original-fixture-key")
        block.set(true)
        val operation = CredentialOperation()
        val settingsChanged = AtomicBoolean(false)
        val save = CompletableFuture.supplyAsync {
            first.saveServerSettings(server, "abandoned-fixture-key", operation) { settingsChanged.set(true) }
        }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS))
            operation.cancel()
            second.saveLoginKey(server, "current-fixture-key")
        } finally { release.countDown() }
        assertFalse(save.get(5, TimeUnit.SECONDS))
        assertFalse(settingsChanged.get())
        assertTrue(second.getLoginKey(server) == "current-fixture-key")
    }

    @Test fun scopeCleanupCannotRemoveARecordReplacedDuringDecryption() {
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val block = AtomicBoolean(false)
        val material = KeyGenerator.getInstance("AES").generateKey()
        val keys = VaultKeyAccess({
            if (block.compareAndSet(true, false)) {
                held.countDown()
                check(release.await(10, TimeUnit.SECONDS))
            }
            material
        }, { error("Unexpected key creation") }, false)
        val first = SecureVault(context, "fixture", name, false, keys)
        val second = SecureVault(context, "fixture", name, false, keys)
        val trust = RememberedDeviceTrust.Platform
        first.rememberedDevice.save(server, "old-fixture", "old-fixture-cookie", 1, trust)
        block.set(true)
        val cleanup = CompletableFuture.supplyAsync {
            first.rememberedDevice.prepareSignIn(server, "fixture-a", trust, CredentialOperation())
        }
        try {
            assertTrue(held.await(5, TimeUnit.SECONDS))
            assertTrue(second.rememberedDevice.save(server, "fixture-b", "replacement-fixture-cookie", 1, trust))
        } finally { release.countDown() }
        assertTrue(cleanup.get(5, TimeUnit.SECONDS) == null)
        assertTrue(second.rememberedDevice.get(server, "fixture-b") != null)
    }

    @Test fun aPreparedRequestCannotUseReplacedAccountOrAccessKeyRecords() {
        val operation = CredentialOperation()
        val writer = SecureVault(context, "fixture", name)
        vault.saveCredentials("fixture-a", "synthetic", server)
        val firstCredentials = checkNotNull(vault.readCredentials(server, operation))
        val noKey = checkNotNull(vault.readLoginKey(server, operation))
        writer.saveCredentials("fixture-b", "synthetic", server)
        assertTrue(vault.whileSignInRecordsCurrent(firstCredentials.record, noKey) { true } == null)

        val currentCredentials = checkNotNull(vault.readCredentials(server, operation))
        writer.saveLoginKey(server, "replacement-fixture-key")
        assertTrue(vault.whileSignInRecordsCurrent(currentCredentials.record, noKey) { true } == null)
        val currentKey = checkNotNull(vault.readLoginKey(server, operation))
        assertTrue(vault.whileSignInRecordsCurrent(currentCredentials.record, currentKey) { true } == true)
    }

    @Test fun onlyAnAcceptedWriteCarriesApprovalToTheExactNextRecord() {
        val operation = CredentialOperation()
        val challenge = "fixture-challenge"
        val writer = SecureVault(context, "fixture", name)
        val original = checkNotNull(vault.snapshotCredentials(operation))
        val accepted = checkNotNull(vault.saveAcceptedCredentials(
            "fixture-a", "synthetic", server, original, operation, challenge, explicit = true,
        ) { true })
        assertTrue(writer.hasExplicitSignInProof(challenge, server))
        assertFalse(writer.hasExplicitSignInProof(challenge, "https://another.example/"))
        assertFalse(SecureVault(context, "other-fixture", name).hasExplicitSignInProof(challenge, server))

        val refreshed = checkNotNull(vault.saveAcceptedCredentials(
            "fixture-a", "synthetic", server, accepted, operation, challenge, explicit = false,
        ) { true })
        assertFalse(accepted.stored == refreshed.stored)
        assertTrue(writer.hasExplicitSignInProof(challenge, server))

        writer.saveCredentials("fixture-b", "synthetic-other", server)
        assertFalse(vault.hasExplicitSignInProof(challenge, server))
        assertTrue(vault.getCredentials(server)?.username == "fixture-b")
        assertTrue(vault.saveAcceptedCredentials(
            "fixture-a", "synthetic", server, refreshed, operation, challenge, explicit = true,
        ) { true } == null)
        assertTrue(vault.getCredentials(server)?.username == "fixture-b")
        assertFalse(vault.hasExplicitSignInProof(challenge, server))
    }

    @Test fun deletionInvalidatesAnAcceptanceEvenWhenTheAttemptStartedEmpty() {
        val operation = CredentialOperation()
        val challenge = "fixture-challenge"
        val empty = checkNotNull(vault.snapshotCredentials(operation))
        val writer = SecureVault(context, "fixture", name)
        writer.saveCredentials("fixture-b", "synthetic", server)
        writer.clearCredentials()
        assertTrue(vault.saveAcceptedCredentials(
            "fixture-a", "synthetic", server, empty, operation, challenge, explicit = true,
        ) { true } == null)
        assertTrue(vault.getCredentials(server) == null)
        assertFalse(vault.hasExplicitSignInProof(challenge, server))
    }

    @Test fun failedCredentialEncryptionLeavesThePreviousRecordAndProofTogether() {
        val operation = CredentialOperation()
        val challenge = "fixture-challenge"
        val unavailable = AtomicBoolean(false)
        val material = KeyGenerator.getInstance("AES").generateKey()
        val keys = VaultKeyAccess({
            if (unavailable.get()) throw ProviderException("Synthetic unavailability")
            material
        }, { error("Unexpected key creation") }, false)
        val reader = SecureVault(context, "fixture", name, false, keys)
        val writer = SecureVault(context, "fixture", name, false, keys)
        val empty = checkNotNull(writer.snapshotCredentials(operation))
        val accepted = checkNotNull(writer.saveAcceptedCredentials(
            "fixture-a", "synthetic", server, empty, operation, challenge, explicit = true,
        ) { true })
        unavailable.set(true)
        try {
            org.junit.Assert.assertThrows(ProviderException::class.java) {
                writer.saveAcceptedCredentials(
                    "fixture-b", "synthetic-other", server, accepted, operation, challenge, explicit = true,
                ) { true }
            }
        } finally {
            unavailable.set(false)
        }
        assertTrue(reader.getCredentials(server)?.username == "fixture-a")
        assertTrue(reader.hasExplicitSignInProof(challenge, server))
        writer.clearCredentials()
        assertTrue(reader.getCredentials(server) == null)
        assertFalse(reader.hasExplicitSignInProof(challenge, server))
    }

    @Test fun closingAnEmptyVaultSaveAlsoPreventsKeyCreation() {
        val isolated = object : ContextWrapper(context) {
            override fun getApplicationContext(): Context = this
            override fun getSharedPreferences(prefsName: String, mode: Int) = prefs
        }
        val reading = CountDownLatch(1)
        val release = CountDownLatch(1)
        val created = AtomicBoolean(false)
        val keys = VaultKeyAccess({
            reading.countDown()
            check(release.await(10, TimeUnit.SECONDS))
            null
        }, { created.set(true); KeyGenerator.getInstance("AES").generateKey() }, false)
        val empty = SecureVault(isolated, "fixture", name, false, keys)
        val operation = CredentialOperation()
        val pending = CompletableFuture.supplyAsync {
            runCatching { empty.saveServerSettings(server, "fixture-key", operation) {} }.getOrDefault(false)
        }
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            operation.cancel()
        } finally { release.countDown() }
        assertFalse(pending.get(5, TimeUnit.SECONDS))
        assertFalse(created.get())
        assertTrue(prefs.all.isEmpty())
    }
}
