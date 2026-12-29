package eu.transittrack.rider

import com.github.benmanes.caffeine.cache.Caffeine
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.gtfs.model.RouteRepository
import eu.transittrack.gtfs.model.StopRepository
import eu.transittrack.gtfs.revision.RevisionDerivedRowsChangedEvent
import eu.transittrack.schedule.model.ScheduleTimeRepository
import eu.transittrack.schedule.model.StopCallRow

/** The timetable at a platform, kept in memory: it changes only with the revision. */
@Component
@ConditionalOnRole(Role.API)
class RiderTimetable(
    private val stops: StopRepository,
    private val routes: RouteRepository,
    private val scheduleTimes: ScheduleTimeRepository,
) {
    private data class Key(
        val revisionId: Long,
        val stopId: String,
    )

    private val callsAt = Caffeine.newBuilder().maximumSize(5_000).build<Key, List<TimetableCall>>()

    /** Calls by stop id. A stop that isn't in the timetable has no key; one nothing departs from has no calls. */
    fun calls(
        revisionId: Long,
        stopIds: Collection<String>,
    ): Map<String, List<TimetableCall>> =
        callsAt
            .getAll(stopIds.map { Key(revisionId, it) }) { missing -> load(revisionId, missing.map { it.stopId }) }
            .mapKeys { (key, _) -> key.stopId }

    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    fun onRevisionDerivedRowsChanged(
        @Suppress("unused") event: RevisionDerivedRowsChangedEvent,
    ) = callsAt.invalidateAll()

    private fun load(
        revisionId: Long,
        stopIds: List<String>,
    ): Map<Key, List<TimetableCall>> {
        val known = stops.findByStopIds(revisionId, stopIds).map { it.stopId }
        if (known.isEmpty()) return emptyMap()
        val rows = scheduleTimes.findCallsAtStops(revisionId, known).filter(::canBoard)
        val hidden =
            routes
                .findByRouteIds(revisionId, rows.map { it.routeId }.toSet())
                .filter { it.hidden }
                .map { it.routeId }
                .toSet()
        val byStop = rows.filter { it.routeId !in hidden }.groupBy { it.stopId }
        return known.associate { stopId -> Key(revisionId, stopId) to byStop[stopId].orEmpty().map(::call) }
    }

    private fun canBoard(row: StopCallRow) = row.stopPathIndex < row.patternStopCount - 1 && row.pickupType != NO_PICKUP

    private fun call(row: StopCallRow) =
        TimetableCall(
            stopId = row.stopId,
            tripRowId = row.tripRowId,
            tripId = row.tripId,
            patternId = row.patternId,
            stopPathIndex = row.stopPathIndex,
            serviceId = row.serviceId,
            tripStartSec = row.tripStartSec,
            arrivalSec = row.arrivalSec,
            departureSec = row.departureSec,
            routeId = row.routeId,
            directionId = row.directionId,
            headsign = row.headsign,
            frequencyBased = row.frequencyBased,
        )

    private companion object {
        /** GTFS `pickup_type`. */
        const val NO_PICKUP = 1
    }
}
