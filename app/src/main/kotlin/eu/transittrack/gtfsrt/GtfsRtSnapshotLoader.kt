package eu.transittrack.gtfsrt

import java.time.ZoneId

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Service

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.avl.match.cache.CachedAgencyReader
import eu.transittrack.avl.match.cache.CachedStopPathReader
import eu.transittrack.avl.match.cache.CachedTripReader
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.VehicleStateRepository
import eu.transittrack.gtfs.feed.GtfsFeedRepository
import eu.transittrack.gtfs.model.StopTimeRepository
import eu.transittrack.gtfs.model.Trip
import eu.transittrack.gtfs.revision.GtfsRevisionRepository
import eu.transittrack.gtfs.revision.RevisionService
import eu.transittrack.predict.model.VehiclePredictionRepository
import eu.transittrack.predict.read.inferDisplayServiceDate

/** Reads vehicle state, open predictions and the active revision's trips / stops for one AVL feed. */
@Service
@ConditionalOnRole(Role.API)
@ConditionalOnExpression("\${transittrack.avl.enabled:false} and \${transittrack.gtfs-rt.enabled:true}")
class GtfsRtSnapshotLoader(
    private val avlFeeds: AvlFeedRepository,
    private val gtfsFeeds: GtfsFeedRepository,
    private val revisions: GtfsRevisionRepository,
    private val revisionService: RevisionService,
    private val vehicleStates: VehicleStateRepository,
    private val predictions: VehiclePredictionRepository,
    private val trips: CachedTripReader,
    private val stopPaths: CachedStopPathReader,
    private val stopTimes: StopTimeRepository,
    private val agencies: CachedAgencyReader,
) : GtfsRtSnapshotSource {
    override fun load(feedCode: String): GtfsRtSnapshot {
        val avlFeed = avlFeeds.findByCode(feedCode)?.takeIf { it.enabled }
            ?: throw GtfsRtFeedNotFoundException("No enabled AVL feed '$feedCode'")
        val gtfsFeed = gtfsFeeds.findByCode(avlFeed.gtfsFeedCode)
            ?: throw GtfsRtFeedNotFoundException("AVL feed '$feedCode' has no GTFS feed '${avlFeed.gtfsFeedCode}'")
        val gtfsFeedId = gtfsFeed.id!!
        val revisionId =
            checkPublishable(feedCode, revisionService.activeRevisionId(gtfsFeedId), revisions.findByFeedNewestFirst(gtfsFeedId))
        val zone = agencies.timezoneOf(revisionId) ?: ZoneId.systemDefault()

        val states = vehicleStates.findByFeedCode(feedCode)
        val preds = predictions.openPredictions(feedCode, avlFeed.predictionAlgorithms.first()).filter { it.sourceReportTs != null }

        // CachedTripReader.byRowId does not filter by revision: keep only trips of the guarded revision.
        val keptTrips: Map<Long, Trip> =
            (states.mapNotNull { it.tripRowId } + preds.map { it.tripRowId })
                .distinct()
                .mapNotNull { id -> trips.byRowId(revisionId, id)?.takeIf { it.revisionId == revisionId }?.let { id to it } }
                .toMap()

        val timesByTrip = if (keptTrips.isEmpty()) {
            emptyMap()
        } else {
            stopTimes.findByTripIds(revisionId, keptTrips.values.map { it.tripId }.distinct()).groupBy { it.tripId }
        }
        val stops =
            keptTrips.mapValues { (_, trip) ->
                val paths = stopPaths.orderedByPattern(revisionId, trip.tripPatternId!!)
                val times = timesByTrip[trip.tripId].orEmpty()
                val seqs = stopSequencesByStopPath(
                    paths.map { it.stopPathIndex to it.stopId },
                    times.mapNotNull { st -> st.stopId?.let { st.stopSequence to it } },
                )
                paths.associate { it.stopPathIndex to RtStop(it.stopPathIndex, it.stopId, seqs[it.stopPathIndex]) }
            }

        val rtPredictions =
            preds.mapNotNull { p ->
                val trip = keptTrips[p.tripRowId] ?: return@mapNotNull null
                val sourceReportTs = p.sourceReportTs!!
                RtPrediction(
                    vehicleId = p.vehicleId,
                    tripRowId = p.tripRowId,
                    stopPathIndex = p.stopPathIndex,
                    serviceDate = p.serviceDate ?: inferDisplayServiceDate(sourceReportTs, zone, trip.startTimeSec),
                    predictedArrival = p.predictedArrivalTs,
                    predictedDeparture = p.predictedDepartureTs,
                    confidenceSec = p.confidenceSec,
                    sourceReportTs = sourceReportTs,
                )
            }
        val predictionDates = rtPredictions.associate { (it.vehicleId to it.tripRowId) to it.serviceDate }

        val vehicles =
            states.map { s ->
                val trip = s.tripRowId?.let { keptTrips[it] }
                val serviceDate =
                    s.tripRowId?.let { predictionDates[s.vehicleId to it] }
                        ?: trip?.let { inferDisplayServiceDate(s.reportTs, zone, it.startTimeSec) }
                RtVehicle(
                    vehicleId = s.vehicleId,
                    label = s.vehicleLabel,
                    reportTs = s.reportTs,
                    lat = s.lat,
                    lon = s.lon,
                    bearing = s.bearing,
                    speedMps = s.speedMps,
                    occupancyStatus = s.occupancyStatus,
                    matched = s.matched,
                    stale = s.stale,
                    tripRowId = s.tripRowId,
                    stopPathIndex = s.stopPathIndex,
                    serviceDate = serviceDate,
                )
            }

        return GtfsRtSnapshot(
            trips = keptTrips.mapValues { (id, t) -> RtTrip(id, t.tripId, t.routeId, t.directionId, t.frequencyBased == true) },
            stops = stops,
            vehicles = vehicles,
            predictions = rtPredictions,
        )
    }
}
