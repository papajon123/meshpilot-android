package ru.papajon.meshcentralmobile.security

import ru.papajon.meshcentralmobile.json.optText

import android.content.Context
import android.os.Build
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.Base64
import kotlinx.coroutines.CancellationException
import org.json.JSONException
import org.json.JSONObject
import ru.papajon.meshcentralmobile.model.StoredCredentials
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec

internal sealed interface SavedSignIn {
    class Available(val credentials: StoredCredentials) : SavedSignIn
    data object Missing : SavedSignIn
    data object Unreadable : SavedSignIn
    data object Unavailable : SavedSignIn
}

internal class VaultKeyAccess(
    val lookup: () -> SecretKey?,
    val create: () -> SecretKey,
    val missingIsDefinitive: Boolean,
) {
    var hasSeenKey = false
}

class SecureVault internal constructor(
    context: Context,
    private val credentialNamespace: String?,
    preferencesName: String,
    private val readOnly: Boolean,
    private val keys: VaultKeyAccess,
) {
    constructor(context: Context, credentialNamespace: String? = null, preferencesName: String = PREFS_NAME,
        readOnly: Boolean = false) : this(context, credentialNamespace, preferencesName, readOnly, platformKeys)

    private val prefs = context.applicationContext.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private val sharedPrefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val random = SecureRandom()
    private val credentialKey = credentialNamespace?.let {
        require(it.matches(Regex("[A-Za-z0-9_-]{1,64}"))) { "Invalid credential namespace" }
        "$KEY_CREDENTIALS.$it"
    } ?: KEY_CREDENTIALS
    private val migrationMarker = "migrated.$credentialKey"
    private val recoveryNotice = "recovery.$credentialKey"
    private val rememberedKey = "remembered.$credentialKey"
    private val loginKey = "secret.$credentialKey.login_key"
    private val explicitSignInProof = "explicit_sign_in_proof.$credentialKey"
    private val credentialRemoval = "removed.$credentialKey"

    val rememberedDevice = RememberedDeviceStore(
        read = { prefs.all[rememberedKey] as? String },
        prepareWrite = { payload, operation -> prepareEncryptedWrite(rememberedKey, payload, operation) },
        remove = { if (!readOnly) synchronized(prefs) { prefs.edit().remove(rememberedKey).apply() } },
        decode = ::decryptValue,
        removeIfMatches = { snapshot ->
            if (!readOnly) synchronized(prefs) {
                if (prefs.all[rememberedKey] == snapshot) prefs.edit().remove(rememberedKey).apply()
            }
        },
    )

    /** Called only for the profile created from pre-profile settings. */
    fun migrateLegacyCredentials(serverUrl: String) {
        require(credentialNamespace == "default") { "Only the legacy profile can claim legacy credentials" }
        restoreCredentials(serverUrl)
    }

    fun saveCredentials(username: String, password: String, serverUrl: String) {
        writeCredentials(username, password, serverUrl, CredentialOperation.unrestricted) { true }
    }

    internal fun saveAcceptedCredentials(
        username: String, password: String, serverUrl: String, expected: CredentialRecord,
        operation: CredentialOperation, recoveryChallenge: String?, explicit: Boolean,
        isCurrent: () -> Boolean,
    ): CredentialRecord? = writeCredentials(username, password, serverUrl, operation, expected, recoveryChallenge, explicit, isCurrent)

    private fun writeCredentials(
        username: String, password: String, serverUrl: String, operation: CredentialOperation,
        expected: CredentialRecord? = null, recoveryChallenge: String? = null, explicit: Boolean = false,
        isCurrent: () -> Boolean,
    ): CredentialRecord? {
        if (readOnly || operation.whileCurrent(isCurrent) != true) return null
        val server = requireNotNull(CredentialScope.normalize(serverUrl)) { "Invalid credential server" }
        val payload = JSONObject()
            .put("server", server)
            .put("username", username)
            .put("password", password)
            .toString()
        val encrypted = encryptedValue(payload, operation)
        return operation.whileCurrent {
            synchronized(prefs) {
                val current = prefs.all
                if (!isCurrent() || (expected != null && !matchesRecord(current, expected))) return@synchronized null
                val editor = prefs.edit().putString(credentialKey, encrypted)
                    .remove(recoveryNotice).remove(credentialRemoval)
                if (credentialNamespace == "default") editor.putBoolean(migrationMarker, true)
                // Only an accepted save can grant or carry approval to the new ciphertext.
                if (recoveryChallenge != null && (explicit || hasProof(current, recoveryChallenge, server))) {
                    editor.putString(explicitSignInProof, proofFor(recoveryChallenge, server, encrypted))
                } else editor.remove(explicitSignInProof)
                editor.apply()
                CredentialRecord(encrypted, null)
            }
        }
    }

    fun getCredentials(serverUrl: String): StoredCredentials? =
        readCredentials(serverUrl, CredentialOperation.unrestricted)?.credentials

    internal fun hasExplicitSignInProof(challenge: String, serverUrl: String): Boolean {
        val server = CredentialScope.normalize(serverUrl) ?: return false
        return hasProof(prefs.all, challenge, server)
    }

    private fun hasProof(stored: Map<String, *>, challenge: String, server: String): Boolean {
        val encrypted = stored[credentialKey] as? String ?: return false
        return stored[explicitSignInProof] == proofFor(challenge, server, encrypted)
    }

    private fun proofFor(challenge: String, server: String, encrypted: String): String =
        MessageDigest.getInstance("SHA-256")
            .digest(listOf(challenge, credentialKey, server, encrypted).joinToString("\u0000").toByteArray(Charsets.UTF_8))
            .encodeBase64()

    // The removal marker distinguishes a still-empty vault from a later explicit deletion.
    internal class CredentialRecord(internal val stored: Any?, internal val removal: Any?)
    internal class CredentialSnapshot(val credentials: StoredCredentials, internal val record: CredentialRecord)

    internal fun snapshotCredentials(operation: CredentialOperation): CredentialRecord? = operation.whileCurrent {
        val stored = prefs.all
        CredentialRecord(stored[credentialKey], stored[credentialRemoval])
    }

    private fun matchesRecord(current: Map<String, *>, record: CredentialRecord): Boolean =
        current[credentialKey] == record.stored && current[credentialRemoval] == record.removal

    internal fun readCredentials(serverUrl: String, operation: CredentialOperation): CredentialSnapshot? {
        val record = snapshotCredentials(operation) ?: return null
        val credentials = readCredentials(serverUrl, record) ?: return null
        return CredentialSnapshot(credentials, record)
    }

    internal fun readCredentials(serverUrl: String, record: CredentialRecord): StoredCredentials? =
        (readSavedSignIn(serverUrl, record) as? SavedSignIn.Available)?.credentials

    internal fun readSavedSignIn(serverUrl: String, record: CredentialRecord): SavedSignIn =
        readCredentialRecord(record.stored, serverUrl, ::decryptValue)

    internal class LoginKeySnapshot(val value: String?, internal val encrypted: Any?)

    internal fun <T> whileSignInRecordsCurrent(
        credentials: CredentialRecord?, accessKey: LoginKeySnapshot, action: () -> T,
    ): T? = synchronized(prefs) {
        val current = prefs.all
        if (current[loginKey] != accessKey.encrypted ||
            (credentials != null && !matchesRecord(current, credentials))
        ) null else action()
    }

    internal fun observeCredentialChanges(onChanged: () -> Unit): AutoCloseable {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == credentialKey || key == null) onChanged()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    /** Foreground recovery owns migration and removal. Run on a worker thread. */
    internal fun restoreCredentials(serverUrl: String, operation: CredentialOperation = CredentialOperation.unrestricted,
        decrypt: (String) -> String = ::decryptValue): SavedSignIn {
        val scope = CredentialScope.normalize(serverUrl) ?: return SavedSignIn.Missing
        val noticeScope = MessageDigest.getInstance("SHA-256").digest(scope.toByteArray(Charsets.UTF_8)).encodeBase64()
        while (true) {
            val snapshot = operation.whileCurrent { prefs.all } ?: return SavedSignIn.Missing
            val stored = snapshot[credentialKey]
            if (stored != null) {
                val result = readCredentialRecord(stored, serverUrl, decrypt)
                if (readOnly || result != SavedSignIn.Unreadable) return result
                val removed = operation.whileCurrent {
                    synchronized(prefs) {
                        if (prefs.all[credentialKey] != stored) return@synchronized false
                        val editor = removeCredentialRecord(prefs.edit()).putString(recoveryNotice, noticeScope)
                        if (credentialNamespace == "default") editor.putBoolean(migrationMarker, true)
                        editor.apply()
                        true
                    }
                } ?: return SavedSignIn.Missing
                if (removed) return result
                continue
            }
            if (snapshot[recoveryNotice] == noticeScope) return SavedSignIn.Unreadable
            if (readOnly || credentialNamespace != "default") return SavedSignIn.Missing
            val marker = snapshot[migrationMarker]
            if (marker == true)
                return SavedSignIn.Missing
            if (marker != null && marker != false) return SavedSignIn.Unavailable
            val legacy = snapshot[KEY_CREDENTIALS]
            val result = readCredentialRecord(legacy, serverUrl, decrypt)
            if (result == SavedSignIn.Unavailable) return result
            val migrated = operation.whileCurrent {
                synchronized(prefs) {
                    val current = prefs.all
                    if (current[credentialKey] != null || current[migrationMarker] != marker ||
                        current[KEY_CREDENTIALS] != legacy
                    ) return@synchronized false
                    val editor = prefs.edit().putBoolean(migrationMarker, true)
                    // The legacy envelope already uses the same vault key and format.
                    if (result is SavedSignIn.Available) {
                        editor.putString(credentialKey, legacy as String).remove(credentialRemoval).remove(explicitSignInProof)
                    }
                    if (result == SavedSignIn.Unreadable)
                        editor.remove(KEY_CREDENTIALS).putString(recoveryNotice, noticeScope)
                    editor.apply()
                    true
                }
            } ?: return SavedSignIn.Missing
            if (migrated) return result
        }
    }

    private fun readCredentialRecord(stored: Any?, serverUrl: String, decrypt: (String) -> String): SavedSignIn {
        if (stored == null) return SavedSignIn.Missing
        if (stored !is String) return SavedSignIn.Unreadable
        return try {
            val json = JSONObject(decrypt(stored))
            val user = json.opt("username") as? String
            val password = json.opt("password") as? String
            // Older, unscoped payloads require an explicit sign-in. Never guess their server.
            when {
                user.isNullOrBlank() || password == null -> SavedSignIn.Unreadable
                !CredentialScope.matches(json.optText("server"), serverUrl) -> SavedSignIn.Missing
                else -> SavedSignIn.Available(StoredCredentials(user, password))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            when (failure) {
                is JSONException, is MalformedEnvelope, is KeyPermanentlyInvalidatedException,
                is AEADBadTagException -> SavedSignIn.Unreadable
                // Keystore before API 31 can surface an unavailable service as a missing alias.
                is MissingVaultKey -> if (keys.missingIsDefinitive)
                    SavedSignIn.Unreadable else SavedSignIn.Unavailable
                else -> SavedSignIn.Unavailable
            }
        }
    }

    fun clearCredentials() {
        if (readOnly) return
        rememberedDevice.clear()
        synchronized(prefs) {
            val editor = removeCredentialRecord(prefs.edit()).remove(recoveryNotice)
            if (credentialNamespace != null) editor.putBoolean(migrationMarker, true)
            if (credentialNamespace == "default") editor.remove(KEY_CREDENTIALS)
            editor.apply()
        }
    }

    private fun removeCredentialRecord(editor: android.content.SharedPreferences.Editor) =
        editor.remove(credentialKey).remove(explicitSignInProof)
            .putString(credentialRemoval, java.util.UUID.randomUUID().toString())

    /** Small profile- and origin-bound auxiliary secrets, such as a read-only notification token. */
    fun saveScopedSecret(label: String, serverUrl: String, value: String) {
        require(label.matches(Regex("[a-z_]{1,40}")) && value.length <= 8192)
        val server = requireNotNull(CredentialScope.normalize(serverUrl))
        putEncrypted("secret.$credentialKey.$label", JSONObject().put("server", server).put("value", value).toString())
    }
    fun getScopedSecret(label: String, serverUrl: String): String? {
        require(label.matches(Regex("[a-z_]{1,40}")))
        val json = getEncrypted("secret.$credentialKey.$label")?.let(::JSONObject) ?: return null
        return if (CredentialScope.matches(json.optText("server"), serverUrl)) json.optText("value") else null
    }
    fun clearScopedSecret(label: String) {
        require(label.matches(Regex("[a-z_]{1,40}")))
        if (!readOnly) prefs.edit().remove("secret.$credentialKey.$label").apply()
    }

    /** Server setting, separate from account credentials; never store it in profile metadata. */
    fun saveLoginKey(serverUrl: String, value: String) {
        if (value.isEmpty()) clearLoginKey() else saveScopedSecret("login_key", serverUrl, value)
    }

    fun getLoginKey(serverUrl: String): String? = getScopedSecret("login_key", serverUrl)

    internal fun getAvailableLoginKey(serverUrl: String, operation: CredentialOperation): String? =
        readLoginKey(serverUrl, operation)?.value

    internal fun readLoginKey(serverUrl: String, operation: CredentialOperation): LoginKeySnapshot? {
        val snapshot = operation.whileCurrent { prefs.all } ?: return null
        val encrypted = snapshot[loginKey]
        val value = try {
            val json = (encrypted as? String)?.let { JSONObject(decryptValue(it)) }
            if (json != null && CredentialScope.matches(json.optText("server"), serverUrl)) json.optText("value") else null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        return LoginKeySnapshot(value, encrypted)
    }

    /** Stage encryption first, then apply the key and its associated settings as a current operation. */
    internal fun saveServerSettings(
        serverUrl: String, loginKey: String?, operation: CredentialOperation, saveSettings: (Boolean) -> Unit,
    ): Boolean {
        if (loginKey == null) return operation.whileCurrent {
            saveSettings(false)
            true
        } ?: false
        if (readOnly || operation.whileCurrent { true } == null) return false
        require(loginKey.length <= 8192)
        val server = requireNotNull(CredentialScope.normalize(serverUrl))
        val snapshot = operation.whileCurrent { prefs.all } ?: return false
        val before = snapshot[this.loginKey]
        val previous = (before as? String)?.takeIf { loginKey.isNotEmpty() }
            ?.let { runCatching { JSONObject(decryptValue(it)) }.getOrNull() }
        val unchanged = if (loginKey.isEmpty()) before == null
            else previous != null && CredentialScope.matches(previous.optText("server"), server) &&
                previous.optText("value") == loginKey
        val replacement = if (loginKey.isNotEmpty() && !unchanged) {
            encryptedValue(JSONObject().put("server", server).put("value", loginKey).toString(), operation)
        } else null
        return operation.whileCurrent {
            synchronized(prefs) {
                if (prefs.all[this.loginKey] != before) return@synchronized false
                if (!unchanged) {
                    val editor = prefs.edit()
                    if (replacement == null) editor.remove(this.loginKey) else editor.putString(this.loginKey, replacement)
                    editor.apply()
                }
                saveSettings(!unchanged)
                true
            }
        } ?: false
    }

    fun clearLoginKey() = clearScopedSecret("login_key")

    fun savePin(pin: String) {
        val salt = ByteArray(PIN_SALT_BYTES)
        random.nextBytes(salt)
        val hash = hashPin(pin, salt)
        val payload = JSONObject()
            .put("salt", salt.encodeBase64())
            .put("hash", hash.encodeBase64())
            .put("length", pin.length)
            .toString()
        putEncrypted(KEY_PIN, payload)
    }

    fun hasPin(): Boolean = prefs.contains(KEY_PIN)

    /** Kept inside the encrypted record; null means a pre-auto-submit PIN. */
    fun pinLength(): Int? = getEncrypted(KEY_PIN)?.let { payload ->
        JSONObject(payload).optInt("length").takeIf { it in 4..12 }
    }

    fun verifyPin(pin: String): Boolean {
        val payload = getEncrypted(KEY_PIN) ?: return false
        val json = JSONObject(payload)
        val salt = json.getString("salt").decodeBase64()
        val expectedHash = json.getString("hash").decodeBase64()
        val actualHash = hashPin(pin, salt)
        val matches = java.security.MessageDigest.isEqual(expectedHash, actualHash)
        // Never infer a legacy PIN's length from a failed candidate or change its hash/salt.
        if (matches && !json.has("length") && !readOnly) {
            putEncrypted(KEY_PIN, json.put("length", pin.length).toString())
        }
        return matches
    }

    fun clearPin() {
        if (!readOnly) prefs.edit().remove(KEY_PIN).apply()
    }

    fun clearAll() {
        if (!readOnly) synchronized(prefs) { prefs.edit().clear().apply() }
    }

    private fun putEncrypted(key: String, plaintext: String) {
        prepareEncryptedWrite(key, plaintext)?.invoke()
    }

    private fun prepareEncryptedWrite(key: String, plaintext: String,
        operation: CredentialOperation = CredentialOperation.unrestricted): (() -> Unit)? {
        if (readOnly) return null
        val encrypted = encryptedValue(plaintext, operation)
        return { synchronized(prefs) { prefs.edit().putString(key, encrypted).apply() } }
    }

    private fun encryptedValue(plaintext: String, operation: CredentialOperation): String {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey(operation))
        val ciphertext = cipher.doFinal(plaintext.toByteArray(Charsets.UTF_8))
        return JSONObject()
            .put("iv", cipher.iv.encodeBase64())
            .put("ciphertext", ciphertext.encodeBase64())
            .toString()
    }

    private fun getEncrypted(key: String): String? {
        val stored = prefs.getString(key, null) ?: return null
        return decryptValue(stored)
    }

    private class MalformedEnvelope : GeneralSecurityException()
    private class MissingVaultKey : GeneralSecurityException()

    private fun decryptValue(stored: String): String {
        val json = JSONObject(stored)
        val (iv, ciphertext) = try {
            json.getString("iv").decodeBase64() to json.getString("ciphertext").decodeBase64()
        } catch (_: IllegalArgumentException) {
            throw MalformedEnvelope()
        }
        if (iv.size != GCM_IV_BYTES || ciphertext.size < GCM_TAG_BITS / Byte.SIZE_BITS) throw MalformedEnvelope()
        val cipher = Cipher.getInstance(TRANSFORMATION)
        val key = keys.lookup() ?: throw MissingVaultKey()
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
        return cipher.doFinal(ciphertext).toString(Charsets.UTF_8)
    }

    private fun getOrCreateSecretKey(operation: CredentialOperation): SecretKey = synchronized(keyCreationLock) {
        val key = keys.lookup() ?: run {
            // Legacy Keystore can report a failed lookup as an absent alias. Generating over
            // that alias could replace a valid key for any profile, PIN or scoped secret.
            if (!keys.missingIsDefinitive && (keys.hasSeenKey || hasProtectedRecords())) throw MissingVaultKey()
            // Generation is serialized with other uses of the shared alias, but must never
            // hold a window or profile monitor while the provider runs. The guarded write
            // below encryption still rejects a cancelled operation.
            if (operation.whileCurrent { true } == null) throw MissingVaultKey()
            keys.create()
        }
        keys.hasSeenKey = true
        key
    }

    private fun hasProtectedRecords(): Boolean =
        (prefs.all.keys + sharedPrefs.all.keys).any {
            it == KEY_PIN || it == KEY_CREDENTIALS || it.startsWith("$KEY_CREDENTIALS.") ||
                it.startsWith("remembered.") || it.startsWith("secret.")
        }

    private fun hashPin(pin: String, salt: ByteArray): ByteArray {
        val spec = PBEKeySpec(pin.toCharArray(), salt, PIN_ITERATIONS, PIN_HASH_BITS)
        return SecretKeyFactory.getInstance(PBKDF2_ALGORITHM).generateSecret(spec).encoded
    }

    private fun ByteArray.encodeBase64(): String = Base64.encodeToString(this, Base64.NO_WRAP)

    private fun String.decodeBase64(): ByteArray = Base64.decode(this, Base64.NO_WRAP)

    companion object {
        private const val PREFS_NAME = "secure_vault"
        private const val ANDROID_KEY_STORE = "AndroidKeyStore"
        private const val KEY_ALIAS = "meshcentral_mobile_secure_vault"
        private const val TRANSFORMATION = "AES/GCM/NoPadding"
        private const val GCM_TAG_BITS = 128
        private const val GCM_IV_BYTES = 12
        private const val KEY_CREDENTIALS = "credentials"
        private const val KEY_PIN = "pin"
        private const val PIN_SALT_BYTES = 16
        private const val PIN_ITERATIONS = 120_000
        private const val PIN_HASH_BITS = 256
        private const val PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256"
        private val keyCreationLock = Any()
        private val platformKeys = VaultKeyAccess(
            lookup = {
                KeyStore.getInstance(ANDROID_KEY_STORE).apply { load(null) }.getKey(KEY_ALIAS, null) as SecretKey?
            },
            create = {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEY_STORE)
                val spec = KeyGenParameterSpec.Builder(
                    KEY_ALIAS,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                    .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setRandomizedEncryptionRequired(true)
                    .build()
                generator.init(spec)
                generator.generateKey()
            },
            missingIsDefinitive = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
        )
    }
}
