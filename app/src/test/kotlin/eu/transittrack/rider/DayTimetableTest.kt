package eu.transittrack.rider

import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo

class DayTimetableTest {
    private fun call(
        timeSec: Int?,
        serviceId: String = "daily",
        headsign: String = "Centru",
        frequencyBased: Boolean = false,
    ) = TimetableCall(
        stopId = "S", tripRowId = 1, tripId = "T", patternId = 1, stopPathIndex = 1, serviceId = serviceId, tripStartSec = 0,
        arrivalSec = timeSec, departureSec = timeSec, routeId = "13", directionId = 0, headsign = headsign,
        frequencyBased = frequencyBased,
    )

    private fun lines(vararg calls: TimetableCall) = linesOn(DAY, calls.toList(), ACTIVE, ZoneId.of("Europe/Bucharest"))

    @Test
    fun `a day has its times in order, by destination`() {
        val lines = lines(call(at(9, 5)), call(at(6, 30)), call(at(7, 0), headsign = "Gara"), call(at(6, 30)))

        assertThat(lines.map { it.headsign to it.times }).isEqualTo(listOf("Centru" to listOf("06:30", "09:05"), "Gara" to listOf("07:00")))
    }

    @Test
    fun `a trip after midnight belongs to the day riders catch it`() {
        // 24:40 of yesterday's service is 00:40 today; 24:40 of today's is tomorrow's.
        assertThat(lines(call(at(24, 40), "yesterday")).single().times).isEqualTo(listOf("00:40"))
        assertThat(lines(call(at(24, 40), "today"))).isEmpty()
        assertThat(lines(call(at(24, 40)), call(at(23, 50))).single().times).isEqualTo(listOf("00:40", "23:50"))
    }

    @Test
    fun `other days, trips by frequency and calls without a time are left out`() {
        assertThat(lines(call(at(8, 0), "other"), call(at(8, 0), frequencyBased = true), call(null))).isEmpty()
    }

    private companion object {
        val DAY: LocalDate = LocalDate.of(2026, 9, 7)
        val ACTIVE = mapOf(DAY.minusDays(1) to setOf("daily", "yesterday"), DAY to setOf("daily", "today"))

        fun at(
            hour: Int,
            minute: Int,
        ) = hour * 3600 + minute * 60
    }
}
