package eu.transittrack.reports.read

import java.time.Instant
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isFalse
import assertk.assertions.isTrue

import eu.transittrack.avl.model.VehicleMatch

class VehicleTimelineTest {
    private val t0: Instant = Instant.parse("2026-10-01T08:00:00Z")

    private fun at(seconds: Long) = t0.plusSeconds(seconds)

    private fun match(
        seconds: Long,
        tripRowId: Long,
    ) = VehicleMatch(
        avlReportId = seconds, feedCode = "g", vehicleId = "v", ts = at(seconds),
        revisionId = 1L, tripRowId = tripRowId, blockPk = null,
        tripPatternId = null, stopPathIndex = 0,
        distanceAlongTripM = 0.0, deviationM = 0.0, scheduleAdherenceSec = null,
        snappedLat = 0.0, snappedLon = 0.0, heading = null, score = null,
        createdAt = at(seconds),
    )

    @Test
    fun `an assignment to another trip strictly between the instants is found`() {
        // Given out of order: the timeline sorts its history itself.
        val timeline = VehicleTimeline(listOf(match(60, 1), match(0, 1), match(30, 2), match(90, 1)))

        assertThat(timeline.assignedElsewhereBetween(1, at(0), at(60))).isTrue()
        assertThat(timeline.assignedElsewhereBetween(2, at(0), at(60))).isFalse()
    }

    @Test
    fun `assignments at either bound do not count`() {
        val timeline = VehicleTimeline(listOf(match(0, 2), match(30, 1), match(60, 2)))

        assertThat(timeline.assignedElsewhereBetween(1, at(0), at(60))).isFalse()
        assertThat(timeline.assignedElsewhereBetween(1, at(-1), at(60))).isTrue()
        assertThat(timeline.assignedElsewhereBetween(1, at(0), at(61))).isTrue()
    }

    @Test
    fun `a long run of the same trip is skipped to the next other trip`() {
        val sameTrip = (0L..100L).map { match(it * 10, 1) }
        val timeline = VehicleTimeline(sameTrip + match(1_005, 3) + match(2_000, 1))

        assertThat(timeline.assignedElsewhereBetween(1, at(0), at(1_000))).isFalse()
        assertThat(timeline.assignedElsewhereBetween(1, at(0), at(1_010))).isTrue()
        assertThat(timeline.assignedElsewhereBetween(1, at(1_005), at(2_000))).isFalse()
    }

    @Test
    fun `an empty history or an empty interval has no other assignment`() {
        assertThat(VehicleTimeline(emptyList()).assignedElsewhereBetween(1, at(0), at(60))).isFalse()
        assertThat(VehicleTimeline(listOf(match(30, 2))).assignedElsewhereBetween(1, at(60), at(0))).isFalse()
    }
}
