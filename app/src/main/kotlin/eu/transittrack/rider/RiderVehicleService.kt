package eu.transittrack.rider

import java.time.Clock

import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.stereotype.Service

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.VehicleStateRepository
import eu.transittrack.gtfs.model.RouteRepository
import eu.transittrack.predict.PredictProperties
import eu.transittrack.rider.generated.model.RiderVehicle
import eu.transittrack.schedule.model.TripPatternRepository

/** Vehicles riders can see on the map: in service, on the current timetable and reporting. */
@Service
@ConditionalOnRole(Role.API)
class RiderVehicleService(
    private val avlFeeds: AvlFeedRepository,
    private val vehicles: VehicleStateRepository,
    private val patterns: TripPatternRepository,
    private val routes: RouteRepository,
    private val predict: PredictProperties,
    private val clock: Clock,
    props: RiderProperties,
) {
    private val visible = Caffeine.newBuilder().expireAfterWrite(props.liveCacheTtl).build<RiderFeed, List<RiderVehicle>>(::load)

    /** Those on [routeIds], or on every line when it is null. */
    fun vehicles(
        feed: RiderFeed,
        routeIds: Set<String>?,
    ): List<RiderVehicle> = visible.get(feed).let { all -> if (routeIds == null) all else all.filter { it.routeId in routeIds } }

    private fun load(feed: RiderFeed): List<RiderVehicle> {
        val now = clock.instant()
        val inService =
            avlFeeds
                .findByGtfsFeedCode(feed.code)
                .flatMap { vehicles.findByFeedCode(it.code) }
                .filter { it.matched && !it.stale && it.revisionId == feed.revisionId && predict.run.isFreshSource(it.reportTs, now) }
        if (inService.isEmpty()) return emptyList()
        val patternOf = patterns.findAllById(inService.mapNotNull { it.tripPatternId }.toSet()).associateBy { it.id }
        val shown =
            routes
                .findByRouteIds(feed.revisionId, patternOf.values.map { it.routeId }.toSet())
                .filter { !it.hidden }
                .map { it.routeId }
                .toSet()
        return inService.mapNotNull { state ->
            val pattern = patternOf[state.tripPatternId]?.takeIf { it.routeId in shown } ?: return@mapNotNull null
            RiderVehicle(
                id = state.vehicleId,
                routeId = pattern.routeId,
                lat = state.lat,
                lon = state.lon,
                reportedAt = state.reportTs.toString(),
                label = state.vehicleLabel,
                directionId = pattern.directionId,
                headsign = pattern.headsign,
                bearing = state.bearing,
            )
        }
    }
}
