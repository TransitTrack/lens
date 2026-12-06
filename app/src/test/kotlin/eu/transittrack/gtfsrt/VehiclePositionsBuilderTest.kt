package eu.transittrack.gtfsrt

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isTrue
import com.google.transit.realtime.GtfsRealtime.FeedHeader
import com.google.transit.realtime.GtfsRealtime.TripDescriptor
import com.google.transit.realtime.GtfsRealtime.VehiclePosition

class VehiclePositionsBuilderTest {
    private val now = Instant.parse("2026-12-06T10:00:00Z")
    private val maxAge = Duration.ofMinutes(10)
    private val date = LocalDate.of(2026, 12, 6)

    private val trip = RtTrip(1, "T1", "R1", 1, false)
    private val stops =
        mapOf(
            1L to
                mapOf(
                    0 to RtStop(0, "S0", 5),
                    1 to RtStop(1, "S1", null),
                ),
        )

    private fun vehicle(
        id: String = "V1",
        label: String? = "Bus 1",
        reportTs: Instant = now.minusSeconds(30),
        bearing: Double? = 90.0,
        speedMps: Double? = 8.5,
        occupancy: Int? = null,
        matched: Boolean = true,
        stale: Boolean = false,
        tripRowId: Long? = 1,
        stopPathIndex: Int? = 0,
    ) = RtVehicle(id, label, reportTs, 46.77, 23.59, bearing, speedMps, occupancy, matched, stale, tripRowId, stopPathIndex, date)

    private fun snapshot(
        vehicles: List<RtVehicle> = listOf(vehicle()),
        trips: Map<Long, RtTrip> = mapOf(1L to trip),
    ) = GtfsRtSnapshot(trips, stops, vehicles, emptyList())

    private fun build(s: GtfsRtSnapshot) = VehiclePositionsBuilder.build(s, now, maxAge)

    @Test
    fun `live matched vehicle carries trip and current stop`() {
        val msg = build(snapshot())
        assertThat(msg.entityList).hasSize(1)
        val e = msg.getEntity(0)
        assertThat(e.id).isEqualTo("V1")
        val v = e.vehicle
        assertThat(v.vehicle.id).isEqualTo("V1")
        assertThat(v.vehicle.label).isEqualTo("Bus 1")
        assertThat(v.position.latitude).isEqualTo(46.77f)
        assertThat(v.position.longitude).isEqualTo(23.59f)
        assertThat(v.position.bearing).isEqualTo(90.0f)
        assertThat(v.position.speed).isEqualTo(8.5f)
        assertThat(v.timestamp).isEqualTo(now.minusSeconds(30).epochSecond)
        assertThat(v.trip.tripId).isEqualTo("T1")
        assertThat(v.trip.routeId).isEqualTo("R1")
        assertThat(v.trip.directionId).isEqualTo(1)
        assertThat(v.trip.startDate).isEqualTo("20261206")
        assertThat(v.trip.scheduleRelationship).isEqualTo(TripDescriptor.ScheduleRelationship.SCHEDULED)
        assertThat(v.stopId).isEqualTo("S0")
        assertThat(v.currentStopSequence).isEqualTo(5)
    }

    @Test
    fun `current stop sequence is absent when stop has none`() {
        val v = build(snapshot(vehicles = listOf(vehicle(stopPathIndex = 1)))).getEntity(0).vehicle
        assertThat(v.stopId).isEqualTo("S1")
        assertThat(v.hasCurrentStopSequence()).isFalse()
    }

    @Test
    fun `unmatched vehicle has position but no trip`() {
        val v = build(snapshot(vehicles = listOf(vehicle(matched = false)))).getEntity(0).vehicle
        assertThat(v.hasPosition()).isTrue()
        assertThat(v.hasTrip()).isFalse()
        assertThat(v.hasStopId()).isFalse()
        assertThat(v.hasCurrentStopSequence()).isFalse()
    }

    @Test
    fun `vehicle on trip outside active revision has no trip`() {
        val msg = build(snapshot(vehicles = listOf(vehicle(tripRowId = 99))))
        assertThat(msg.entityList).hasSize(1)
        val v = msg.getEntity(0).vehicle
        assertThat(v.hasPosition()).isTrue()
        assertThat(v.hasTrip()).isFalse()
        assertThat(v.hasStopId()).isFalse()
    }

    @Test
    fun `vehicle on frequency trip has no trip`() {
        val v = build(snapshot(trips = mapOf(1L to trip.copy(frequencyBased = true)))).getEntity(0).vehicle
        assertThat(v.hasPosition()).isTrue()
        assertThat(v.hasTrip()).isFalse()
        assertThat(v.hasStopId()).isFalse()
    }

    @Test
    fun `stale and silent vehicles are omitted`() {
        val s =
            snapshot(
                vehicles =
                    listOf(
                        vehicle("V1", stale = true),
                        vehicle("V2", reportTs = now.minus(Duration.ofMinutes(11))),
                    ),
            )
        assertThat(build(s).entityList).isEmpty()
    }

    @Test
    fun `entities are sorted by vehicle id`() {
        val s = snapshot(vehicles = listOf(vehicle("V2"), vehicle("V1")))
        assertThat(build(s).entityList.map { it.id }).isEqualTo(listOf("V1", "V2"))
    }

    @Test
    fun `optional fields are absent when null`() {
        val v = build(snapshot(vehicles = listOf(vehicle(label = null, bearing = null, speedMps = null)))).getEntity(0).vehicle
        assertThat(v.position.hasBearing()).isFalse()
        assertThat(v.position.hasSpeed()).isFalse()
        assertThat(v.hasOccupancyStatus()).isFalse()
        assertThat(v.vehicle.hasLabel()).isFalse()
    }

    @Test
    fun `occupancy status maps by ordinal`() {
        val v = build(snapshot(vehicles = listOf(vehicle(occupancy = 2)))).getEntity(0).vehicle
        assertThat(v.occupancyStatus).isEqualTo(VehiclePosition.OccupancyStatus.FEW_SEATS_AVAILABLE)
    }

    @Test
    fun `unknown occupancy status is omitted`() {
        val v = build(snapshot(vehicles = listOf(vehicle(occupancy = 99)))).getEntity(0).vehicle
        assertThat(v.hasOccupancyStatus()).isFalse()
    }

    @Test
    fun `future report timestamp is capped at build time`() {
        val msg = build(snapshot(listOf(vehicle("V1", reportTs = now.plusSeconds(5)))))
        assertThat(msg.getEntity(0).vehicle.timestamp).isEqualTo(now.epochSecond)
    }

    @Test
    fun `header is full dataset 2_0 with build timestamp`() {
        val h = build(snapshot()).header
        assertThat(h.gtfsRealtimeVersion).isEqualTo("2.0")
        assertThat(h.incrementality).isEqualTo(FeedHeader.Incrementality.FULL_DATASET)
        assertThat(h.timestamp).isEqualTo(now.epochSecond)
    }
}
