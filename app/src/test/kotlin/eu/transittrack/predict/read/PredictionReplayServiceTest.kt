package eu.transittrack.predict.read

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test

import assertk.assertThat
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isNotNull
import assertk.assertions.isNull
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
import eu.transittrack.avl.match.AvlAssignmentMode
import eu.transittrack.avl.match.AvlMatchContextFactory
import eu.transittrack.avl.model.AvlFeed
import eu.transittrack.avl.model.AvlFeedRepository
import eu.transittrack.avl.model.AvlFeedSourceKind
import eu.transittrack.gtfs.download.FeedDownloader
import eu.transittrack.gtfs.feed.FeedInput
import eu.transittrack.gtfs.feed.GtfsFeedService
import eu.transittrack.gtfs.ingest.IngestionService
import eu.transittrack.gtfs.model.TripRepository
import eu.transittrack.gtfs.support.FixtureDownloader
import eu.transittrack.predict.PredictionAlgorithm
import eu.transittrack.predict.model.PredictionAccuracy
import eu.transittrack.predict.model.PredictionAccuracyRepository
import eu.transittrack.support.PostgresPerClassTest
import eu.transittrack.rest.generated.model.PredictionAlgorithm as ApiPredictionAlgorithm

/**
 * `schedule-sample`: T1 (route RA, block B1) runs S1 08:00, S2 08:10, S3 08:20, S4 08:30; T2 runs
 * the same route from 09:00. Scored snapshots are written straight into `prediction_accuracy`.
 */
@SpringBootTest(classes = [eu.transittrack.Application::class])
@Import(PredictionReplayServiceTest.Stub::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class PredictionReplayServiceTest(
    @Autowired val replays: PredictionReplayService,
    @Autowired val feedService: GtfsFeedService,
    @Autowired val ingestion: IngestionService,
    @Autowired val factory: AvlMatchContextFactory,
    @Autowired val trips: TripRepository,
    @Autowired val feeds: AvlFeedRepository,
    @Autowired val accuracies: PredictionAccuracyRepository,
) : PostgresPerClassTest() {
    @TestConfiguration(proxyBeanMethods = false)
    class Stub {
        @Bean
        @Primary
        fun dl(): FeedDownloader = FixtureDownloader("schedule-sample")
    }

    private val day: LocalDate = LocalDate.of(2026, 9, 7)
    private var feedId = 0L
    private lateinit var zone: ZoneId

    @BeforeAll
    fun setup() {
        truncateBeforeFixture()
        feedService.register(FeedInput("g", "G", null, "http://x/g.zip", null))
        ingestion.ingestBlocking("g")
        feedId =
            feeds
                .save(
                    AvlFeed(
                        code = "a", name = "A", gtfsFeedCode = "g", url = "x",
                        format = AvlFormat.GTFS_RT, pollIntervalSec = 15,
                        assignmentMode = AvlAssignmentMode.TRUST_DESCRIPTOR, enabled = true,
                        headers = null, source = AvlFeedSourceKind.CONFIG,
                        createdAt = Instant.EPOCH, updatedAt = Instant.EPOCH,
                        predictionAlgorithms = listOf(PredictionAlgorithm.KALMAN, PredictionAlgorithm.SCHEDULE_ADHERENCE),
                    ),
                ).id!!
        val feed = feeds.findById(feedId)!!
        zone = factory.open(feed)!!.zone
        val revisionId = factory.open(feed)!!.revisionId
        val t1 = trips.findByTripId(revisionId, "T1")!!.id!!
        val t2 = trips.findByTripId(revisionId, "T2")!!.id!!

        fun at(
            date: LocalDate,
            hour: Int,
            minute: Int,
        ): Instant = date.atTime(hour, minute).atZone(zone).toInstant()

        fun row(
            tripRowId: Long,
            vehicle: String,
            stop: Int,
            algorithm: PredictionAlgorithm,
            actual: Instant,
            horizon: Int,
            lead: Int,
            error: Int?,
        ) = PredictionAccuracy(
            feedCode = "a", vehicleId = vehicle, tripRowId = tripRowId, stopPathIndex = stop, algorithm = algorithm,
            predictedTs = error?.let { actual.minusSeconds(it.toLong()) }, actualTs = actual, errorSec = error,
            absErrorSec = error?.let { kotlin.math.abs(it) }, createdAt = actual, horizonSec = horizon,
            predictedAt = actual.minusSeconds(lead.toLong()), producedAt = actual.minusSeconds(lead.toLong()),
            actualLeadSec = lead, routeId = "RA", directionId = 0,
        )
        val s2 = at(day, 8, 11)
        val s3 = at(day, 8, 22)
        accuracies.saveAll(
            listOf(
                // bus-1 runs T1: stop 1 (S2) scored at two horizons, stop 2 (S3) at one.
                row(t1, "bus-1", 1, PredictionAlgorithm.KALMAN, s2, 300, 240, 30),
                row(t1, "bus-1", 1, PredictionAlgorithm.SCHEDULE_ADHERENCE, s2, 300, 240, -90),
                // A later snapshot in the same horizon: the earliest one is the scored one.
                row(t1, "bus-1", 1, PredictionAlgorithm.KALMAN, s2, 300, 200, 5),
                row(t1, "bus-1", 1, PredictionAlgorithm.KALMAN, s2, 600, 540, 60),
                row(t1, "bus-1", 1, PredictionAlgorithm.SCHEDULE_ADHERENCE, s2, 600, 540, null),
                row(t1, "bus-1", 2, PredictionAlgorithm.KALMAN, s3, 300, 240, -10),
                row(t1, "bus-1", 2, PredictionAlgorithm.SCHEDULE_ADHERENCE, s3, 300, 240, 50),
                // T1 the next day: another service date.
                row(t1, "bus-9", 1, PredictionAlgorithm.KALMAN, at(day.plusDays(1), 8, 11), 300, 240, 999),
                // T2 on the same day, by another bus.
                row(t2, "bus-2", 1, PredictionAlgorithm.KALMAN, at(day, 9, 12), 300, 240, 20),
            ),
        )
    }

    @AfterAll
    fun tearDown() {
        accuracies.deleteAll()
        feeds.deleteById(feedId)
    }

    @Test
    fun `trips of a route on a day list each algorithm's error, earliest trip first`() {
        val list = replays.tripAccuracy("a", "RA", day)

        assertThat(list.map { it.tripId }).isEqualTo(listOf("T1", "T2"))
        val t1 = list.first()
        assertThat(t1.vehicleIds).isEqualTo(listOf("bus-1"))
        assertThat(t1.stopCount).isEqualTo(2)
        assertThat(t1.byAlgorithm.map { it.algorithm })
            .isEqualTo(listOf(ApiPredictionAlgorithm.KALMAN, ApiPredictionAlgorithm.SCHEDULE_ADHERENCE))
        val kalman = t1.byAlgorithm.first()
        assertThat(kalman.sampleCount).isEqualTo(4)
        assertThat(kalman.meanAbsErrorSec).isEqualTo((30 + 5 + 60 + 10) / 4.0)
        val schedule = t1.byAlgorithm.last()
        assertThat(schedule.sampleCount).isEqualTo(2)
        assertThat(schedule.meanErrorSec).isEqualTo((-90 + 50) / 2.0)
    }

    @Test
    fun `a trip's replay lines up every algorithm's earliest prediction per horizon with the actual arrival`() {
        val replay = replays.tripReplay("a", "T1", day)

        assertThat(replay).isNotNull()
        replay!!
        assertThat(replay.algorithms).isEqualTo(listOf(ApiPredictionAlgorithm.KALMAN, ApiPredictionAlgorithm.SCHEDULE_ADHERENCE))
        assertThat(replay.horizonsSec).isEqualTo(listOf(300, 600))
        val run = replay.runs.single()
        assertThat(run.vehicleId).isEqualTo("bus-1")
        assertThat(run.stops.map { it.stopId }).isEqualTo(listOf("S1", "S2", "S3", "S4"))

        val s1 = run.stops[0]
        assertThat(s1.actualArrival).isNull()
        assertThat(s1.predictions).isEmpty()

        val s2 = run.stops[1]
        assertThat(s2.scheduledArrival).isEqualTo(
            day
                .atTime(8, 10)
                .atZone(zone)
                .toInstant()
                .toString(),
        )
        assertThat(s2.actualArrival).isEqualTo(
            day
                .atTime(8, 11)
                .atZone(zone)
                .toInstant()
                .toString(),
        )
        assertThat(s2.predictions.map { Triple(it.algorithm, it.horizonSec, it.errorSec) }).isEqualTo(
            listOf(
                Triple(ApiPredictionAlgorithm.KALMAN, 300, 30),
                Triple(ApiPredictionAlgorithm.KALMAN, 600, 60),
                Triple(ApiPredictionAlgorithm.SCHEDULE_ADHERENCE, 300, -90),
                Triple(ApiPredictionAlgorithm.SCHEDULE_ADHERENCE, 600, null),
            ),
        )
        assertThat(s2.predictions.first().leadSec).isEqualTo(240)
    }

    @Test
    fun `a trip with nothing scored on the day has no replay`() {
        assertThat(replays.tripReplay("a", "T1", day.minusDays(1))).isNull()
        assertThat(replays.tripReplay("a", "nope", day)).isNull()
        assertThat(replays.tripAccuracy("a", "RB", day)).isEmpty()
    }
}
