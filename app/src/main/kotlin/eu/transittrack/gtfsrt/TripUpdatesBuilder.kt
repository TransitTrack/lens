package eu.transittrack.gtfsrt

import java.time.Duration
import java.time.Instant

import com.google.transit.realtime.GtfsRealtime

import eu.transittrack.predict.read.pickTripPredictor

object TripUpdatesBuilder {
    fun build(
        snapshot: GtfsRtSnapshot,
        now: Instant,
        maxSourceAge: Duration,
    ): GtfsRealtime.FeedMessage {
        val cutoff = now.minus(maxSourceAge)
        val liveVehicles =
            snapshot.vehicles
                .filter { it.matched && !it.stale && !it.reportTs.isBefore(cutoff) }
                .associateBy { it.vehicleId }
        val kept =
            snapshot.predictions.filter { p ->
                val trip = snapshot.trips[p.tripRowId]
                trip != null && !trip.frequencyBased && !p.sourceReportTs.isBefore(cutoff) && p.vehicleId in liveVehicles
            }
        val entities =
            kept
                .groupBy { it.tripRowId to it.serviceDate }
                .mapNotNull { (key, rows) -> entity(snapshot, key.first, rows, liveVehicles, now) }
                .sortedBy { it.id }
        return GtfsRealtime.FeedMessage
            .newBuilder()
            .setHeader(feedHeader(now))
            .addAllEntity(entities)
            .build()
    }

    private fun entity(
        snapshot: GtfsRtSnapshot,
        tripRowId: Long,
        group: List<RtPrediction>,
        vehicles: Map<String, RtVehicle>,
        now: Instant,
    ): GtfsRealtime.FeedEntity? {
        val trip = snapshot.trips.getValue(tripRowId)
        val stops = snapshot.stops[tripRowId].orEmpty()
        val newestByVehicle = group.groupBy { it.vehicleId }.mapValues { (_, r) -> r.maxOf { it.sourceReportTs } }
        val chosen =
            pickTripPredictor(
                candidates = newestByVehicle.keys.toList(),
                tripRowId = tripRowId,
                vehicleId = { it },
                sourceReportTs = { newestByVehicle[it] },
                currentTripOf = { vehicles[it]?.tripRowId },
            )
        val rows = group.filter { it.vehicleId == chosen }.sortedBy { it.stopPathIndex }
        val updates = stopTimeUpdates(rows, stops)
        if (updates.isEmpty()) return null
        val serviceDate = rows.first().serviceDate
        val vehicle = vehicles.getValue(chosen)
        val tripUpdate =
            GtfsRealtime.TripUpdate
                .newBuilder()
                .setTrip(tripDescriptor(trip, serviceDate))
                .setTimestamp(minOf(rows.maxOf { it.sourceReportTs }, now).epochSecond)
                .addAllStopTimeUpdate(updates)
        // Only name the vehicle when it is currently on this trip; a next-in-block trip gets none (validator E047).
        if (vehicle.tripRowId == tripRowId) {
            tripUpdate.setVehicle(
                GtfsRealtime.VehicleDescriptor
                    .newBuilder()
                    .setId(chosen)
                    .apply { vehicle.label?.let { setLabel(it) } }
                    .build(),
            )
        }
        return GtfsRealtime.FeedEntity
            .newBuilder()
            .setId("${trip.tripId}:${serviceDate.gtfsDate()}")
            .setTripUpdate(tripUpdate.build())
            .build()
    }

    private fun stopTimeUpdates(
        rows: List<RtPrediction>,
        stops: Map<Int, RtStop>,
    ): List<GtfsRealtime.TripUpdate.StopTimeUpdate> {
        var prev: Long? = null
        val result = ArrayList<GtfsRealtime.TripUpdate.StopTimeUpdate>()
        for (row in rows) {
            val stop = stops[row.stopPathIndex] ?: continue
            // Times must strictly increase between consecutive stops; arrival == departure within a stop is fine.
            val arrival = row.predictedArrival?.epochSecond?.let { a -> prev?.let { maxOf(a, it + 1) } ?: a }
            val departure =
                row.predictedDeparture?.epochSecond?.let { d ->
                    val floor = arrival ?: prev?.plus(1)
                    if (floor == null) d else maxOf(d, floor)
                }
            prev = departure ?: arrival ?: prev
            val update = GtfsRealtime.TripUpdate.StopTimeUpdate
                .newBuilder()
                .setStopId(stop.stopId)
            stop.stopSequence?.let { update.setStopSequence(it) }
            arrival?.let { update.setArrival(event(it, row.confidenceSec)) }
            departure?.let { update.setDeparture(event(it, row.confidenceSec)) }
            result += update.build()
        }
        return result
    }

    private fun event(
        epochSec: Long,
        uncertainty: Int?,
    ): GtfsRealtime.TripUpdate.StopTimeEvent =
        GtfsRealtime.TripUpdate.StopTimeEvent
            .newBuilder()
            .setTime(epochSec)
            .apply { uncertainty?.let { setUncertainty(it) } }
            .build()
}
