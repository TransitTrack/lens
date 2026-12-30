package eu.transittrack.rider

import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

import eu.transittrack.avl.model.AvlFeed
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.VehicleState
import eu.transittrack.avl.model.VehicleStateRepository
import eu.transittrack.gtfs.model.Route
import eu.transittrack.gtfs.model.RouteRepository
import eu.transittrack.predict.PredictProperties
import eu.transittrack.rider.generated.model.RiderVehicle
import eu.transittrack.schedule.model.TripPattern
import eu.transittrack.schedule.model.TripPatternRepository

class RiderVehicleServiceTest {
    private val now = Instant.parse("2026-09-07T06:00:00Z")
    private val feed = RiderFeed("g", 7, "1.0.0")
    private val vehicles = mock<VehicleStateRepository>()
    private val routes = mock<RouteRepository>()
    private val avlFeeds = mock<AvlFeedRepository>()
    private val patterns = mock<TripPatternRepository>()
    private val service =
        RiderVehicleService(
            avlFeeds, vehicles, patterns, routes, PredictProperties(), Clock.fixed(now, ZoneOffset.UTC), RiderProperties(),
        )

    init {
        val live = mock<AvlFeed>()
        whenever(live.code).thenReturn("live")
        whenever(avlFeeds.findByGtfsFeedCode("g")).thenReturn(listOf(live))
        whenever(patterns.findAllById(any())).thenReturn(listOf(pattern(1, "R1"), pattern(2, "R2")))
        whenever(routes.findByRouteIds(eq(7L), any())).thenReturn(listOf(route("R1"), route("R2")))
    }

    private fun pattern(
        id: Long,
        routeId: String,
    ) = TripPattern(
        revisionId = 7, patternKey = "$id", routeId = routeId, routeShortName = null, directionId = 1, headsign = "Centru",
        shapeId = null, stopCount = 2, lengthM = null, tripCount = 1,
    ).apply { this.id = id }

    private fun route(
        id: String,
        hidden: Boolean = false,
    ) = Route(
        revisionId = 7, routeId = id, agencyId = null, routeShortName = id, routeLongName = null, routeDesc = null, routeType = 3,
        routeUrl = null, routeColor = null, routeTextColor = null, routeSortOrder = null, continuousPickup = null,
        continuousDropOff = null, networkId = null, hidden = hidden,
    )

    private fun state(
        id: String,
        patternId: Long = 1,
        matched: Boolean = true,
        stale: Boolean = false,
        ageSec: Long = 30,
        revisionId: Long = 7,
    ) = VehicleState(
        feedCode = "live", vehicleId = id, vehicleLabel = "No $id", reportTs = now.minusSeconds(ageSec), lat = 45.7, lon = 21.2,
        bearing = 90.0, speedMps = 3.0, occupancyStatus = null, matched = matched, stale = stale, consecutiveFailures = 0,
        revisionId = revisionId, tripRowId = 5, blockPk = null, tripPatternId = patternId, stopPathIndex = 1, distanceAlongTripM = null,
        scheduleAdherenceSec = 60, snappedLat = null, snappedLon = null, updatedAt = now,
    )

    @Test
    fun `a vehicle on a chosen line is shown with where it goes`() {
        whenever(vehicles.findByFeedCode("live")).thenReturn(listOf(state("1"), state("2", patternId = 2)))

        assertThat(service.vehicles(feed, setOf("R1"))).isEqualTo(
            listOf(
                RiderVehicle(
                    id = "1", routeId = "R1", lat = 45.7, lon = 21.2, reportedAt = "2026-09-07T05:59:30Z", label = "No 1",
                    directionId = 1, headsign = "Centru", bearing = 90.0,
                ),
            ),
        )
    }

    @Test
    fun `vehicles not in service or not reporting are left out`() {
        whenever(vehicles.findByFeedCode("live")).thenReturn(
            listOf(
                state("off-route", matched = false),
                state("lost", stale = true),
                state("old", ageSec = 601),
                state("other timetable", revisionId = 6),
                state("at the limit", ageSec = 600),
            ),
        )

        assertThat(service.vehicles(feed, setOf("R1")).map { it.id }).isEqualTo(listOf("at the limit"))
    }

    @Test
    fun `an unknown line has no vehicles`() {
        whenever(vehicles.findByFeedCode("live")).thenReturn(listOf(state("1")))

        assertThat(service.vehicles(feed, setOf("nope"))).isEmpty()
    }

    @Test
    fun `a hidden line has no vehicles`() {
        whenever(vehicles.findByFeedCode("live")).thenReturn(listOf(state("1")))
        whenever(routes.findByRouteIds(eq(7L), any())).thenReturn(listOf(route("R1", hidden = true)))

        assertThat(service.vehicles(feed, setOf("R1"))).isEmpty()
    }

    @Test
    fun `without lines every visible vehicle is given, but none of a hidden line`() {
        whenever(vehicles.findByFeedCode("live")).thenReturn(listOf(state("1"), state("2", patternId = 2)))
        whenever(routes.findByRouteIds(eq(7L), any())).thenReturn(listOf(route("R1"), route("R2", hidden = true)))

        assertThat(service.vehicles(feed, null).map { it.id }).isEqualTo(listOf("1"))
    }

    @Test
    fun `one read serves riders of every line`() {
        whenever(vehicles.findByFeedCode("live")).thenReturn(listOf(state("1"), state("2", patternId = 2)))

        assertThat(listOf("R1", "R2").flatMap { service.vehicles(feed, setOf(it)) }.map { it.id }).isEqualTo(listOf("1", "2"))

        verify(vehicles, times(1)).findByFeedCode("live")
    }
}
