package eu.transittrack.rider

import java.time.Clock

import com.github.benmanes.caffeine.cache.Caffeine
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.avl.model.AvlFeed
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.VehicleStateRepository
import eu.transittrack.predict.PredictProperties
import eu.transittrack.predict.model.AvlStopCrossingRepository
import eu.transittrack.predict.model.VehiclePredictionRepository

/** The live state of an agency and how far its predictions can be trusted. */
data class RiderLive(
    val snapshot: LiveSnapshot,
    val margins: MarginTable,
)

/** One read of an agency's live state serves every rider for a few seconds, whatever stops they ask about. */
@Component
@ConditionalOnRole(Role.API)
class RiderLiveSnapshots(
    private val avlFeeds: AvlFeedRepository,
    private val predictions: VehiclePredictionRepository,
    private val vehicles: VehicleStateRepository,
    private val crossings: AvlStopCrossingRepository,
    private val margins: RiderMargins,
    private val predict: PredictProperties,
    private val clock: Clock,
    props: RiderProperties,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    private val snapshots =
        Caffeine
            .newBuilder()
            .expireAfterWrite(props.liveCacheTtl)
            .build<Pair<String, Long>, RiderLive> { (feedCode, revisionId) -> load(feedCode, revisionId) }

    /** Never fails: without live data riders still get the timetable. */
    fun of(
        feedCode: String,
        revisionId: Long,
    ): RiderLive =
        try {
            snapshots.get(feedCode to revisionId)
        } catch (ex: RuntimeException) {
            log.warn("Reading live data of '{}' failed, answering with the timetable", feedCode, ex)
            NOTHING_LIVE
        }

    /** Live feeds have codes of their own; an agency may have none or several. */
    private fun load(
        feedCode: String,
        revisionId: Long,
    ): RiderLive {
        val feeds = avlFeeds.findByGtfsFeedCode(feedCode).sortedBy { it.code }
        val first = feeds.firstOrNull() ?: return NOTHING_LIVE
        val parts = feeds.map { load(it, revisionId) }
        return RiderLive(
            LiveSnapshot(
                predictions = parts.flatMap { it.predictions },
                positions = parts.fold(emptyMap()) { all, part -> all + part.positions },
                passes = parts.fold(emptySet()) { all, part -> all + part.passes },
            ),
            first.predictionAlgorithms.firstOrNull()?.let { margins.of(first.code, it) } ?: NOTHING_LIVE.margins,
        )
    }

    private fun load(
        feed: AvlFeed,
        revisionId: Long,
    ): LiveSnapshot {
        val now = clock.instant()

        // Vehicle ids are unique only within a live feed.
        fun key(vehicleId: String) = "${feed.code}/$vehicleId"
        return LiveSnapshot(
            predictions =
                feed.predictionAlgorithms.firstOrNull()?.let { predictions.openPredictions(feed.code, it) }.orEmpty().mapNotNull {
                    val reportedAt = it.sourceReportTs ?: it.computedAt
                    if (!predict.run.isFreshSource(reportedAt, now)) return@mapNotNull null
                    LivePrediction(
                        vehicleId = key(it.vehicleId),
                        tripRowId = it.tripRowId,
                        stopPathIndex = it.stopPathIndex,
                        serviceDate = it.serviceDate,
                        arrival = it.predictedArrivalTs,
                        departure = it.predictedDepartureTs,
                        reportedAt = reportedAt,
                    )
                },
            positions =
                vehicles
                    .findByFeedCode(feed.code)
                    .filter { it.matched && !it.stale && it.revisionId == revisionId && predict.run.isFreshSource(it.reportTs, now) }
                    .mapNotNull { state -> state.tripRowId?.let { key(state.vehicleId) to TripPosition(it, state.stopPathIndex) } }
                    .toMap(),
            passes = crossings.findPassesSince(feed.code, revisionId, now - PASSED_WITHIN),
        )
    }

    private companion object {
        val NOTHING_LIVE = RiderLive(LiveSnapshot.EMPTY, MarginTable(emptyList()))
    }
}
