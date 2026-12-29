package ru.papajon.meshcentralmobile.management

import java.time.Instant
import java.time.ZoneId

data class PowerInterval(val startMillis: Long, val endMillis: Long, val power: Int?)

object PowerHistoryWindow {
    const val DAY = 86_400_000L
    const val WEEK = 7 * DAY
    /** Seven local calendar dates, including today; DST days need not be 24 hours. */
    fun days(nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): List<PowerInterval> {
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        return (6 downTo 0).map { offset ->
            val day = today.minusDays(offset.toLong())
            PowerInterval(day.atStartOfDay(zone).toInstant().toEpochMilli(),
                day.plusDays(1).atStartOfDay(zone).toInstant().toEpochMilli(), null)
        }
    }

    /** Newest first, as returned by the parser. A tied observation can establish a state without changing it. */
    fun recentTransitions(
        transitions: List<PowerTransition>,
        nowMillis: Long,
        receivedAtMillis: Long,
    ): List<PowerTransition> {
        val end = minOf(nowMillis, receivedAtMillis)
        return transitions.asSequence()
            .filter { it.timeMillis <= end && it.previous != it.current }
            .take(DeviceHistoryParser.TIMELINE_LIMIT)
            .toList()
    }

    /** Never extend the last observation beyond the reply, even after the local date changes. */
    fun intervals(
        transitions: List<PowerTransition>,
        nowMillis: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        receivedAtMillis: Long = nowMillis,
    ): List<PowerInterval> {
        val end = minOf(nowMillis, receivedAtMillis)
        val start = days(nowMillis, zone).first().startMillis
        if (end <= start) return emptyList()
        val sorted = transitions.filter { it.timeMillis <= end }.sortedBy { it.timeMillis }
        var state = sorted.lastOrNull { it.timeMillis <= start }?.current
        var cursor = start
        return buildList {
            for (event in sorted.filter { it.timeMillis > start }) {
                if (event.timeMillis > cursor) add(PowerInterval(cursor, event.timeMillis, state))
                state = event.current
                cursor = event.timeMillis
            }
            if (cursor < end) add(PowerInterval(cursor, end, state))
        }
    }

    fun segments(day: PowerInterval, intervals: List<PowerInterval>): List<PowerInterval> =
        intervals.mapNotNull { interval ->
            // Null is a gap, unlike a reported loss of contact (0 or 7).
            if (interval.power == null) return@mapNotNull null
            val start = maxOf(day.startMillis, interval.startMillis)
            val end = minOf(day.endMillis, interval.endMillis)
            if (start < end) PowerInterval(start, end, interval.power) else null
        }
}
