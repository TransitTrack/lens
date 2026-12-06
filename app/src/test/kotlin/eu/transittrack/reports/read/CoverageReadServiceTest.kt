package eu.transittrack.reports.read

import java.time.Instant
import java.time.LocalDate
import kotlin.test.Test

import assertk.assertFailure
import assertk.assertThat
import assertk.assertions.containsExactly
import assertk.assertions.isEmpty
import assertk.assertions.isEqualTo
import assertk.assertions.isInstanceOf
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
import eu.transittrack.avl.model.AvlReportRow
import eu.transittrack.avl.model.AvlReportRowRepository
import eu.transittrack.avl.model.MatchStatus
import eu.transittrack.avl.model.VehicleMatch
import eu.transittrack.avl.model.VehicleMatchRepository
import eu.transittrack.gtfs.download.FeedDownloader
import eu.transittrack.gtfs.feed.FeedInput
import eu.transittrack.gtfs.feed.GtfsFeedService
import eu.transittrack.gtfs.ingest.IngestionService
import eu.transittrack.gtfs.model.TripRepository
import eu.transittrack.gtfs.support.FixtureDownloader
import eu.transittrack.schedule.model.StopPathRepository
import eu.transittrack.support.PostgresPerClassTest

/**
 * Coverage counts [VehicleMatch] rows per agency-local day, route and trip. `schedule-edge` facts:
 * route RA has trips E1/E2/EF, route RB has trip E3. Seeded: E1 three times and E2 once on the
 * first day, E1 once just after local midnight on the next day (so a UTC-based bucket would be
 * wrong), nothing for RB.
 */
@SpringBootTest(
    classes = [eu.transittrack.Application::class],
    properties = ["transittrack.avl.enabled=true"],
)
@Import(CoverageReadServiceTest.Stub::class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class CoverageReadServiceTest(
    @Autowired val service: CoverageReadService,
    @Autowired val feedService: GtfsFeedService,
    @Autowired val ingestion: IngestionService,
    @Autowired val factory: AvlMatchContextFactory,
    @Autowired val trips: TripRepository,
    @Autowired val feeds: AvlFeedRepository,
    @Autowired val reports: AvlReportRowRepository,
    @Autowired val vehicleMatches: VehicleMatchRepository,
) : PostgresPerClassTest() {
    @TestConfiguration(proxyBeanMethods = false)
    class Stub {
        @Bean
        @Primary
        fun dl(): FeedDownloader = FixtureDownloader("schedule-edge")
    }

    private var feedId = 0L
    private val day1: LocalDate = LocalDate.of(2026, 9, 7)
    private val day2: LocalDate = day1.plusDays(1)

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

        fun insertMatch(
            tripId: String,
            routeId: String,
            date: LocalDate,
            hour: Int,
            minute: Int,
        ) {
            val at = date.atTime(hour, minute).atZone(ctx.zone).toInstant()
            val tripRow = trips.findByTripId(ctx.revisionId, tripId)!!
            val reportId =
                reports
                    .save(
                        AvlReportRow(
                            feedCode = feed.code, vehicleId = "bus-$tripId", vehicleLabel = null, ts = at,
                            lat = 51.1, lon = 17.0, bearing = null, speedMps = null, odometerM = null,
                            descTripId = tripId, descRouteId = routeId, descDirectionId = 0,
                            descStartDate = date, descStartTimeSec = null,
                            descScheduleRelationship = null, currentStopSequence = null, currentStopId = null,
                            currentStatus = null, occupancyStatus = null, congestionLevel = null,
                            matchStatus = MatchStatus.PENDING, matchedAt = null, createdAt = at,
                        ),
                    ).id!!
            vehicleMatches.save(
                VehicleMatch(
                    avlReportId = reportId, feedCode = feed.code, vehicleId = "bus-$tripId", ts = at,
                    revisionId = ctx.revisionId, tripRowId = tripRow.id!!, blockPk = null,
                    tripPatternId = tripRow.tripPatternId, stopPathIndex = 1,
                    distanceAlongTripM = 0.0, deviationM = 0.0, scheduleAdherenceSec = 0,
                    snappedLat = 51.1, snappedLon = 17.0, heading = null, score = null, createdAt = at,
                ),
            )
        }

        insertMatch("E1", "RA", day1, 8, 0)
        insertMatch("E1", "RA", day1, 8, 30)
        insertMatch("E1", "RA", day1, 9, 0)
        insertMatch("E2", "RA", day1, 9, 30)
        insertMatch("E1", "RA", day2, 0, 30)
    }

    @AfterAll
    fun tearDown() {
        vehicleMatches.deleteAll()
        reports.deleteAll()
        feeds.deleteById(feedId)
    }

    @Test
    fun `rejects an inverted range`() {
        assertFailure { service.coverage("g", "2026-09-08", "2026-09-07", null) }
            .isInstanceOf(IllegalArgumentException::class)
    }

    @Test
    fun `rejects an unknown feed`() {
        assertFailure { service.coverage("nope", day1.toString(), day1.toString(), null) }
            .isInstanceOf(IllegalArgumentException::class)
    }

    @Test
    fun `buckets days in the agency time zone and omits days without data`() {
        val c = service.coverage("g", day1.minusDays(2).toString(), day2.plusDays(2).toString(), null)

        assertThat(c.days.map { it.date }).containsExactly(day1.toString(), day2.toString())
        assertThat(c.days.map { it.matchCount }).containsExactly(4L, 1L)
        assertThat(c.days.map { it.tripCount }).containsExactly(2, 1)
    }

    @Test
    fun `lists routes with data in the range only`() {
        val c = service.coverage("g", day2.toString(), day2.toString(), null)

        assertThat(c.days.map { it.date }).containsExactly(day2.toString())
        assertThat(c.routes.map { it.routeId }).containsExactly("RA")
        assertThat(c.routes.single().matchCount).isEqualTo(1L)
    }

    @Test
    fun `lists trips only for the requested route`() {
        val ra = service.coverage("g", day1.toString(), day2.toString(), "RA")
        assertThat(ra.trips.map { it.tripId }).containsExactly("E1", "E2")
        assertThat(ra.trips.map { it.matchCount }).containsExactly(4L, 1L)

        val rb = service.coverage("g", day1.toString(), day2.toString(), "RB")
        assertThat(rb.trips).isEmpty()

        val none = service.coverage("g", day1.toString(), day2.toString(), null)
        assertThat(none.trips).isEmpty()
    }

    @Test
    fun `empty range returns empty lists`() {
        val c = service.coverage("g", "2020-01-01", "2020-01-02", null)

        assertThat(c.days).isEmpty()
        assertThat(c.routes).isEmpty()
    }
}
