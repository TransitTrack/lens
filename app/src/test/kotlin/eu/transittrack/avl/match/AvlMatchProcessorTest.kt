package eu.transittrack.avl.match

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.contains
import assertk.assertions.doesNotContain
import assertk.assertions.hasSize
import assertk.assertions.isCloseTo
import assertk.assertions.isEqualTo
import assertk.assertions.isFalse
import assertk.assertions.isGreaterThan
import assertk.assertions.isGreaterThanOrEqualTo
import assertk.assertions.isLessThan
import assertk.assertions.isNotEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
import assertk.assertions.isTrue
import net.javacrumbs.shedlock.provider.exposed.ExposedLockProvider
import org.junit.jupiter.api.AfterEach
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
import eu.transittrack.avl.model.AvlFeed
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.AvlFeedSourceKind
import eu.transittrack.avl.model.AvlReportRow
import eu.transittrack.avl.model.AvlReportRowRepository
import eu.transittrack.avl.model.MatchStatus
import eu.transittrack.avl.model.VehicleMatchRepository
import eu.transittrack.avl.model.VehicleStateRepository
import eu.transittrack.geo.Point
import eu.transittrack.gtfs.download.FeedDownloader
import eu.transittrack.gtfs.feed.FeedInput
import eu.transittrack.gtfs.feed.GtfsFeedService
import eu.transittrack.gtfs.ingest.IngestionService
import eu.transittrack.gtfs.model.TripRepository
import eu.transittrack.gtfs.support.FixtureDownloader
import eu.transittrack.predict.PredictionProcessor
import eu.transittrack.predict.model.AvlStopCrossingRepository
import eu.transittrack.support.PostgresPerClassTest
import eu.transittrack.util.concurrency.FeedLockCoordinator
import eu.transittrack.util.paging.PageRequest

@SpringBootTest(
    classes = [eu.transittrack.Application::class],
    properties = [
        "transittrack.avl.enabled=true",
        "transittrack.avl.match.match-interval-ms=3600000",
    ],
)
@Import(AvlMatchProcessorTest.Stub::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class AvlMatchProcessorTest(
    @Autowired val processor: AvlMatchProcessor,
    @Autowired val factory: AvlMatchContextFactory,
    @Autowired val feedService: GtfsFeedService,
    @Autowired val ingestion: IngestionService,
    @Autowired val trips: TripRepository,
    @Autowired val feeds: AvlFeedRepository,
    @Autowired val reports: AvlReportRowRepository,
    @Autowired val vehicleStates: VehicleStateRepository,
    @Autowired val vehicleMatches: VehicleMatchRepository,
    @Autowired val lockProvider: ExposedLockProvider,
    @Autowired val predictor: PredictionProcessor,
    @Autowired val crossings: AvlStopCrossingRepository,
) : PostgresPerClassTest() {
    @TestConfiguration(proxyBeanMethods = false)
    class Stub {
        @Bean
        @Primary
        fun dl(): FeedDownloader = FixtureDownloader("schedule-sample")
    }

    private var feedId = 0L

    @BeforeAll
    fun ingest() {
        // See AvlPollerTest for why this is needed: ExposedLockProvider's in-memory registry
        // of lock names it believes already have a row otherwise survives the truncate, so a later
        // UPDATE against the now-gone row matches zero rows and every subsequent lock() attempt for
        // that name (including the one reconcile()'s own @SchedulerLock acquires) silently fails as
        // "locked". Runs *after* the truncate, not before: a background @Scheduled reconcile tick
        // can race the truncate and re-populate the cache in between an earlier clearCache() call
        // and the truncate actually deleting its row.
        truncateBeforeFixture()
        lockProvider.clearCache()
        feedService.register(FeedInput("g", "G", null, "http://x/g.zip", null))
        ingestion.ingestBlocking("g")
    }

    @org.junit.jupiter.api.BeforeEach
    fun seed() {
        feedId =
            feeds
                .save(
                    AvlFeed(
                        code = "a", name = "A", gtfsFeedCode = "g", url = "x",
                        format = AvlFormat.GTFS_RT, pollIntervalSec = 15,
                        assignmentMode = AvlAssignmentMode.FULL_INFERENCE, enabled = true,
                        headers = null, source = AvlFeedSourceKind.CONFIG,
                        createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
                    ),
                ).id!!
    }

    @AfterEach
    fun cleanup() {
        crossings.deleteAll()
        vehicleMatches.deleteAll()
        vehicleStates.deleteAll()
        reports.deleteAll()
        feeds.deleteById(feedId)
    }

    private fun ts(
        hour: Int,
        minute: Int,
    ): Instant =
        LocalDate
            .of(2026, 9, 7)
            .atTime(hour, minute)
            .atZone(factory.open(feedRow())!!.zone)
            .toInstant()

    private fun feedRow(): AvlFeed = feeds.findById(feedId)!!

    private fun t1Geom() = tripGeom("T1")

    private fun tripGeom(tripId: String) =
        factory.open(feedRow())!!.let { ctx ->
            val trip = trips.findByTripId(ctx.revisionId, tripId)!!
            trip to ctx.patternGeometry(trip.tripPatternId!!)!!
        }

    private fun insertReport(
        vehicleId: String,
        p: Point,
        at: Instant,
        descTripId: String? = null,
    ) {
        reports.save(
            AvlReportRow(
                feedCode = feedRow().code, vehicleId = vehicleId, vehicleLabel = null, ts = at,
                lat = p.lat, lon = p.lon, bearing = null, speedMps = null, odometerM = null,
                descTripId = descTripId, descRouteId = null, descDirectionId = null,
                descStartDate = LocalDate.of(2026, 9, 7), descStartTimeSec = null,
                descScheduleRelationship = null, currentStopSequence = null, currentStopId = null,
                currentStatus = null, occupancyStatus = null, congestionLevel = null,
                matchStatus = MatchStatus.PENDING, matchedAt = null, createdAt = at,
            ),
        )
    }

    @Test
    fun `a batch matches every report per vehicle and state reflects the newest`() {
        val (trip, geom) = t1Geom()
        val len = geom.line.lengthM

        insertReport("bus-1", geom.line.pointAt(0.25 * len), ts(8, 10))
        insertReport("bus-1", geom.line.pointAt(0.60 * len), ts(8, 12))

        assertThat(processor.processBatch()).isEqualTo(2)

        // every claimed report for the vehicle is matched individually, oldest-first; there's no
        // "skip all but the newest" behavior (see AvlMatchProcessor.processFeed).
        assertThat(reports.findAll().map { it.matchStatus }.toSet())
            .isEqualTo(setOf(MatchStatus.MATCHED))

        // vehicle_state is upserted once per report in the same oldest-first order, so it ends up
        // reflecting the last (newest) one processed.
        val state = vehicleStates.findByFeedCodeAndVehicleId(feedRow().code, "bus-1")!!
        assertThat(state.matched).isTrue()
        assertThat(state.consecutiveFailures).isEqualTo(0)
        assertThat(state.tripRowId).isEqualTo(trip.id)
        assertThat(state.distanceAlongTripM!!).isCloseTo(0.60 * len, 0.1 * len)

        assertThat(vehicleMatches.findByVehicle(feedRow().code, "bus-1", PageRequest(0, Int.MAX_VALUE))).hasSize(2)
    }

    @Test
    fun `missing bearing and speed are derived from the vehicle's previous position`() {
        val (_, geom) = t1Geom()
        val len = geom.line.lengthM

        // insertReport always leaves bearing/speedMps null, as a real feed that omits them would.
        insertReport("bus-4", geom.line.pointAt(0.25 * len), ts(8, 10))
        insertReport("bus-4", geom.line.pointAt(0.60 * len), ts(8, 12))

        processor.processBatch()

        val state = vehicleStates.findByFeedCodeAndVehicleId(feedRow().code, "bus-4")!!
        assertThat(state.bearing).isNotNull()
        assertThat(state.bearing!!).isGreaterThanOrEqualTo(0.0)
        assertThat(state.bearing!!).isLessThan(360.0)
        assertThat(state.speedMps).isNotNull()
        assertThat(state.speedMps!!).isGreaterThan(0.0)
    }

    @Test
    fun `garbage reports fail every attempt and never match the vehicle`() {
        val (_, geom) = t1Geom()
        val mid = geom.line.pointAt(0.5 * geom.line.lengthM)
        val garbage = Point(mid.lat + 0.05, mid.lon + 0.05)

        insertReport("bus-2", garbage, ts(8, 10))
        insertReport("bus-2", garbage, ts(8, 12))
        insertReport("bus-2", garbage, ts(8, 14))

        processor.processBatch()

        // every claimed report for the vehicle is matched individually; all three are off the
        // candidates' extent so all three come back UNMATCHED (see AvlMatchProcessor.processFeed).
        assertThat(reports.findAll().map { it.matchStatus }.toSet())
            .isEqualTo(setOf(MatchStatus.UNMATCHED))

        val state = vehicleStates.findByFeedCodeAndVehicleId(feedRow().code, "bus-2")!!
        // a vehicle that never had a trip assignment stays unmatched from the first failure
        assertThat(state.matched).isFalse()
        assertThat(state.stale).isTrue()
        // each report in the batch sees the previous report's outcome, so all three failures count
        assertThat(state.consecutiveFailures).isEqualTo(3)
        assertThat(state.tripRowId).isNull()
    }

    @Test
    fun `a matched vehicle keeps its trip through failed cycles until unmatchAfterFailures`() {
        val (trip, geom) = t1Geom()
        val len = geom.line.lengthM
        val mid = geom.line.pointAt(0.5 * len)
        val garbage = Point(mid.lat + 0.05, mid.lon + 0.05)

        insertReport("bus-3", geom.line.pointAt(0.3 * len), ts(8, 0))
        processor.processBatch()
        assertThat(vehicleStates.findByFeedCodeAndVehicleId(feedRow().code, "bus-3")!!.matched).isTrue()

        // unmatchAfterFailures = 5: cycles 1..4 retain the trip (stale), cycle 5 drops it
        for (cycle in 1..5) {
            insertReport("bus-3", garbage, ts(8, cycle * 2))
            processor.processBatch()
            val state = vehicleStates.findByFeedCodeAndVehicleId(feedRow().code, "bus-3")!!
            assertThat(state.stale).isTrue()
            assertThat(state.consecutiveFailures).isEqualTo(cycle)
            if (cycle < 5) {
                assertThat(state.matched).isFalse()
                assertThat(state.tripRowId).isEqualTo(trip.id)
            } else {
                assertThat(state.matched).isFalse()
                assertThat(state.tripRowId).isNull()
            }
        }
    }

    /** Stop [k] of the pattern sits at the end of stop path [k] (see [PatternGeometry.endOfPath]). */
    private fun stopPoint(
        geom: PatternGeometry,
        k: Int,
    ): Point = geom.line.pointAt(geom.stopPathCumM[k + 1])

    private fun stateOf(vehicleId: String) = vehicleStates.findByFeedCodeAndVehicleId(feedRow().code, vehicleId)!!

    private fun useAssignmentMode(mode: AvlAssignmentMode) {
        feeds.save(feedRow().apply { assignmentMode = mode })
    }

    /**
     * Both vehicles report `descTripId = T1`, so the descriptor puts both on T1: `bus-x` on schedule
     * at S2, `bus-y` nine minutes early at S3. Then `bus-y` sends a report off the route, which fails.
     * Its trip is the feed's word and `bus-x` legitimately shares it, so the failure must not drop it
     * before `unmatchAfterFailures`.
     */
    private fun assertSharedDescriptorTripSurvivesAFailure(mode: AvlAssignmentMode) {
        useAssignmentMode(mode)
        val (trip, geom) = t1Geom()
        val mid = geom.line.pointAt(0.5 * geom.line.lengthM)

        insertReport("bus-x", stopPoint(geom, 1), ts(8, 10), descTripId = "T1")
        processor.processBatch()
        insertReport("bus-y", stopPoint(geom, 2), ts(8, 11), descTripId = "T1")
        processor.processBatch()
        assertThat(stateOf("bus-x").tripRowId).isEqualTo(trip.id)
        assertThat(stateOf("bus-y").tripRowId).isEqualTo(trip.id)

        insertReport("bus-y", Point(mid.lat + 0.05, mid.lon + 0.05), ts(8, 12), descTripId = "T1")
        processor.processBatch()

        val y = stateOf("bus-y")
        assertThat(y.matched).isFalse()
        assertThat(y.stale).isTrue()
        assertThat(y.consecutiveFailures).isEqualTo(1)
        assertThat(y.tripRowId).isEqualTo(trip.id)
        assertThat(stateOf("bus-x").tripRowId).isEqualTo(trip.id)
    }

    @Test
    fun `on a trusted-descriptor feed a failed report keeps a shared trip until unmatchAfterFailures`() =
        assertSharedDescriptorTripSurvivesAFailure(AvlAssignmentMode.TRUST_DESCRIPTOR)

    @Test
    fun `on a descriptor-then-infer feed a failed report keeps a shared trip until unmatchAfterFailures`() =
        assertSharedDescriptorTripSurvivesAFailure(AvlAssignmentMode.DESCRIPTOR_THEN_INFER)

    /**
     * T1 runs S1 08:00, S2 08:10, S3 08:20, S4 08:30. `bus-stray` claims T1 at S3 twelve minutes
     * early, then `bus-real` reports repeatedly at S2 a minute early and takes it over after three
     * observations. Each report is its own batch, so every claim comes from `vehicle_state`.
     */
    private fun strayThenRealOnT1(): Long {
        val (trip, geom) = t1Geom()

        insertReport("bus-stray", stopPoint(geom, 2), ts(8, 8))
        processor.processBatch()
        val stray = stateOf("bus-stray")
        assertThat(stray.tripRowId).isEqualTo(trip.id)
        assertThat(stray.scheduleAdherenceSec!!.toDouble()).isCloseTo(-720.0, 30.0)

        insertReport("bus-real", stopPoint(geom, 1), ts(8, 9))
        processor.processBatch()
        assertThat(stateOf("bus-real").matched).isFalse()
        insertReport("bus-real", stopPoint(geom, 1), ts(8, 9).plusSeconds(10))
        processor.processBatch()
        assertThat(stateOf("bus-real").matched).isFalse()
        insertReport("bus-real", stopPoint(geom, 1), ts(8, 9).plusSeconds(20))
        processor.processBatch()
        val real = stateOf("bus-real")
        assertThat(real.matched).isTrue()
        assertThat(real.tripRowId).isEqualTo(trip.id)
        assertThat(real.scheduleAdherenceSec!!.toDouble()).isCloseTo(-60.0, 30.0)

        return trip.id!!
    }

    @Test
    fun `a vehicle closer to schedule takes a trip over and the displaced vehicle leaves it`() {
        val t1 = strayThenRealOnT1()
        val (_, geom) = t1Geom()

        // about -600 now, and 600 + 300 > 60: the stray can't take T1 back
        insertReport("bus-stray", stopPoint(geom, 2), ts(8, 10))
        processor.processBatch()

        assertThat(stateOf("bus-stray").tripRowId).isNotEqualTo(t1)
        assertThat(stateOf("bus-real").tripRowId).isEqualTo(t1)
    }

    @Test
    fun `a displaced vehicle that then fails to match drops the taken trip at once`() {
        val t1 = strayThenRealOnT1()
        val (_, geom) = t1Geom()

        // At 08:10 on the outbound shape T1 is the only candidate (T2 starts 09:00, T3 ended 07:25,
        // T5's stored run is 00:00–00:10, T4 runs the other way from 08:40), and bus-real holds it.
        insertReport("bus-stray", stopPoint(geom, 2), ts(8, 10))
        processor.processBatch()

        // not kept stale on T1 until unmatchAfterFailures: bus-real is running it
        val stray = stateOf("bus-stray")
        assertThat(stray.matched).isFalse()
        assertThat(stray.stale).isTrue()
        assertThat(stray.consecutiveFailures).isEqualTo(1)
        assertThat(stray.tripRowId).isNull()
        assertThat(stray.scheduleAdherenceSec).isNull()
        assertThat(stateOf("bus-real").tripRowId).isEqualTo(t1)
    }

    @Test
    fun `on a descriptor-then-infer feed without descriptors a displaced vehicle that fails drops the trip at once`() {
        // No report carries a descriptor, so every match comes from the inference fallback.
        useAssignmentMode(AvlAssignmentMode.DESCRIPTOR_THEN_INFER)
        val t1 = strayThenRealOnT1()
        val (_, geom) = t1Geom()

        insertReport("bus-stray", stopPoint(geom, 2), ts(8, 10))
        processor.processBatch()

        val stray = stateOf("bus-stray")
        assertThat(stray.matched).isFalse()
        assertThat(stray.stale).isTrue()
        assertThat(stray.consecutiveFailures).isEqualTo(1)
        assertThat(stray.tripRowId).isNull()
        assertThat(stray.scheduleAdherenceSec).isNull()
        assertThat(stateOf("bus-real").tripRowId).isEqualTo(t1)
    }

    @Test
    fun `a failed report keeps a frequency trip another vehicle shares until unmatchAfterFailures`() {
        // T5 is frequency-based and stored with its template run as 00:00–00:10 service time, which
        // makes it the only candidate around 00:05.
        val (trip, geom) = tripGeom("T5")
        assertThat(trip.frequencyBased).isEqualTo(true)
        val len = geom.line.lengthM
        val mid = geom.line.pointAt(0.5 * len)

        insertReport("bus-f1", geom.line.pointAt(0.6 * len), ts(0, 5))
        processor.processBatch()
        insertReport("bus-f2", geom.line.pointAt(0.3 * len), ts(0, 5))
        processor.processBatch()
        assertThat(stateOf("bus-f1").tripRowId).isEqualTo(trip.id)
        assertThat(stateOf("bus-f2").tripRowId).isEqualTo(trip.id)

        // Frequency trips are never held against another vehicle, so bus-f1 running T5 doesn't take it from bus-f2.
        insertReport("bus-f2", Point(mid.lat + 0.05, mid.lon + 0.05), ts(0, 6))
        processor.processBatch()

        val f2 = stateOf("bus-f2")
        assertThat(f2.matched).isFalse()
        assertThat(f2.stale).isTrue()
        assertThat(f2.consecutiveFailures).isEqualTo(1)
        assertThat(f2.tripRowId).isEqualTo(trip.id)
        assertThat(stateOf("bus-f1").tripRowId).isEqualTo(trip.id)
    }

    @Test
    fun `a second vehicle cannot take a trip from a vehicle on schedule`() {
        val (trip, geom) = t1Geom()

        insertReport("bus-a", stopPoint(geom, 1), ts(8, 10))
        processor.processBatch()
        assertThat(stateOf("bus-a").tripRowId).isEqualTo(trip.id)
        assertThat(stateOf("bus-a").scheduleAdherenceSec!!.toDouble()).isCloseTo(0.0, 30.0)

        // about -540 at S3, and 540 + 300 > 0
        insertReport("bus-b", stopPoint(geom, 2), ts(8, 11))
        processor.processBatch()

        assertThat(stateOf("bus-a").tripRowId).isEqualTo(trip.id)
        assertThat(stateOf("bus-b").tripRowId).isNotEqualTo(trip.id)
    }

    @Test
    fun `a holder that fails one report keeps its trip against a stray within the takeover margin`() {
        val (trip, geom) = t1Geom()
        val mid = geom.line.pointAt(0.5 * geom.line.lengthM)

        insertReport("bus-real", stopPoint(geom, 1), ts(8, 10))
        processor.processBatch()
        assertThat(stateOf("bus-real").scheduleAdherenceSec!!.toDouble()).isCloseTo(0.0, 30.0)

        // GPS jitter: one report off the route fails; nobody else holds T1, so it is kept, stale.
        insertReport("bus-real", Point(mid.lat + 0.05, mid.lon + 0.05), ts(8, 14))
        processor.processBatch()
        val failed = stateOf("bus-real")
        assertThat(failed.matched).isFalse()
        assertThat(failed.stale).isTrue()
        assertThat(failed.tripRowId).isEqualTo(trip.id)

        // About -120 at S3, four minutes after the holder's failed report: 120 + 300 > 0.
        insertReport("bus-stray", stopPoint(geom, 2), ts(8, 18))
        processor.processBatch()

        assertThat(stateOf("bus-stray").tripRowId).isNotEqualTo(trip.id)
        assertThat(stateOf("bus-real").tripRowId).isEqualTo(trip.id)
    }

    /** bus-a runs T1 on schedule from S2 to its last stop (08:30), and its stop passes are recorded. */
    private fun runT1ToTheEnd(geom: PatternGeometry) {
        insertReport("bus-a", stopPoint(geom, 1), ts(8, 10))
        insertReport("bus-a", stopPoint(geom, 2), ts(8, 20))
        insertReport("bus-a", geom.line.pointAt(geom.line.lengthM), ts(8, 30))
        processor.processBatch()
        predictor.processBatch()
    }

    @Test
    fun `a trip one vehicle has finished isn't given to a late vehicle passing along its route`() {
        val (trip, geom) = t1Geom()
        runT1ToTheEnd(geom)
        assertThat(stateOf("bus-a").tripRowId).isEqualTo(trip.id)

        // Six minutes later bus-a's claim has expired; bus-b, on no trip, passes S2 26 minutes behind T1.
        insertReport("bus-b", stopPoint(geom, 1), ts(8, 36))
        processor.processBatch()
        assertThat(stateOf("bus-b").tripRowId).isNotEqualTo(trip.id)

        // Control: without bus-a's recorded stop passes the same report is matched to T1.
        crossings.deleteAll()
        insertReport("bus-c", stopPoint(geom, 1), ts(8, 36))
        processor.processBatch()
        assertThat(stateOf("bus-c").tripRowId).isEqualTo(trip.id)
    }

    @Test
    fun `a trip one vehicle left before its last leg is still offered to another vehicle`() {
        val (trip, geom) = t1Geom()
        insertReport("bus-a", stopPoint(geom, 0), ts(8, 0))
        insertReport("bus-a", stopPoint(geom, 1), ts(8, 10))
        processor.processBatch()
        predictor.processBatch()

        insertReport("bus-b", stopPoint(geom, 1), ts(8, 25))
        processor.processBatch()

        assertThat(stateOf("bus-b").tripRowId).isEqualTo(trip.id)
    }

    @Test
    fun `within one batch a vehicle matched first holds its trip against the next vehicle`() {
        val (trip, geom) = t1Geom()

        // One batch, ordered by vehicleId then ts: bus-1-real is matched first, on schedule at S2,
        // so its claim exists only inside the batch when bus-2-stray (about -540 at S3) is matched.
        insertReport("bus-1-real", stopPoint(geom, 1), ts(8, 10))
        insertReport("bus-2-stray", stopPoint(geom, 2), ts(8, 11))
        assertThat(processor.processBatch()).isEqualTo(2)

        assertThat(stateOf("bus-1-real").tripRowId).isEqualTo(trip.id)
        assertThat(stateOf("bus-2-stray").tripRowId).isNotEqualTo(trip.id)
    }

    @Test
    fun `reconcile does not start a task for a feed already owned by another coordinator`() {
        // lockAtLeastFor is deliberately ~zero: a nonzero value keeps the lock held for that
        // minimum even across an explicit release()/unlock(), which is correct ShedLock behavior
        // but would make this test's second assertion (release frees it) flaky/wrong.
        val otherPod = FeedLockCoordinator(lockProvider, "avl-feed", Duration.ofMinutes(3), Duration.ZERO)
        otherPod.reconcileOwnership(setOf(feedRow().code))

        processor.reconcile()
        assertThat(processor.runningFeedIds()).doesNotContain(feedRow().code)

        otherPod.release(feedRow().code)
        processor.reconcile()
        assertThat(processor.runningFeedIds()).contains(feedRow().code)
    }
}
