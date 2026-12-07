package ru.papajon.meshcentralmobile.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.model.StoredCredentials
import ru.papajon.meshcentralmobile.security.SavedSignIn
import ru.papajon.meshcentralmobile.security.SecureVault
import ru.papajon.meshcentralmobile.security.CredentialOperation

internal class SavedSignInPresentation(
    val username: String?,
    val notice: Int?,
    val refresh: () -> Unit,
)

@Composable
internal fun rememberSavedSignIn(
    vault: SecureVault,
    server: String,
    enabled: Boolean,
    started: Boolean,
    operation: CredentialOperation? = null,
    isCurrent: () -> Boolean,
    canAutoSignIn: () -> Boolean,
    onAutoSignIn: (StoredCredentials) -> Unit,
): SavedSignInPresentation {
    val allowAutoSignIn by rememberUpdatedState(canAutoSignIn)
    var revision by remember(vault) { mutableIntStateOf(0) }
    val refresh: () -> Unit = remember(vault) { { revision++ } }
    DisposableEffect(vault) {
        val observation = vault.observeCredentialChanges(refresh)
        onDispose { observation.close() }
    }

    var username by remember(vault, server) { mutableStateOf<String?>(null) }
    var notice by remember(vault, server) { mutableStateOf<Int?>(null) }
    var displayedRevision by remember(vault, server) { mutableIntStateOf(-1) }
    var decidedAutoSignIn by remember(vault, server) { mutableStateOf(false) }
    LaunchedEffect(vault, server, enabled, started, revision, operation) {
        if (!enabled || !started) return@LaunchedEffect
        val requestRevision = revision
        val stored = withContext(Dispatchers.IO) { vault.restoreCredentials(server, operation ?: CredentialOperation.unrestricted) }
        if (!isCurrent() || requestRevision != revision) return@LaunchedEffect
        displayedRevision = requestRevision
        val credentials = (stored as? SavedSignIn.Available)?.credentials
        username = credentials?.username
        notice = when (stored) {
            SavedSignIn.Unreadable -> R.string.login_saved_sign_in_unreadable
            SavedSignIn.Unavailable -> R.string.login_saved_sign_in_unavailable
            else -> null
        }
        if (!decidedAutoSignIn) {
            decidedAutoSignIn = true
            if (credentials != null && allowAutoSignIn()) onAutoSignIn(credentials)
        }
    }
    return SavedSignInPresentation(username.takeIf { displayedRevision == revision },
        notice.takeIf { displayedRevision == revision }, refresh)
}
