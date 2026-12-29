package eu.transittrack.rider

import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isNull
import assertk.assertions.isTrue

import eu.transittrack.predict.model.EarlyError

class DepartureMergerTest {
    private val zone = ZoneId.of("Europe/Warsaw")
    private val monday = LocalDate.of(2026, 9, 7)

    /** 08:00 on [monday]. */
    private val now = local(monday, "08:00")

    private fun local(
        date: LocalDate,
        time: String,
    ): Instant = date.atTime(LocalTime.parse(time)).atZone(zone).toInstant()

    private fun sec(time: String): Int = time.split(":").let { (h, m) -> h.toInt() * 3600 + m.toInt() * 60 }

    private fun call(
        time: String?,
        trip: Long = 1,
        index: Int = 2,
        route: String = "R1",
        departure: String? = time,
        stop: String = "S",
        frequencyBased: Boolean = false,
    ) = TimetableCall(
        stopId = stop, tripRowId = trip, tripId = "T$trip", patternId = 1, stopPathIndex = index, serviceId = "WK",
        tripStartSec = time?.let { sec(it) - index * 300 }, arrivalSec = time?.let(::sec), departureSec = departure?.let(::sec),
        routeId = route, directionId = 0, headsign = "Centru", frequencyBased = frequencyBased,
    )

    private fun prediction(
        arrival: Instant?,
        trip: Long = 1,
        index: Int = 2,
        vehicle: String = "bus",
        departure: Instant? = arrival,
        reportedAt: Instant = now.minusSeconds(30),
        serviceDate: LocalDate? = monday,
    ) = LivePrediction(vehicle, trip, index, serviceDate, arrival, departure, reportedAt)

    private fun merge(
        calls: List<TimetableCall>,
        live: LiveSnapshot = LiveSnapshot.EMPTY,
        at: Instant = now,
        margins: MarginTable = MarginTable(emptyList()),
    ): List<Departure> {
        val today = at.atZone(zone).toLocalDate()
        val services = listOf(today.minusDays(1), today, today.plusDays(1)).associateWith { setOf("WK") }
        return mergeDepartures(calls, live, services, zone, at, margins)
    }

    private fun live(vararg predictions: LivePrediction) = LiveSnapshot(predictions.toList(), emptyMap(), emptySet())

    @Test
    fun `prediction replaces its timetable row`() {
        val departure = merge(listOf(call("08:10")), live(prediction(local(monday, "08:14")))).single()

        assertThat(departure.live).isTrue()
        assertThat(departure.expectedAt).isEqualTo(local(monday, "08:14"))
        assertThat(departure.scheduledAt).isEqualTo(local(monday, "08:10"))
        assertThat(departure.reportedAt).isEqualTo(now.minusSeconds(30))
    }

    @Test
    fun `late bus stays listed after its timetable time`() {
        val departure = merge(listOf(call("07:55")), live(prediction(local(monday, "08:03")))).single()

        assertThat(departure.live).isTrue()
        assertThat(departure.expectedAt).isEqualTo(local(monday, "08:03"))
    }

    @Test
    fun `timetable row without a vehicle is not live`() {
        val departure = merge(listOf(call("08:10"))).single()

        assertThat(departure.live).isFalse()
        assertThat(departure.reportedAt).isNull()
        assertThat(departure.marginSec).isEqualTo(120)
    }

    @Test
    fun `timetable row in the past is gone`() {
        assertThat(merge(listOf(call("07:59"))).map { it.expectedAt }).isEqualTo(listOf(local(monday.plusDays(1), "07:59")))
    }

    @Test
    fun `early bus that already passed is not listed`() {
        val seenAtStop = LiveSnapshot(emptyList(), emptyMap(), setOf(1L to 2))
        val seenBeyond = LiveSnapshot(emptyList(), mapOf("bus" to TripPosition(1, 3)), emptySet())

        for (live in listOf(seenAtStop, seenBeyond)) {
            assertThat(merge(listOf(call("08:05")), live)).isEmpty()
        }
    }

    @Test
    fun `a bus still before the stop does not hide it`() {
        val approaching = LiveSnapshot(emptyList(), mapOf("bus" to TripPosition(1, 2)), emptySet())

        assertThat(merge(listOf(call("08:05")), approaching).single().expectedAt).isEqualTo(local(monday, "08:05"))
    }

    /** Matching never reports a vehicle on stop path 0, and one standing a few metres past the sign has "passed" stop 0. */
    @Test
    fun `a bus waiting at its first stop does not hide the departure`() {
        val waiting = LiveSnapshot(emptyList(), mapOf("bus" to TripPosition(1, 1)), setOf(1L to 0))

        val departure = merge(listOf(call("08:05", index = 0)), waiting).single()

        assertThat(departure.live).isFalse()
        assertThat(departure.expectedAt).isEqualTo(local(monday, "08:05"))
    }

    @Test
    fun `a bus that reached the second stop has left the first`() {
        val seenAtSecond = LiveSnapshot(emptyList(), emptyMap(), setOf(1L to 1))
        val seenBeyond = LiveSnapshot(emptyList(), mapOf("bus" to TripPosition(1, 2)), emptySet())

        for (live in listOf(seenAtSecond, seenBeyond)) {
            assertThat(merge(listOf(call("08:05", index = 0)), live)).isEmpty()
        }
    }

    @Test
    fun `a trip already past the stop is not live from the vehicle due to run it next`() {
        val snapshot =
            LiveSnapshot(
                listOf(prediction(local(monday, "08:06"), vehicle = "next")),
                mapOf("running" to TripPosition(1, 3), "next" to TripPosition(99, 4)),
                setOf(1L to 2),
            )

        assertThat(merge(listOf(call("08:05")), snapshot)).isEmpty()
    }

    @Test
    fun `a vehicle running the trip after another one passed is still live`() {
        val snapshot =
            LiveSnapshot(
                listOf(prediction(local(monday, "08:06"), vehicle = "second")),
                mapOf("second" to TripPosition(1, 2)),
                setOf(1L to 2),
            )

        assertThat(merge(listOf(call("08:05")), snapshot).single().live).isTrue()
    }

    @Test
    fun `today's passed trip doesn't hide tomorrow's`() {
        val passed = LiveSnapshot(emptyList(), emptyMap(), setOf(1L to 2))

        assertThat(merge(listOf(call("07:55")), passed).single().expectedAt).isEqualTo(local(monday.plusDays(1), "07:55"))
    }

    @Test
    fun `overdue prediction disappears and stays gone`() {
        assertThat(merge(listOf(call("08:02")), live(prediction(local(monday, "07:58"))))).isEmpty()
    }

    @Test
    fun `a prediction a minute overdue is still shown`() {
        assertThat(merge(listOf(call("08:02")), live(prediction(local(monday, "07:59")))).single().live).isTrue()
    }

    @Test
    fun `trip calling twice gives two departures`() {
        val departures =
            merge(
                listOf(call("08:10", index = 1), call("08:40", index = 5)),
                live(prediction(local(monday, "08:12"), index = 1), prediction(local(monday, "08:43"), index = 5)),
            )

        assertThat(departures.map { it.expectedAt }).isEqualTo(listOf(local(monday, "08:12"), local(monday, "08:43")))
    }

    @Test
    fun `two vehicles predicting one trip give one departure, from the one running it`() {
        val snapshot =
            LiveSnapshot(
                listOf(
                    prediction(local(monday, "08:20"), vehicle = "next", reportedAt = now),
                    prediction(local(monday, "08:12"), vehicle = "running"),
                ),
                mapOf("running" to TripPosition(1, 1), "next" to TripPosition(99, 4)),
                emptySet(),
            )

        assertThat(merge(listOf(call("08:10")), snapshot).single().expectedAt).isEqualTo(local(monday, "08:12"))
    }

    @Test
    fun `trip after midnight belongs to the previous service date`() {
        val at = local(monday, "00:10")
        val departure = merge(listOf(call("24:15")), at = at).first()

        assertThat(departure.expectedAt).isEqualTo(local(monday, "00:15"))
    }

    @Test
    fun `live trip after midnight without a stored date keeps its timetable time`() {
        val at = local(monday, "00:10")
        val live = live(prediction(local(monday, "00:17"), serviceDate = null, reportedAt = at.minusSeconds(20)))
        val departure = merge(listOf(call("24:15")), live, at).first()

        assertThat(departure.live).isTrue()
        assertThat(departure.scheduledAt).isEqualTo(local(monday, "00:15"))
    }

    @Test
    fun `first stop uses departure, later stops arrival`() {
        val departures =
            merge(
                listOf(call("08:05", trip = 1, index = 0, departure = "08:10"), call("08:20", trip = 2, index = 3, departure = "08:25")),
                live(prediction(local(monday, "08:01"), trip = 1, index = 0, departure = local(monday, "08:11"))),
            )

        assertThat(departures.map { it.expectedAt }).isEqualTo(listOf(local(monday, "08:11"), local(monday, "08:20")))
        assertThat(departures.first().scheduledAt).isEqualTo(local(monday, "08:10"))
    }

    @Test
    fun `frequency trip appears only when live`() {
        val trip = call("00:10", frequencyBased = true)

        assertThat(merge(listOf(trip))).isEmpty()
        val departure = merge(listOf(trip), live(prediction(local(monday, "08:07")))).single()
        assertThat(departure.live).isTrue()
        assertThat(departure.scheduledAt).isNull()
    }

    @Test
    fun `service that doesn't run is not listed`() {
        val services = mapOf(monday to emptySet<String>(), monday.plusDays(1) to setOf("OTHER"))

        assertThat(mergeDepartures(listOf(call("08:10")), LiveSnapshot.EMPTY, services, zone, now, MarginTable(emptyList()))).isEmpty()
    }

    @Test
    fun `line without departures in the window shows its next one`() {
        val departures =
            merge(
                listOf(
                    call("05:30", trip = 1, route = "night"),
                    call("07:50", trip = 2, route = "night"),
                    call("08:10", trip = 3, route = "day"),
                    call("11:00", trip = 4, route = "day"),
                ),
            )

        assertThat(departures.map { it.call.routeId to it.expectedAt })
            .isEqualTo(listOf("day" to local(monday, "08:10"), "night" to local(monday.plusDays(1), "05:30")))
    }

    @Test
    fun `clock change keeps local departure times`() {
        for (date in listOf(LocalDate.of(2026, 3, 29), LocalDate.of(2026, 10, 25))) {
            val departure = merge(listOf(call("08:00")), at = local(date, "07:30")).single()
            assertThat(departure.expectedAt).isEqualTo(local(date, "08:00"))
        }
    }

    @Test
    fun `margin follows lead time`() {
        val margins = MarginTable(listOf(EarlyError(300, 900, -60.0), EarlyError(1_800, 900, -240.0)))
        val departures =
            merge(
                listOf(call("08:03", trip = 1), call("08:20", trip = 2)),
                live(prediction(local(monday, "08:03"), trip = 1), prediction(local(monday, "08:20"), trip = 2)),
                margins = margins,
            )

        assertThat(departures.map { it.marginSec }).isEqualTo(listOf(60, 240))
    }

    @Test
    fun `departures are earliest first`() {
        val departures = merge(listOf(call("08:30", trip = 1), call("08:10", trip = 2), call("08:20", trip = 3)))

        assertThat(departures.map { it.call.tripId }).isEqualTo(listOf("T2", "T3", "T1"))
    }
}
