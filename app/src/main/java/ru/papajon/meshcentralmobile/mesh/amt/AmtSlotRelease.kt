package ru.papajon.meshcentralmobile.mesh.amt

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first

/**
 * Waits for the terminal failure that frees an Intel AMT desktop slot: one for this device, from the
 * session opened at [since] or a later Retry. A replayed failure of an earlier session is ignored.
 */
suspend fun awaitAmtTerminalFailure(failures: Flow<AmtSessionFailure>, nodeId: String, since: Long): AmtSessionFailure =
    failures.first { it.nodeId == nodeId && it.generation >= since }
