package eu.transittrack.rider

import java.time.ZoneId
import java.util.Base64

import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.stereotype.Service
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.gtfs.model.AgencyRepository
import eu.transittrack.gtfs.model.RouteRepository
import eu.transittrack.gtfs.model.StopRepository
import eu.transittrack.gtfs.revision.RevisionDerivedRowsChangedEvent
import eu.transittrack.rider.generated.model.RiderNetwork
import eu.transittrack.rider.generated.model.RiderPattern
import eu.transittrack.rider.generated.model.RiderPlatform
import eu.transittrack.rider.generated.model.RiderRoute
import eu.transittrack.rider.generated.model.RiderRouteDetail
import eu.transittrack.rider.generated.model.RiderStop
import eu.transittrack.schedule.model.StopPathRepository
import eu.transittrack.schedule.model.TripPattern
import eu.transittrack.schedule.model.TripPatternRepository
import eu.transittrack.schedule.read.FeedGeometryService

/** Lines and stops of an agency, as the phone keeps them for search and nearby stops. */
@Service
@ConditionalOnRole(Role.API)
class RiderNetworkService(
    private val agencies: AgencyRepository,
    private val routes: RouteRepository,
    private val stops: StopRepository,
    private val patterns: TripPatternRepository,
    private val stopPaths: StopPathRepository,
    private val feedGeometry: FeedGeometryService,
) {
    private val networks = Caffeine.newBuilder().maximumSize(50).build<RiderFeed, RiderNetwork>(::load)
    private val geometries = Caffeine.newBuilder().maximumSize(50).build<RiderFeed, ByteArray>(::loadGeometry)

    fun network(feed: RiderFeed): RiderNetwork = networks.get(feed)

    /** Line shapes and stops for the map, as gzipped GeoJSON. */
    fun geometry(feed: RiderFeed): ByteArray = geometries.get(feed)

    /** `null` when the line isn't in the timetable. */
    fun route(
        feed: RiderFeed,
        routeId: String,
    ): RiderRouteDetail? {
        routes.findByRouteId(feed.revisionId, routeId)?.takeUnless { it.hidden } ?: return null
        val variants = patterns.findByRouteId(feed.revisionId, routeId)
        if (variants.isEmpty()) return null
        val stopsOf =
            stopPaths.findByTripPatternsOrdered(feed.revisionId, variants.mapNotNull { it.id }).groupBy({ it.tripPatternId }, { it.stopId })
        return RiderRouteDetail(
            routeId = routeId,
            patterns =
                variants
                    .sortedWith(compareByDescending<TripPattern> { it.tripCount }.thenBy { it.patternKey })
                    .map {
                        RiderPattern(
                            tripCount = it.tripCount,
                            stopIds = stopsOf[it.id].orEmpty(),
                            directionId = it.directionId,
                            headsign = it.headsign,
                        )
                    },
        )
    }

    /** A revision's derived rows can be rebuilt in place, under the same revision id. */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    fun onRevisionDerivedRowsChanged(
        @Suppress("unused") event: RevisionDerivedRowsChangedEvent,
    ) {
        networks.invalidateAll()
        geometries.invalidateAll()
    }

    /** Shows exactly what the network lists, so hidden lines and stops stay private. */
    private fun loadGeometry(feed: RiderFeed): ByteArray {
        val network = network(feed)
        val routeIds = network.routes.map { it.routeId }.toSet()
        val stopIds = network.stops.flatMap { stop -> stop.platforms.map { it.stopId } }.toSet()
        val encoded = feedGeometry.feedGeometry(feed.code, feed.revisionId.toString(), routeIds::contains, stopIds::contains)
        return Base64.getDecoder().decode(encoded)
    }

    private fun load(feed: RiderFeed): RiderNetwork {
        val agency = agencies.findByRevisionId(feed.revisionId)
        val routeOfPattern = patterns.findByRevisionId(feed.revisionId).associate { it.id to it.routeId }
        val runningRoutes = routeOfPattern.values.toSet()
        val lines =
            routes
                .findByRevisionId(feed.revisionId)
                .filter { !it.hidden && it.routeId in runningRoutes }
                .sortedWith(compareBy({ it.routeSortOrder ?: Int.MAX_VALUE }, { it.routeShortName }, { it.routeId }))
        val shown = lines.map { it.routeId }.toSet()
        val routesAt =
            stopPaths
                .findByRevisionId(feed.revisionId)
                .groupBy({ it.stopId }, { routeOfPattern[it.tripPatternId] })
                .mapValues { (_, ids) ->
                    ids
                        .filterNotNull()
                        .filter(shown::contains)
                        .distinct()
                        .sorted()
                }

        val platforms =
            stops.findByRevisionId(feed.revisionId).mapNotNull { stop ->
                val lat = stop.stopLat ?: return@mapNotNull null
                val lon = stop.stopLon ?: return@mapNotNull null
                val calling = routesAt[stop.stopId].orEmpty()
                if (stop.hidden == true || (stop.locationType ?: 0) != 0 || calling.isEmpty()) return@mapNotNull null
                Platform(stop.stopId, stop.stopName ?: stop.stopId, lat, lon, stop.platformCode, stop.parentStation, calling)
            }
        return RiderNetwork(
            agencyName = agency.firstNotNullOfOrNull { it.agencyName } ?: feed.code,
            timeZone = (agency.firstNotNullOfOrNull { it.agencyTimezone } ?: ZoneId.systemDefault()).id,
            revisionId = feed.revisionId.toString(),
            minAppVersion = feed.minAppVersion,
            routes =
                lines.map {
                    RiderRoute(
                        routeId = it.routeId,
                        shortName = listOf(it.routeShortName, it.routeLongName).firstOrNull { name -> !name.isNullOrBlank() } ?: it.routeId,
                        longName = it.routeLongName,
                        type = it.routeType,
                        color = it.routeColor,
                        textColor = it.routeTextColor,
                    )
                },
            stops =
                groupPlatforms(platforms).map { group ->
                    RiderStop(
                        id = group.id,
                        name = group.name,
                        platforms = group.platforms.map { RiderPlatform(it.stopId, it.lat, it.lon, it.routeIds, it.code) },
                    )
                },
        )
    }
}
