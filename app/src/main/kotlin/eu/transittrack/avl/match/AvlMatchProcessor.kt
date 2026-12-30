package eu.transittrack.avl.match

import java.time.Duration
import java.time.Instant

import net.javacrumbs.shedlock.spring.annotation.SchedulerLock
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

import eu.transittrack.ConditionalOnRole
import eu.transittrack.Role
import eu.transittrack.avl.AvlProperties
import eu.transittrack.avl.ingest.AvlWriter
import eu.transittrack.avl.ingest.VehicleStateUpsert
import eu.transittrack.avl.model.AvlFeed
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.AvlReportRow
import eu.transittrack.avl.model.AvlReportRowRepository
import eu.transittrack.avl.model.MatchStatus
import eu.transittrack.avl.model.VehicleMatch
import eu.transittrack.avl.model.VehicleStateRepository
import eu.transittrack.geo.Edge
import eu.transittrack.geo.Point
import eu.transittrack.predict.model.AvlStopCrossingRepository
import eu.transittrack.util.concurrency.FeedLockCoordinator
import eu.transittrack.util.concurrency.FeedReconciler
import eu.transittrack.util.observability.TransitTrackMetrics

/**
 * Claims PENDING `avl_report` rows for one feed at a time, dispatches each to the [VehicleMatcher] for
 * its feed's assignment mode, and accumulates the outcome (a `vehicle_match` row plus a `vehicle_state`
 * upsert on success; a stale `vehicle_state` upsert on failure). Outcomes for a feed are flushed as a
 * single batch once all of its claimed reports are processed, followed by a summary log line.
 *
 * The task lifecycle (one `scheduleWithFixedDelay` task per enabled feed, reconciled every 30s, so a
 * slow or high-volume feed can never delay or starve another feed's claim/processing turn) lives in
 * [FeedReconciler]. [processBatch] stays as a synchronous, deterministic entry point driving every
 * enabled feed once — used by tests and manual/ops triggers; it does not touch the scheduler.
 */
@Component
@ConditionalOnProperty("transittrack.avl.enabled", havingValue = "true")
@ConditionalOnRole(Role.FEED_PROCESSOR)
class AvlMatchProcessor(
    private val reports: AvlReportRowRepository,
    feeds: AvlFeedRepository,
    private val vehicleStates: VehicleStateRepository,
    private val crossings: AvlStopCrossingRepository,
    private val contextFactory: AvlMatchContextFactory,
    matchers: List<VehicleMatcher>,
    private val writer: AvlWriter,
    private val metrics: TransitTrackMetrics,
    props: AvlProperties,
    @Qualifier("avlFeedLockCoordinator") feedLocks: FeedLockCoordinator,
    @Value("\${spring.threads.virtual.enabled:false}") useVirtualThreads: Boolean,
) : FeedReconciler(feeds, feedLocks, "avl-match-", useVirtualThreads) {
    private companion object {
        /** Scheduled time allowed between a trip's next-to-last stop and its end. */
        const val LAST_LEG_SEC = 1_800L
    }

    private val cfg = props.match
    private val matchers: Map<AvlAssignmentMode, VehicleMatcher> = matchers.associateBy { it.mode }

    override fun intervalFor(feed: AvlFeed): Duration = Duration.ofMillis(cfg.matchIntervalMs)

    override fun isEligible(feed: AvlFeed): Boolean = contextFactory.hasActiveRevision(feed)

    override fun run(feedCode: String) {
        runCatching { processFeed(feedCode) }
            .onFailure { log.warn("avl match for feed '{}' failed", feedCode, it) }
    }

    @Scheduled(fixedDelay = 60_000)
    // See AvlPoller.reconcile for why lockAtLeastFor is ~zero rather than a nonzero minimum.
    @SchedulerLock(name = "avl-match-processor-reconcile-lock", lockAtMostFor = "PT30M", lockAtLeastFor = "PT0S")
    override fun reconcile() = reconcileTasks()

    /**
     * Processes every currently-enabled feed once, synchronously, and returns the total number of
     * reports processed. Used by tests and manual/ops triggers; the scheduled path drives each feed
     * independently via [processFeed] instead.
     */
    fun processBatch(): Int =
        feeds
            .findAllEnabled()
            .sumOf { processFeed(it.code) }

    /**
     * Claims and processes one feed's own PENDING batch. Returns the number of reports processed.
     *
     * On inferring feeds, vehicles are matched one after another against a shared [TripClaims] map,
     * seeded from `vehicle_state` and updated after every report, so an inferred trip is held by at
     * most one vehicle. The map also carries the trips already served to their end ([tripEnds]), which
     * are not given to another vehicle. In a batch spanning several polls a vehicle can see another vehicle's newer
     * state; `match.claimMaxAgeSec` bounds how far apart those reports can be. A trusted descriptor is
     * the feed's word, so TRUST_DESCRIPTOR feeds keep no claims.
     *
     * The batch is ordered by `vehicleId, ts`, so while a backlog exceeds one batch each vehicle is
     * processed through its whole backlog before the next one. Claims then rarely overlap in time,
     * and matching falls back to the behaviour without claims, plus the plausibility bounds
     * (`match.maxEarlySec`, `match.maxLateSec`).
     */
    private fun processFeed(feedCode: String): Int {
        val startedAt = Instant.now()
        val feed = feeds.findByCode(feedCode) ?: return 0

        log.info("processing matches for feed '{}'", feed.code)

        fun finish(
            processed: Int,
            reason: String? = null,
        ): Int {
            log.info("finished processing matches for feed '{}' result {}, reason: {}", feed.code, processed, reason)
            metrics.avlMatchBatch(feed.code, TransitTrackMetrics.Outcome.SUCCESS, Duration.between(startedAt, Instant.now()), processed)
            return processed
        }

        val batch = reports.findClaimBatch(feed.code, cfg.claimBatchSize)
        if (batch.isEmpty()) return finish(0, "no batch found")
        val ctx = contextFactory.open(feed) ?: return finish(0, "failed to open context") // leave rows PENDING when no active revision
        val matcher = matchers[feed.assignmentMode] ?: return finish(0, "no matchers found for assignment mode")

        val vehiclesForFeed = batch.groupBy { it.vehicleId }
        val vehiclesPreviousStates = vehicleStates.findByFeedCode(feed.code).associateBy { it.vehicleId }
        val claims =
            when (feed.assignmentMode) {
                AvlAssignmentMode.FULL_INFERENCE, AvlAssignmentMode.DESCRIPTOR_THEN_INFER -> {
                    TripClaims.of(vehiclesPreviousStates.values, cfg.claimMaxAgeSec, tripEnds(feed.code, batch))
                }

                AvlAssignmentMode.TRUST_DESCRIPTOR -> {
                    TripClaims.NONE
                }
            }
        val stats = BatchProcessingStats(feed)
        var processed = 0

        for ((vehicleId, vehicleReports) in vehiclesForFeed) {
            val prev = vehiclesPreviousStates[vehicleId]
            // Advanced after every report, so a multi-report batch matches each report against its
            // immediate predecessor's outcome (sequential constraint, block advance, failure count),
            // not against the state from before the whole batch.
            var prevState: VehicleStateView? = prev
            var prevPoint = prev?.point
            var cursorTs = prev?.reportTs

            // oldest-first so the sequential constraint sees a vehicle's reports in order
            vehicleReports
                .sortedBy { it.ts }
                .forEach { report ->
                    // Many GTFS-RT feeds omit bearing/speed; derive them from the vehicle's last
                    // known position when the feed itself doesn't report them. The cursor walks the
                    // batch's own reports (not just `prev`) so a multi-report batch derives each
                    // report's kinematics from its immediate predecessor, not a stale starting point.
                    report.fillMissingKinematics(prevPoint, cursorTs)
                    prevPoint = report.point
                    cursorTs = report.ts

                    val match = matcher.match(report, prevState, ctx, claims)

                    log.debug(
                        "avl outcome feed={} mode={} vehicle={} report={} at={} previous={} outcome={} trip_row={} score={}",
                        feed.code, feed.assignmentMode, report.vehicleId, report.id, report.ts, prevState?.tripRowId,
                        match.javaClass.simpleName, (match as? MatchOutcome.Matched)?.tripRowId,
                        (match as? MatchOutcome.Matched)?.score,
                    )

                    prevState = stats.accumulate(report, match, prevState, ctx, claims)
                    // A skipped report leaves the state as it was: re-recording it could reclaim a trip taken over since.
                    if (match != MatchOutcome.Skipped) prevState?.let(claims::record)

                    metrics.avlReportMatched(
                        feed.code,
                        feed.assignmentMode.name.lowercase(),
                        when (match) {
                            is MatchOutcome.Matched -> TransitTrackMetrics.MatchMetricOutcome.MATCHED
                            MatchOutcome.Failed -> TransitTrackMetrics.MatchMetricOutcome.FAILED
                            MatchOutcome.Skipped -> TransitTrackMetrics.MatchMetricOutcome.SKIPPED
                        },
                        Duration.between(report.createdAt, Instant.now()),
                        deviationM = (match as? MatchOutcome.Matched)?.deviationM,
                        score = (match as? MatchOutcome.Matched)?.score,
                    )
                    processed++
                }
        }

        stats.flush()
        return finish(processed)
    }

    /**
     * The trips vehicles of the feed have served to their end, by trip, going back far enough from the
     * oldest report of [batch] to cover every trip that can still be a candidate for it. They come from
     * the stop passes the prediction pipeline records, so they survive a restart, but lag matching by
     * one prediction cycle; until then the finishing vehicle's own claim protects the trip, unless it
     * has already moved on to its next one. Without the prediction pipeline there are none.
     */
    private fun tripEnds(
        feedCode: String,
        batch: List<AvlReportRow>,
    ): Map<Long, List<TripEnd>> {
        val lookbackSec = cfg.maxEarlySec + cfg.candidateTimeSlackSec + LAST_LEG_SEC
        return crossings
            .findTripEnds(feedCode, batch.minOf { it.ts }.minusSeconds(lookbackSec), batch.maxOf { it.ts })
            .groupBy({ it.tripRowId }, { TripEnd(it.vehicleId, it.stopPathIndex, it.observedAt) })
    }

    /** Accumulates one feed's persistence side effects so they can be flushed as a single batch. */
    private inner class BatchProcessingStats(
        val feed: AvlFeed,
    ) {
        val matches = mutableListOf<VehicleMatch>()
        val stateUpserts = mutableListOf<VehicleStateUpsert>()
        val matchedIds = mutableListOf<Long>()
        val unmatchedIds = mutableListOf<Long>()
        val skippedIds = mutableListOf<Long>()

        /** Returns the vehicle's state after this report, for matching its next report. */
        fun accumulate(
            report: AvlReportRow,
            outcome: MatchOutcome,
            prev: VehicleStateView?,
            ctx: AvlMatchContext,
            claims: TripClaims,
        ): VehicleStateView? {
            val now = Instant.now()
            when (outcome) {
                is MatchOutcome.Matched -> {
                    matches.add(
                        VehicleMatch(
                            avlReportId = report.id!!,
                            feedCode = feed.code,
                            vehicleId = report.vehicleId,
                            ts = report.ts,
                            revisionId = outcome.revisionId,
                            tripRowId = outcome.tripRowId,
                            blockPk = outcome.blockPk,
                            tripPatternId = outcome.tripPatternId,
                            stopPathIndex = outcome.stopPathIndex,
                            distanceAlongTripM = outcome.distanceAlongTripM,
                            deviationM = outcome.deviationM,
                            scheduleAdherenceSec = outcome.scheduleAdherenceSec,
                            snappedLat = outcome.snapped.lat,
                            snappedLon = outcome.snapped.lon,
                            heading = outcome.heading,
                            score = outcome.score,
                            createdAt = now,
                        ),
                    )
                    stateUpserts.add(
                        VehicleStateUpsert(
                            feedCode = feed.code,
                            vehicleId = report.vehicleId,
                            vehicleLabel = report.vehicleLabel,
                            reportTs = report.ts,
                            lat = report.lat,
                            lon = report.lon,
                            bearing = report.bearing,
                            speedMps = report.speedMps,
                            occupancyStatus = report.occupancyStatus,
                            matched = true,
                            stale = false,
                            consecutiveFailures = 0,
                            revisionId = outcome.revisionId,
                            tripRowId = outcome.tripRowId,
                            blockPk = outcome.blockPk,
                            tripPatternId = outcome.tripPatternId,
                            stopPathIndex = outcome.stopPathIndex,
                            distanceAlongTripM = outcome.distanceAlongTripM,
                            scheduleAdherenceSec = outcome.scheduleAdherenceSec,
                            snappedLat = outcome.snapped.lat,
                            snappedLon = outcome.snapped.lon,
                            updatedAt = now,
                        ),
                    )
                    matchedIds.add(report.id!!)
                }

                MatchOutcome.Failed -> {
                    val failures = (prev?.consecutiveFailures ?: 0) + 1
                    val cleared = failures >= cfg.unmatchAfterFailures || takenOver(report, prev, ctx, claims)
                    stateUpserts.add(
                        VehicleStateUpsert(
                            feedCode = feed.code,
                            vehicleId = report.vehicleId,
                            vehicleLabel = report.vehicleLabel,
                            reportTs = report.ts,
                            lat = report.lat,
                            lon = report.lon,
                            bearing = report.bearing,
                            speedMps = report.speedMps,
                            occupancyStatus = report.occupancyStatus,
                            matched = false,
                            stale = true,
                            consecutiveFailures = failures,
                            revisionId = if (cleared) null else prev?.revisionId,
                            tripRowId = if (cleared) null else prev?.tripRowId,
                            blockPk = if (cleared) null else prev?.blockPk,
                            tripPatternId = if (cleared) null else prev?.tripPatternId,
                            stopPathIndex = if (cleared) null else prev?.stopPathIndex,
                            distanceAlongTripM = if (cleared) null else prev?.distanceAlongTripM,
                            scheduleAdherenceSec = if (cleared) null else prev?.scheduleAdherenceSec,
                            snappedLat = if (cleared) null else prev?.snappedLat,
                            snappedLon = if (cleared) null else prev?.snappedLon,
                            updatedAt = now,
                        ),
                    )

                    unmatchedIds.add(report.id!!)
                }

                MatchOutcome.Skipped -> {
                    skippedIds.add(report.id!!)
                    return prev
                }
            }
            return stateUpserts.last()
        }

        /**
         * Whether another vehicle has since taken over [prev]'s trip, so a failed report drops it at
         * once instead of keeping it stale. Which feeds hold trips at all is decided where [claims]
         * are built (TRUST_DESCRIPTOR feeds get [TripClaims.NONE], so never drop here). Only scheduled
         * trips: the matcher never holds frequency-based or unscheduled trips against another vehicle,
         * so vehicles may share them. A trip the report's own descriptor names is the feed's word and
         * may be legitimately shared, so it is kept. A trip that can't be found is not dropped.
         */
        private fun takenOver(
            report: AvlReportRow,
            prev: VehicleStateView?,
            ctx: AvlMatchContext,
            claims: TripClaims,
        ): Boolean {
            val tripRowId = prev?.tripRowId ?: return false
            if (claims.holderOf(tripRowId, report.vehicleId, report.ts) == null) return false
            val trip = ctx.trip(tripRowId) ?: return false
            if (trip.frequencyBased == true || trip.noSchedule == true) return false
            val descTripRowId = report.descTripId?.let { ctx.tripByGtfsId(it) }?.id
            return descTripRowId != tripRowId
        }

        fun flush() {
            writer.insertMatches(matches)
            writer.upsertStates(stateUpserts)
            val at = Instant.now()

            if (matchedIds.isNotEmpty()) {
                reports.markMatchedBatch(matchedIds, MatchStatus.MATCHED, at)
            }

            if (unmatchedIds.isNotEmpty()) {
                reports.markMatchedBatch(unmatchedIds, MatchStatus.UNMATCHED, at)
            }

            if (skippedIds.isNotEmpty()) {
                reports.markMatchedBatch(skippedIds, MatchStatus.SKIPPED, at)
            }

            log.info(
                "avl match feed={} ✅ matched={} ⚠️ skipped={} ‼️ rejected={}",
                feed.code,
                matchedIds.size,
                skippedIds.size,
                unmatchedIds.size,
            )
        }
    }
}

/**
 * Fills [AvlReportRow.bearing]/[AvlReportRow.speedMps] from the vehicle's last known position when
 * the feed itself didn't report them, instead of leaving the matcher/vehicle-state without a heading
 * or speed signal. `prevTs`/`ts` equal or out of order (e.g. a duplicate/backdated report) is left
 * alone rather than dividing by a non-positive elapsed time.
 */
private fun AvlReportRow.fillMissingKinematics(
    prevPoint: Point?,
    prevTs: Instant?,
) {
    if (prevPoint == null || prevTs == null) return
    val elapsedSec = Duration.between(prevTs, ts).seconds
    if (elapsedSec <= 0) return

    val edge = Edge(prevPoint, point)
    if (bearing == null) bearing = edge.heading()
    if (speedMps == null) speedMps = edge.length / elapsedSec
}
