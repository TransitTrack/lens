package eu.transittrack.rider

import java.time.Clock
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

import org.springframework.stereotype.Service

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.avl.match.cache.CachedAgencyReader
import eu.transittrack.avl.match.cache.CachedServiceDateReader
import eu.transittrack.predict.generate.serviceSecToInstant
import eu.transittrack.rider.generated.model.RiderDayTimetable
import eu.transittrack.rider.generated.model.RiderTimetableLine

/** What the sign at a stop says for one day. */
@Service
@ConditionalOnRole(Role.API)
class DayTimetableService(
    private val timetable: RiderTimetable,
    private val services: CachedServiceDateReader,
    private val agencies: CachedAgencyReader,
    private val clock: Clock,
) {
    fun timetable(
        feed: RiderFeed,
        stopIds: List<String>,
        day: Int,
    ): RiderDayTimetable {
        val zone = agencies.timezoneOf(feed.revisionId) ?: ZoneId.systemDefault()
        val date = clock
            .instant()
            .atZone(zone)
            .toLocalDate()
            .plusDays(day.toLong())
        // Trips of the day before still run after midnight.
        val active = listOf(date.minusDays(1), date).associateWith { services.activeServiceIds(feed.revisionId, it) }
        val calls = timetable.calls(feed.revisionId, stopIds.distinct()).values.flatten()
        return RiderDayTimetable(date = date.toString(), lines = linesOn(date, calls, active, zone))
    }
}

/** The departures between midnight and midnight of [date], by line and destination, each with its times in order. */
fun linesOn(
    date: LocalDate,
    calls: List<TimetableCall>,
    activeServices: Map<LocalDate, Set<String>>,
    zone: ZoneId,
): List<RiderTimetableLine> =
    calls
        .filterNot { it.frequencyBased }
        .flatMap { call ->
            activeServices
                .filterValues { call.serviceId in it }
                .keys
                .mapNotNull { serviceDate -> call.timeSec?.let { serviceSecToInstant(serviceDate, it, zone).atZone(zone) } }
                .filter { it.toLocalDate() == date }
                .map { call to it }
        }.groupBy({ (call, _) -> Triple(call.routeId, call.directionId, call.headsign) }, { (_, at) -> at })
        .map { (line, times) ->
            val (routeId, directionId, headsign) = line
            RiderTimetableLine(
                routeId = routeId,
                times = times.sorted().map(CLOCK::format).distinct(),
                directionId = directionId,
                headsign = headsign,
            )
        }.sortedWith(compareBy({ it.routeId }, { it.directionId }, { it.headsign }))

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")
