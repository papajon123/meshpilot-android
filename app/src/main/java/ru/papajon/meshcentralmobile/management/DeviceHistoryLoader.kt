package ru.papajon.meshcentralmobile.management

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flow
import org.json.JSONObject
import ru.papajon.meshcentralmobile.mesh.control.ControlRequestException

sealed interface HistorySection<out T> {
    data object Loading : HistorySection<Nothing>
    data object NoReply : HistorySection<Nothing>
    data object Rejected : HistorySection<Nothing>
    data object Failed : HistorySection<Nothing>
    data class Records<T>(val items: List<T>, val receivedAtMillis: Long) : HistorySection<T>
}

data class DeviceHistory(
    val events: HistorySection<DeviceHistoryEvent> = HistorySection.Loading,
    val power: HistorySection<PowerTransition> = HistorySection.Loading,
)

object DeviceHistoryLoader {
    /** One pair of reads per collection. A silent server says nothing about either rights or records. */
    fun load(
        events: suspend () -> JSONObject,
        power: suspend () -> JSONObject,
        now: () -> Long = System::currentTimeMillis,
    ): Flow<DeviceHistory> = combine(
        section(events, now, DeviceHistoryParser::events),
        section(power, now) { DeviceHistoryParser.timeline(it, limit = 10_000) },
        ::DeviceHistory,
    )

    private fun <T> section(
        request: suspend () -> JSONObject,
        now: () -> Long,
        parse: (JSONObject) -> List<T>,
    ): Flow<HistorySection<T>> = flow {
        emit(HistorySection.Loading)
        val result = try {
            val reply = request()
            val receivedAt = now()
            HistorySection.Records(parse(reply), receivedAt)
        } catch (_: TimeoutCancellationException) {
            currentCoroutineContext().ensureActive()
            HistorySection.NoReply
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: ControlRequestException) {
            if (error.code == "server_rejected") HistorySection.Rejected else HistorySection.Failed
        } catch (_: Exception) {
            HistorySection.Failed
        }
        emit(result)
    }
}
