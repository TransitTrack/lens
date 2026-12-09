package eu.transittrack.avl.match

import java.time.Instant
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull

import eu.transittrack.avl.model.VehicleState

class TripClaimsTest {
    private val t0 = Instant.parse("2026-12-08T07:00:00Z")

    private fun state(
        vehicleId: String,
        tripRowId: Long?,
        adherenceSec: Int? = null,
        matched: Boolean = true,
        stale: Boolean = false,
        reportTs: Instant = t0,
    ): VehicleStateView =
        VehicleState(
            feedCode = "f1",
            vehicleId = vehicleId,
            vehicleLabel = null,
            reportTs = reportTs,
            lat = 0.0,
            lon = 0.0,
            bearing = null,
            speedMps = null,
            occupancyStatus = null,
            matched = matched,
            stale = stale,
            consecutiveFailures = 0,
            revisionId = null,
            tripRowId = tripRowId,
            blockPk = null,
            tripPatternId = null,
            stopPathIndex = null,
            distanceAlongTripM = null,
            scheduleAdherenceSec = adherenceSec,
            snappedLat = null,
            snappedLon = null,
            updatedAt = t0,
        )

    @Test
    fun `holderOf returns another vehicle's claim`() {
        val claims = TripClaims.of(listOf(state("A", 1, adherenceSec = 30)), 300)

        val holder = claims.holderOf(1, "B", t0.plusSeconds(60))

        assertThat(holder?.vehicleId).isEqualTo("A")
        assertThat(holder?.scheduleAdherenceSec).isEqualTo(30)
    }

    @Test
    fun `holderOf ignores the asking vehicle's own claim`() {
        val claims = TripClaims.of(listOf(state("A", 1)), 300)

        assertThat(claims.holderOf(1, "A", t0)).isNull()
    }

    @Test
    fun `holderOf ignores claims older or newer than maxAgeSec`() {
        val claims = TripClaims.of(listOf(state("A", 1)), 300)

        assertThat(claims.holderOf(1, "B", t0.plusSeconds(301))).isNull()
        assertThat(claims.holderOf(1, "B", t0.minusSeconds(301))).isNull()
        assertThat(claims.holderOf(1, "B", t0.plusSeconds(300))).isNotNull()
    }

    @Test
    fun `of skips trip-less states, but stale and unmatched states with a trip still claim`() {
        val claims =
            TripClaims.of(
                listOf(
                    state("A", 1, matched = false),
                    state("B", 2, stale = true),
                    state("C", null),
                ),
                300,
            )

        assertThat(claims.holderOf(1, "Z", t0)?.vehicleId).isEqualTo("A")
        assertThat(claims.holderOf(2, "Z", t0)?.vehicleId).isEqualTo("B")
    }

    @Test
    fun `of prefers a fresh holder over an older state closer to schedule`() {
        // A was on schedule but last reported 400 s before B; past maxAgeSec it must not shadow B.
        val claims =
            TripClaims.of(
                listOf(
                    state("A", 1, adherenceSec = 0, reportTs = t0),
                    state("B", 1, adherenceSec = -600, reportTs = t0.plusSeconds(400)),
                ),
                300,
            )

        assertThat(claims.holderOf(1, "Z", t0.plusSeconds(400))?.vehicleId).isEqualTo("B")
    }

    @Test
    fun `of keeps the holder closer to schedule when two states share a trip`() {
        val claims =
            TripClaims.of(
                listOf(state("A", 1, adherenceSec = -900), state("B", 1, adherenceSec = 120)),
                300,
            )

        assertThat(claims.holderOf(1, "Z", t0)?.vehicleId).isEqualTo("B")
    }

    @Test
    fun `record moves a vehicle's claim to its new trip`() {
        val claims = TripClaims.of(listOf(state("A", 1)), 300)

        claims.record(state("A", 2))

        assertThat(claims.holderOf(1, "Z", t0)).isNull()
        assertThat(claims.holderOf(2, "Z", t0)?.vehicleId).isEqualTo("A")
    }

    @Test
    fun `record of a trip-less state releases the claim, but a stale state with a trip keeps it`() {
        val claims = TripClaims.of(listOf(state("A", 1), state("B", 2)), 300)

        claims.record(state("A", null, matched = false, stale = true))
        claims.record(state("B", 2, matched = false, stale = true))

        assertThat(claims.holderOf(1, "Z", t0)).isNull()
        assertThat(claims.holderOf(2, "Z", t0)?.vehicleId).isEqualTo("B")
    }

    @Test
    fun `record of a failed state with a trip never displaces another vehicle's claim`() {
        val claims = TripClaims.of(listOf(state("A", 1, adherenceSec = 240)), 300)

        claims.record(state("B", 1, adherenceSec = 0, matched = false, stale = true, reportTs = t0.plusSeconds(60)))

        val holder = claims.holderOf(1, "Z", t0.plusSeconds(60))
        assertThat(holder?.vehicleId).isEqualTo("A")
        assertThat(holder?.reportTs).isEqualTo(t0)
    }

    @Test
    fun `record of a failed state refreshes its own claim`() {
        val claims = TripClaims.of(listOf(state("A", 1)), 300)

        claims.record(state("A", 1, matched = false, stale = true, reportTs = t0.plusSeconds(60)))

        val holder = claims.holderOf(1, "Z", t0.plusSeconds(60))
        assertThat(holder?.vehicleId).isEqualTo("A")
        assertThat(holder?.reportTs).isEqualTo(t0.plusSeconds(60))
    }

    @Test
    fun `a failed state may claim an unclaimed trip`() {
        val claims = TripClaims.of(emptyList(), 300)

        claims.record(state("A", 1, matched = false, stale = true))

        assertThat(claims.holderOf(1, "Z", t0)?.vehicleId).isEqualTo("A")
    }

    @Test
    fun `record replaces the previous holder`() {
        val claims = TripClaims.of(listOf(state("A", 1)), 300)

        claims.record(state("B", 1))
        assertThat(claims.holderOf(1, "Z", t0)?.vehicleId).isEqualTo("B")

        claims.record(state("A", 3))
        assertThat(claims.holderOf(1, "Z", t0)?.vehicleId).isEqualTo("B")
    }

    @Test
    fun `NONE never blocks`() {
        TripClaims.NONE.record(state("A", 1))

        assertThat(TripClaims.NONE.holderOf(1, "B", t0)).isNull()
    }
}
