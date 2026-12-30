package eu.transittrack.rider

import java.time.Clock
import java.time.ZoneId

import org.springframework.stereotype.Service

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.avl.match.cache.CachedAgencyReader
import eu.transittrack.avl.match.cache.CachedServiceDateReader
import eu.transittrack.rider.generated.model.RiderDeparture
import eu.transittrack.rider.generated.model.RiderDepartures

/** The next departures from the platforms a rider looks at. */
@Service
@ConditionalOnRole(Role.API)
class DepartureService(
    private val timetable: RiderTimetable,
    private val live: RiderLiveSnapshots,
    private val services: CachedServiceDateReader,
    private val agencies: CachedAgencyReader,
    private val clock: Clock,
) {
    fun departures(
        feed: RiderFeed,
        stopIds: List<String>,
        routeId: String? = null,
    ): RiderDepartures {
        val asked = stopIds.distinct()
        val calls = timetable.calls(feed.revisionId, asked)
        val now = clock.instant()
        val zone = agencies.timezoneOf(feed.revisionId) ?: ZoneId.systemDefault()
        val today = now.atZone(zone).toLocalDate()
        // Yesterday's service still runs after midnight, and tomorrow's is within a day.
        val active = listOf(today.minusDays(1), today, today.plusDays(1)).associateWith { services.activeServiceIds(feed.revisionId, it) }
        val wanted = calls.values.flatten().filter { routeId == null || it.routeId == routeId }
        val state = live.of(feed.code, feed.revisionId)
        return RiderDepartures(
            serverTime = now.toString(),
            departures =
                mergeDepartures(wanted, state.snapshot, active, zone, now, state.margins).map {
                    RiderDeparture(
                        stopId = it.call.stopId,
                        routeId = it.call.routeId,
                        tripId = it.call.tripId,
                        expectedAt = it.expectedAt.toString(),
                        live = it.live,
                        marginSec = it.marginSec,
                        directionId = it.call.directionId,
                        headsign = it.call.headsign,
                        scheduledAt = it.scheduledAt?.toString(),
                        reportedAt = it.reportedAt?.toString(),
                    )
                },
            unknownStopIds = asked.filter { it !in calls },
        )
    }
}
