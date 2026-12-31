package ru.papajon.meshcentralmobile.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material3.Scaffold
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import ru.papajon.meshcentralmobile.BuildConfig
import ru.papajon.meshcentralmobile.R
import ru.papajon.meshcentralmobile.model.AppDestination
import ru.papajon.meshcentralmobile.security.SecureVault
import ru.papajon.meshcentralmobile.security.CredentialOperation
import ru.papajon.meshcentralmobile.settings.AppLockController
import ru.papajon.meshcentralmobile.settings.ServerCertificateApproval
import ru.papajon.meshcentralmobile.ui.screens.ForgetServerKeyDialog
import ru.papajon.meshcentralmobile.settings.ServerUrlValidator
import ru.papajon.meshcentralmobile.settings.SettingsRepository
import ru.papajon.meshcentralmobile.ui.components.MeshNavigationRail
import ru.papajon.meshcentralmobile.ui.components.MeshNavigationBar
import ru.papajon.meshcentralmobile.ui.components.ConnectionNotice
import ru.papajon.meshcentralmobile.ui.screens.DevicesScreen
import ru.papajon.meshcentralmobile.ui.screens.DeviceScreen
import ru.papajon.meshcentralmobile.ui.screens.TerminalScreen
import ru.papajon.meshcentralmobile.ui.screens.FilesScreen
import ru.papajon.meshcentralmobile.ui.screens.LoginScreen
import ru.papajon.meshcentralmobile.ui.screens.AmtSignInDialog
import ru.papajon.meshcentralmobile.ui.screens.LockScreen
import ru.papajon.meshcentralmobile.ui.screens.OnboardingScreen
import ru.papajon.meshcentralmobile.ui.screens.RemoteDesktopScreen
import ru.papajon.meshcentralmobile.ui.screens.ServerSettingsScreen
import ru.papajon.meshcentralmobile.ui.screens.SettingsScreen
import ru.papajon.meshcentralmobile.ui.theme.MeshTheme
import ru.papajon.meshcentralmobile.ui.screens.profiles.ServerProfilesSheet
import ru.papajon.meshcentralmobile.discovery.RecentDevicesStore
import ru.papajon.meshcentralmobile.model.ProfileCatalog
import ru.papajon.meshcentralmobile.security.CredentialScope
import androidx.compose.runtime.key
import ru.papajon.meshcentralmobile.localization.UiText
import ru.papajon.meshcentralmobile.localization.asString
import ru.papajon.meshcentralmobile.ui.components.SessionWorkspaceSheet
import ru.papajon.meshcentralmobile.management.DeviceInspectorController
import ru.papajon.meshcentralmobile.mesh.MeshClientState
import ru.papajon.meshcentralmobile.ui.screens.management.DeviceInspectorScreen
import ru.papajon.meshcentralmobile.ui.screens.companion.CompanionScreen
import ru.papajon.meshcentralmobile.ui.screens.transfers.TransferQueueSheet
import ru.papajon.meshcentralmobile.ui.components.ShareDestinationPanel
import ru.papajon.meshcentralmobile.background.FileTransferService
import androidx.core.content.ContextCompat
import ru.papajon.meshcentralmobile.notifications.NotificationController
import ru.papajon.meshcentralmobile.ui.screens.notifications.NotificationSettingsSheet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ru.papajon.meshcentralmobile.update.AppUpdateViewModel
import ru.papajon.meshcentralmobile.ui.components.UpdateConsentDialog
import ru.papajon.meshcentralmobile.ui.components.UpdateLifecycle
import ru.papajon.meshcentralmobile.ui.components.UpdateNotice
import ru.papajon.meshcentralmobile.ui.components.UpdateSettings

@Composable
internal fun rememberHistorySession(
    inspector: DeviceInspectorController,
    profileId: String,
    state: MeshClientState,
): Any = remember(inspector, profileId, state.userId, state.socketConnected, state.controlGeneration) { Any() }

@Composable
@OptIn(ExperimentalMaterial3Api::class)
fun MeshCentralApp(
    settingsRepository: SettingsRepository,
    secureVault: SecureVault,
    appLockController: AppLockController,
    onScreenshotBlockingChanged: (Boolean) -> Unit,
    onBiometricUnlockRequested: ((Boolean, String?) -> Unit) -> Unit,
    onRemoteFullscreenChanged: (Boolean) -> Unit,
) {
    val activeProfileId by settingsRepository.activeProfileIdState
    val profileGeneration by settingsRepository.profileGenerationState
    var currentDestination by rememberSaveable(activeProfileId) { mutableStateOf(AppDestination.Devices) }
    var remoteFullscreen by rememberSaveable(activeProfileId) { mutableStateOf(false) }
    var loginDismissed by rememberSaveable(activeProfileId) { mutableStateOf(false) }
    var editingServer by rememberSaveable(activeProfileId) { mutableStateOf(false) }
    var serverEditorVersion by rememberSaveable(activeProfileId) { mutableIntStateOf(0) }
    var managingProfiles by rememberSaveable(activeProfileId) { mutableStateOf(false) }
    var managingSessions by rememberSaveable { mutableStateOf(false) }
    var managingTransfers by rememberSaveable { mutableStateOf(false) }
    var managingNotifications by rememberSaveable { mutableStateOf(false) }
    var managingBackup by rememberSaveable { mutableStateOf(false) }
    var profileError by remember { mutableStateOf<ru.papajon.meshcentralmobile.localization.UiText?>(null) }
    val settings by settingsRepository.settingsState
    val favorites by settingsRepository.favoritesState
    val profiles by settingsRepository.profilesState
    val sessionViewModel: MeshSessionViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
    val meshClient = sessionViewModel.client
    val activeProfile = profiles.first { it.id == activeProfileId }
    val certificateApproval = remember(meshClient, activeProfileId, settings.serverUrl, profileGeneration) {
        ServerCertificateApproval(settingsRepository, appLockController)
    }
    val workspace = sessionViewModel.workspace
    if (workspace.clearingSession) {
        // Keep every sign-in/profile action inaccessible until persisted cleanup has completed.
        // The state/job belongs to the workspace and survives Activity recreation.
        BackHandler { }
        AlertDialog(onDismissRequest = {}, text = {
            Text(stringResource(R.string.reliability_clearing_session))
        }, confirmButton = {})
        return
    }
    LaunchedEffect(workspace.selectedDeviceId, workspace.deviceTab) { sessionViewModel.rememberSelection() }
    val transfers by workspace.transfers.state.collectAsState()
    val profileVault = sessionViewModel.credentialVault
    val clientState by meshClient.clientState.collectAsState()
    LaunchedEffect(meshClient, clientState.savedSignInWriteFailed) {
        if (workspace.client === meshClient && clientState.savedSignInWriteFailed && meshClient.consumeSavedSignInWriteFailure()) {
            workspace.message = ru.papajon.meshcentralmobile.localization.UiText.Resource(R.string.login_saved_sign_in_write_failed)
        }
    }
    val amtSignIn by meshClient.amtSignInPrompt.collectAsState()
    val amtSignInResult by meshClient.amtSignInResult.collectAsState()
    LaunchedEffect(meshClient, amtSignInResult) {
        amtSignInResult?.let(meshClient::consumeAmtSignInResult)?.let { workspace.message = it }
    }
    val context = LocalContext.current
    val forwardNotificationPermission = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { /* Denying notifications does not revoke a user-started foreground connection. */ }
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateFlow.collectAsState()
    val signInServer = activeProfile.serverUrl
    val recoveredAddress = settingsRepository.recoveredServerAddress(activeProfileId)
    val profileOperation = remember(meshClient, activeProfile.id, signInServer, profileGeneration) {
        workspace.credentialOperation(meshClient, settingsRepository, activeProfile)
    }
    val started = lifecycleState.isAtLeast(Lifecycle.State.STARTED)
    var windowGeneration by remember(lifecycleOwner) { mutableStateOf(0) }
    val windowOperation = remember(profileOperation, lifecycleOwner, started, windowGeneration) {
        if (started) profileOperation?.let { CredentialOperation(it) } else null
    }
    DisposableEffect(windowOperation, lifecycleOwner) {
        fun cancelWindowOperations() {
            windowOperation?.let {
                it.cancel()
                meshClient.cancelPreparingSignIn(it)
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                cancelWindowOperations()
                windowGeneration++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            cancelWindowOperations()
        }
    }
    val updateModel: AppUpdateViewModel = androidx.lifecycle.viewmodel.compose.viewModel()
    val updateState by updateModel.state.collectAsState()
    val notificationController = remember(activeProfileId, settings.serverUrl, clientState.userId, meshClient) {
        NotificationController(context, activeProfileId, settings.serverUrl, clientState.userId.orEmpty(), meshClient, workspace.scope)
    }
    LaunchedEffect(workspace.transfers, transfers.any { it.status == ru.papajon.meshcentralmobile.transfer.TransferStatus.Queued || it.status == ru.papajon.meshcentralmobile.transfer.TransferStatus.Active }) {
        if (workspace.transfers.hasPending) {
            try { ContextCompat.startForegroundService(context, Intent(context, FileTransferService::class.java)) }
            catch (_: Exception) {
                workspace.transfers.cancelAll()
                workspace.message = ru.papajon.meshcentralmobile.localization.UiText.resource(R.string.workspace_background_unavailable)
            }
        }
    }
    LaunchedEffect(workspace.showChatsRequested) {
        if (workspace.showChatsRequested) { managingSessions = true; workspace.showChatsRequested = false }
    }
    LaunchedEffect(workspace.showTransfersRequested) {
        if (workspace.showTransfersRequested) { managingTransfers = true; workspace.showTransfersRequested = false }
    }
    val recentStore = remember(activeProfileId) { RecentDevicesStore(context, activeProfileId) }
    val recentScope = "$activeProfileId|${CredentialScope.normalize(settings.serverUrl)}|${clientState.userId.orEmpty()}"
    var recentIds by remember(recentScope) { mutableStateOf(recentStore.ids(recentScope)) }
    val devicesObservedAt = remember(meshClient, clientState.devices, clientState.devicesCurrent) { System.currentTimeMillis() }
    fun recordRecent(device: ru.papajon.meshcentralmobile.mesh.MeshDevice) {
        recentStore.record(recentScope, device.nodeId)
        recentIds = recentStore.ids(recentScope)
    }
    LaunchedEffect(activeProfileId, settings.serverUrl, clientState.userId, clientState.devices,
        clientState.devicesCurrent, clientState.socketConnected, favorites, recentIds) {
        val user = clientState.userId
        if (user != null && clientState.socketConnected && clientState.devicesCurrent && !clientState.requiresSignIn) {
            kotlinx.coroutines.delay(250)
            ru.papajon.meshcentralmobile.integration.LauncherCoordinator.publish(context,
                activeProfileId,
                ru.papajon.meshcentralmobile.integration.LauncherStore.scope(activeProfileId, settings.serverUrl, user),
                clientState.devices, favorites.map { it.url }.toSet(), recentIds, devicesObservedAt,
                canPublish = { !workspace.clearingSession && workspace.client === meshClient && workspace.profileId == activeProfileId &&
                    meshClient.clientState.value.userId == user && meshClient.clientState.value.devicesCurrent &&
                    CredentialScope.matches(meshClient.configuredServerAddress.orEmpty(), settings.serverUrl) },
            ).join()
        }
    }
    LaunchedEffect(meshClient, clientState.socketConnected, clientState.devicesCurrent, clientState.userId, appLockController.isLocked, lifecycleState) {
        if (lifecycleState.isAtLeast(Lifecycle.State.STARTED) && !appLockController.isLocked && clientState.socketConnected && clientState.devicesCurrent &&
            clientState.userId != null && !clientState.requiresSignIn && workspace.client === meshClient &&
            workspace.profileId == activeProfile.id && CredentialScope.matches(meshClient.configuredServerAddress.orEmpty(), activeProfile.serverUrl)) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                // Capture the authenticated profile object, never read a possibly switched
                // activeProfileId delegate after dispatching to IO.
                ru.papajon.meshcentralmobile.integration.WidgetRefreshGate(context).appAuthenticated(activeProfile.id)
            }
        }
    }
    var pendingFileClose by remember { mutableStateOf<(() -> Unit)?>(null) }
    var browserUnavailable by remember { mutableStateOf(false) }
    val fileState = sessionViewModel.filesController?.state?.collectAsState()?.value
    val sessionFileOperations = workspace.sessions.map { session ->
        key(session.id) {
            val state = session.files?.state?.collectAsState()?.value
            state?.let { it.busy || it.batchBusy } == true
        }
    }
    val fileOperationBusy = workspace.transfers.hasPending || sessionFileOperations.any { it }
    LaunchedEffect(fileState?.transferName, fileState?.batchBusy) {
        if (fileState?.batchBusy == true || (fileState?.transferName != null && fileState.busy)) {
            try { ContextCompat.startForegroundService(context, Intent(context, FileTransferService::class.java)) }
            catch (_: Exception) {
                sessionViewModel.filesController?.cancel()
                workspace.message = ru.papajon.meshcentralmobile.localization.UiText.resource(R.string.workspace_background_unavailable)
            }
        }
    }
    fun changeDeviceScreen(action: () -> Unit) {
        if (fileOperationBusy) pendingFileClose = action else action()
    }
    fun activateProfile(id: String, fromDestination: Boolean = false) {
        val operation = if (fromDestination) profileOperation else windowOperation
        operation?.whileCurrent {
            if (!fromDestination) workspace.cancelPendingDestinations()
            changeDeviceScreen {
                operation.whileCurrent activate@{
                    if (!settingsRepository.activateProfile(id)) return@activate
                    sessionViewModel.switchProfile(id)
                    managingProfiles = false
                    editingServer = false
                    loginDismissed = false
                    currentDestination = AppDestination.Devices
                    remoteFullscreen = false
                    onRemoteFullscreenChanged(false)
                }
            }
        }
    }
    LaunchedEffect(windowOperation, signInServer, clientState.userId) {
        windowOperation?.whileCurrent { sessionViewModel.bindIdentity(signInServer, clientState.userId) }
        pendingFileClose = null
    }
    BackHandler(enabled = currentDestination == AppDestination.Settings && !editingServer) {
        currentDestination = AppDestination.Devices
    }
    BackHandler(enabled = currentDestination == AppDestination.Devices && sessionViewModel.selectedDeviceId != null) {
        if (sessionViewModel.deviceTab == DeviceTab.Overview) sessionViewModel.browseDevices()
        else sessionViewModel.showOverview()
    }

    // An empty or invalid saved address must never be handed to the client, even if
    // a previous onboarding flag says setup has completed.
    val serverUrlIsValid = remember(settings.serverUrl, settings.allowHttpInDebug) {
        settings.serverUrl.isNotBlank() &&
            ServerUrlValidator.validate(
                settings.serverUrl,
                BuildConfig.DEBUG && settings.allowHttpInDebug,
            ) == null
    }

    LaunchedEffect(windowOperation, signInServer, settings.onboardingCompleted, recoveredAddress, settings.allowHttpInDebug,
        settings.trustSelfSignedCertificates, activeProfile.pinnedSpkiSha256, activeProfile.expectedSpkiSha256) {
        windowOperation?.whileCurrent {
            workspace.configureSelectedProfile(settingsRepository, activeProfile)
        }
    }
    DisposableEffect(settingsRepository, lifecycleOwner, started) {
        if (!started) return@DisposableEffect onDispose {}
        val main = android.os.Handler(android.os.Looper.getMainLooper())
        val refresh = Runnable {
            if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && !workspace.clearingSession) {
                workspace.refreshProfile(settingsRepository)
            }
        }
        val observation = settingsRepository.observeCatalog {
            // Apply after the settings transaction and its synchronous listeners have finished.
            main.removeCallbacks(refresh)
            main.post(refresh)
        }
        main.post(refresh)
        onDispose {
            observation.close()
            main.removeCallbacks(refresh)
        }
    }

    fun canNavigateProfile() = windowOperation?.whileCurrent { !appLockController.isLocked } == true
    fun openServerEditor() {
        if (canNavigateProfile() && !editingServer) {
            serverEditorVersion++
            editingServer = true
        }
    }

    fun profileIsCurrent() = canNavigateProfile() && recoveredAddress == null &&
        CredentialScope.matches(meshClient.configuredServerAddress, signInServer)

    fun openDeviceSignIn() {
        if (!meshClient.clientState.value.controlVerificationRequired || profileIsCurrent() &&
            windowOperation?.whileCurrent { meshClient.beginControlSignIn() } == true) loginDismissed = false
    }

    val signInVisible = !loginDismissed && !editingServer && currentDestination != AppDestination.Settings
    val signInOperation = remember(windowOperation, signInVisible) {
        if (signInVisible) windowOperation?.let { CredentialOperation(it) } else null
    }
    DisposableEffect(signInOperation) {
        onDispose {
            signInOperation?.let {
                it.cancel()
                meshClient.cancelPreparingSignIn(it)
            }
        }
    }

    val savedSignIn = rememberSavedSignIn(
        vault = profileVault,
        server = signInServer,
        enabled = recoveredAddress == null && settings.onboardingCompleted && serverUrlIsValid &&
            windowOperation != null && !appLockController.isLocked,
        started = started,
        operation = windowOperation,
        isCurrent = ::profileIsCurrent,
        canAutoSignIn = {
            signInOperation != null && !loginDismissed && settingsRepository.allowsAutomaticSignIn(activeProfileId) &&
                meshClient.canRestoreSignIn &&
                lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
        },
        onAutoSignIn = { credentials ->
            meshClient.loginFrom(signInOperation, signInServer, credentials.username, credentials.password,
                checkSavedCredentials = true, automatic = true)
        },
    )

    DisposableEffect(meshClient) {
        // The client lives in a ViewModel: only stop the network work here, do not close it on
        // recomposition or rotation.
        onDispose { }
    }

    val desktopPipHost = ru.papajon.meshcentralmobile.ui.screens.session.LocalDesktopPip.current
    LaunchedEffect(meshClient, currentDestination, appLockController.isLocked) {
        meshClient.setRemotePaused(currentDestination != AppDestination.Session || appLockController.isLocked)
    }
    DisposableEffect(lifecycleOwner, meshClient, currentDestination, appLockController.isLocked) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                // Stop the remote screen stream while the app is in the background.
                Lifecycle.Event.ON_STOP -> meshClient.onAppBackground()
                Lifecycle.Event.ON_START -> {
                    meshClient.onAppForeground()
                    if (currentDestination != AppDestination.Session || appLockController.isLocked) meshClient.setRemotePaused(true)
                }
                else -> Unit
            }
        }
        // MainActivity uses the process window registry; a stopped second Activity must not
        // background an already visible PiP. Standalone hosts retain the legacy lifecycle adapter.
        if (desktopPipHost == null) lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    // A successful sign-in returns the user to the computer list.
    LaunchedEffect(clientState.socketConnected) {
        if (clientState.socketConnected) loginDismissed = false
    }

    if (managingBackup) {
        ru.papajon.meshcentralmobile.backup.BackupScreen(settingsRepository,
            onClose = { managingBackup = false },
            onPreferencesImported = {
                onScreenshotBlockingChanged(settingsRepository.getSettings().blockScreenshots)
                appLockController.refreshLockRequirement()
            }, locked = appLockController.isLocked)
        if (!appLockController.isLocked) return
    }

    if (appLockController.isLocked) {
        if (desktopPipHost?.active == true) {
            ru.papajon.meshcentralmobile.ui.screens.session.LockedDesktopPip()
            return
        }
        val pinLength by produceState<Int?>(initialValue = null, secureVault) {
            value = withContext(Dispatchers.IO) { runCatching { secureVault.pinLength() }.getOrNull() }
        }
        LockScreen(
            biometricEnabled = settings.biometricUnlockEnabled,
            pinEnabled = secureVault.hasPin(),
            pinLength = pinLength,
            onPinSubmit = appLockController::unlockWithPinAsync,
            onBiometricUnlockRequested = { callback ->
                onBiometricUnlockRequested { success, error ->
                    if (success) appLockController.unlockAfterBiometric()
                    callback(success, error)
                }
            },
        )
        return
    }

    UpdateLifecycle(updateModel)
    ru.papajon.meshcentralmobile.ui.components.ArchiveCleanupNoticeDialog()
    // Ask once the user is signed in: before that the question interrupts first-run setup, and
    // Settings → Updates offers the same choice at any time.
    if (updateState.needsConsent && clientState.userId != null) UpdateConsentDialog(updateModel::consent)

    // Deliberately below the lock gate. Only opaque local tokens can address a cached device;
    // the current server snapshot and account must authorize it again before opening anything.
    // Incoming destinations belong to the workspace, including when Android saves window state.
    fun canHandleDestination() = profileOperation?.whileCurrent { !appLockController.isLocked } == true
    LaunchedEffect(workspace.launcherDestination, profileOperation, clientState.devicesCurrent, clientState.userId) {
        if (!canHandleDestination()) return@LaunchedEffect
        val token = workspace.launcherDestination ?: return@LaunchedEffect
        val cached = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            ru.papajon.meshcentralmobile.integration.LauncherStore(context).find(token)
        }
        // A new intent/manual cancellation may arrive before Compose cancels this IO lookup.
        if (workspace.launcherDestination != token || !canHandleDestination()) return@LaunchedEffect
        val entry = cached?.devices?.firstOrNull { it.token == token }
        if (cached == null || entry == null || profiles.none { it.id == cached.profileId }) {
            workspace.launcherDestination = null
            workspace.message = ru.papajon.meshcentralmobile.localization.UiText.resource(R.string.integration_unavailable)
            return@LaunchedEffect
        }
        val mayActivate = workspace.claimLauncherActivation(token)
        if (cached.profileId != activeProfileId) {
            if (mayActivate) activateProfile(cached.profileId, fromDestination = true)
            else workspace.launcherDestination = null
            return@LaunchedEffect
        }
        if (!clientState.devicesCurrent || clientState.requiresSignIn || clientState.userId == null) {
            loginDismissed = false
            return@LaunchedEffect
        }
        workspace.launcherDestination = null
        val currentScope = ru.papajon.meshcentralmobile.integration.LauncherStore.scope(activeProfileId, settings.serverUrl, clientState.userId!!)
        val device = clientState.devices.firstOrNull { it.nodeId == entry.nodeId && cached.scope == currentScope }
        if (device == null) {
            workspace.message = ru.papajon.meshcentralmobile.localization.UiText.resource(R.string.integration_unavailable)
        } else changeDeviceScreen {
            profileOperation?.whileCurrent {
                recordRecent(device)
                sessionViewModel.openDevice(device)
                sessionViewModel.showOverview()
                currentDestination = AppDestination.Devices
            }
        }
    }

    LaunchedEffect(workspace.eventDestination, profileOperation, clientState.devicesCurrent, clientState.userId) {
        if (!canHandleDestination()) return@LaunchedEffect
        val target = workspace.eventDestination ?: return@LaunchedEffect
        if (target.profileId != activeProfileId) { activateProfile(target.profileId, fromDestination = true); return@LaunchedEffect }
        if (target.nodeId == null) { managingNotifications = true; workspace.eventDestination = null; return@LaunchedEffect }
        if (!clientState.devicesCurrent || clientState.requiresSignIn) { loginDismissed = false; return@LaunchedEffect }
        val expectedClient = meshClient
        val device = try { expectedClient.resolveDevice(target.nodeId) }
        catch (_: kotlinx.coroutines.TimeoutCancellationException) { null }
        catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
        catch (_: Exception) { return@LaunchedEffect }
        if (workspace.client !== expectedClient || workspace.eventDestination != target || !canHandleDestination()) return@LaunchedEffect
        if (device != null) {
            sessionViewModel.openDevice(device)
            if (target.chatSession != null) {
                // Notifications only reopen an existing conversation; never invite a user implicitly.
                workspace.sessions.firstOrNull { it.id == target.chatSession && it.nodeId == device.nodeId && it.tab == DeviceTab.Chat }
                    ?.let { sessionViewModel.selectSession(it.id) } ?: sessionViewModel.showOverview()
            } else sessionViewModel.selectDeviceTab(DeviceTab.Help)
            currentDestination = AppDestination.Devices
            target.jobId?.let { jobId ->
                val companion = workspace.companion(device.nodeId)
                companion.refresh().join()
                if (workspace.eventDestination != target) return@LaunchedEffect
                companion.selectJob(jobId)
            }
        }
        if (device == null) {
            workspace.selectedDeviceId = target.nodeId
            sessionViewModel.showOverview()
            currentDestination = AppDestination.Devices
        }
        if (workspace.eventDestination == target) workspace.eventDestination = null
    }

    if (managingProfiles) ServerProfilesSheet(
        profiles = profiles,
        activeProfileId = activeProfileId,
        onActivate = { activateProfile(it) },
        onCreate = { name, url ->
            windowOperation?.whileCurrent {
                val validation = ServerUrlValidator.validate(url, allowHttpInDebug = false)
                when {
                    validation != null -> profileError = validation
                    profiles.size >= ProfileCatalog.MAX_PROFILES -> profileError = ru.papajon.meshcentralmobile.localization.UiText.resource(R.string.workspace_profile_limit, ProfileCatalog.MAX_PROFILES)
                    name.isBlank() || name.trim().length > 80 -> profileError = ru.papajon.meshcentralmobile.localization.UiText.resource(R.string.workspace_profile_error)
                    else -> {
                        profileError = null
                        val profile = settingsRepository.createProfile(name, url, onboardingCompleted = true)
                        activateProfile(profile.id)
                    }
                }
            }
        },
        onRename = { id, name ->
            windowOperation?.whileCurrent {
                profileError = if (settingsRepository.renameProfile(id, name)) null else
                    ru.papajon.meshcentralmobile.localization.UiText.resource(R.string.workspace_profile_error)
            }
        },
        onDelete = { id ->
            if (profiles.size > 1 && profiles.any { it.id == id }) changeDeviceScreen {
                windowOperation?.whileCurrent delete@{
                    if (!ru.papajon.meshcentralmobile.forward.PortForwardStore(context).deleteProfile(id)) {
                        profileError = ru.papajon.meshcentralmobile.localization.UiText.resource(R.string.workspace_profile_error)
                        return@delete
                    }
                    workspace.cancelPendingDestinations()
                    if (activeProfileId == id) {
                        sessionViewModel.switchProfile(profiles.first { it.id != id }.id)
                        loginDismissed = false
                    }
                    SecureVault(context, id).apply { clearCredentials(); clearLoginKey() }
                    NotificationController.disableLocal(context, id)
                    RecentDevicesStore(context, id).clearProfile()
                    settingsRepository.removeProfile(id)
                }
            }
        },
        onClose = { managingProfiles = false; profileError = null },
        error = profileError?.asString(),
    )
    if (managingSessions) SessionWorkspaceSheet(
        sessions = workspace.sessions,
        onSelect = { id ->
            sessionViewModel.selectSession(id)?.let { session ->
                currentDestination = if (session.tab == DeviceTab.Desktop) AppDestination.Session else AppDestination.Devices
            }
            managingSessions = false
        },
        onCloseSession = sessionViewModel::closeSession,
        onDismiss = { managingSessions = false },
    )
    if (managingTransfers) TransferQueueSheet(workspace.transfers, onClose = { managingTransfers = false }, onRetry = { id, name ->
        managingTransfers = false
        currentDestination = AppDestination.Devices
        workspace.retryTransfer(id, name)
    })
    if (managingNotifications) NotificationSettingsSheet(notificationController, onClose = { managingNotifications = false }, onOpenEvent = {
        managingNotifications = false
        workspace.eventDestination = ru.papajon.meshcentralmobile.workspace.EventDestination(activeProfileId, it.nodeId, it.jobId)
    })
    workspace.message?.let { message ->
        val sessionsAction = (message as? ru.papajon.meshcentralmobile.localization.UiText.Resource)?.id in
            setOf(R.string.workspace_capacity, R.string.workspace_desktop_limit)
        AlertDialog(
            onDismissRequest = { workspace.message = null },
            text = { Text(message.asString()) },
            confirmButton = { TextButton(onClick = { workspace.message = null; if (sessionsAction) managingSessions = true }) {
                Text(stringResource(if (sessionsAction) R.string.workspace_sessions else android.R.string.ok))
            } },
            dismissButton = { TextButton(onClick = { workspace.message = null }) { Text(stringResource(R.string.cancel)) } },
        )
    }

    val onboarding = recoveredAddress != null || !settings.onboardingCompleted || !serverUrlIsValid
    val editorVersion = serverEditorVersion
    val serverFormOperation = remember(windowOperation, onboarding, editingServer, editorVersion) {
        if (onboarding || editingServer) windowOperation?.let { CredentialOperation(it) } else null
    }
    DisposableEffect(serverFormOperation) { onDispose { serverFormOperation?.cancel() } }
    fun closeServerEditor() {
        if (serverEditorVersion == editorVersion && settingsRepository.activeProfile.id == activeProfile.id) {
            serverFormOperation?.cancel()
            editingServer = false
        }
    }

    suspend fun saveServer(url: String, key: String?): Boolean {
        val operation = serverFormOperation ?: return false
        val sameServer = CredentialScope.matches(signInServer, url)
        return withContext(Dispatchers.IO) {
            var reconnect = false
            val saved = try {
                profileVault.saveServerSettings(url, key, operation) { changedKey ->
                    if (!onboarding && !sameServer) NotificationController.disableLocal(context, activeProfile.id)
                    settingsRepository.saveServerAddress(url, completeSetup = onboarding)
                    reconnect = !onboarding && sameServer && changedKey
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                false
            }
            if (saved && !onboarding) withContext(NonCancellable + Dispatchers.Main.immediate) {
                closeServerEditor()
                if (reconnect) profileOperation?.whileCurrent { meshClient.logout(clearStoredCredentials = false) }
            }
            saved
        }
    }

    if (onboarding) {
        key(activeProfileId, recoveredAddress) {
            OnboardingScreen(
                settings = settings,
                initialLoginKey = if (recoveredAddress == null) rememberServerLoginKey(profileVault, signInServer, serverFormOperation) else null,
                onSaveServer = ::saveServer,
                onServerUrlSaved = {},
                recoveredAddress = recoveredAddress,
                onChooseProfile = { if (canNavigateProfile()) managingProfiles = true },
                onAllowHttpInDebugChanged = { value -> serverFormOperation?.whileCurrent { settingsRepository.updateAllowHttpInDebug(value) } },
                onTrustSelfSignedChanged = { value -> serverFormOperation?.whileCurrent { settingsRepository.updateTrustSelfSignedCertificates(value) } },
            )
        }
        return
    }

    if (editingServer) {
        key(editorVersion) {
            ModalBottomSheet(onDismissRequest = ::closeServerEditor) {
                ServerSettingsScreen(
                    settings = settings,
                    initialLoginKey = rememberServerLoginKey(profileVault, signInServer, serverFormOperation),
                    onSaveServer = ::saveServer,
                    pinnedSpkiSha256 = activeProfile.pinnedSpkiSha256,
                    onForgetServerKey = { serverFormOperation?.whileCurrent { certificateApproval.requestForget() } },
                    rememberedDeviceExpiresAt = clientState.rememberedDeviceExpiresAt,
                    onForgetRememberedDevice = { serverFormOperation?.whileCurrent { meshClient.forgetRememberedDevice() } },
                    onServerUrlSaved = {},
                    onAllowHttpInDebugChanged = { value -> serverFormOperation?.whileCurrent { settingsRepository.updateAllowHttpInDebug(value) } },
                    onTrustSelfSignedChanged = { value -> serverFormOperation?.whileCurrent { settingsRepository.updateTrustSelfSignedCertificates(value) } },
                )
            }
        }
    }

    if (certificateApproval.pendingForget) ForgetServerKeyDialog(
        onConfirm = {
            windowOperation?.whileCurrent {
                if (certificateApproval.confirmForget()) workspace.configureSelectedProfile(settingsRepository, activeProfile)
            }
        },
        onDismiss = certificateApproval::dismiss,
    )

    if (!loginDismissed && clientState.requiresSignIn && currentDestination != AppDestination.Settings) {
        key(activeProfileId) { LoginScreen(
            meshClient = meshClient,
            secureVault = profileVault,
            serverUrl = signInServer,
            storedUsername = savedSignIn.username,
            savedSignInNotice = savedSignIn.notice,
            operation = signInOperation,
            canAct = {
                profileIsCurrent() && !appLockController.isLocked && !loginDismissed &&
                    lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) &&
                    currentDestination != AppDestination.Settings && meshClient.clientState.value.requiresSignIn
            },
            canNavigate = ::canNavigateProfile,
            onStoredCredentialsChanged = savedSignIn.refresh,
            onContinueWithoutSignIn = {
                loginDismissed = true
                signInOperation?.cancel()
                if (!meshClient.cancelPendingChatSignIn()) meshClient.cancelPreparingSignIn()
                workspace.cancelPendingDestinations()
            },
            onEditServer = { managingProfiles = true },
            onEditServerSettings = ::openServerEditor,
            confirmingCertificateReplacement = certificateApproval.pendingReplacement == clientState.certificateFailure &&
                clientState.certificateFailure != null,
            onTrustCertificate = { failure ->
                // Reject a stale dialog or an attempt that changed while the app was locked.
                if (meshClient.clientState.value.certificateFailure == failure && certificateApproval.approve(failure)) {
                    workspace.configureSelectedProfile(settingsRepository, activeProfile)
                    meshClient.retryAfterCertificateTrust(signInOperation)
                }
            },
            onReplaceCertificate = { failure ->
                if (meshClient.clientState.value.certificateFailure == failure) certificateApproval.requestReplacement(failure)
            },
            onDismissCertificate = {
                workspace.cancelPendingDestinations()
                certificateApproval.dismiss()
                meshClient.dismissCertificateFailure()
            },
        ) }
        return
    }

    if (lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
        amtSignIn?.let { AmtSignInDialog(it, meshClient::submitAmtSignIn, meshClient::dismissAmtSignIn) }
    }

    pendingFileClose?.let { action ->
        AlertDialog(
            onDismissRequest = { pendingFileClose = null; workspace.cancelPendingDestinations() },
            title = { Text(stringResource(R.string.device_close_transfer_title)) },
            text = { Text(stringResource(R.string.device_close_transfer_message)) },
            confirmButton = { TextButton(onClick = { pendingFileClose = null; action() }) {
                Text(stringResource(R.string.device_close_session))
            } },
            dismissButton = { TextButton(onClick = { pendingFileClose = null; workspace.cancelPendingDestinations() }) { Text(stringResource(R.string.cancel)) } },
        )
    }
    if (browserUnavailable) AlertDialog(
        onDismissRequest = { browserUnavailable = false },
        text = { Text(stringResource(R.string.device_browser_unavailable)) },
        confirmButton = { TextButton(onClick = { browserUnavailable = false }) { Text(stringResource(android.R.string.ok)) } },
    )

    val showMainNavigation = currentDestination != AppDestination.Session || !remoteFullscreen
    // While typing (terminal, files, sign-in) the server/sessions strip yields its height to content.
    val keyboardOpen = ru.papajon.meshcentralmobile.ui.components.imeVisible()
    val useNavigationRail = LocalConfiguration.current.screenWidthDp >= 600 && showMainNavigation
    val selectDestination: (AppDestination) -> Unit = { destination ->
        if (currentDestination == AppDestination.Session && destination != AppDestination.Session) {
            remoteFullscreen = false
            onRemoteFullscreenChanged(false)
        }
        currentDestination = destination
    }
    Scaffold(
        contentWindowInsets = if (currentDestination == AppDestination.Session) WindowInsets(0, 0, 0, 0) else WindowInsets.safeDrawing,
        topBar = {
            if (showMainNavigation && !keyboardOpen) Column(Modifier.windowInsetsPadding(WindowInsets.statusBars)) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                    TextButton(onClick = { managingProfiles = true }, modifier = Modifier.weight(1f)) {
                        Text(settingsRepository.activeProfile.name, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = { managingSessions = true }) {
                        Text(stringResource(R.string.workspace_sessions_count, workspace.sessions.size))
                        ru.papajon.meshcentralmobile.ui.components.ChatUnreadBadge(workspace.unreadChats)
                    }
                }
                if (transfers.isNotEmpty()) TextButton(onClick = { managingTransfers = true }, modifier = Modifier.padding(horizontal = 12.dp)) {
                    Text(stringResource(R.string.workspace_transfers_count, transfers.size))
                }
                if (workspace.sharedFiles.isNotEmpty()) Row(Modifier.padding(horizontal = 20.dp)) {
                    Text(stringResource(R.string.workspace_share_destination, workspace.sharedFiles.size), modifier = Modifier.weight(1f))
                    TextButton(onClick = workspace::dismissShare) { Text(stringResource(R.string.cancel)) }
                }
            }
        },
        bottomBar = {
            // Only explicit fullscreen owns the whole window. Ordinary sessions keep navigation.
            if (showMainNavigation && !useNavigationRail) {
                MeshNavigationBar(currentDestination, selectDestination)
            }
        },
    ) { innerPadding ->
        Box(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxSize()) {
        if (useNavigationRail) MeshNavigationRail(currentDestination, selectDestination)
        Crossfade(
            modifier = Modifier.weight(1f),
            targetState = currentDestination,
            animationSpec = MeshTheme.motion.effectDefault,
            label = "destination",
        ) { destination ->
            // The session canvas wants the whole window (its own chrome handles insets); the list
            // and settings screens keep the status bar clear.
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .consumeWindowInsets(innerPadding)
                    .clipToBounds(),
            ) {
                if (clientState.controlVerificationRequired && when (destination) {
                    AppDestination.Devices -> sessionViewModel.selectedDeviceId != null &&
                        (sessionViewModel.deviceTab != DeviceTab.Chat || workspace.selectedSession?.chat == null)
                    AppDestination.Session -> !meshClient.desktopState.collectAsState().value.handshakeComplete
                    AppDestination.Settings -> false
                }) {
                    ConnectionNotice(stringResource(R.string.runtime_auth_two_factor_required),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        onRetry = ::openDeviceSignIn, actionLabel = R.string.devices_sign_in_action)
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                key(activeProfileId) { when (destination) {
                    AppDestination.Devices -> if (sessionViewModel.selectedDeviceId == null) DevicesScreen(
                        updateBanner = updateState.candidate?.let { candidate ->
                            { UpdateNotice(candidate, updateModel::later, modifier = Modifier.padding(horizontal = MeshTheme.spacing.lg, vertical = MeshTheme.spacing.sm)) }
                        },
                        meshClient = meshClient,
                        favorites = favorites,
                        onAddFavorite = settingsRepository::addFavorite,
                        onRemoveFavorite = settingsRepository::removeFavorite,
                        onOpenRemote = {
                            meshClient.desktopState.value.device?.let(::recordRecent)
                            currentDestination = AppDestination.Session
                        },
                        onOpenSettings = { currentDestination = AppDestination.Settings },
                        onSignIn = ::openDeviceSignIn,
                        onOpenDevice = {
                            recordRecent(it); sessionViewModel.openDevice(it)
                            // A running desktop session stays alive but does not take over the screen:
                            // the computer opens on Details so Files/Terminal stay one tap away, and
                            // the Desktop tab or the Session destination resumes the session.
                            if (workspace.deviceTab == DeviceTab.Desktop) sessionViewModel.showOverview()
                        },
                        recentDeviceIds = recentIds,
                        onClearRecents = { recentStore.clear(recentScope); recentIds = emptyList() },
                        onConnectDevice = { device ->
                            if (sessionViewModel.connectDesktop(device)) {
                                recordRecent(device)
                                currentDestination = AppDestination.Session
                            }
                        },
                    ) else {
                        val currentDevice = clientState.devices.firstOrNull { it.nodeId == sessionViewModel.selectedDeviceId }
                        val toolSession = workspace.selectedSession
                        val device = currentDevice ?: toolSession?.deviceAtOpen
                        val toolSessionBlock = sessionViewModel.deviceTab.protocol?.let {
                            workspace.toolSessionBlock(clientState, currentDevice, it)
                        }
                        var androidTasks by remember(meshClient, currentDevice?.nodeId) { mutableStateOf(false) }
                        LaunchedEffect(meshClient, currentDevice?.nodeId, currentDevice?.conn, currentDevice?.rights, clientState.devicesCurrent, clientState.socketConnected) {
                            if (currentDevice?.isAndroidAgent == true && ru.papajon.meshcentralmobile.management.tasks.TaskToolsProtocol.canRead(currentDevice, clientState.devicesCurrent && clientState.socketConnected)) {
                                androidTasks = try {
                                    ru.papajon.meshcentralmobile.management.tasks.TaskToolsProtocol.processes(meshClient.taskTools(currentDevice.nodeId).read("ps"))
                                    true
                                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                                    if (cancelled !is kotlinx.coroutines.TimeoutCancellationException) throw cancelled
                                    false
                                } catch (failure: Exception) {
                                    ru.papajon.meshcentralmobile.model.FailureLog.record("MeshCentralApp", "Android task tools probe", failure)
                                    false
                                }
                            }
                        }
                        if (device == null) {
                            val inspector = remember(meshClient, sessionViewModel.selectedDeviceId) {
                                workspace.inspector(requireNotNull(sessionViewModel.selectedDeviceId))
                            }
                            val info by inspector.state.collectAsState()
                            Column(Modifier.padding(16.dp)) {
                                Text(stringResource(if (!clientState.devicesCurrent || sessionViewModel.selectedDeviceId in clientState.resolvingDeviceIds)
                                    R.string.devices_syncing else R.string.device_missing))
                                info.notice?.let { Text(it.asString()) }
                                info.error?.let { Text(it.asString()) }
                                if (!clientState.controlVerificationRequired) TextButton(onClick = {
                                    if (!clientState.devicesCurrent) meshClient.retryDevices()
                                    meshClient.selectDevice(sessionViewModel.selectedDeviceId)
                                }) { Text(stringResource(R.string.connection_retry)) }
                                TextButton(onClick = { sessionViewModel.browseDevices() }) {
                                    Text(stringResource(R.string.device_back))
                                }
                            }
                        } else DeviceScreen(
                            device = device,
                            server = clientState.serverCapabilities,
                            current = currentDevice != null && clientState.socketConnected && clientState.devicesCurrent,
                            selected = sessionViewModel.deviceTab,
                            taskToolsSupported = currentDevice != null &&
                                (androidTasks || ru.papajon.meshcentralmobile.management.tasks.TaskToolsProtocol.visible(currentDevice)),
                            hasChat = workspace.sessions.any { it.nodeId == device.nodeId && it.chat != null },
                            onSelect = { tab ->
                                if (tab == DeviceTab.Desktop) {
                                    if (sessionViewModel.connectDesktop(device)) currentDestination = AppDestination.Session
                                } else if (tab == DeviceTab.IntelAmt) {
                                    if (sessionViewModel.connectAmtDesktop(device)) currentDestination = AppDestination.Session
                                } else sessionViewModel.selectDeviceTab(tab)
                            },
                            onBack = sessionViewModel::browseDevices,
                            onWebPanel = {
                                try { context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(settings.serverUrl))) }
                                catch (_: ActivityNotFoundException) { browserUnavailable = true }
                            },
                        ) {
                            when (sessionViewModel.deviceTab) {
                                DeviceTab.Processes, DeviceTab.Services -> {
                                    val taskScope = rememberCoroutineScope()
                                    val services = sessionViewModel.deviceTab == DeviceTab.Services
                                    val controller = remember(meshClient, device.nodeId, services) {
                                        ru.papajon.meshcentralmobile.management.tasks.TaskToolsController(meshClient.taskTools(device.nodeId), services, taskScope)
                                    }
                                    DisposableEffect(controller) { onDispose { controller.close() } }
                                    ru.papajon.meshcentralmobile.ui.screens.management.TaskToolsScreen(controller, device,
                                        clientState.devicesCurrent && clientState.socketConnected, services, sessionViewModel::showOverview,
                                        features2 = clientState.serverCapabilities.features2,
                                        screenVisible = !managingSessions && !managingProfiles && !managingNotifications && !managingTransfers && !editingServer)
                                }
                                DeviceTab.Chat -> workspace.selectedSession?.let { session ->
                                    session.chat?.let { controller ->
                                        ru.papajon.meshcentralmobile.ui.screens.ChatScreen(controller,
                                            deviceName = session.deviceName,
                                            onBack = sessionViewModel::showOverview,
                                            onKeepAlive = workspace::ensureChatService,
                                            onSignIn = {
                                                if (profileIsCurrent() &&
                                                    windowOperation?.whileCurrent { meshClient.beginChatSignIn(controller) } == true) {
                                                    loginDismissed = false
                                                }
                                            },
                                            screenVisible = !managingSessions && !managingProfiles && !managingNotifications && !managingTransfers && !editingServer,
                                            onClose = { sessionViewModel.closeSession(session.id) },
                                            onRead = { ru.papajon.meshcentralmobile.mesh.chat.ChatNotifier.cancel(context, activeProfileId, session.id) })
                                    }
                                } ?: EndedSession { sessionViewModel.selectDeviceTab(DeviceTab.Chat) }
                                DeviceTab.PortForwarding -> {
                                    val store = remember(context) { ru.papajon.meshcentralmobile.forward.PortForwardStore(context) }
                                    ru.papajon.meshcentralmobile.forward.PortForwardScreen(
                                        activeProfileId, device.nodeId, meshClient.portForwards, store,
                                        onStart = { rule ->
                                            if (rule.profileId == activeProfileId && meshClient.portForwards.start(rule)) {
                                                try { ContextCompat.startForegroundService(context, Intent(context, ru.papajon.meshcentralmobile.background.PortForwardService::class.java)) }
                                                catch (_: Exception) { meshClient.portForwards.serviceFailed() }
                                                if (android.os.Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(context,
                                                        android.Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                                                    forwardNotificationPermission.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                                                }
                                            }
                                        }, onBack = sessionViewModel::showOverview,
                                    )
                                }
                                DeviceTab.Desktop -> EndedSession {
                                    if (sessionViewModel.connectDesktop(device)) currentDestination = AppDestination.Session
                                }
                                DeviceTab.Terminal, DeviceTab.Ssh -> toolSession?.terminal?.let { controller ->
                                    // A shell switch replaces the controller; keying recreates the WebView host
                                    // (AndroidView builds its view once) instead of keeping the disposed one.
                                    androidx.compose.runtime.key(controller) {
                                        TerminalScreen(controller, onBack = sessionViewModel::showOverview,
                                            onReopen = { workspace.reopenTerminal(toolSession) },
                                            favoriteCommands = profiles.firstOrNull { it.id == activeProfileId }?.favoriteCommands.orEmpty(),
                                            onAddFavorite = { settingsRepository.addFavoriteCommand(activeProfileId, it) },
                                            onRemoveFavorite = { settingsRepository.removeFavoriteCommand(activeProfileId, it) }, profileId = activeProfileId,
                                            shells = if (sessionViewModel.deviceTab == DeviceTab.Terminal && currentDevice != null)
                                                ru.papajon.meshcentralmobile.mesh.TerminalShell.available(device) else emptyList(),
                                            shell = workspace.terminalShell(device),
                                            onShellSelected = { shell -> workspace.selectTerminalShell(toolSession, shell); sessionViewModel.rememberSelection() },
                                            reconnectBlocked = toolSessionBlock,
                                            onReconnectRejected = { workspace.terminalReconnectRejected(toolSession) })
                                    }
                                } ?: EndedSession(toolSessionBlock) { sessionViewModel.selectDeviceTab(sessionViewModel.deviceTab) }
                                DeviceTab.Files, DeviceTab.Sftp -> toolSession?.files?.let { controller ->
                                    Column(Modifier.fillMaxSize()) {
                                        currentDevice?.let {
                                            ShareDestinationPanel(workspace, settingsRepository.activeProfile.name, it, controller) { managingTransfers = true }
                                        }
                                        val reopenBlocked = toolSessionBlock ?: if (
                                            workspace.transfers.target?.controller === controller && workspace.transfers.hasPending
                                        ) UiText.resource(R.string.workspace_transfers_active) else null
                                        FilesScreen(controller, onBack = sessionViewModel::showOverview, modifier = Modifier.weight(1f),
                                            preserveOnBack = true, onReopen = { workspace.reopenFiles(toolSession) }, reopenBlocked = reopenBlocked)
                                    }
                                } ?: EndedSession(toolSessionBlock) { sessionViewModel.selectDeviceTab(sessionViewModel.deviceTab) }
                                DeviceTab.System -> {
                                    val inspector = remember(meshClient, device.nodeId) { workspace.inspector(device.nodeId) }
                                    val info by inspector.state.collectAsState()
                                    LaunchedEffect(inspector) { if (info.snapshot == null) inspector.refresh() }
                                    DeviceInspectorScreen(
                                        adminContent = { ru.papajon.meshcentralmobile.ui.screens.management.DeviceAdminActions(meshClient, device) },
                                        device = device,
                                        canSendToast = ru.papajon.meshcentralmobile.management.ToastCommand.allowed(device, clientState.socketConnected && clientState.devicesCurrent),
                                        onSendToast = inspector::sendToast,
                                        historySession = rememberHistorySession(inspector, activeProfileId, clientState),
                                        onLoadHistory = inspector::loadHistory,
                                        software = info.software,
                                        softwareError = info.softwareError,
                                        onLoadSoftware = inspector::loadSoftware,
                                        metrics = info.metrics,
                                        metricsError = info.metricsError,
                                        onLoadMetrics = inspector::loadMetrics,
                                        commandOutput = info.commandOutput,
                                        commandUncertain = info.commandUncertain,
                                        commandOutputTruncated = info.commandOutputTruncated,
                                        onRunCommand = inspector::runCommand,
                                        onRemove = inspector::remove,
                                        onOpenTerminal = { sessionViewModel.selectDeviceTab(DeviceTab.Terminal) },
                                        snapshot = info.snapshot?.copy(deviceName = device.name) ?: ru.papajon.meshcentralmobile.management.DeviceSystemSnapshot(deviceName = device.name, osName = device.osDescription.takeIf { it.isNotBlank() }),
                                        services = info.services,
                                        processes = info.processes,
                                        loading = info.loading,
                                        error = info.error?.asString(),
                                        pendingAction = info.notice?.takeIf { info.loading }?.asString(),
                                        notice = info.notice?.takeUnless { info.loading }?.asString(),
                                        availablePowerActions = DeviceInspectorController.availablePowerActions(device, clientState.devicesCurrent, clientState.serverCapabilities.features2),
                                        canManageServices = info.companionAvailable && device.rights?.let { it and ru.papajon.meshcentralmobile.mesh.MeshRights.REMOTE_COMMAND != 0 } == true,
                                        onRefresh = inspector::refresh,
                                        onLoadServices = inspector::loadServices,
                                        onLoadProcesses = inspector::loadProcesses,
                                        onPower = inspector::power,
                                        onServiceAction = inspector::serviceAction,
                                        onBack = sessionViewModel::showOverview,
                                        onOpenHelp = { sessionViewModel.selectDeviceTab(DeviceTab.Help) },
                                        phoneDevice = device.takeIf { it.isAndroidAgent },
                                        devicesCurrent = clientState.socketConnected && clientState.devicesCurrent,
                                        onPhoneCommand = inspector::phoneCommand,
                                    )
                                }
                                DeviceTab.Help -> {
                                    val companion = remember(meshClient, device.nodeId) { workspace.companion(device.nodeId) }
                                    CompanionScreen(companion, device.name, onBack = sessionViewModel::showOverview)
                                }
                                else -> Unit
                            }
                        }
                    }

                    AppDestination.Session -> RemoteDesktopScreen(
                        meshClient = meshClient,
                        hardwareKeyboardCapture = workspace.sessions
                            .firstOrNull { it.tab == DeviceTab.Desktop }?.hardwareKeyboardCapture,
                        customShortcuts = profiles.firstOrNull { it.id == activeProfileId }?.customShortcuts.orEmpty(),
                        onAddShortcut = { settingsRepository.addShortcut(activeProfileId, it) },
                        onRemoveShortcut = { settingsRepository.removeShortcut(activeProfileId, it) },
                        shortcutProfileId = activeProfileId,
                        stylusPrecisionEnabled = settings.stylusPrecisionEnabled,
                        stylusHintSeen = settings.stylusHintSeen,
                        onStylusHintSeen = settingsRepository::markStylusHintSeen,
                        onFullscreenChanged = {
                            remoteFullscreen = it
                            onRemoteFullscreenChanged(it)
                        },
                        onBrowseDevices = { sessionViewModel.browseDevices(); currentDestination = AppDestination.Devices },
                        onMinimize = { sessionViewModel.browseDevices(); currentDestination = AppDestination.Devices },
                        onCloseSession = {
                            workspace.sessions.firstOrNull { it.tab == DeviceTab.Desktop }?.let { sessionViewModel.closeSession(it.id) }
                            sessionViewModel.browseDevices()
                            currentDestination = AppDestination.Devices
                        },
                    )

                    AppDestination.Settings -> SettingsScreen(
                        updates = {
                            if (BuildConfig.EXTERNAL_UPDATES_ENABLED) {
                                UpdateSettings(updateState, updateModel::consent, { updateModel.check(manual = true) }, updateModel::later, updateModel::skip)
                            }
                        },
                        settings = settings,
                        serverUrl = settings.serverUrl,
                        onStylusPrecisionChanged = settingsRepository::updateStylusPrecision,
                        hasPin = secureVault.hasPin(),
                        onScreenshotBlockingChanged = { enabled ->
                            settingsRepository.updateBlockScreenshots(enabled)
                            onScreenshotBlockingChanged(enabled)
                        },
                        onBiometricUnlockChanged = { enabled ->
                            settingsRepository.updateBiometricUnlock(enabled)
                            appLockController.refreshLockRequirement()
                        },
                        onBiometricVerificationRequested = onBiometricUnlockRequested,
                        onRequestUserConsentChanged = settingsRepository::updateRequestUserConsent,
                        onLockTimeoutChanged = settingsRepository::updateLockTimeoutSeconds,
                        onHideDevicesWhenLockedChanged = settingsRepository::updateHideDevicesWhenLocked,
                        onPinSaved = { pin ->
                            secureVault.savePin(pin)
                            appLockController.lockNow()
                        },
                        onPinCleared = {
                            secureVault.clearPin()
                            appLockController.refreshLockRequirement()
                        },
                        onLockNow = appLockController::lockNow,
                        onClearSession = { windowOperation?.whileCurrent { workspace.clearSavedSession(notificationController::disable) } },
                        activeProfileName = settingsRepository.activeProfile.name,
                        onManageProfiles = { if (canNavigateProfile()) { profileError = null; managingProfiles = true } },
                        onEditServer = ::openServerEditor,
                        onNotifications = { managingNotifications = true },
                        forwarding = {
                            val savedRulesStore = remember(context) {
                                ru.papajon.meshcentralmobile.forward.PortForwardStore(context)
                            }
                            ru.papajon.meshcentralmobile.forward.SavedPortForwardRules(
                                profileId = activeProfileId,
                                store = savedRulesStore,
                                manager = meshClient.portForwards,
                                devices = clientState.devices,
                            )
                        },
                        onBackup = { managingBackup = true },
                    )
                } }
                }
            }
        }
        }
        if (currentDestination == AppDestination.Session && workspace.unreadChats > 0) {
            ru.papajon.meshcentralmobile.ui.components.ChatUnreadAction(workspace.unreadChats,
                onClick = { managingSessions = true }, modifier = Modifier.align(androidx.compose.ui.Alignment.TopEnd)
                    .windowInsetsPadding(WindowInsets.statusBars).padding(top = 64.dp, end = 16.dp))
        }
        }
    }
}

@Composable
private fun rememberServerLoginKey(
    vault: SecureVault, server: String, operation: CredentialOperation?,
): String? {
    var value by remember(vault, server, operation) { mutableStateOf<String?>(null) }
    LaunchedEffect(vault, server, operation) {
        if (operation == null) return@LaunchedEffect
        val loaded = withContext(Dispatchers.IO) { vault.getAvailableLoginKey(server, operation) }
        withContext(Dispatchers.Main.immediate) {
            operation.whileCurrent { value = loaded }
        }
    }
    return value
}

@Composable
private fun EndedSession(reopenBlocked: UiText? = null, onReopen: () -> Unit) {
    Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.workspace_ended))
        reopenBlocked?.let { Text(it.asString()) }
        TextButton(onClick = onReopen, enabled = reopenBlocked == null) { Text(stringResource(R.string.workspace_reopen)) }
    }
}
