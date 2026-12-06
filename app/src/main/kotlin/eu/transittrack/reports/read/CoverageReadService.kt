package eu.transittrack.reports.read

import java.time.LocalDate
import java.time.ZoneId

import org.springframework.stereotype.Service

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.avl.match.AvlMatchContextFactory
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.DayTripMatchCount
import eu.transittrack.avl.model.VehicleMatchRepository
import eu.transittrack.gtfs.model.Trip
import eu.transittrack.gtfs.model.TripRepository
import eu.transittrack.rest.generated.model.AvlReportCoverage
import eu.transittrack.rest.generated.model.CoverageDay
import eu.transittrack.rest.generated.model.CoverageRoute
import eu.transittrack.rest.generated.model.CoverageTrip

/**
 * Where matched AVL data exists, so report filters can show what is selectable before a report is
 * run. Counts [eu.transittrack.avl.model.VehicleMatch] rows with one aggregate query instead of
 * deriving stop passages, so it stays cheap. A listed day/route/trip can still yield no adherence
 * rows (for example when its stops were never reached), and days are agency-local calendar days of
 * the position timestamp, not inferred service dates.
 */
@Service
@ConditionalOnRole(Role.API)
class CoverageReadService(
    private val avlFeeds: AvlFeedRepository,
    private val vehicleMatches: VehicleMatchRepository,
    private val trips: TripRepository,
    private val matchContextFactory: AvlMatchContextFactory,
) {
    fun coverage(
        feedCode: String,
        startDate: String,
        endDate: String,
        routeId: String?,
    ): AvlReportCoverage {
        val start = LocalDate.parse(startDate)
        val end = LocalDate.parse(endDate)
        require(!end.isBefore(start)) { "end date must not be before start date" }
        val feed = avlFeeds.findByCode(feedCode) ?: throw IllegalArgumentException("no avl feed '$feedCode'")
        val zone = matchContextFactory.open(feed)?.zone ?: ZoneId.systemDefault()

        val counts =
            vehicleMatches.countByDayAndTrip(
                feed.code,
                start.atStartOfDay(zone).toInstant(),
                end.plusDays(1).atStartOfDay(zone).toInstant(),
                zone,
            )
        val tripByRow: Map<Long, Trip> =
            counts
                .map { it.tripRowId }
                .distinct()
                .chunked(10_000)
                .flatMap { trips.findAllById(it) }
                .associateBy { it.id!! }
        // Rows whose trip no longer exists in any stored revision cannot be attributed to a route.
        val known = counts.filter { it.tripRowId in tripByRow }

        return AvlReportCoverage(
            timeZone = zone.id,
            days = days(known, tripByRow),
            routes = routes(known, tripByRow),
            trips = if (routeId == null) emptyList() else tripsOf(routeId, known, tripByRow),
        )
    }

    private fun days(
        counts: List<DayTripMatchCount>,
        tripByRow: Map<Long, Trip>,
    ) = counts
        .groupBy { it.day }
        .toSortedMap()
        .map { (day, rows) ->
            CoverageDay(
                date = day.toString(),
                matchCount = rows.sumOf { it.matchCount },
                tripCount = rows.map { tripByRow.getValue(it.tripRowId).tripId }.distinct().size,
            )
        }

    private fun routes(
        counts: List<DayTripMatchCount>,
        tripByRow: Map<Long, Trip>,
    ) = counts
        .groupBy { tripByRow.getValue(it.tripRowId).routeId }
        .toSortedMap()
        .map { (route, rows) ->
            CoverageRoute(
                routeId = route,
                matchCount = rows.sumOf { it.matchCount },
                tripCount = rows.map { tripByRow.getValue(it.tripRowId).tripId }.distinct().size,
            )
        }

    private fun tripsOf(
        routeId: String,
        counts: List<DayTripMatchCount>,
        tripByRow: Map<Long, Trip>,
    ) = counts
        .filter { tripByRow.getValue(it.tripRowId).routeId == routeId }
        .groupBy { tripByRow.getValue(it.tripRowId).tripId }
        .toSortedMap()
        .map { (tripId, rows) -> CoverageTrip(tripId = tripId, matchCount = rows.sumOf { it.matchCount }) }
}
