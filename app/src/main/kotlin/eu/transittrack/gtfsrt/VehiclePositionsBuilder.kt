package eu.transittrack.gtfsrt

import java.time.Duration
import java.time.Instant

import com.google.transit.realtime.GtfsRealtime

object VehiclePositionsBuilder {
    fun build(
        snapshot: GtfsRtSnapshot,
        now: Instant,
        maxSourceAge: Duration,
    ): GtfsRealtime.FeedMessage {
        val cutoff = now.minus(maxSourceAge)
        val entities =
            snapshot.vehicles
                .filter { !it.stale && !it.reportTs.isBefore(cutoff) }
                .map { entity(snapshot, it, now) }
                .sortedBy { it.id }
        return GtfsRealtime.FeedMessage
            .newBuilder()
            .setHeader(feedHeader(now))
            .addAllEntity(entities)
            .build()
    }

    private fun entity(
        snapshot: GtfsRtSnapshot,
        vehicle: RtVehicle,
        now: Instant,
    ): GtfsRealtime.FeedEntity {
        val descriptor =
            GtfsRealtime.VehicleDescriptor
                .newBuilder()
                .setId(vehicle.vehicleId)
                .apply { vehicle.label?.let { setLabel(it) } }
                .build()
        val position =
            GtfsRealtime.Position
                .newBuilder()
                .setLatitude(vehicle.lat.toFloat())
                .setLongitude(vehicle.lon.toFloat())
                .apply {
                    vehicle.bearing?.let { setBearing(it.toFloat()) }
                    vehicle.speedMps?.let { setSpeed(it.toFloat()) }
                }.build()
        val builder =
            GtfsRealtime.VehiclePosition
                .newBuilder()
                .setVehicle(descriptor)
                .setPosition(position)
                .setTimestamp(minOf(vehicle.reportTs, now).epochSecond)
        vehicle.occupancyStatus
            ?.let { GtfsRealtime.VehiclePosition.OccupancyStatus.forNumber(it) }
            ?.let { builder.setOccupancyStatus(it) }
        val trip = vehicle.tripRowId?.let { snapshot.trips[it] }
        if (vehicle.matched && trip != null && !trip.frequencyBased) {
            builder.setTrip(tripDescriptor(trip, vehicle.serviceDate))
            val stop = vehicle.stopPathIndex?.let { snapshot.stops[trip.tripRowId]?.get(it) }
            if (stop != null) {
                builder.setStopId(stop.stopId)
                stop.stopSequence?.let { builder.setCurrentStopSequence(it) }
            }
        }
        return GtfsRealtime.FeedEntity
            .newBuilder()
            .setId(vehicle.vehicleId)
            .setVehicle(builder.build())
            .build()
    }
}
