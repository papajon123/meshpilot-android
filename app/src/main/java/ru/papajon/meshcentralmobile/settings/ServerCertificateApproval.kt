package ru.papajon.meshcentralmobile.settings

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import ru.papajon.meshcentralmobile.mesh.tls.ServerCertificateFailure
import ru.papajon.meshcentralmobile.mesh.tls.ServerCertificateFailureKind
import ru.papajon.meshcentralmobile.security.CredentialScope

/** Binds a confirmation to one profile, endpoint, old pin and certificate; survives the lock screen. */
internal class ServerCertificateApproval(
    private val settings: SettingsRepository,
    private val appLock: AppLockController,
) {
    private val profile = settings.activeProfile
    private var previousPin: String? = null
    var pendingReplacement by mutableStateOf<ServerCertificateFailure?>(null)
        private set
    var pendingForget by mutableStateOf(false)
        private set

    private fun currentServer(failure: ServerCertificateFailure): Boolean =
        CredentialScope.matches(profile.serverUrl, failure.serverAddress)

    fun requestReplacement(failure: ServerCertificateFailure) {
        if (!currentServer(failure) || failure.kind != ServerCertificateFailureKind.Changed) return
        settings.withSelectedProfile(profile) { current ->
            previousPin = current.pinnedSpkiSha256 ?: return@withSelectedProfile
            pendingReplacement = failure
            appLock.lockNow() // Fresh PIN/biometric proof, even if the app was already unlocked.
        }
    }

    fun approve(failure: ServerCertificateFailure): Boolean = settings.withSelectedProfile(profile) { current ->
        if (appLock.isLocked || !currentServer(failure)) return@withSelectedProfile false
        val allowed = when (failure.kind) {
            ServerCertificateFailureKind.Untrusted -> current.pinnedSpkiSha256 == null && current.expectedSpkiSha256 == null
            ServerCertificateFailureKind.Changed -> pendingReplacement == failure &&
                previousPin != null && current.pinnedSpkiSha256 == previousPin
            ServerCertificateFailureKind.ExpectedKeyConfirmation -> current.pinnedSpkiSha256 == null &&
                current.expectedSpkiSha256 != null && current.expectedSpkiSha256 == failure.expectedSpkiSha256
            else -> false
        }
        if (!allowed) return@withSelectedProfile false
        settings.updatePinnedServerKey(failure.spkiSha256)
        dismiss()
        true
    } == true

    fun requestForget() {
        settings.withSelectedProfile(profile) { current ->
            previousPin = current.pinnedSpkiSha256 ?: return@withSelectedProfile
            pendingForget = true
            // Otherwise forgetting and then trusting anew could bypass replacement reauthentication.
            appLock.lockNow()
        }
    }

    fun confirmForget(): Boolean = settings.withSelectedProfile(profile) { current ->
        if (appLock.isLocked || !pendingForget || current.pinnedSpkiSha256 != previousPin)
            return@withSelectedProfile false
        settings.updatePinnedServerKey(null)
        dismiss()
        true
    } == true

    fun dismiss() {
        pendingReplacement = null
        pendingForget = false
        previousPin = null
    }
}
