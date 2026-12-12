package eu.transittrack.reports.read

import java.time.LocalDate
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs

import org.springframework.stereotype.Service

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.gtfs.model.RouteRepository
import eu.transittrack.gtfs.read.RevisionResolver
import eu.transittrack.reports.model.BlockAdherenceSummary
import eu.transittrack.reports.model.RouteAdherenceSummary
import eu.transittrack.reports.model.StopPassage
import eu.transittrack.reports.model.TripAdherenceSummary

/**
 * Read-only query layer for the Schedule Adherence reports feature, built on top of
 * [StopPassageDerivationService]'s on-demand per-stop-passage derivation. Exposes both raw
 * per-stop-passage detail ([routeAdherence]/[tripAdherence]/[stopAdherence]) and route/trip-level
 * summary aggregates ([allRoutesAdherence]/[allTripsAdherence]: mean adherence seconds + on-time
 * percentage).
 *
 * "On time" means `abs(adherenceSec) <= ON_TIME_THRESHOLD_SEC`, the single boundary used
 * everywhere in this service - matching the frontend's already-shipped `adherenceBadge` success
 * cutoff. [StopPassage.adherenceSec] is `null` for stops the AVL match history never actually
 * covers (see [StopPassage]'s KDoc); such rows are excluded from a summary's sample entirely,
 * never treated as a zero-adherence observation. A route or trip execution with zero non-null
 * samples produces no summary row at all, so summaries never divide by zero.
 */
@Service
@ConditionalOnRole(Role.API)
class AdherenceReadService(
    private val derivation: StopPassageDerivationService,
    private val routes: RouteRepository,
    private val avlFeeds: AvlFeedRepository,
    private val revisionResolver: RevisionResolver,
) {
    companion object {
        const val ON_TIME_THRESHOLD_SEC = 60
    }

    /**
     * Whole-feed derivations under way, by feed and dates. The reports page asks for route, trip and
     * block summaries at once, and each needs the same whole-feed derivation: a request that finds one
     * under way waits for it instead of deriving again. Nothing is kept once it finishes.
     */
    private val inFlight = ConcurrentHashMap<Triple<String, LocalDate, LocalDate>, CompletableFuture<List<StopPassage>>>()

    private fun deriveWholeFeed(
        feedCode: String,
        start: LocalDate,
        end: LocalDate,
    ): List<StopPassage> {
        val key = Triple(feedCode, start, end)
        val mine = CompletableFuture<List<StopPassage>>()
        val running = inFlight.putIfAbsent(key, mine)
        if (running != null) {
            try {
                return running.join()
            } catch (ex: CompletionException) {
                throw ex.cause ?: ex
            }
        }
        try {
            return derivation.derive(feedCode, start, end).also(mine::complete)
        } catch (ex: Throwable) {
            mine.completeExceptionally(ex)
            throw ex
        } finally {
            inFlight.remove(key, mine)
        }
    }

    fun routeAdherence(
        feedCode: String,
        routeId: String,
        startDate: String,
        endDate: String,
    ): List<StopPassage> {
        val (start, end) = parseRange(startDate, endDate)
        return derivation.derive(feedCode, start, end, routeId = routeId)
    }

    fun tripAdherence(
        feedCode: String,
        tripId: String,
        startDate: String,
        endDate: String,
    ): List<StopPassage> {
        val (start, end) = parseRange(startDate, endDate)
        return derivation.derive(feedCode, start, end, tripId = tripId)
    }

    fun stopAdherence(
        feedCode: String,
        stopId: String,
        startDate: String,
        endDate: String,
    ): List<StopPassage> {
        val (start, end) = parseRange(startDate, endDate)
        // StopPassageDerivationService.derive has no stop-id filter of its own, so derive across
        // the whole feed/window and filter down to the requested stop here.
        return deriveWholeFeed(feedCode, start, end).filter { it.stopId == stopId }
    }

    fun allRoutesAdherence(
        feedCode: String,
        startDate: String,
        endDate: String,
    ): List<RouteAdherenceSummary> {
        val (start, end) = parseRange(startDate, endDate)
        val revisionId = resolveRevisionId(feedCode)

        return deriveWholeFeed(feedCode, start, end)
            .groupBy { it.routeId }
            .mapNotNull { (routeId, passages) -> summarizeRoute(routeId, passages, revisionId) }
            .sortedBy { it.routeId }
    }

    fun allTripsAdherence(
        feedCode: String,
        routeId: String?,
        startDate: String,
        endDate: String,
        blockId: String? = null,
    ): List<TripAdherenceSummary> {
        val (start, end) = parseRange(startDate, endDate)
        val passages = if (routeId ==
            null
        ) {
            deriveWholeFeed(feedCode, start, end)
        } else {
            derivation.derive(feedCode, start, end, routeId = routeId)
        }
        return passages
            .filter { blockId == null || it.blockId == blockId }
            .groupBy { it.tripId to it.serviceDate }
            .mapNotNull { (key, passages) -> summarizeTrip(key.first, key.second, passages) }
            .sortedWith(compareBy({ it.tripId }, { it.serviceDate }))
    }

    /** One summary per block that has at least one adherence sample; passages without a block are skipped. */
    fun allBlocksAdherence(
        feedCode: String,
        routeId: String?,
        startDate: String,
        endDate: String,
    ): List<BlockAdherenceSummary> {
        val (start, end) = parseRange(startDate, endDate)
        return deriveWholeFeed(feedCode, start, end)
            .filter { it.blockId != null }
            .groupBy { it.blockId!! }
            .filterValues { passages -> routeId == null || passages.any { it.routeId == routeId } }
            .mapNotNull { (blockId, passages) -> summarizeBlock(blockId, passages) }
            .sortedBy { it.blockId }
    }

    private fun summarizeBlock(
        blockId: String,
        passages: List<StopPassage>,
    ): BlockAdherenceSummary? {
        val sampled = passages.filter { it.adherenceSec != null }
        if (sampled.isEmpty()) return null
        val samples = sampled.mapNotNull { it.adherenceSec }
        return BlockAdherenceSummary(
            blockId = blockId,
            routeIds = sampled.map { it.routeId }.distinct().sorted(),
            tripCount = sampled.map { it.tripId to it.serviceDate }.distinct().size,
            sampleCount = samples.size,
            meanAdherenceSec = samples.average(),
            onTimePct = onTimePct(samples),
        )
    }

    private fun resolveRevisionId(feedCode: String): Long {
        val feed = avlFeeds.findByCode(feedCode) ?: throw IllegalArgumentException("no avl feed '$feedCode'")
        return revisionResolver.resolve(feed.gtfsFeedCode, null)
    }

    private fun summarizeRoute(
        routeId: String,
        passages: List<StopPassage>,
        revisionId: Long,
    ): RouteAdherenceSummary? {
        val samples = passages.mapNotNull { it.adherenceSec }
        if (samples.isEmpty()) return null
        return RouteAdherenceSummary(
            routeId = routeId,
            routeShortName = routes.findByRouteId(revisionId, routeId)?.routeShortName,
            sampleCount = samples.size,
            meanAdherenceSec = samples.average(),
            onTimePct = onTimePct(samples),
        )
    }

    private fun summarizeTrip(
        tripId: String,
        serviceDate: LocalDate,
        passages: List<StopPassage>,
    ): TripAdherenceSummary? {
        val samples = passages.mapNotNull { it.adherenceSec }
        if (samples.isEmpty()) return null
        return TripAdherenceSummary(
            tripId = tripId,
            routeId = passages.first().routeId,
            serviceDate = serviceDate,
            sampleCount = samples.size,
            meanAdherenceSec = samples.average(),
            onTimePct = onTimePct(samples),
            blockId = passages.firstNotNullOfOrNull { it.blockId },
        )
    }

    private fun onTimePct(samples: List<Int>): Double = 100.0 * samples.count { abs(it) <= ON_TIME_THRESHOLD_SEC } / samples.size

    private fun parseRange(
        startDate: String,
        endDate: String,
    ): Pair<LocalDate, LocalDate> {
        val start = LocalDate.parse(startDate)
        val end = LocalDate.parse(endDate)
        require(!end.isBefore(start)) { "end date must not be before start date" }
        return start to end
    }
}
