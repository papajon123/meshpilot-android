package ru.papajon.meshcentralmobile.management

import org.junit.Assert.*
import java.time.Instant
import java.time.ZoneId
import org.junit.Test

class PowerHistoryWindowTest {
    @Test fun simultaneousRoundTripsAreObservationsButNotChanges() {
        val time = 1700000000000L
        for (initial in listOf(0, 1)) {
            val reply = org.json.JSONObject("""{"timeline":[$initial,1700000000,${1 - initial},0,$initial]}""")
            val observations = DeviceHistoryParser.timeline(reply)
            val end = time + 60_000
            assertEquals(PowerInterval(time, end, initial), PowerHistoryWindow.intervals(observations, end).last())
            assertTrue(PowerHistoryWindow.recentTransitions(observations, end, end).isEmpty())
        }
    }

    @Test fun recentChangesUseTheSameInclusiveCutoffAsTheChart() {
        val observations = DeviceHistoryParser.timeline(org.json.JSONObject("""{"timeline":[0,1700000000,1,120,6]}"""))
        val time = 1700000000000L
        val cutoff = time + 60_000
        val later = time + 120_000
        for ((now, received) in listOf(cutoff to later, later to cutoff)) {
            assertEquals(PowerInterval(time, cutoff, 1),
                PowerHistoryWindow.intervals(observations, now, receivedAtMillis = received).last())
            assertEquals(listOf(PowerTransition(time, 0, 1)), PowerHistoryWindow.recentTransitions(observations, now, received))
        }
        assertEquals(observations, PowerHistoryWindow.recentTransitions(observations, later, later))
    }

    @Test fun excludedObservationsNeverUseUpTheHundredRecentRows() {
        val changes = (100L downTo 0L).map { PowerTransition(it, 0, 1) }
        val observations = listOf(PowerTransition(102, 1, 6), PowerTransition(101, 1, 1)) + changes
        assertEquals(changes.take(100), PowerHistoryWindow.recentTransitions(observations, 101, 101))
    }

    @Test fun clipsToSevenDaysAndKeepsUnobservedPastUnknown() {
        val now = 10 * PowerHistoryWindow.DAY
        val result = PowerHistoryWindow.intervals(listOf(PowerTransition(5 * PowerHistoryWindow.DAY, 0, 1), PowerTransition(9 * PowerHistoryWindow.DAY, 1, 6)), now, java.time.ZoneId.of("UTC"))
        assertEquals(3, result.size)
        assertEquals(4 * PowerHistoryWindow.DAY, result[0].startMillis)
        assertNull(result[0].power)
        assertEquals(1, result[1].power)
        assertEquals(now, result.last().endMillis)
    }
    @Test fun earlierStateCarriesIntoWindowButFutureDoesNot() {
        val now = 10 * PowerHistoryWindow.DAY
        val result = PowerHistoryWindow.intervals(listOf(PowerTransition(PowerHistoryWindow.DAY, 0, 4), PowerTransition(now + 1, 4, 1)), now, java.time.ZoneId.of("UTC"))
        assertEquals(listOf(PowerInterval(4 * PowerHistoryWindow.DAY, now, 4)), result)
        assertNull(PowerHistoryWindow.intervals(emptyList(), now, java.time.ZoneId.of("UTC")).single().power)
    }
    @Test fun fallbackCurrentStateDoesNotInventSevenDaysOfHistory() {
        val now = 10 * PowerHistoryWindow.DAY
        assertNull(PowerHistoryWindow.intervals(listOf(PowerTransition(now, 1, 1)), now, java.time.ZoneId.of("UTC")).single().power)
    }
    @Test fun lastServerStateWinsForSimultaneousChanges() {
        val changes = DeviceHistoryParser.timeline(org.json.JSONObject("""{"timeline":[0,1700000000,1,0,6]}"""))
        val result = PowerHistoryWindow.intervals(changes, 1700000300000, java.time.ZoneOffset.UTC)
        assertEquals(PowerInterval(1700000000000, 1700000300000, 6), result.last())
    }

    @Test fun lossOfContactStaysUnknownUntilReconnectAndNoStateBeforeFirstObservation() {
        val changes = DeviceHistoryParser.timeline(org.json.JSONObject("""{"timeline":[6,1700000000,1,80,0,180,1]}"""))
        val result = PowerHistoryWindow.intervals(changes, 1700000300000, java.time.ZoneOffset.UTC)
        assertNull(result.first().power)
        assertEquals(1700000000000, result.first().endMillis)
        assertEquals(PowerInterval(1700000080000, 1700000260000, 0), result[2])
        assertEquals(1, result.last().power)
        val days = PowerHistoryWindow.days(1700000300000, java.time.ZoneOffset.UTC)
        assertTrue(PowerHistoryWindow.segments(days.first(), result).isEmpty())
        assertEquals(result.drop(1), PowerHistoryWindow.segments(days.last(), result))
    }

    @Test fun midnightMovesTheWindowWithoutExtendingOrReplayingTheSnapshot() {
        val snapshot = 10 * PowerHistoryWindow.DAY - 500
        val now = snapshot + 1000
        val zone = java.time.ZoneOffset.UTC
        val changes = listOf(PowerTransition(snapshot - 5000, 0, 1), PowerTransition(snapshot + 100, 1, 6))
        val days = PowerHistoryWindow.days(now, zone)
        val segments = PowerHistoryWindow.intervals(changes, now, zone, snapshot)
        assertEquals(days.first().startMillis, segments.first().startMillis)
        assertEquals(PowerInterval(snapshot - 5000, snapshot, 1), segments.last())
        assertTrue(PowerHistoryWindow.segments(days.last(), segments).isEmpty())
        assertTrue(PowerHistoryWindow.intervals(changes, now + PowerHistoryWindow.WEEK, zone, snapshot).isEmpty())
    }

    @Test fun localDayClippingPreservesBothShortAndLongDays() {
        val zone = ZoneId.of("Europe/Berlin")
        for ((instant, hours) in listOf("2026-03-30T12:00:00Z" to 23L, "2026-10-26T12:00:00Z" to 25L)) {
            val now = Instant.parse(instant).toEpochMilli()
            val day = PowerHistoryWindow.days(now, zone)[5]
            val active = PowerHistoryWindow.intervals(listOf(PowerTransition(day.startMillis - 1, 0, 1)), now, zone)
            val clipped = PowerHistoryWindow.segments(day, active).single()
            assertEquals(day.copy(power = 1), clipped)
            assertEquals(hours * 3600000, clipped.endMillis - clipped.startMillis)
        }
    }
}
