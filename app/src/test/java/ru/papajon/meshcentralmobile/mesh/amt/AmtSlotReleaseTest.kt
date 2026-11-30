package ru.papajon.meshcentralmobile.mesh.amt

import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import ru.papajon.meshcentralmobile.localization.UiText

class AmtSlotReleaseTest {
    private fun failure(generation: Long, node: String = "node//amt") = AmtSessionFailure(generation, node, UiText.Literal("reason $generation"))

    @Test fun aSynchronousFailureIsNotLostAndOlderOrForeignFailuresAreIgnored() = runBlocking {
        val failures = MutableSharedFlow<AmtSessionFailure>(replay = 1, extraBufferCapacity = 4)
        // A failure emitted before anyone listens (for example a missing cookie at connect) is replayed.
        failures.tryEmit(failure(3))
        assertEquals(failure(3), withTimeout(1_000) { awaitAmtTerminalFailure(failures, "node//amt", since = 3) })

        val waiting = async { awaitAmtTerminalFailure(failures, "node//amt", since = 4) }
        yield()
        failures.tryEmit(failure(2))                // an earlier session of this device
        failures.tryEmit(failure(9, "node//other")) // another device
        yield()
        assertFalse(waiting.isCompleted)
        failures.tryEmit(failure(5))                // a Retry of this session
        assertEquals(failure(5), withTimeout(1_000) { waiting.await() })
    }
}
