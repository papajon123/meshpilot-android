package ru.papajon.meshcentralmobile.workspace

import android.net.ConnectivityManager
import android.net.Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** Reconciles the default-network callbacks on the same scope as the workspace client. */
internal class DefaultNetworkChanges(
    initialNetwork: Network?,
    private val scope: CoroutineScope,
    private val onLossPending: () -> Unit,
    private val onOnline: () -> Unit,
    private val onOffline: () -> Unit,
    private val onHandoff: () -> Unit,
) : ConnectivityManager.NetworkCallback() {
    private var current = initialNetwork
    private var pendingLoss: Job? = null
    val isOnline: Boolean get() = current != null
    val isLossPending: Boolean get() = pendingLoss != null

    override fun onAvailable(network: Network) {
        scope.launch {
            val wasLost = pendingLoss != null
            pendingLoss?.cancel()
            pendingLoss = null
            val previous = current
            if (previous == network && !wasLost) return@launch
            current = network
            if (previous == null) onOnline() else onHandoff()
        }
    }

    override fun onLost(network: Network) {
        scope.launch {
            if (current != network || pendingLoss != null) return@launch
            // A replacement may be reported just after the old default is lost. Give it a
            // short window to arrive before tearing down connections for a true offline period.
            pendingLoss = scope.launch {
                delay(500)
                pendingLoss = null
                current = null
                onOffline()
            }
            onLossPending()
        }
    }
}
