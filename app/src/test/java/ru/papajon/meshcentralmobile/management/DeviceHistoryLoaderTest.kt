package ru.papajon.meshcentralmobile.management

import kotlinx.coroutines.*
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.flow.onEach
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import ru.papajon.meshcentralmobile.mesh.control.ControlRequestException

class DeviceHistoryLoaderTest {
    @Test fun eventsAreVisibleBeforePowerReplyAndRemainAfterRejection() = runBlocking {
        val allowPower = CompletableDeferred<Unit>()
        val event = DeviceHistoryEvent(null, null, "Example")
        val expected = HistorySection.Records(listOf(event), 123)
        val result = withTimeout(2000) {
            DeviceHistoryLoader.load(
                events = { JSONObject("""{"events":[{"msg":"Example"}]}""") },
                power = {
                    allowPower.await()
                    throw ControlRequestException("server_rejected", "Access Denied")
                },
                now = { 123L },
            ).onEach {
                if (it.events == expected && it.power == HistorySection.Loading) allowPower.complete(Unit)
            }.last()
        }
        assertEquals(expected, result.events)
        assertEquals(HistorySection.Rejected, result.power)
    }

    @Test fun malformedAndTransportErrorsAreNotEmptyRepliesOrDenials() = runBlocking {
        val result = DeviceHistoryLoader.load({ JSONObject() }, { throw java.io.IOException() }).last()
        assertEquals(DeviceHistory(HistorySection.Failed, HistorySection.Failed), result)
        val empty = DeviceHistoryLoader.load({ throw ControlRequestException("disconnected") },
            { JSONObject("""{"timeline":[]}""") }, { 500L }).last()
        assertEquals(HistorySection.Failed, empty.events)
        assertEquals(HistorySection.Records<PowerTransition>(emptyList(), 500), empty.power)
    }

    @Test fun powerSnapshotIsTimestampedBeforeSlowEventsFinish() = runBlocking {
        var clock = 100L
        val events = CompletableDeferred<JSONObject>()
        val result = withTimeout(2000) {
            DeviceHistoryLoader.load({ events.await() }, { JSONObject("""{"timeline":[0,1,1]}""") }, { clock })
                .onEach {
                    if (it.power is HistorySection.Records && it.events == HistorySection.Loading) {
                        clock = 200L
                        events.complete(JSONObject("""{"events":[]}"""))
                    }
                }.last()
        }
        assertEquals(100L, (result.power as HistorySection.Records).receivedAtMillis)
        assertEquals(200L, (result.events as HistorySection.Records).receivedAtMillis)
    }
}
