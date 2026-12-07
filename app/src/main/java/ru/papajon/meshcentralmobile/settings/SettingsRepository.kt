package ru.papajon.meshcentralmobile.settings

import ru.papajon.meshcentralmobile.json.optText

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.snapshots.Snapshot
import org.json.JSONArray
import org.json.JSONObject
import ru.papajon.meshcentralmobile.model.AppSettings
import ru.papajon.meshcentralmobile.model.DEFAULT_LOCK_TIMEOUT_SECONDS
import ru.papajon.meshcentralmobile.model.DEFAULT_SERVER_URL
import ru.papajon.meshcentralmobile.model.FavoriteLink
import ru.papajon.meshcentralmobile.model.ProfileCatalog
import ru.papajon.meshcentralmobile.model.ServerProfile
import ru.papajon.meshcentralmobile.model.CustomShortcut
import ru.papajon.meshcentralmobile.model.FavoriteCommand
import ru.papajon.meshcentralmobile.security.CredentialScope
import ru.papajon.meshcentralmobile.security.CredentialOperation
import ru.papajon.meshcentralmobile.security.SecureVault
import java.security.MessageDigest
import java.util.UUID
import java.util.Locale

class SettingsRepository(context: Context, private val preferencesName: String = PREFS_NAME) {
    val appContext: Context = context.applicationContext
    private val prefs = appContext.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    private val connectionScope = synchronized(connectionScopes) { connectionScopes.getOrPut(prefs, ::ConnectionScope) }

    val profilesState = mutableStateOf(synchronized(connectionScope) { restoreCatalogAddress(); loadProfiles() })
    val activeProfileIdState = mutableStateOf(selectedProfile(profilesState.value).id)
    internal val profileGenerationState = mutableLongStateOf(synchronized(connectionScope) { connectionScope.generation })
    val activeProfile: ServerProfile get() = profilesState.value.first { it.id == activeProfileIdState.value }

    val settingsState = mutableStateOf(loadSettings())
    val favoritesState = mutableStateOf(loadFavorites())

    init {
        // The first profile inherits the legacy settings. PIN/privacy and their existing keys stay global.
        if (usesLegacyCatalog()) {
            val legacyFavorites = prefs.getString(KEY_FAVORITES, null)
            val editor = prefs.edit()
                .putString(KEY_PROFILES, ProfileCatalog.encode(profilesState.value))
                .putString(KEY_ACTIVE_PROFILE, activeProfileIdState.value)
            if (legacyFavorites != null) editor.putString(favoriteKey(activeProfile), legacyFavorites)
            editor.apply()
        }
    }

    fun createProfile(name: String, serverUrl: String, onboardingCompleted: Boolean = false): ServerProfile = synchronized(connectionScope) {
        val profiles = loadProfiles()
        require(profiles.size < ProfileCatalog.MAX_PROFILES) { "Profile limit reached" }
        require(name.isNotBlank() && name.trim().length <= 80) { "Invalid profile name" }
        val profile = ServerProfile(UUID.randomUUID().toString(), name.trim(), serverUrl.trim(),
            onboardingCompleted = onboardingCompleted)
        persistProfiles(profiles + profile, selectedProfile(profiles).id)
        profile
    }

    fun activateProfile(id: String): Boolean = synchronized(connectionScope) {
        val profiles = loadProfiles()
        if (profiles.none { it.id == id }) return@synchronized false
        val previousId = selectedProfile(profiles).id
        if (id != previousId) {
            ru.papajon.meshcentralmobile.integration.LauncherCoordinator.activate(appContext, id)
            SecureVault(appContext, previousId).rememberedDevice.clear()
        }
        persistProfiles(profiles, id)
        true
    }

    fun renameProfile(id: String, name: String): Boolean = synchronized(connectionScope) {
        val profiles = loadProfiles()
        if (name.isBlank() || name.trim().length > 80 || profiles.none { it.id == id }) return@synchronized false
        persistProfiles(profiles.map { if (it.id == id) it.copy(name = name.trim()) else it }, selectedProfile(profiles).id)
        true
    }

    fun removeProfile(id: String): Boolean = synchronized(connectionScope) {
        val profiles = loadProfiles()
        if (profiles.size <= 1 || profiles.none { it.id == id }) return@synchronized false
        ru.papajon.meshcentralmobile.integration.LauncherCoordinator.clear(appContext, id)
        SecureVault(appContext, id).rememberedDevice.clear()
        val remaining = profiles.filterNot { it.id == id }
        val previousId = selectedProfile(profiles).id
        val active = previousId.takeIf { it != id } ?: remaining.first().id
        if (previousId == id) ru.papajon.meshcentralmobile.integration.LauncherCoordinator.activate(appContext, active)
        val editor = prefs.edit()
        prefs.all.keys.filter { it.startsWith("profile_favorites.$id.") }.forEach(editor::remove)
        editor.apply()
        persistProfiles(remaining, active, removedId = id)
        true
    }

    fun getSettings(): AppSettings = settingsState.value

    /** A window refreshes its presentation on reentry. Mutations still check the persisted selection. */
    internal fun refreshSelection(): ServerProfile = synchronized(connectionScope) {
        restoreCatalogAddress()
        val profiles = loadProfiles()
        val profile = selectedProfile(profiles)
        publishProfiles(profiles, profile.id, loadFavorites(profile))
        profile
    }

    internal fun credentialOperation(parent: CredentialOperation, profile: ServerProfile): CredentialOperation {
        val generation = synchronized(connectionScope) { connectionScope.generation }
        return CredentialOperation(parent, connectionScope) {
            connectionScope.generation == generation && matchesSelection(profile, selectedProfile(loadProfiles()))
        }
    }

    internal fun <T> withSelectedProfile(expected: ServerProfile, action: (ServerProfile) -> T): T? =
        synchronized(connectionScope) {
            val current = selectedProfile(loadProfiles())
            if (matchesSelection(expected, current)) action(current) else null
        }

    internal fun recoveredServerAddress(profileId: String): String? =
        prefs.getString(recoveredAddressKey(profileId), null)

    internal fun allowsAutomaticSignIn(profileId: String): Boolean = synchronized(connectionScope) {
        !prefs.contains(recoveredAddressKey(profileId)) && pendingExplicitSignIn(profileId) == null
    }

    internal fun pendingExplicitSignIn(profileId: String): String? = synchronized(connectionScope) {
        explicitSignInChallenge(profileId)?.takeUnless { challenge ->
            val server = currentProfile(profileId)?.serverUrl
            server != null && SecureVault(appContext, profileId).hasExplicitSignInProof(challenge, server)
        }
    }

    internal fun explicitSignInChallenge(profileId: String): String? =
        prefs.getString(explicitSignInKey(profileId), null)

    /** Read persisted policy, including changes made by another repository instance. */
    fun currentProfile(id: String): ServerProfile? = loadProfiles().firstOrNull { it.id == id }

    /** Keep the listener strongly referenced until the caller closes its in-flight operation. */
    fun observeProfile(id: String, onChanged: (ServerProfile?) -> Unit): AutoCloseable {
        return observeCatalog { onChanged(currentProfile(id)) }
    }

    internal fun observeCatalog(onChanged: () -> Unit): AutoCloseable {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == KEY_PROFILES || key == KEY_ACTIVE_PROFILE || key == null) onChanged()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        return AutoCloseable { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    fun addFavoriteCommand(profileId: String, command: FavoriteCommand): Boolean = editProfile(profileId) {
        if (!command.valid || it.favoriteCommands.size >= FavoriteCommand.LIMIT) null
        else it.copy(favoriteCommands = it.favoriteCommands + command)
    }

    fun removeFavoriteCommand(profileId: String, index: Int) {
        editProfile(profileId) { it.copy(favoriteCommands = it.favoriteCommands.filterIndexed { i, _ -> i != index }) }
    }

    fun addShortcut(profileId: String, shortcut: CustomShortcut): Boolean = editProfile(profileId) {
        if (!shortcut.valid || it.customShortcuts.size >= CustomShortcut.MAX_SHORTCUTS) null
        else it.copy(customShortcuts = it.customShortcuts + shortcut)
    }

    fun removeShortcut(profileId: String, index: Int) {
        editProfile(profileId) { it.copy(customShortcuts = it.customShortcuts.filterIndexed { i, _ -> i != index }) }
    }

    private fun editProfile(id: String, change: (ServerProfile) -> ServerProfile?): Boolean = synchronized(connectionScope) {
        val profiles = loadProfiles()
        val profile = profiles.firstOrNull { it.id == id } ?: return@synchronized false
        val edited = change(profile) ?: return@synchronized false
        persistProfiles(profiles.map { if (it.id == id) edited else it }, selectedProfile(profiles).id)
        true
    }

    fun updateServerUrl(url: String) {
        saveServerAddress(url, completeSetup = false)
    }

    internal fun saveServerAddress(url: String, completeSetup: Boolean) = synchronized(connectionScope) {
        val expected = activeProfile
        withSelectedProfile(expected) { current ->
            if (!sameAddress(current.serverUrl, url)) {
                ru.papajon.meshcentralmobile.integration.LauncherCoordinator.clear(appContext, current.id)
                SecureVault(appContext, current.id).rememberedDevice.clear()
            }
            updateActiveProfile(confirmAddress = completeSetup) {
                it.withServerUrl(url).let { updated ->
                    if (completeSetup) updated.copy(onboardingCompleted = true) else updated
                }
            }
        }
    }

    fun updatePinnedServerKey(spkiSha256: String?) {
        require(spkiSha256 == null || spkiSha256.matches(Regex("[0-9a-f]{64}")))
        updateActiveProfile {
            SecureVault(appContext, it.id).rememberedDevice.clear()
            it.copy(pinnedSpkiSha256 = spkiSha256, expectedSpkiSha256 = null)
        }
    }

    fun completeOnboarding() {
        updateActiveProfile { it.copy(onboardingCompleted = true) }
    }

    fun updateAllowHttpInDebug(enabled: Boolean) {
        updateActiveProfile { it.copy(allowHttpInDebug = enabled) }
    }

    fun updateBlockScreenshots(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BLOCK_SCREENSHOTS, enabled).apply()
        settingsState.value = loadSettings()
    }

    fun updateTrustSelfSignedCertificates(enabled: Boolean) {
        updateActiveProfile {
            if (it.trustSelfSignedCertificates != enabled) {
                SecureVault(appContext, it.id).rememberedDevice.clear()
            }
            it.copy(trustSelfSignedCertificates = enabled)
        }
    }

    fun updateBiometricUnlock(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_BIOMETRIC_UNLOCK, enabled).apply()
        settingsState.value = loadSettings()
    }

    fun updateRequestUserConsent(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_REQUEST_CONSENT, enabled).apply()
        settingsState.value = loadSettings()
    }
    internal fun currentRequestUserConsent(): Boolean = prefs.getBoolean(KEY_REQUEST_CONSENT, false)

    fun updateLockTimeoutSeconds(seconds: Long) {
        require(seconds in AppLockTimeout.range)
        prefs.edit().putLong(KEY_LOCK_TIMEOUT_SECONDS, seconds).apply()
        settingsState.value = loadSettings()
    }

    fun updateStylusPrecision(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_STYLUS_PRECISION, enabled).apply()
        settingsState.value = loadSettings()
    }

    fun markStylusHintSeen() {
        updateStylusHintSeen(true)
    }

    fun updateStylusHintSeen(seen: Boolean) {
        prefs.edit().putBoolean(KEY_STYLUS_HINT_SEEN, seen).apply()
        settingsState.value = loadSettings()
    }

    fun saveLastBackgroundAt(timestampMillis: Long) {
        prefs.edit().putLong(KEY_LAST_BACKGROUND_AT, timestampMillis).apply()
    }

    fun getLastBackgroundAt(): Long = prefs.getLong(KEY_LAST_BACKGROUND_AT, 0L)

    fun updateHideDevicesWhenLocked(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_HIDE_DEVICES, enabled).apply()
        settingsState.value = loadSettings()
        ru.papajon.meshcentralmobile.integration.LauncherCoordinator.render(appContext)
    }

    internal fun readAppearance() = ru.papajon.meshcentralmobile.ui.theme.AppearancePreferences(appContext, preferencesName).read()

    fun favoritesForProfile(profile: ServerProfile): List<FavoriteLink> = loadFavorites(profile)

    /** Add a validated backup in one preference transaction. Never replace an existing profile. */
    suspend fun appendImportedProfiles(entries: List<Pair<ServerProfile, List<FavoriteLink>>>,
        preferences: ru.papajon.meshcentralmobile.backup.BackupPreferences? = null,
        commit: (SharedPreferences.Editor) -> Boolean = { it.commit() }) {
        val combined = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        readAppearance() // Migrate existing appearance before making the single import transaction.
        val current = loadProfiles()
        require(current.size + entries.size <= ProfileCatalog.MAX_PROFILES)
        require(entries.map { it.first.id }.distinct().size == entries.size)
        require(entries.none { pair -> current.any { it.id == pair.first.id } })
        val combined = current + entries.map { it.first }
        val editor = prefs.edit().putString(KEY_PROFILES, ProfileCatalog.encode(combined))
            .putString(KEY_PROFILES_BACKUP, ProfileCatalog.encode(current))
        val affected = mutableSetOf(KEY_PROFILES, KEY_PROFILES_BACKUP)
        entries.forEach { (profile, favorites) ->
            affected += favoriteKey(profile)
            editor.putString(favoriteKey(profile), JSONArray().apply {
                favorites.forEach { put(JSONObject().put("name", it.name).put("url", it.url)) }
            }.toString())
        }
        preferences?.let { values ->
            editor.putBoolean(KEY_BLOCK_SCREENSHOTS, values.blockScreenshots)
                .putLong(KEY_LOCK_TIMEOUT_SECONDS, values.lockTimeoutSeconds)
                .putBoolean(KEY_STYLUS_PRECISION, values.stylusPrecisionEnabled)
                .putBoolean(KEY_STYLUS_HINT_SEEN, values.stylusHintSeen)
                .putBoolean(KEY_HIDE_DEVICES, values.hideDevicesWhenLocked)
                .putString("theme_mode", values.themeMode).putBoolean("dynamic_color", values.dynamicColor)
            affected += setOf(KEY_BLOCK_SCREENSHOTS, KEY_LOCK_TIMEOUT_SECONDS, KEY_STYLUS_PRECISION, KEY_STYLUS_HINT_SEEN,
                KEY_HIDE_DEVICES, "theme_mode", "dynamic_color")
        }
        val previous = prefs.all.filterKeys { it in affected }
        try { check(commit(editor)) { "Import storage unavailable" } }
        catch (error: Exception) {
            // SharedPreferences may publish its memory map before a failed disk commit. Restore
            // only this transaction's keys, never unrelated timestamps or concurrent preferences.
            val rollback = prefs.edit()
            affected.forEach { key -> when (val value = previous[key]) {
                is String -> rollback.putString(key, value)
                is Boolean -> rollback.putBoolean(key, value)
                is Long -> rollback.putLong(key, value)
                else -> rollback.remove(key)
            } }
            rollback.commit()
            throw error
        }
        combined
        }
        profilesState.value = combined
        settingsState.value = loadSettings()
    }

    // Lock policy is process-wide even when another Activity owns a different UI repository.
    internal fun currentBiometricUnlockEnabled(): Boolean = prefs.getBoolean(KEY_BIOMETRIC_UNLOCK, false)
    internal fun currentLockTimeoutSeconds(): Long = prefs.getLong(KEY_LOCK_TIMEOUT_SECONDS, DEFAULT_LOCK_TIMEOUT_SECONDS)

    fun addFavorite(name: String, url: String) {
        val updated = favoritesState.value
            .filterNot { it.url == url }
            .plus(FavoriteLink(name = name.ifBlank { url }, url = url))
        saveFavorites(updated)
    }

    fun removeFavorite(url: String) {
        saveFavorites(favoritesState.value.filterNot { it.url == url })
    }

    private fun loadSettings(): AppSettings {
        val profile = activeProfile
        return AppSettings(
            serverUrl = profile.serverUrl,
            onboardingCompleted = profile.onboardingCompleted,
            allowHttpInDebug = profile.allowHttpInDebug,
            trustSelfSignedCertificates = profile.trustSelfSignedCertificates,
            blockScreenshots = prefs.getBoolean(KEY_BLOCK_SCREENSHOTS, false),
            biometricUnlockEnabled = prefs.getBoolean(KEY_BIOMETRIC_UNLOCK, false),
            requestUserConsent = currentRequestUserConsent(),
            lockTimeoutSeconds = prefs.getLong(KEY_LOCK_TIMEOUT_SECONDS, DEFAULT_LOCK_TIMEOUT_SECONDS),
            stylusPrecisionEnabled = prefs.getBoolean(KEY_STYLUS_PRECISION, true),
            stylusHintSeen = prefs.getBoolean(KEY_STYLUS_HINT_SEEN, false),
            hideDevicesWhenLocked = prefs.getBoolean(KEY_HIDE_DEVICES, false),
        )
    }

    private fun loadFavorites(profile: ServerProfile = activeProfile): List<FavoriteLink> {
        val stored = prefs.getString(favoriteKey(profile), null)
            ?: (if (usesLegacyCatalog() && profile.id == ProfileCatalog.DEFAULT_ID) prefs.getString(KEY_FAVORITES, null) else null)
            ?: return emptyList()
        return runCatching {
        val array = JSONArray(stored)
        buildList {
            for (index in 0 until array.length()) {
                val item = array.optJSONObject(index) ?: continue
                val name = item.optText("name")
                val url = item.optText("url")
                if (name.isNotBlank() && url.isNotBlank()) {
                    add(FavoriteLink(name = name, url = url))
                }
            }
        }
        }.getOrDefault(emptyList())
    }

    private fun saveFavorites(favorites: List<FavoriteLink>) {
        val array = JSONArray()
        favorites.forEach { favorite ->
            array.put(
                JSONObject()
                    .put("name", favorite.name)
                    .put("url", favorite.url),
            )
        }
        prefs.edit().putString(favoriteKey(activeProfile), array.toString())
            .putString(KEY_FAVORITES, array.toString()).apply()
        favoritesState.value = favorites
    }

    private fun loadProfiles(): List<ServerProfile> {
        val current = ProfileCatalog.decode(prefs.getString(KEY_PROFILES, null))
        if (current.isNotEmpty()) return current
        val previous = ProfileCatalog.decode(prefs.getString(KEY_PROFILES_BACKUP, null))
        if (previous.isNotEmpty()) return previous
        val url = prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL) ?: DEFAULT_SERVER_URL
        return listOf(ServerProfile(ProfileCatalog.DEFAULT_ID,
            runCatching { java.net.URI(url).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: "MeshCentral",
            url, prefs.getBoolean(KEY_ONBOARDING_DONE, false), prefs.getBoolean(KEY_ALLOW_HTTP_DEBUG, false),
            prefs.getBoolean(KEY_TRUST_SELF_SIGNED, false)))
    }

    private fun selectedProfile(profiles: List<ServerProfile>): ServerProfile =
        profiles.firstOrNull { it.id == prefs.getString(KEY_ACTIVE_PROFILE, null) } ?: profiles.first()

    private fun matchesSelection(expected: ServerProfile, current: ServerProfile): Boolean =
        expected.id == current.id && sameAddress(expected.serverUrl, current.serverUrl) &&
            sameAddress(prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL).orEmpty(), current.serverUrl)

    private fun recoveredAddressKey(id: String) = "profile_recovered_server.$id"
    private fun explicitSignInKey(id: String) = "profile_explicit_sign_in.$id"

    /** A recovered catalog is a draft when the last active endpoint disagrees with it. */
    private fun restoreCatalogAddress() {
        if (ProfileCatalog.decode(prefs.getString(KEY_PROFILES, null)).isNotEmpty()) return
        val backup = ProfileCatalog.decode(prefs.getString(KEY_PROFILES_BACKUP, null))
        if (backup.isEmpty()) return
        val profile = selectedProfile(backup)
        val lastActiveId = prefs.getString(KEY_ACTIVE_PROFILE, null)
        val lastAddress = prefs.getString(KEY_SERVER_URL, null)
        if (lastActiveId == profile.id && lastAddress != null && sameAddress(profile.serverUrl, lastAddress)) return

        val candidate = recoveredServerAddress(profile.id) ?: lastAddress?.takeIf {
            lastActiveId == profile.id && ServerUrlValidator.validate(it, allowHttpInDebug = true) == null
        }.orEmpty()
        val draft = profile.copy(onboardingCompleted = false, trustSelfSignedCertificates = false,
            pinnedSpkiSha256 = null, expectedSpkiSha256 = null)
        persistProfiles(backup.map { if (it.id == profile.id) draft else it }, profile.id, recoveredAddress = candidate,
            publish = false)
    }

    private fun usesLegacyCatalog(): Boolean =
        ProfileCatalog.decode(prefs.getString(KEY_PROFILES, null)).isEmpty() &&
            ProfileCatalog.decode(prefs.getString(KEY_PROFILES_BACKUP, null)).isEmpty()

    private fun favoriteKey(profile: ServerProfile): String {
        val server = CredentialScope.normalize(profile.serverUrl) ?: profile.serverUrl.trim()
        val digest = MessageDigest.getInstance("SHA-256").digest(server.toByteArray())
            .joinToString("") { "%02x".format(Locale.ROOT, it.toInt() and 0xff) }
        return "profile_favorites.${profile.id}.$digest"
    }

    private fun updateActiveProfile(confirmAddress: Boolean = false, change: (ServerProfile) -> ServerProfile) =
        withSelectedProfile(activeProfile) { profile ->
            persistProfiles(loadProfiles().map { if (it.id == profile.id) change(it) else it }, profile.id,
                confirmAddress = confirmAddress)
        }

    private fun publishProfiles(profiles: List<ServerProfile>, activeId: String, favorites: List<FavoriteLink>) {
        Snapshot.withMutableSnapshot {
            profilesState.value = profiles
            activeProfileIdState.value = activeId
            profileGenerationState.longValue = connectionScope.generation
            settingsState.value = loadSettings()
            favoritesState.value = favorites
        }
    }

    private fun persistProfiles(
        profiles: List<ServerProfile>, activeId: String, removedId: String? = null,
        confirmAddress: Boolean = false, recoveredAddress: String? = null, publish: Boolean = true,
    ) =
        synchronized(connectionScope) {
            val profile = profiles.first { it.id == activeId }
            if (prefs.getString(KEY_ACTIVE_PROFILE, ProfileCatalog.DEFAULT_ID) != activeId ||
                !sameAddress(prefs.getString(KEY_SERVER_URL, DEFAULT_SERVER_URL).orEmpty(), profile.serverUrl) ||
                recoveredAddress != null || (confirmAddress && recoveredServerAddress(activeId) != null)) {
                connectionScope.generation++
            }
            val previousProfiles = ProfileCatalog.decode(prefs.getString(KEY_PROFILES, null))
            val favorites = loadFavorites(profile)
            val editor = prefs.edit()
            if (removedId != null) editor.remove(recoveredAddressKey(removedId)).remove(explicitSignInKey(removedId))
            if (recoveredAddress != null) editor.putString(recoveredAddressKey(activeId), recoveredAddress)
            else if (confirmAddress && recoveredServerAddress(activeId) != null) {
                editor.remove(recoveredAddressKey(activeId)).putString(explicitSignInKey(activeId), UUID.randomUUID().toString())
            } else if (prefs.contains(explicitSignInKey(activeId)) &&
                previousProfiles.any { it.id == activeId && !sameAddress(it.serverUrl, profile.serverUrl) }
            ) {
                // A new endpoint cannot use proof from the previous address.
                editor.putString(explicitSignInKey(activeId), UUID.randomUUID().toString())
            }
            val backup = previousProfiles.filterNot { it.id == removedId }.map { previous ->
                val current = profiles.firstOrNull { it.id == previous.id }
                // Recovery may restore old display metadata, but never resurrect revoked trust or
                // apply a new endpoint's key to the previous endpoint.
                previous.copy(pinnedSpkiSha256 = current?.pinnedSpkiSha256?.takeIf {
                    CredentialScope.matches(previous.serverUrl, current.serverUrl)
                }, expectedSpkiSha256 = current?.expectedSpkiSha256?.takeIf { CredentialScope.matches(previous.serverUrl, current.serverUrl) })
            }
            if (backup.isNotEmpty() && previousProfiles != profiles) {
                editor.putString(KEY_PROFILES_BACKUP, ProfileCatalog.encode(backup))
            }
            editor.putString(KEY_PROFILES, ProfileCatalog.encode(profiles))
                .putString(KEY_ACTIVE_PROFILE, activeId)
                .putString(KEY_SERVER_URL, profile.serverUrl)
                .putBoolean(KEY_ONBOARDING_DONE, profile.onboardingCompleted)
                .putBoolean(KEY_ALLOW_HTTP_DEBUG, profile.allowHttpInDebug)
                .putBoolean(KEY_TRUST_SELF_SIGNED, profile.trustSelfSignedCertificates)
                .putString(KEY_FAVORITES, JSONArray().apply {
                    favorites.forEach { put(JSONObject().put("name", it.name).put("url", it.url)) }
                }.toString()).apply()
            if (publish) publishProfiles(profiles, activeId, favorites)
        }

    private fun sameAddress(first: String, second: String) =
        first == second || CredentialScope.matches(first, second)

    private class ConnectionScope(var generation: Long = 0)

    companion object {
        private val connectionScopes = java.util.WeakHashMap<SharedPreferences, ConnectionScope>()
        private const val PREFS_NAME = "app_settings"
        private const val KEY_SERVER_URL = "server_url"
        private const val KEY_ONBOARDING_DONE = "onboarding_done"
        private const val KEY_ALLOW_HTTP_DEBUG = "allow_http_debug"
        private const val KEY_TRUST_SELF_SIGNED = "trust_self_signed"
        private const val KEY_BLOCK_SCREENSHOTS = "block_screenshots"
        private const val KEY_BIOMETRIC_UNLOCK = "biometric_unlock"
        private const val KEY_REQUEST_CONSENT = "request_user_consent"
        private const val KEY_LOCK_TIMEOUT_SECONDS = "lock_timeout_seconds"
        private const val KEY_LAST_BACKGROUND_AT = "last_background_at"
        private const val KEY_STYLUS_PRECISION = "stylus_precision"
        private const val KEY_STYLUS_HINT_SEEN = "stylus_hint_seen"
        private const val KEY_HIDE_DEVICES = "hide_devices_when_locked"
        private const val KEY_FAVORITES = "favorites"
        private const val KEY_PROFILES = "server_profiles_v1"
        private const val KEY_PROFILES_BACKUP = "server_profiles_v1_previous"
        private const val KEY_ACTIVE_PROFILE = "active_server_profile"
    }
}
