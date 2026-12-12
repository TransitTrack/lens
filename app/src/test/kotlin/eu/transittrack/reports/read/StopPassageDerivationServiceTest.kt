package eu.transittrack.reports.read

import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.hasSize
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import assertk.assertions.startsWith
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.TestInstance
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.context.TestConfiguration
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Import
import org.springframework.context.annotation.Primary
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional

import eu.transittrack.avl.ingest.AvlFormat
import eu.transittrack.avl.ingest.AvlOccupancyStatus
import eu.transittrack.avl.match.AvlAssignmentMode
import eu.transittrack.avl.match.AvlMatchContextFactory
import eu.transittrack.avl.model.AvlFeed
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.AvlFeedSourceKind
import eu.transittrack.avl.model.AvlReportRow
import eu.transittrack.avl.model.AvlReportRowRepository
import eu.transittrack.avl.model.MatchStatus
import eu.transittrack.avl.model.VehicleMatch
import eu.transittrack.avl.model.VehicleMatchRepository
import eu.transittrack.gtfs.download.FeedDownloader
import eu.transittrack.gtfs.feed.FeedInput
import eu.transittrack.gtfs.feed.GtfsFeedRepository
import eu.transittrack.gtfs.feed.GtfsFeedService
import eu.transittrack.gtfs.ingest.IngestionService
import eu.transittrack.gtfs.model.Trip
import eu.transittrack.gtfs.model.TripRepository
import eu.transittrack.gtfs.revision.GtfsRevision
import eu.transittrack.gtfs.revision.GtfsRevisionRepository
import eu.transittrack.gtfs.revision.GtfsRevisionStatus
import eu.transittrack.gtfs.support.FixtureDownloader
import eu.transittrack.schedule.model.ScheduleTime
import eu.transittrack.schedule.model.ScheduleTimeRepository
import eu.transittrack.schedule.model.StopPath
import eu.transittrack.schedule.model.StopPathRepository
import eu.transittrack.schedule.model.TripPattern
import eu.transittrack.schedule.model.TripPatternRepository
import eu.transittrack.support.PostgresPerClassTest

/**
 * `schedule-sample` facts used here: trip T1 (route RA, service WK) has 4 scheduled stops
 * S1,S2,S3,S4 at stopPathIndex 0,1,2,3 (08:00/08:10/08:20/08:30 local). Each test below targets a
 * distinct service date so "one group per (tripRowId, serviceDate) trip execution" - the
 * derivation's grouping key - never accidentally merges two separate test scenarios together.
 *
 * **VehicleMatch.stopPathIndex semantics** (see [StopPassageDerivationService]'s KDoc for the full
 * derivation): a match whose reported `stopPathIndex == j` means the vehicle has *already arrived*
 * at stop `j - 1` and has *not yet* arrived at stop `j`. So "bus arrived at stop k" is represented
 * by a match with `stopPathIndex == k + 1`, never `stopPathIndex == k`.
 *
 * - [completeDate]: bus-1 runs T1 end to end, stopping at all 4 scheduled stops (so its 4 matches
 *   carry stopPathIndex 1,2,3,4 - one past each scheduled stop's own index 0,1,2,3).
 * - [partialDate]: bus-2 runs T1 but only ever reaches scheduled stop 1, sending several repeated
 *   pings (stopPathIndex 2, i.e. already past stop 1 and lingering, approaching stop 2) before going
 *   silent - scheduled stops 2 and 3 are never reached.
 * - [leadingStopDate]: bus-3's AVL coverage only starts once it's already arrived at scheduled stop
 *   1 (first match stopPathIndex 3, i.e. already past stop 2's predecessor) - scheduled stop 0 and 1
 *   must come back unreached (null), not inherit that first match.
 * - [crossDayQueryDate]/[crossDayServiceDate]: bus-4's ping ts falls inside the query window, but
 *   its inferred serviceDate ([crossDayServiceDate]) is the next day - its passages must not leak
 *   into a query for [crossDayQueryDate].
 * - [offByOneDate]: bus-5 regression test for the off-by-one bug itself - a ping that has merely
 *   left scheduled stop 0 (stopPathIndex 1, i.e. still approaching stop 1) must NOT be mistaken for
 *   the arrival at stop 1; only a later ping with stopPathIndex > 1 may be.
 * - [revisionDriftDate]: a trip matched under a non-active GTFS revision must still resolve its
 *   schedule/stop-path lookups against that trip's OWN revision, not the feed's current one.
 *
 * **One plausible vehicle per run**: a match is plausible when its trip is frequency-based or
 * unscheduled, or its adherence lies within `[-match.maxEarlySec, match.maxLateSec]` (defaults
 * 1200 / 3600). Each run `(trip, serviceDate)` keeps only its primary vehicle: most plausible
 * matches, then most distinct stopPathIndex values, then the smallest vehicleId.
 * - [oneVehicleDate]: bus-real (4 matches) and bus-stray (1 match) on the same run.
 * - [implausibleOnlyDate]: bus-x's only matches are 6862 s early.
 * - [implausiblePrimaryDate]: bus-real's first ping is 9000 s late, its later ones plausible.
 * - [tieDistinctDate]: bus-b and bus-a have 2 matches each, bus-b at more distinct stops.
 * - [tieVehicleIdDate]: bus-d and bus-c have 1 match each at the same stop.
 * - [countOverDistinctDate]: bus-many has more matches, bus-spread more distinct stops.
 * - [implausibleNotCountedDate]: bus-noisy has more matches, but only one of them plausible.
 * - [frequencyDate]: on frequency-based T5, bus-freq-a's matches are far off the clock schedule.
 * - [frequencyRunsDate]: two vehicles each run frequency-based T5 once; both runs are real.
 * - [inferredBlockDate]: bus-noblock runs T3, which has no GTFS `block_id`; derivation puts it in an
 *   inferred block, which its passages and the block summary must carry.
 * - [frequencyRestartDate]: bus-loop runs frequency-based T5 to its terminus at 08:10, then starts
 *   it again at 08:14: the second run's start must not wipe out the first run's arrival.
 */
@SpringBootTest(
    classes = [eu.transittrack.Application::class],
    properties = ["transittrack.avl.enabled=true"],
)
@Import(StopPassageDerivationServiceTest.Stub::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class StopPassageDerivationServiceTest(
    @Autowired val derivation: StopPassageDerivationService,
    @Autowired val feedService: GtfsFeedService,
    @Autowired val ingestion: IngestionService,
    @Autowired val factory: AvlMatchContextFactory,
    @Autowired val trips: TripRepository,
    @Autowired val feeds: AvlFeedRepository,
    @Autowired val reports: AvlReportRowRepository,
    @Autowired val vehicleMatches: VehicleMatchRepository,
    @Autowired val scheduleTimes: ScheduleTimeRepository,
    @Autowired val stopPaths: StopPathRepository,
    @Autowired val gtfsFeeds: GtfsFeedRepository,
    @Autowired val gtfsRevisions: GtfsRevisionRepository,
    @Autowired val tripPatterns: TripPatternRepository,
    @Autowired val adherence: AdherenceReadService,
) : PostgresPerClassTest() {
    @TestConfiguration(proxyBeanMethods = false)
    class Stub {
        @Bean
        @Primary
        fun dl(): FeedDownloader = FixtureDownloader("schedule-sample")
    }

    private var feedId = 0L
    private val completeDate: LocalDate = LocalDate.of(2026, 9, 7)
    private val partialDate: LocalDate = LocalDate.of(2026, 9, 8)
    private val emptyDate: LocalDate = LocalDate.of(2026, 9, 9)
    private val leadingStopDate: LocalDate = LocalDate.of(2026, 9, 10)
    private val crossDayQueryDate: LocalDate = LocalDate.of(2026, 9, 11)
    private val crossDayServiceDate: LocalDate = crossDayQueryDate.plusDays(1)
    private val offByOneDate: LocalDate = LocalDate.of(2026, 9, 12)
    private val revisionDriftDate: LocalDate = LocalDate.of(2026, 9, 13)
    private val terminalDate: LocalDate = LocalDate.of(2026, 9, 14)
    private val terminalShortDate: LocalDate = LocalDate.of(2026, 9, 15)
    private val oneVehicleDate: LocalDate = LocalDate.of(2026, 9, 16)
    private val implausibleOnlyDate: LocalDate = LocalDate.of(2026, 9, 17)
    private val implausiblePrimaryDate: LocalDate = LocalDate.of(2026, 9, 18)
    private val tieDistinctDate: LocalDate = LocalDate.of(2026, 9, 19)
    private val tieVehicleIdDate: LocalDate = LocalDate.of(2026, 9, 20)
    private val countOverDistinctDate: LocalDate = LocalDate.of(2026, 9, 21)
    private val implausibleNotCountedDate: LocalDate = LocalDate.of(2026, 9, 22)
    private val frequencyDate: LocalDate = LocalDate.of(2026, 9, 23)
    private val frequencyRunsDate: LocalDate = LocalDate.of(2026, 9, 24)
    private val vehicleLabelDate: LocalDate = LocalDate.of(2026, 9, 25)
    private val nullAdherenceDate: LocalDate = LocalDate.of(2026, 9, 26)
    private val inferredBlockDate: LocalDate = LocalDate.of(2026, 9, 27)
    private val jumpDate: LocalDate = LocalDate.of(2026, 9, 28)
    private val gapJumpDate: LocalDate = LocalDate.of(2026, 9, 29)
    private val skippedSegmentDate: LocalDate = LocalDate.of(2026, 9, 30)
    private val intervalDate: LocalDate = LocalDate.of(2026, 10, 2)
    private val nearbyTerminalDate: LocalDate = LocalDate.of(2026, 10, 3)
    private val nearbyStopDate: LocalDate = LocalDate.of(2026, 10, 4)
    private val otherTripGapDate: LocalDate = LocalDate.of(2026, 10, 1)
    private val frequencyRestartDate: LocalDate = LocalDate.of(2026, 10, 5)

    @BeforeAll
    fun setup() {
        truncateBeforeFixture()
        feedService.register(FeedInput("g", "G", null, "http://x/g.zip", null))
        ingestion.ingestBlocking("g")

        feedId =
            feeds
                .save(
                    AvlFeed(
                        code = "g", name = "G", gtfsFeedCode = "g", url = "x",
                        format = AvlFormat.GTFS_RT, pollIntervalSec = 15,
                        assignmentMode = AvlAssignmentMode.TRUST_DESCRIPTOR, enabled = true,
                        headers = null, source = AvlFeedSourceKind.CONFIG,
                        createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
                    ),
                ).id!!

        val feed = feeds.findById(feedId)!!
        val ctx = factory.open(feed)!!
        val t1 = trips.findByTripId(ctx.revisionId, "T1")!!
        // T1's pattern total shape length - used below to build matches that land at the pattern's
        // last stop-path index (3) with a `distanceAlongTripM` near the end, the only way
        // StopPassageDerivationService's terminal-stop special case can confirm the vehicle reached
        // the final scheduled stop (SpatialMatcher.stopPathIndexAt never returns index 4 == n).
        val t1Paths = stopPaths.findByTripPatternOrdered(ctx.revisionId, t1.tripPatternId!!)
        val t1TotalLengthM = t1Paths.sumOf { it.lengthM }

        fun ts(
            date: LocalDate,
            hour: Int,
            minute: Int,
        ): Instant = date.atTime(hour, minute).atZone(ctx.zone).toInstant()

        fun avlReport(
            vehicleId: String,
            at: Instant,
            descStartDate: LocalDate,
            descTripId: String = "T1",
            descRouteId: String = "RA",
            occupancyStatus: Int? = null,
            vehicleLabel: String? = null,
            lat: Double = 51.1,
            lon: Double = 17.0,
        ): Long =
            reports
                .save(
                    AvlReportRow(
                        feedCode = feed.code, vehicleId = vehicleId, vehicleLabel = vehicleLabel, ts = at,
                        lat = lat, lon = lon, bearing = null, speedMps = null, odometerM = null,
                        descTripId = descTripId, descRouteId = descRouteId, descDirectionId = 0,
                        descStartDate = descStartDate, descStartTimeSec = null,
                        descScheduleRelationship = null, currentStopSequence = null, currentStopId = null,
                        currentStatus = null, occupancyStatus = occupancyStatus, congestionLevel = null,
                        matchStatus = MatchStatus.PENDING, matchedAt = null, createdAt = at,
                    ),
                ).id!!

        fun insertMatch(
            vehicleId: String,
            serviceDate: LocalDate,
            at: Instant,
            stopPathIndex: Int,
            adherenceSec: Int?,
            descStartDate: LocalDate = serviceDate,
            tripRowId: Long = t1.id!!,
            tripPatternId: Long? = t1.tripPatternId,
            revisionId: Long = ctx.revisionId,
            descTripId: String = "T1",
            descRouteId: String = "RA",
            distanceAlongTripM: Double = 0.0,
            occupancyStatus: Int? = null,
            vehicleLabel: String? = null,
            lat: Double = 51.1,
            lon: Double = 17.0,
        ) {
            val reportId = avlReport(vehicleId, at, descStartDate, descTripId, descRouteId, occupancyStatus, vehicleLabel, lat, lon)
            vehicleMatches.save(
                VehicleMatch(
                    avlReportId = reportId, feedCode = feed.code, vehicleId = vehicleId, ts = at,
                    revisionId = revisionId, tripRowId = tripRowId, blockPk = null,
                    tripPatternId = tripPatternId, stopPathIndex = stopPathIndex,
                    distanceAlongTripM = distanceAlongTripM, deviationM = 0.0, scheduleAdherenceSec = adherenceSec,
                    snappedLat = 51.1, snappedLon = 17.0, heading = null, score = null,
                    createdAt = at,
                ),
            )
        }

        // bus-1 on T1, completeDate: completes the full run, arriving at every one of the 4
        // scheduled stops (stopPathIndex 0..3). Stops 0-2 are represented by matches reporting
        // stopPathIndex 1..3 (one past each scheduled stop's own index, per the "arrived at stop
        // (j-1)" semantics documented above). Stop 3 is the pattern's FINAL scheduled stop, so it
        // can't be represented that way at all - SpatialMatcher.stopPathIndexAt clamps to the
        // pattern's last stop-path index (3) and can never report 4 - so its arrival is instead
        // represented by a match AT index 3 whose distanceAlongTripM is at the pattern's total
        // shape length (see StopPassageDerivationService's terminal-stop special case).
        insertMatch("bus-1", completeDate, ts(completeDate, 7, 59), 1, 60)
        insertMatch("bus-1", completeDate, ts(completeDate, 8, 9), 2, 30)
        insertMatch("bus-1", completeDate, ts(completeDate, 8, 19), 3, -10)
        insertMatch(
            "bus-1", completeDate, ts(completeDate, 8, 29), 3, 0,
            distanceAlongTripM = t1TotalLengthM,
            occupancyStatus = AvlOccupancyStatus.FEW_SEATS_AVAILABLE.ordinal,
        )

        // bus-2 on T1, partialDate: never gets past scheduled stop 1 (vehicle dropped off AVL, or
        // trip abandoned) - it sends several repeated pings while lingering just past stop 1
        // (stopPathIndex 2, i.e. already arrived at scheduled stop 1, approaching stop 2), which
        // must collapse into a single observed passage per scheduled stop, not one per ping.
        insertMatch("bus-2", partialDate, ts(partialDate, 7, 59), 1, 15)
        insertMatch("bus-2", partialDate, ts(partialDate, 8, 8), 2, 5)
        insertMatch("bus-2", partialDate, ts(partialDate, 8, 9), 2, 6)
        insertMatch("bus-2", partialDate, ts(partialDate, 8, 10), 2, 7)
        insertMatch("bus-2", partialDate, ts(partialDate, 8, 11), 2, 8)

        // bus-3 on T1, leadingStopDate: AVL coverage starts only once the vehicle has already
        // arrived at scheduled stop 1 (first match stopPathIndex 3, i.e. already past stop 2's
        // predecessor) - scheduled stop 0 and 1 must stay unreached (null), not inherit this first
        // match's data.
        insertMatch("bus-3", leadingStopDate, ts(leadingStopDate, 8, 19), 3, -10)
        insertMatch(
            "bus-3", leadingStopDate, ts(leadingStopDate, 8, 29), 3, 0,
            distanceAlongTripM = t1TotalLengthM,
        )

        // bus-4 on T1: its single ping's ts falls inside `crossDayQueryDate`'s AVL fetch window,
        // but its `descStartDate` (and therefore its *inferred* serviceDate, which takes priority
        // in `inferServiceDate`) is the following day - simulating a trip execution whose
        // service-date grouping lands just outside the requested `[startDate, endDate]` range.
        insertMatch(
            "bus-4", crossDayServiceDate, ts(crossDayQueryDate, 23, 50), 2, 20,
            descStartDate = crossDayServiceDate,
        )

        // bus-5 on T1, offByOneDate: regression test for the off-by-one stop-passage bug itself.
        // The first ping (stopPathIndex 1) merely means the vehicle has left scheduled stop 0 and
        // is *approaching* scheduled stop 1 - it must NOT be picked as the observed arrival for
        // stop 1 (the old, buggy `>=` selection would have done exactly that). Only the second ping
        // (stopPathIndex 2, adherenceSec 42) actually represents arrival at stop 1.
        insertMatch("bus-5", offByOneDate, ts(offByOneDate, 8, 5), 1, 999)
        insertMatch("bus-5", offByOneDate, ts(offByOneDate, 8, 12), 2, 42)
        insertMatch("bus-jump", jumpDate, ts(jumpDate, 8, 5), 1, 0, distanceAlongTripM = 100.0)
        insertMatch("bus-jump", jumpDate, ts(jumpDate, 8, 6), 3, 0, distanceAlongTripM = 8_000.0)
        insertMatch("bus-jump", jumpDate, ts(jumpDate, 8, 7), 2, 0, distanceAlongTripM = 200.0)
        insertMatch("bus-gap", gapJumpDate, ts(gapJumpDate, 8, 5), 1, 0, distanceAlongTripM = 100.0)
        insertMatch("bus-gap", gapJumpDate, ts(gapJumpDate, 8, 15), 3, 0, distanceAlongTripM = 8_000.0)
        insertMatch("bus-gap", gapJumpDate, ts(gapJumpDate, 8, 16), 2, 0, distanceAlongTripM = 200.0)
        insertMatch("bus-gap", gapJumpDate, ts(gapJumpDate, 8, 17), 2, 0, distanceAlongTripM = 300.0)
        val secondStopAlong = t1Paths.take(2).sumOf { it.lengthM }
        insertMatch("bus-skip", skippedSegmentDate, ts(skippedSegmentDate, 8, 5), 1, 0, distanceAlongTripM = secondStopAlong - 100)
        insertMatch("bus-skip", skippedSegmentDate, ts(skippedSegmentDate, 8, 15), 3, 0, distanceAlongTripM = secondStopAlong + 100)
        insertMatch("bus-interval", intervalDate, ts(intervalDate, 8, 5), 1, 0, distanceAlongTripM = secondStopAlong - 100)
        insertMatch("bus-interval", intervalDate, ts(intervalDate, 8, 8), 3, 0, distanceAlongTripM = secondStopAlong + 100)
        insertMatch(
            "bus-near-terminal", nearbyTerminalDate, ts(nearbyTerminalDate, 8, 30), 3, 0,
            distanceAlongTripM = t1TotalLengthM - 36, lat = 51.13, lon = 17.03,
        )
        insertMatch("bus-near-stop", nearbyStopDate, ts(nearbyStopDate, 8, 10), 1, 0, lat = 51.11, lon = 17.01)

        // revisionDriftDate: a synthetic trip ("T-OLD") belonging to a non-active GTFS revision
        // (`oldRevisionId`, distinct from the feed's currently-active `ctx.revisionId`), with its
        // own ScheduleTime/StopPath rows seeded under that SAME old revision. A VehicleMatch
        // against this trip's row id must still resolve those schedule/stop-path lookups via the
        // trip's own revision, not the feed's globally-active one - otherwise they'd silently
        // return zero rows and every passage would be lost.
        // A second, non-active `gtfs_revision` row for the same GTFS feed - satisfies the FK
        // `gtfs_*.revision_id -> gtfs_revision(id)` while remaining distinct from (and SUPERSEDED
        // relative to) the feed's currently-active revision (`ctx.revisionId`).
        val gtfsFeed = gtfsFeeds.findByCode("g")!!
        val oldRevisionId =
            gtfsRevisions
                .save(
                    GtfsRevision(
                        feedId = gtfsFeed.id!!,
                        status = GtfsRevisionStatus.SUPERSEDED,
                        sourceUrl = "http://x/g.zip",
                        createdAt = Instant.EPOCH,
                    ),
                ).id!!
        val oldPatternId =
            tripPatterns
                .save(
                    TripPattern(
                        revisionId = oldRevisionId, patternKey = "RX-old", routeId = "RX",
                        routeShortName = null, directionId = 0, headsign = null, shapeId = null,
                        stopCount = 2, lengthM = null, tripCount = 1,
                    ),
                ).id!!
        val oldTrip =
            trips.save(
                Trip(
                    revisionId = oldRevisionId, routeId = "RX", serviceId = "WK", tripId = "T-OLD",
                    tripHeadsign = null, tripShortName = null, directionId = 0, blockId = null,
                    shapeId = null, wheelchairAccessible = null, bikesAllowed = null,
                    tripPatternId = oldPatternId,
                ),
            )
        // The same public ID in the active revision has a different database row ID.
        trips.save(
            Trip(
                revisionId = ctx.revisionId, routeId = "RX", serviceId = "WK", tripId = "T-OLD",
                tripHeadsign = null, tripShortName = null, directionId = 0, blockId = null,
                shapeId = null, wheelchairAccessible = null, bikesAllowed = null, tripPatternId = null,
            ),
        )
        scheduleTimes.save(
            ScheduleTime(
                revisionId = oldRevisionId, tripId = oldTrip.id!!, stopPathIndex = 0,
                arrivalSec = 28800, departureSec = 28800, interpolated = false,
                schedTravelTimeSec = null, schedDwellTimeSec = null,
            ),
        )
        scheduleTimes.save(
            ScheduleTime(
                revisionId = oldRevisionId, tripId = oldTrip.id!!, stopPathIndex = 1,
                arrivalSec = 29400, departureSec = 29400, interpolated = false,
                schedTravelTimeSec = null, schedDwellTimeSec = null,
            ),
        )
        stopPaths.save(
            StopPath(
                revisionId = oldRevisionId, tripPatternId = oldPatternId, stopPathIndex = 0,
                stopId = "OLD-S0", routeId = null, stopSeq = 1, lengthM = 0.0,
                pickupType = null, dropOffType = null, waitStop = false, scheduleAdherenceStop = true,
                layoverStop = false, breakTimeSec = null,
            ),
        )
        // OLD-S1's lengthM (500.0, unlike OLD-S0's placeholder 0.0) gives this synthetic pattern a
        // non-trivial total shape length, so the terminal-stop distance check below actually
        // discriminates between "merely arrived at stop 0, approaching stop 1" and "reached the end
        // of stop path 1" instead of being trivially satisfied by both (as it would be if every
        // stop path's lengthM were 0.0).
        val oldStop1LengthM = 500.0
        stopPaths.save(
            StopPath(
                revisionId = oldRevisionId, tripPatternId = oldPatternId, stopPathIndex = 1,
                stopId = "OLD-S1", routeId = null, stopSeq = 2, lengthM = oldStop1LengthM,
                pickupType = null, dropOffType = null, waitStop = false, scheduleAdherenceStop = true,
                layoverStop = false, breakTimeSec = null,
            ),
        )
        insertMatch(
            "bus-old", revisionDriftDate, ts(revisionDriftDate, 7, 59), 1, 50,
            tripRowId = oldTrip.id!!, tripPatternId = oldPatternId, revisionId = oldRevisionId,
            descTripId = "T-OLD", descRouteId = "RX",
        )
        // oldTrip's pattern has only 2 stop paths (indices 0,1), so stop-path index 1 is itself the
        // pattern's LAST stop-path index - its arrival must be represented at index 1 (not the
        // impossible index 2), with distanceAlongTripM at the pattern's total length (OLD-S0's
        // 0.0 + OLD-S1's oldStop1LengthM).
        insertMatch(
            "bus-old", revisionDriftDate, ts(revisionDriftDate, 8, 9), 1, 20,
            tripRowId = oldTrip.id!!, tripPatternId = oldPatternId, revisionId = oldRevisionId,
            descTripId = "T-OLD", descRouteId = "RX",
            distanceAlongTripM = oldStop1LengthM,
        )

        // bus-6 on T1, terminalDate: regression test for the terminal-stop special case itself.
        // Reaches scheduled stops 0-2 normally, then a match AT the last stop-path index (3) but
        // only a few metres short of the pattern's total shape length (well within
        // TERMINAL_STOP_TOLERANCE_M) - this must be recognized as having reached the final
        // scheduled stop (index 3), not come back null.
        insertMatch("bus-6", terminalDate, ts(terminalDate, 7, 59), 1, 60)
        insertMatch("bus-6", terminalDate, ts(terminalDate, 8, 9), 2, 30)
        insertMatch("bus-6", terminalDate, ts(terminalDate, 8, 19), 3, -10)
        insertMatch(
            "bus-6", terminalDate, ts(terminalDate, 8, 29), 3, 5,
            distanceAlongTripM = t1TotalLengthM - 2.0,
        )

        // bus-7 on T1, terminalShortDate: a match AT the last stop-path index (3) but still far
        // short of the pattern's total shape length (well outside TERMINAL_STOP_TOLERANCE_M) must
        // NOT be mistaken for reaching the final scheduled stop - the vehicle has only just entered
        // the last stop path, not reached its end, so stop 3 must stay unreached (null).
        insertMatch("bus-7", terminalShortDate, ts(terminalShortDate, 8, 19), 3, -10)

        // oneVehicleDate: bus-real runs T1 end to end (4 matches, the last one at the pattern's
        // end); bus-stray was briefly matched to the same run (1 match). Only bus-real is kept.
        insertMatch("bus-real", oneVehicleDate, ts(oneVehicleDate, 7, 59), 1, 30)
        insertMatch("bus-real", oneVehicleDate, ts(oneVehicleDate, 8, 9), 2, 20)
        insertMatch("bus-real", oneVehicleDate, ts(oneVehicleDate, 8, 19), 3, 10)
        insertMatch(
            "bus-real", oneVehicleDate, ts(oneVehicleDate, 8, 29), 3, 0,
            distanceAlongTripM = t1TotalLengthM,
        )
        insertMatch("bus-stray", oneVehicleDate, ts(oneVehicleDate, 8, 10), 2, 40)

        // implausibleOnlyDate: bus-x's only matches are 6862 s early, beyond match.maxEarlySec.
        insertMatch("bus-x", implausibleOnlyDate, ts(implausibleOnlyDate, 8, 0), 1, -6862)
        insertMatch("bus-x", implausibleOnlyDate, ts(implausibleOnlyDate, 8, 10), 2, -6862)

        // implausiblePrimaryDate: bus-real's first ping (idx 1) is 9000 s late, beyond
        // match.maxLateSec. Unfiltered, it would be the earliest match and observe stop 0.
        insertMatch("bus-real", implausiblePrimaryDate, ts(implausiblePrimaryDate, 8, 5), 1, 9000)
        insertMatch("bus-real", implausiblePrimaryDate, ts(implausiblePrimaryDate, 8, 12), 2, 20)
        insertMatch("bus-real", implausiblePrimaryDate, ts(implausiblePrimaryDate, 8, 22), 3, 10)

        // tieDistinctDate: 2 matches each; bus-b at 2 distinct stop-path indexes, bus-a at 1.
        // bus-a sorts first by vehicleId, so only the distinct-stop rule picks bus-b.
        insertMatch("bus-a", tieDistinctDate, ts(tieDistinctDate, 8, 8), 2, 10)
        insertMatch("bus-a", tieDistinctDate, ts(tieDistinctDate, 8, 9), 2, 15)
        insertMatch("bus-b", tieDistinctDate, ts(tieDistinctDate, 7, 59), 1, 5)
        insertMatch("bus-b", tieDistinctDate, ts(tieDistinctDate, 8, 10), 2, 25)

        // tieVehicleIdDate: 1 match each at the same index; bus-d reports first, bus-c wins on
        // vehicleId order.
        insertMatch("bus-d", tieVehicleIdDate, ts(tieVehicleIdDate, 8, 0), 1, 0)
        insertMatch("bus-c", tieVehicleIdDate, ts(tieVehicleIdDate, 8, 1), 1, 60)

        // countOverDistinctDate: bus-many has 3 matches at 1 index, bus-spread 2 matches at 2
        // indexes. The match count decides first.
        insertMatch("bus-many", countOverDistinctDate, ts(countOverDistinctDate, 8, 0), 1, 0)
        insertMatch("bus-many", countOverDistinctDate, ts(countOverDistinctDate, 8, 1), 1, 60)
        insertMatch("bus-many", countOverDistinctDate, ts(countOverDistinctDate, 8, 2), 1, 120)
        insertMatch("bus-spread", countOverDistinctDate, ts(countOverDistinctDate, 7, 59), 1, 5)
        insertMatch("bus-spread", countOverDistinctDate, ts(countOverDistinctDate, 8, 10), 2, 25)

        // implausibleNotCountedDate: bus-noisy has 4 matches but only 1 plausible; bus-steady has
        // 2 plausible ones. Only plausible matches count towards the primary vehicle.
        insertMatch("bus-noisy", implausibleNotCountedDate, ts(implausibleNotCountedDate, 8, 0), 1, 5000)
        insertMatch("bus-noisy", implausibleNotCountedDate, ts(implausibleNotCountedDate, 8, 5), 2, 5000)
        insertMatch("bus-noisy", implausibleNotCountedDate, ts(implausibleNotCountedDate, 8, 15), 3, -5000)
        insertMatch("bus-noisy", implausibleNotCountedDate, ts(implausibleNotCountedDate, 8, 20), 3, 30)
        insertMatch("bus-steady", implausibleNotCountedDate, ts(implausibleNotCountedDate, 7, 59), 1, 10)
        insertMatch("bus-steady", implausibleNotCountedDate, ts(implausibleNotCountedDate, 8, 10), 2, 20)

        // frequencyDate: T5 is frequency-based (frequencies.txt), so its clock schedule says
        // nothing about adherence and no match of it is implausible. bus-freq-a has 2 matches
        // that would be implausible on a scheduled trip, bus-freq-b 1 plausible match; both are
        // kept (frequency-based runs keep every vehicle).
        val t5 = trips.findByTripId(ctx.revisionId, "T5")!!
        check(t5.frequencyBased == true) { "fixture: T5 must be frequency-based" }
        insertMatch("bus-gap-trip", otherTripGapDate, ts(otherTripGapDate, 8, 5), 1, 0, distanceAlongTripM = secondStopAlong - 100)
        insertMatch(
            "bus-gap-trip", otherTripGapDate, ts(otherTripGapDate, 8, 6), 1, 0,
            tripRowId = t5.id!!, tripPatternId = t5.tripPatternId, descTripId = "T5",
        )
        insertMatch("bus-gap-trip", otherTripGapDate, ts(otherTripGapDate, 8, 7), 2, 0, distanceAlongTripM = secondStopAlong + 100)
        insertMatch("bus-gap-trip", otherTripGapDate, ts(otherTripGapDate, 8, 8), 2, 0, distanceAlongTripM = secondStopAlong + 200)
        insertMatch("bus-gap-trip", otherTripGapDate, ts(otherTripGapDate, 8, 9), 3, 0, distanceAlongTripM = secondStopAlong + 300)
        insertMatch(
            "bus-freq-a", frequencyDate, ts(frequencyDate, 8, 0), 1, -6862,
            tripRowId = t5.id!!, tripPatternId = t5.tripPatternId, descTripId = "T5",
        )
        insertMatch(
            "bus-freq-a", frequencyDate, ts(frequencyDate, 8, 1), 1, -6800,
            tripRowId = t5.id!!, tripPatternId = t5.tripPatternId, descTripId = "T5",
        )
        insertMatch(
            "bus-freq-b", frequencyDate, ts(frequencyDate, 8, 2), 1, 0,
            tripRowId = t5.id!!, tripPatternId = t5.tripPatternId, descTripId = "T5",
        )

        // frequencyRunsDate: T5 runs every 15 minutes, so bus-f2 (2 matches) and bus-f1 (1 match)
        // each served a run of their own. Neither is a stray: both must be reported.
        insertMatch(
            "bus-f2", frequencyRunsDate, ts(frequencyRunsDate, 8, 0), 1, 0,
            tripRowId = t5.id!!, tripPatternId = t5.tripPatternId, descTripId = "T5",
        )
        insertMatch(
            "bus-f2", frequencyRunsDate, ts(frequencyRunsDate, 8, 5), 1, 0,
            tripRowId = t5.id!!, tripPatternId = t5.tripPatternId, descTripId = "T5",
        )
        insertMatch(
            "bus-f1", frequencyRunsDate, ts(frequencyRunsDate, 8, 15), 1, 30,
            tripRowId = t5.id!!, tripPatternId = t5.tripPatternId, descTripId = "T5",
        )

        // frequencyRestartDate: bus-loop runs T5 (S1 -> S2) to its end at 08:10, then again from 08:14.
        val t5LengthM = stopPaths.findByTripPatternOrdered(ctx.revisionId, t5.tripPatternId!!).sumOf { it.lengthM }
        check(t5LengthM > 1_000.0) { "fixture: T5's pattern must be long enough to tell its runs apart" }
        listOf(8 to 0 to 100.0, 8 to 10 to t5LengthM, 8 to 14 to 100.0, 8 to 16 to 400.0).forEach { (time, along) ->
            insertMatch(
                "bus-loop", frequencyRestartDate, ts(frequencyRestartDate, time.first, time.second), 1, null,
                tripRowId = t5.id!!, tripPatternId = t5.tripPatternId, descTripId = "T5", distanceAlongTripM = along,
            )
        }

        // vehicleLabelDate: bus-label's 3 reports carry the labels "old", "PY4652R(pks194)" and none,
        // oldest first. bus-label-stray (1 match, dropped) carries the newest label of the run.
        insertMatch("bus-label", vehicleLabelDate, ts(vehicleLabelDate, 8, 5), 1, 30, vehicleLabel = "old")
        insertMatch("bus-label", vehicleLabelDate, ts(vehicleLabelDate, 8, 12), 2, 20, vehicleLabel = "PY4652R(pks194)")
        insertMatch("bus-label", vehicleLabelDate, ts(vehicleLabelDate, 8, 22), 3, 10)
        insertMatch("bus-label-stray", vehicleLabelDate, ts(vehicleLabelDate, 8, 25), 3, 15, vehicleLabel = "stray")

        // nullAdherenceDate: bus-null's matches all have a null stored adherence (beyond +-7200 s or
        // uncomputable), so on the scheduled trip T1 none of them is plausible.
        insertMatch("bus-null", nullAdherenceDate, ts(nullAdherenceDate, 8, 5), 1, null)
        insertMatch("bus-null", nullAdherenceDate, ts(nullAdherenceDate, 8, 12), 2, null)
        insertMatch("bus-null", nullAdherenceDate, ts(nullAdherenceDate, 8, 22), 3, null)

        // inferredBlockDate: T3 has no GTFS block_id (S1 07:00, S3 07:15, S4 07:25), so it only
        // belongs to a block that derivation inferred. The matches leave blockPk unset, like
        // matches stored before the matcher recorded it.
        val t3 = trips.findByTripId(ctx.revisionId, "T3")!!
        check(t3.blockId == null) { "fixture: T3 must have no GTFS block_id" }
        insertMatch(
            "bus-noblock", inferredBlockDate, ts(inferredBlockDate, 6, 59), 1, 60,
            tripRowId = t3.id!!, tripPatternId = t3.tripPatternId, descTripId = "T3",
        )
        insertMatch(
            "bus-noblock", inferredBlockDate, ts(inferredBlockDate, 7, 14), 2, -30,
            tripRowId = t3.id!!, tripPatternId = t3.tripPatternId, descTripId = "T3",
        )
    }

    @AfterAll
    fun tearDown() {
        vehicleMatches.deleteAll()
        reports.deleteAll()
        feeds.deleteById(feedId)
    }

    @Test
    fun `derive emits one stop passage per scheduled stop for a trip that completed its run`() {
        val passages = derivation.derive("g", completeDate, completeDate, tripId = "T1")

        assertThat(passages).isEqualTo(passages.sortedBy { it.stopPathIndex })
        assertThat(passages.map { it.stopPathIndex }).isEqualTo(listOf(0, 1, 2, 3))
        assertThat(passages.map { it.serviceDate }).isEqualTo(List(4) { completeDate })
        // schedule-sample's T1 visits S1..S4 ("Stop 1".."Stop 4") at stopPathIndex 0..3.
        assertThat(passages.map { it.stopName }).isEqualTo(listOf("Stop 1", "Stop 2", "Stop 3", "Stop 4"))
        // Deviations are calculated against each stop's schedule, not the matched ping's interpolation.
        assertThat(passages.map { it.adherenceSec }).isEqualTo(listOf(-60, -60, -60, -60))
        // vehicleId/direction come from the trip execution's group key and T1 itself, so every
        // passage in the run shares the same value regardless of whether it was reached.
        assertThat(passages.map { it.vehicleId }).isEqualTo(List(4) { "bus-1" })
        assertThat(passages.map { it.direction }).isEqualTo(List(4) { 0 })
        // Only the terminal stop's observed ping carried an occupancyStatus; every other stop's
        // observed match left it unset.
        val terminalStop = passages.single { it.stopPathIndex == 3 }
        assertThat(terminalStop.occupancyStatus).isEqualTo(AvlOccupancyStatus.FEW_SEATS_AVAILABLE)
        assertThat(passages.filter { it.stopPathIndex != 3 }.map { it.occupancyStatus })
            .isEqualTo(listOf(null, null, null))
    }

    @Test
    fun `derive marks a stop never reached as null observed and null adherence`() {
        val passages = derivation.derive("g", partialDate, partialDate, tripId = "T1")

        val lastStop = passages.single { it.stopPathIndex == 3 }
        assertThat(lastStop.observedSec).isNull()
        assertThat(lastStop.adherenceSec).isNull()
        // vehicleId is the group's own key, not read off the (missing) observed match, so it's
        // still populated even for a stop the vehicle never reached.
        assertThat(lastStop.vehicleId).isEqualTo("bus-2")
        assertThat(lastStop.occupancyStatus).isNull()

        val reachedStop = passages.single { it.stopPathIndex == 1 }
        assertThat(reachedStop.observedSec).isNotNull()
        assertThat(reachedStop.adherenceSec).isNotNull()
    }

    @Test
    fun `derive emits exactly one passage per stop when a vehicle sends repeated pings at the same stop path index`() {
        val passages = derivation.derive("g", partialDate, partialDate, tripId = "T1")

        val atIndexOne = passages.filter { it.stopPathIndex == 1 }
        assertThat(atIndexOne).hasSize(1)
        // Of bus-2's 4 repeated pings reporting stopPathIndex 2 (08:08/08:09/08:10/08:11,
        // adherenceSec 5/6/7/8), the first-by-ts one (08:08, adherenceSec 5) must be the one picked
        // as the arrival at scheduled stop 1.
        assertThat(atIndexOne.single().adherenceSec).isEqualTo(-120)
    }

    @Test
    fun `derive returns empty list when no VehicleMatch rows exist in range`() {
        val passages = derivation.derive("g", emptyDate, emptyDate, tripId = "T1")

        assertThat(passages).isEmpty()
    }

    @Test
    fun `derive throws for an unknown tripId in the active revision`() {
        assertFailure { derivation.derive("g", completeDate, completeDate, tripId = "does-not-exist") }
            .isInstanceOf(IllegalArgumentException::class)
    }

    @Test
    fun `derive marks stops before the first observed stopPathIndex as null, not inherited from that first match`() {
        val passages = derivation.derive("g", leadingStopDate, leadingStopDate, tripId = "T1")

        val beforeCoverage = passages.filter { it.stopPathIndex in setOf(0, 1) }
        assertThat(beforeCoverage).hasSize(2)
        beforeCoverage.forEach {
            assertThat(it.observedSec).isNull()
            assertThat(it.adherenceSec).isNull()
        }

        val withinCoverage = passages.filter { it.stopPathIndex in setOf(2, 3) }
        assertThat(withinCoverage).hasSize(2)
        withinCoverage.forEach {
            assertThat(it.observedSec).isNotNull()
            assertThat(it.adherenceSec).isNotNull()
        }
    }

    @Test
    fun `derive excludes a trip execution whose inferred service date falls outside the requested range`() {
        val passages = derivation.derive("g", crossDayQueryDate, crossDayQueryDate, tripId = "T1")

        assertThat(passages).isEmpty()
    }

    @Test
    fun `derive does not attribute a still-approaching ping to the stop it has not yet arrived at`() {
        val passages = derivation.derive("g", offByOneDate, offByOneDate, tripId = "T1")

        // stopPathIndex 0 is correctly attributed bus-5's first ping (stopPathIndex 1, adherence
        // 999) - the ping that confirms arrival at stop 0.
        val stop0 = passages.single { it.stopPathIndex == 0 }
        assertThat(stop0.adherenceSec).isEqualTo(300)

        // stopPathIndex 1 must be attributed the SECOND ping (stopPathIndex 2, adherence 42) - the
        // one that actually confirms arrival at stop 1 - and NOT the first ping (stopPathIndex 1,
        // adherence 999), which only shows the vehicle approaching stop 1, not yet there. Under the
        // old, buggy `>=` selection this would incorrectly have come back as 999.
        val stop1 = passages.single { it.stopPathIndex == 1 }
        assertThat(stop1.adherenceSec).isEqualTo(120)
        assertThat(stop0.source?.stopPathIndex).isEqualTo(1)
        assertThat(stop1.source?.stopPathIndex).isEqualTo(2)
        assertThat(stop1.source?.reportId?.toLongOrNull()).isNotNull()
        assertThat(stop1.source?.matchId?.toLongOrNull()).isNotNull()
        assertThat(stop1.source?.localDate).isEqualTo(offByOneDate.toString())

        // Stops 2 and 3 were never reached.
        val stop2 = passages.single { it.stopPathIndex == 2 }
        val stop3 = passages.single { it.stopPathIndex == 3 }
        assertThat(stop2.observedSec).isNull()
        assertThat(stop3.observedSec).isNull()
        assertThat(stop2.source).isNull()
        assertThat(stop3.source).isNull()
    }

    @Test
    fun `passage deviation is the observed time minus the stop schedule`() {
        val passages = derivation.derive("g", offByOneDate, offByOneDate, tripId = "T1")
        val stop = passages.single { it.stopPathIndex == 1 }
        assertThat(stop.adherenceSec).isEqualTo(stop.observedSec!! - stop.scheduledSec!!)
    }

    @Test
    fun `a historic forward projection jump does not create false stop passages`() {
        val passages = derivation.derive("g", jumpDate, jumpDate, tripId = "T1")
        assertThat(passages.single { it.stopPathIndex == 1 }.source?.stopPathIndex).isEqualTo(2)
        assertThat(passages.single { it.stopPathIndex == 2 }.observedSec).isNull()
    }

    @Test
    fun `later observations disprove an apparently reachable jump after a long gap`() {
        val passages = derivation.derive("g", gapJumpDate, gapJumpDate, tripId = "T1")
        assertThat(passages.single { it.stopPathIndex == 1 }.source?.stopPathIndex).isEqualTo(2)
        assertThat(passages.single { it.stopPathIndex == 2 }.observedSec).isNull()
    }

    @Test
    fun `a skipped segment does not invent a passage at an intermediate stop`() {
        val passages = derivation.derive("g", skippedSegmentDate, skippedSegmentDate, tripId = "T1")
        assertThat(passages.single { it.stopPathIndex == 1 }.observedSec).isNull()
        assertThat(passages.single { it.stopPathIndex == 1 }.estimatedArrival).isNull()
        assertThat(passages.single { it.stopPathIndex == 2 }.observedSec).isNotNull()
    }

    @Test
    fun `a short gap spanning a stop returns an interval without a point observation`() {
        val passage = derivation.derive("g", intervalDate, intervalDate, tripId = "T1").single { it.stopPathIndex == 1 }
        assertThat(passage.observedSec).isNull()
        assertThat(passage.adherenceSec).isNull()
        assertThat(passage.estimatedArrival?.startSec).isEqualTo(8 * 3600 + 5 * 60)
        assertThat(passage.estimatedArrival?.endSec).isEqualTo(8 * 3600 + 8 * 60)
        assertThat(passage.estimatedArrival?.adherenceStartSec).isEqualTo(-300)
        assertThat(passage.estimatedArrival?.adherenceEndSec).isEqualTo(-120)
        assertThat(
            passage.estimatedArrival
                ?.before
                ?.reportId
                ?.toLongOrNull(),
        ).isNotNull()
        assertThat(
            passage.estimatedArrival
                ?.after
                ?.reportId
                ?.toLongOrNull(),
        ).isNotNull()
        val summary = adherence
            .allTripsAdherence("g", null, intervalDate.toString(), intervalDate.toString())
            .single { it.tripId == "T1" }
        assertThat(summary.sampleCount).isEqualTo(2)
    }

    @Test
    fun `first match after a different trip does not imply a stop passage`() {
        val passages = derivation.derive("g", otherTripGapDate, otherTripGapDate, tripId = "T1")
        assertThat(passages.single { it.stopPathIndex == 1 }.observedSec).isNull()
        assertThat(passages.single { it.stopPathIndex == 1 }.estimatedArrival).isNull()
        assertThat(passages.single { it.stopPathIndex == 2 }.observedSec).isNotNull()
    }

    @Test
    fun `derive resolves schedule and stop-path lookups against the matched trip's own revision, not the feed's active one`() {
        val passages = derivation.derive("g", revisionDriftDate, revisionDriftDate)

        val oldTripPassages = passages.filter { it.tripId == "T-OLD" }
        assertThat(oldTripPassages).hasSize(2)

        val stop0 = oldTripPassages.single { it.stopPathIndex == 0 }
        assertThat(stop0.stopId).isEqualTo("OLD-S0")
        assertThat(stop0.adherenceSec).isEqualTo(-60)

        val stop1 = oldTripPassages.single { it.stopPathIndex == 1 }
        assertThat(stop1.stopId).isEqualTo("OLD-S1")
        assertThat(stop1.adherenceSec).isEqualTo(-60)
    }

    @Test
    fun `trip and route filters include matches from historical revisions`() {
        val byTrip = derivation.derive("g", revisionDriftDate, revisionDriftDate, tripId = "T-OLD")
        val byRoute = derivation.derive("g", revisionDriftDate, revisionDriftDate, routeId = "RX")

        for (passages in listOf(byTrip, byRoute)) {
            assertThat(passages.map { it.stopId }).isEqualTo(listOf("OLD-S0", "OLD-S1"))
            assertThat(passages.map { it.adherenceSec }).isEqualTo(listOf(-60, -60))
        }
    }

    @Test
    fun `derive recognizes the pattern's final scheduled stop as reached via a clamped index plus near-end distance`() {
        val passages = derivation.derive("g", terminalDate, terminalDate, tripId = "T1")

        val lastStop = passages.single { it.stopPathIndex == 3 }
        assertThat(lastStop.observedSec).isNotNull()
        assertThat(lastStop.adherenceSec).isEqualTo(-60)
    }

    @Test
    fun `terminal is observed when the GPS fix is near the stop and near the end of the shape`() {
        val passage = derivation
            .derive("g", nearbyTerminalDate, nearbyTerminalDate, tripId = "T1")
            .single { it.stopPathIndex == 3 }
        assertThat(passage.observedSec).isEqualTo(8 * 3600 + 30 * 60)
        assertThat(passage.adherenceSec).isEqualTo(0)
    }

    @Test
    fun `a position close to the stop confirms it when no later segment is available`() {
        val passage = derivation
            .derive("g", nearbyStopDate, nearbyStopDate, tripId = "T1")
            .single { it.stopPathIndex == 1 }
        assertThat(passage.observedSec).isEqualTo(8 * 3600 + 10 * 60)
        assertThat(passage.source?.stopPathIndex).isEqualTo(1)
    }

    @Test
    fun `derive does not treat a match still short of the pattern's end as reaching the final scheduled stop`() {
        val passages = derivation.derive("g", terminalShortDate, terminalShortDate, tripId = "T1")

        val lastStop = passages.single { it.stopPathIndex == 3 }
        assertThat(lastStop.observedSec).isNull()
        assertThat(lastStop.adherenceSec).isNull()
    }

    @Test
    fun `a second vehicle with fewer matches on the same run is dropped`() {
        val passages = derivation.derive("g", oneVehicleDate, oneVehicleDate, tripId = "T1")

        assertThat(passages).hasSize(4)
        assertThat(passages.map { it.vehicleId }).isEqualTo(List(4) { "bus-real" })
        assertThat(passages.sortedBy { it.stopPathIndex }.map { it.adherenceSec }).isEqualTo(listOf(-60, -60, -60, -60))
    }

    @Test
    fun `run whose only vehicle is implausible produces no passages`() {
        assertThat(derivation.derive("g", implausibleOnlyDate, implausibleOnlyDate, tripId = "T1")).isEmpty()
        assertThat(derivation.derive("g", implausibleOnlyDate, implausibleOnlyDate)).isEmpty()
    }

    @Test
    fun `implausible matches of the primary vehicle are ignored`() {
        val passages = derivation.derive("g", implausiblePrimaryDate, implausiblePrimaryDate, tripId = "T1")

        assertThat(passages).hasSize(4)
        val stop0 = passages.single { it.stopPathIndex == 0 }
        assertThat(stop0.observedSec).isNull()
        assertThat(stop0.adherenceSec).isNull()
        assertThat(passages.single { it.stopPathIndex == 1 }.adherenceSec).isEqualTo(120)
        assertThat(passages.single { it.stopPathIndex == 2 }.adherenceSec).isEqualTo(120)
    }

    @Test
    fun `equal plausible counts pick the vehicle with more distinct stops, then the smaller vehicleId`() {
        val byDistinct = derivation.derive("g", tieDistinctDate, tieDistinctDate, tripId = "T1")
        assertThat(byDistinct).hasSize(4)
        assertThat(byDistinct.map { it.vehicleId }.distinct()).isEqualTo(listOf("bus-b"))

        val byVehicleId = derivation.derive("g", tieVehicleIdDate, tieVehicleIdDate, tripId = "T1")
        assertThat(byVehicleId).hasSize(4)
        assertThat(byVehicleId.map { it.vehicleId }.distinct()).isEqualTo(listOf("bus-c"))
        assertThat(byVehicleId.single { it.stopPathIndex == 0 }.adherenceSec).isEqualTo(60)
    }

    @Test
    fun `more plausible matches outrank more distinct stops`() {
        val passages = derivation.derive("g", countOverDistinctDate, countOverDistinctDate, tripId = "T1")

        assertThat(passages).hasSize(4)
        assertThat(passages.map { it.vehicleId }.distinct()).isEqualTo(listOf("bus-many"))
    }

    @Test
    fun `implausible matches do not count towards the primary vehicle`() {
        val passages = derivation.derive("g", implausibleNotCountedDate, implausibleNotCountedDate, tripId = "T1")

        assertThat(passages).hasSize(4)
        assertThat(passages.map { it.vehicleId }.distinct()).isEqualTo(listOf("bus-steady"))
        assertThat(passages.sortedBy { it.stopPathIndex }.map { it.adherenceSec }).isEqualTo(listOf(-60, 0, null, null))
    }

    @Test
    fun `frequency-based trips keep matches whatever their adherence`() {
        val passages = derivation.derive("g", frequencyDate, frequencyDate, tripId = "T5")

        val busA = passages.filter { it.vehicleId == "bus-freq-a" }
        assertThat(busA.map { it.stopPathIndex }).isEqualTo(listOf(0, 1))
        assertThat(busA.single { it.stopPathIndex == 0 }.observedSec).isNotNull()
    }

    @Test
    fun `frequency-based trip runs keep every vehicle`() {
        val passages = derivation.derive("g", frequencyRunsDate, frequencyRunsDate, tripId = "T5")

        assertThat(passages.map { it.vehicleId }.toSet()).isEqualTo(setOf("bus-f1", "bus-f2"))
        assertThat(passages.single { it.vehicleId == "bus-f1" && it.stopPathIndex == 0 }.observedSec).isNotNull()
        assertThat(passages.single { it.vehicleId == "bus-f2" && it.stopPathIndex == 0 }.observedSec).isNotNull()
    }

    @Test
    fun `frequency-based trip passages carry no adherence against the template schedule`() {
        val passages = derivation.derive("g", frequencyDate, frequencyDate, tripId = "T5")

        val observed = passages.filter { it.observedSec != null }
        assertThat(observed.isNotEmpty()).isTrue()
        assertThat(observed.map { it.adherenceSec }.toSet()).isEqualTo(setOf<Int?>(null))
        val summary = adherence
            .allTripsAdherence("g", null, frequencyDate.toString(), frequencyDate.toString())
            .singleOrNull { it.tripId == "T5" }
        assertThat(summary?.sampleCount ?: 0).isEqualTo(0)
    }

    @Test
    fun `a frequency-based trip run again by the same vehicle keeps the first run's arrival`() {
        val passages = derivation.derive("g", frequencyRestartDate, frequencyRestartDate, tripId = "T5")

        val terminal = passages.single { it.stopPathIndex == 1 }
        assertThat(terminal.observedSec).isEqualTo(8 * 3600 + 10 * 60)
    }

    @Test
    fun `scheduled trip matches without adherence are dropped`() {
        assertThat(derivation.derive("g", nullAdherenceDate, nullAdherenceDate, tripId = "T1")).isEmpty()
        assertThat(derivation.derive("g", nullAdherenceDate, nullAdherenceDate)).isEmpty()
    }

    @Test
    fun `passages carry the newest non-null vehicle label of the run`() {
        val passages = derivation.derive("g", vehicleLabelDate, vehicleLabelDate, tripId = "T1")

        assertThat(passages).hasSize(4)
        assertThat(passages.map { it.vehicleId }.distinct()).isEqualTo(listOf("bus-label"))
        assertThat(passages.map { it.vehicleLabel }).isEqualTo(List(4) { "PY4652R(pks194)" })
    }

    @Test
    fun `passages of a run whose reports carry no vehicle label have a null label`() {
        val passages = derivation.derive("g", completeDate, completeDate, tripId = "T1")

        assertThat(passages).hasSize(4)
        assertThat(passages.map { it.vehicleLabel }).isEqualTo(List(4) { null })
    }

    @Test
    fun `summaries count only the primary vehicle`() {
        val summaries =
            adherence
                .allTripsAdherence("g", null, oneVehicleDate.toString(), oneVehicleDate.toString())
                .filter { it.tripId == "T1" }

        // bus-real observes all 4 stops; bus-stray's lone match would add a fifth sample.
        assertThat(summaries).hasSize(1)
        assertThat(summaries.single().sampleCount).isEqualTo(4)
    }

    @Test
    fun `a trip without a GTFS block reports under its inferred block`() {
        val passages = derivation.derive("g", inferredBlockDate, inferredBlockDate, tripId = "T3")

        assertThat(passages.map { it.stopPathIndex }).isEqualTo(listOf(0, 1, 2))
        val blockId = passages.map { it.blockId }.distinct().single()
        assertThat(blockId).isNotNull().startsWith("inferred:")

        val blocks = adherence.allBlocksAdherence("g", null, inferredBlockDate.toString(), inferredBlockDate.toString())
        assertThat(blocks.map { it.blockId }).isEqualTo(listOf(blockId))
        assertThat(blocks.single().sampleCount).isEqualTo(2)
    }
}
