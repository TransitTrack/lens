package eu.transittrack.gtfsrt

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import com.google.transit.realtime.GtfsRealtime.FeedHeader
import com.google.transit.realtime.GtfsRealtime.FeedMessage
import com.google.transit.realtime.GtfsRealtime.TripDescriptor

class TripUpdatesBuilderTest {
    private val now = Instant.parse("2026-12-06T10:00:00Z")
    private val maxAge = Duration.ofMinutes(10)
    private val date = LocalDate.of(2026, 12, 6)

    private val trip = RtTrip(1, "T1", "R1", 1, false)
    private val stops =
        mapOf(
            1L to
                mapOf(
                    0 to RtStop(0, "S0", 1),
                    1 to RtStop(1, "S1", 2),
                    2 to RtStop(2, "S2", null),
                ),
        )

    private fun vehicle(
        id: String = "V1",
        label: String? = "Bus 1",
        reportTs: Instant = now.minusSeconds(30),
        matched: Boolean = true,
        stale: Boolean = false,
        tripRowId: Long? = 1,
    ) = RtVehicle(id, label, reportTs, 0.0, 0.0, null, null, null, matched, stale, tripRowId, 0, date)

    private fun prediction(
        vehicleId: String = "V1",
        tripRowId: Long = 1,
        index: Int = 0,
        serviceDate: LocalDate = date,
        arrival: Instant? = now.plusSeconds(60),
        departure: Instant? = null,
        confidence: Int? = null,
        source: Instant = now.minusSeconds(30),
    ) = RtPrediction(vehicleId, tripRowId, index, serviceDate, arrival, departure, confidence, source)

    private fun snapshot(
        vehicles: List<RtVehicle> = listOf(vehicle()),
        predictions: List<RtPrediction> = listOf(prediction()),
        trips: Map<Long, RtTrip> = mapOf(1L to trip),
    ) = GtfsRtSnapshot(trips, stops, vehicles, predictions)

    private fun build(s: GtfsRtSnapshot) = TripUpdatesBuilder.build(s, now, maxAge)

    @Test
    fun `header is full dataset 2_0 with build timestamp`() {
        val h = build(snapshot()).header
        assertThat(h.gtfsRealtimeVersion).isEqualTo("2.0")
        assertThat(h.incrementality).isEqualTo(FeedHeader.Incrementality.FULL_DATASET)
        assertThat(h.timestamp).isEqualTo(now.epochSecond)
    }

    @Test
    fun `emits one trip update with ordered stop time updates`() {
        val s =
            snapshot(
                predictions =
                    listOf(
                        prediction(index = 1, arrival = now.plusSeconds(200)),
                        prediction(index = 0, arrival = now.plusSeconds(100)),
                    ),
            )
        val msg = build(s)
        assertThat(msg.entityList).hasSize(1)
        val e = msg.getEntity(0)
        assertThat(e.id).isEqualTo("T1:20261206")
        val tu = e.tripUpdate
        assertThat(tu.trip.tripId).isEqualTo("T1")
        assertThat(tu.trip.routeId).isEqualTo("R1")
        assertThat(tu.trip.directionId).isEqualTo(1)
        assertThat(tu.trip.startDate).isEqualTo("20261206")
        assertThat(tu.trip.scheduleRelationship).isEqualTo(TripDescriptor.ScheduleRelationship.SCHEDULED)
        assertThat(tu.vehicle.id).isEqualTo("V1")
        assertThat(tu.vehicle.label).isEqualTo("Bus 1")
        assertThat(tu.timestamp).isEqualTo(now.minusSeconds(30).epochSecond)
        assertThat(tu.stopTimeUpdateList.map { it.stopId }).isEqualTo(listOf("S0", "S1"))
        assertThat(tu.stopTimeUpdateList.map { it.stopSequence }).isEqualTo(listOf(1, 2))
        assertThat(tu.stopTimeUpdateList.map { it.arrival.time })
            .isEqualTo(listOf(now.plusSeconds(100).epochSecond, now.plusSeconds(200).epochSecond))
    }

    @Test
    fun `two vehicles on one trip yield one update from the vehicle on it`() {
        val s =
            snapshot(
                vehicles = listOf(vehicle("V1", tripRowId = 2), vehicle("V2", label = "Bus 2", tripRowId = 1)),
                predictions =
                    listOf(
                        prediction("V1", source = now.minusSeconds(10)),
                        prediction("V2", source = now.minusSeconds(60)),
                    ),
            )
        val msg = build(s)
        assertThat(msg.entityList).hasSize(1)
        assertThat(
            msg
                .getEntity(0)
                .tripUpdate.vehicle.id,
        ).isEqualTo("V2")
    }

    @Test
    fun `same trip on two service dates yields two updates`() {
        val prev = date.minusDays(1)
        val s = snapshot(predictions = listOf(prediction(serviceDate = date), prediction(serviceDate = prev)))
        assertThat(build(s).entityList.map { it.id }).isEqualTo(listOf("T1:20261205", "T1:20261206"))
    }

    @Test
    fun `stale or silent vehicle predictions are dropped`() {
        val s1 = snapshot(vehicles = listOf(vehicle(stale = true)))
        val s2 = snapshot(vehicles = listOf(vehicle(reportTs = now.minus(Duration.ofMinutes(11)))))
        assertThat(build(s1).entityList).isEmpty()
        assertThat(build(s2).entityList).isEmpty()
    }

    @Test
    fun `old prediction is dropped`() {
        val s = snapshot(predictions = listOf(prediction(source = now.minus(Duration.ofMinutes(11)))))
        assertThat(build(s).entityList).isEmpty()
    }

    @Test
    fun `unmatched vehicle predictions are dropped`() {
        assertThat(build(snapshot(vehicles = listOf(vehicle(matched = false)))).entityList).isEmpty()
    }

    @Test
    fun `trip outside the active revision is dropped`() {
        assertThat(build(snapshot(predictions = listOf(prediction(tripRowId = 99)))).entityList).isEmpty()
        assertThat(build(snapshot(trips = emptyMap())).entityList).isEmpty()
    }

    @Test
    fun `frequency based trip is omitted`() {
        assertThat(build(snapshot(trips = mapOf(1L to trip.copy(frequencyBased = true)))).entityList).isEmpty()
    }

    @Test
    fun `arrival only and departure only are kept as given`() {
        val s =
            snapshot(
                predictions =
                    listOf(
                        prediction(index = 0, arrival = now.plusSeconds(60), departure = null),
                        prediction(index = 1, arrival = null, departure = now.plusSeconds(120)),
                    ),
            )
        val u = build(s).getEntity(0).tripUpdate.stopTimeUpdateList
        assertThat(u[0].hasArrival()).isEqualTo(true)
        assertThat(u[0].hasDeparture()).isEqualTo(false)
        assertThat(u[1].hasArrival()).isEqualTo(false)
        assertThat(u[1].departure.time).isEqualTo(now.plusSeconds(120).epochSecond)
    }

    @Test
    fun `decreasing predicted times are clamped`() {
        val s =
            snapshot(
                predictions =
                    listOf(
                        prediction(index = 0, arrival = now.plusSeconds(60), departure = now.plusSeconds(100)),
                        prediction(index = 1, arrival = now.plusSeconds(70), departure = null),
                    ),
            )
        val u = build(s).getEntity(0).tripUpdate.stopTimeUpdateList
        assertThat(u[1].arrival.time).isEqualTo(now.plusSeconds(101).epochSecond)
    }

    @Test
    fun `equal times at consecutive stops are made strictly increasing`() {
        val s =
            snapshot(
                predictions =
                    listOf(
                        prediction(index = 0, arrival = now.plusSeconds(60), departure = now.plusSeconds(60)),
                        prediction(index = 1, arrival = now.plusSeconds(60), departure = now.plusSeconds(60)),
                    ),
            )
        val u = build(s).getEntity(0).tripUpdate.stopTimeUpdateList
        assertThat(u[0].arrival.time).isEqualTo(now.plusSeconds(60).epochSecond)
        assertThat(u[0].departure.time).isEqualTo(now.plusSeconds(60).epochSecond)
        assertThat(u[1].arrival.time).isEqualTo(now.plusSeconds(61).epochSecond)
        assertThat(u[1].departure.time).isEqualTo(now.plusSeconds(61).epochSecond)
    }

    @Test
    fun `departure before own arrival is raised to arrival`() {
        val s = snapshot(predictions = listOf(prediction(index = 0, arrival = now.plusSeconds(60), departure = now.plusSeconds(50))))
        val u = build(s).getEntity(0).tripUpdate.stopTimeUpdateList
        assertThat(u[0].departure.time).isEqualTo(now.plusSeconds(60).epochSecond)
    }

    @Test
    fun `departure only stop is strictly after previous stop`() {
        val s =
            snapshot(
                predictions =
                    listOf(
                        prediction(index = 0, arrival = now.plusSeconds(60), departure = now.plusSeconds(80)),
                        prediction(index = 1, arrival = null, departure = now.plusSeconds(70)),
                    ),
            )
        val u = build(s).getEntity(0).tripUpdate.stopTimeUpdateList
        assertThat(u[1].departure.time).isEqualTo(now.plusSeconds(81).epochSecond)
    }

    @Test
    fun `next block trip has no vehicle descriptor`() {
        val trip2 = RtTrip(2, "T2", "R1", 1, false)
        val s =
            GtfsRtSnapshot(
                mapOf(1L to trip, 2L to trip2),
                stops + (2L to stops.getValue(1L)),
                listOf(vehicle()),
                listOf(prediction(tripRowId = 1), prediction(tripRowId = 2)),
            )
        val entities = build(s).entityList.associateBy { it.id }
        assertThat(entities.getValue("T1:20261206").tripUpdate.hasVehicle()).isEqualTo(true)
        assertThat(entities.getValue("T2:20261206").tripUpdate.hasVehicle()).isEqualTo(false)
    }

    @Test
    fun `future report timestamp is capped at build time`() {
        val s = snapshot(predictions = listOf(prediction(source = now.plusSeconds(5))))
        assertThat(build(s).getEntity(0).tripUpdate.timestamp).isEqualTo(now.epochSecond)
    }

    @Test
    fun `uncertainty comes from confidence`() {
        val s = snapshot(predictions = listOf(prediction(confidence = 45), prediction(index = 1, confidence = null)))
        val u = build(s).getEntity(0).tripUpdate.stopTimeUpdateList
        assertThat(u[0].arrival.uncertainty).isEqualTo(45)
        assertThat(u[1].arrival.hasUncertainty()).isEqualTo(false)
    }

    @Test
    fun `empty snapshot gives header only`() {
        val msg = build(GtfsRtSnapshot(emptyMap(), emptyMap(), emptyList(), emptyList()))
        assertThat(msg.entityList).isEmpty()
        assertThat(msg.hasHeader()).isEqualTo(true)
    }

    @Test
    fun `message round trips through parseFrom`() {
        val msg = build(snapshot())
        assertThat(FeedMessage.parseFrom(msg.toByteArray())).isEqualTo(msg)
    }
}
